package com.bankmicroservices.core;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.bankmicroservices.core.IdentityService.SESSION_COOKIE;

@RestController
@RequestMapping("/api")
class BankController {
    private final IdentityService identity;
    private final LedgerService ledger;
    private final boolean secureCookies;
    private final PaystackService paystack;
    private final PaystackClient paystackClient;
    private final JsonMapper json;

    BankController(IdentityService identity, LedgerService ledger, PaystackService paystack,
                   PaystackClient paystackClient, JsonMapper json,
                   @Value("${bank.secure-cookies}") boolean secureCookies) {
        this.identity = identity;
        this.ledger = ledger;
        this.secureCookies = secureCookies;
        this.paystack = paystack;
        this.paystackClient = paystackClient;
        this.json = json;
    }

    @PostMapping(path = "/auth/signup", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<IdentityService.Customer> signup(@RequestBody Signup body) {
        return authenticated(HttpStatus.CREATED, identity.register(body.fullName(), body.email(), body.password()));
    }

    @PostMapping(path = "/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<IdentityService.Customer> login(@RequestBody Signin body,
            @CookieValue(name = SESSION_COOKIE, required = false) String token) {
        return authenticated(HttpStatus.OK, identity.signIn(body.email(), body.password(), token));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@CookieValue(name = SESSION_COOKIE, required = false) String token) {
        identity.revoke(token);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    @GetMapping("/me")
    IdentityService.Customer me(@CookieValue(name = SESSION_COOKIE, required = false) String token) {
        return identity.requireCustomer(token);
    }

    @GetMapping("/account")
    LedgerService.Dashboard account(@CookieValue(name = SESSION_COOKIE, required = false) String token,
                                     @RequestParam(defaultValue = "9223372036854775807") long before) {
        if (before < 1) {
            throw ApiException.invalid("Invalid transaction cursor.");
        }
        return ledger.dashboard(identity.requireCustomer(token).id(), before);
    }

    @PostMapping(path = "/movements/{operation}", consumes = MediaType.APPLICATION_JSON_VALUE)
    LedgerService.Movement move(@CookieValue(name = SESSION_COOKIE, required = false) String token,
                                @PathVariable String operation, @RequestHeader("Idempotency-Key") String key,
                                @RequestBody MovementRequest body) {
        UUID customer = identity.requireCustomer(token).id();
        LedgerService.Kind kind = switch (operation) {
            case "transfer" -> LedgerService.Kind.TRANSFER;
            case "top-up" -> LedgerService.Kind.SANDBOX_TOP_UP;
            case "withdraw" -> LedgerService.Kind.SANDBOX_WITHDRAWAL;
            default -> throw new ApiException(HttpStatus.NOT_FOUND, "Unknown movement type.");
        };
        return ledger.post(customer, kind, body.amount(), body.accountNumber(), requestKey(key));
    }

    @GetMapping("/funding")
    Map<String, Boolean> funding(@CookieValue(name = SESSION_COOKIE, required = false) String token) {
        identity.requireCustomer(token);
        return Map.of("paystackTest", paystack.enabled());
    }

    @PostMapping(path = "/paystack/checkouts", consumes = MediaType.APPLICATION_JSON_VALUE)
    PaystackService.Checkout checkout(@CookieValue(name = SESSION_COOKIE, required = false) String token,
            @RequestHeader("Idempotency-Key") String key, @RequestBody MovementRequest body) {
        return paystack.start(identity.requireCustomer(token), body.amount(), requestKey(key));
    }

    @PostMapping("/paystack/checkouts/{reference}/verify")
    PaystackService.CheckoutStatus verifyCheckout(
            @CookieValue(name = SESSION_COOKIE, required = false) String token, @PathVariable String reference) {
        return paystack.verify(identity.requireCustomer(token).id(), reference);
    }

    @PostMapping(path = "/paystack/webhook", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> paystackWebhook(
            @RequestHeader(name = "Paystack-Signature", required = false) String signature,
            @RequestHeader(name = "X-Paystack-Signature", required = false) String legacy,
            HttpServletRequest request) throws IOException {
        paystack.requireEnabled();
        byte[] body = request.getInputStream().readNBytes(65_537);
        if (body.length > 65_536) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        if (!paystackClient.validSignature(body, signature, legacy)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode event = json.readTree(body);
        if ("charge.success".equals(event.path("event").asText())) {
            paystack.queue(event.path("data").path("reference").asText());
        }
        return ResponseEntity.ok().build();
    }

    private static UUID requestKey(String key) {
        try {
            UUID parsed = UUID.fromString(key);
            if (parsed.toString().equalsIgnoreCase(key)) {
                return parsed;
            }
        } catch (IllegalArgumentException error) {
            throw ApiException.invalid("Supply a valid request key.");
        }
        throw ApiException.invalid("Supply a valid request key.");
    }

    @GetMapping("/statement")
    ResponseEntity<String> statement(@CookieValue(name = SESSION_COOKIE, required = false) String token,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        String csv = ledger.statement(identity.requireCustomer(token).id(), from, to);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bank-statement.csv\"").body(csv);
    }

    private ResponseEntity<IdentityService.Customer> authenticated(HttpStatus status, IdentityService.Login login) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.SET_COOKIE, cookie(login.token(), IdentityService.SESSION_DURATION))
                .body(login.customer());
    }

    private String cookie(String value, Duration age) {
        return ResponseCookie.from(SESSION_COOKIE, value).httpOnly(true).secure(secureCookies)
                .sameSite("Strict").path("/").maxAge(age).build().toString();
    }

    record Signup(String fullName, String email, String password) {}
    record Signin(String email, String password) {}
    record MovementRequest(String amount, String accountNumber) {}
}
