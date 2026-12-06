package com.bankmicroservices.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class IdentityService {
    static final String SESSION_COOKIE = "bank_session";
    static final Duration SESSION_DURATION = Duration.ofHours(8);
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final JdbcClient db;
    private final SecureRandom random = new SecureRandom();
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummyHash = passwords.encode(UUID.randomUUID().toString());

    IdentityService(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    Login register(String fullName, String email, String password) {
        String name = fullName == null ? "" : fullName.strip();
        String address = normalizeEmail(email);
        if (name.length() < 2 || name.length() > 80 || name.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.invalid("Enter a name between 2 and 80 characters.");
        }
        if (address.length() > 254 || !EMAIL.matcher(address).matches()
                || address.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.invalid("Enter a valid email address.");
        }
        if (!validPassword(password) || password.length() < 12) {
            throw ApiException.invalid("Use at least 12 characters and at most 72 bytes for your password.");
        }
        UUID customer = UUID.randomUUID();
        int rows = db.sql("""
                INSERT INTO customer (id, full_name, email, password_hash)
                VALUES (:id, :name, :email, :hash) ON CONFLICT (email) DO NOTHING
                """).param("id", customer).param("name", name).param("email", address)
                .param("hash", passwords.encode(password)).update();
        if (rows == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "An account with this email already exists.");
        }
        db.sql("""
                INSERT INTO ledger_account (id, customer_id, account_number, kind)
                VALUES (:id, :customer, nextval('customer_account_number')::text, 'CUSTOMER')
                """).param("id", UUID.randomUUID()).param("customer", customer).update();
        return new Login(new Customer(customer, name, address), createSession(customer));
    }

    @Transactional
    Login signIn(String email, String password, String previousToken) {
        if (!validPassword(password)) {
            throw invalidCredentials();
        }
        var credential = db.sql("SELECT id, full_name, email, password_hash FROM customer WHERE email = :email")
                .param("email", normalizeEmail(email))
                .query((rs, row) -> new Credential(
                        new Customer(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email")),
                        rs.getString("password_hash")))
                .optional();
        boolean valid = passwords.matches(password, credential.map(Credential::hash).orElse(dummyHash));
        if (!valid || credential.isEmpty()) {
            throw invalidCredentials();
        }
        Customer customer = credential.get().customer();
        revoke(previousToken);
        return new Login(customer, createSession(customer.id()));
    }

    Customer requireCustomer(String token) {
        if (usableToken(token)) {
            var customer = db.sql("""
                    SELECT c.id, c.full_name, c.email
                    FROM customer_session s JOIN customer c ON c.id = s.customer_id
                    WHERE s.token_hash = :hash AND s.expires_at > now()
                    """).param("hash", digest(token)).query(Customer.class).optional();
            if (customer.isPresent()) {
                return customer.get();
            }
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    void revoke(String token) {
        if (usableToken(token)) {
            db.sql("DELETE FROM customer_session WHERE token_hash = :hash").param("hash", digest(token)).update();
        }
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    void removeExpiredSessions() {
        db.sql("DELETE FROM customer_session WHERE expires_at <= now()").update();
    }

    private String createSession(UUID customer) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.sql("""
                INSERT INTO customer_session (token_hash, customer_id, expires_at)
                VALUES (:hash, :customer, now() + (:seconds * interval '1 second'))
                """).param("hash", digest(token)).param("customer", customer)
                .param("seconds", SESSION_DURATION.toSeconds()).update();
        return token;
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean validPassword(String password) {
        return password != null && !password.isEmpty() && password.indexOf(0) < 0
                && password.length() <= 72 && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static boolean usableToken(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "Email or password is incorrect.");
    }

    record Customer(UUID id, String fullName, String email) {}
    record Login(Customer customer, String token) {}
    private record Credential(Customer customer, String hash) {}
}
