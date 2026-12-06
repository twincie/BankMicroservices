package com.bankmicroservices.core;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;

@Component
class PaystackClient {
    private final RestClient http;
    private final String key;
    private final String webhookSecret;
    private final String callback;

    PaystackClient(@Value("${bank.paystack.test-key}") String key,
                   @Value("${bank.paystack.webhook-secret}") String webhookSecret,
                   @Value("${bank.paystack.public-origin}") String origin) {
        if (!key.isEmpty() && !key.matches("sk_test_[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("BANK_PAYSTACK_TEST_KEY must be a Paystack test key.");
        }
        if (!webhookSecret.isEmpty() && !webhookSecret.matches("whsec_[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("BANK_PAYSTACK_WEBHOOK_SECRET must be a signing secret.");
        }
        URI site = origin.isEmpty() ? null : URI.create(origin);
        if (!key.isEmpty() && (site == null || !"https".equals(site.getScheme()) || site.getHost() == null
                || site.getUserInfo() != null || site.getQuery() != null || site.getFragment() != null
                || !(site.getPath().isEmpty() || "/".equals(site.getPath())))) {
            throw new IllegalArgumentException("Set BANK_PUBLIC_ORIGIN to the portal's HTTPS origin for Paystack.");
        }
        this.key = key;
        this.webhookSecret = webhookSecret;
        this.callback = site == null ? "" : site.resolve("/").toString();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.http = RestClient.builder().requestFactory(factory).baseUrl("https://api.paystack.co").build();
    }

    boolean enabled() {
        return !key.isEmpty();
    }

    String initialize(String email, String reference, long amountMinor) {
        try {
            JsonNode response = http.post().uri("/transaction/initialize")
                    .headers(headers -> headers.setBearerAuth(key)).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("email", email, "reference", reference, "amount", amountMinor,
                            "currency", "NGN", "callback_url", callback))
                    .retrieve().body(JsonNode.class);
            JsonNode data = requireData(response);
            URI url = URI.create(data.path("authorization_url").asText());
            if (!reference.equals(data.path("reference").asText()) || !"https".equals(url.getScheme())
                    || !"checkout.paystack.com".equals(url.getHost()) || url.getUserInfo() != null
                    || url.getPort() != -1) {
                throw unavailable();
            }
            return url.toString();
        } catch (RestClientException | IllegalArgumentException error) {
            throw unavailable();
        }
    }

    VerifiedCharge verify(String reference, long amountMinor) {
        try {
            JsonNode data = requireData(http.get().uri("/transaction/verify/{reference}", reference)
                    .headers(headers -> headers.setBearerAuth(key)).retrieve().body(JsonNode.class));
            return verifiedCharge(data, reference, amountMinor);
        } catch (RestClientException error) {
            throw unavailable();
        }
    }

    static VerifiedCharge verifiedCharge(JsonNode data, String reference, long amountMinor) {
        if (!"success".equals(data.path("status").asText())) {
            return null;
        }
        if (!reference.equals(data.path("reference").asText()) || !"NGN".equals(data.path("currency").asText())
                || !"test".equals(data.path("domain").asText())
                || !data.path("amount").isIntegralNumber() || !data.path("amount").canConvertToLong()
                || data.path("amount").asLong() != amountMinor
                || !data.path("id").isIntegralNumber() || !data.path("id").canConvertToLong()
                || data.path("id").asLong() < 1) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Paystack returned payment details that could not be matched.");
        }
        return new VerifiedCharge(data.path("id").asLong());
    }

    boolean validSignature(byte[] body, String signature, String legacySignature) {
        if (!webhookSecret.isEmpty()) {
            return validTimestampedSignature(body, signature, Instant.now().getEpochSecond());
        }
        return matches(hmac(key, null, body), legacySignature);
    }

    private boolean validTimestampedSignature(byte[] body, String header, long now) {
        if (header == null) {
            return false;
        }
        String timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String raw : header.split(",")) {
            String part = raw.strip();
            if (part.startsWith("t=")) {
                if (timestamp != null) {
                    return false;
                }
                timestamp = part.substring(2);
            } else if (part.startsWith("v1=")) {
                String[] pair = part.substring(3).split(":", 2);
                if (pair.length == 2 && pair[0].startsWith("whk_")) {
                    signatures.add(pair[1]);
                }
            }
        }
        if (timestamp == null || !timestamp.matches("[0-9]{1,12}")) {
            return false;
        }
        long signedAt = Long.parseLong(timestamp);
        if (signedAt < now - 300 || signedAt > now + 300) {
            return false;
        }
        byte[] expected = hmac(webhookSecret, timestamp + ".", body);
        return signatures.stream().anyMatch(value -> matches(expected, value));
    }

    private static boolean matches(byte[] expected, String value) {
        return value != null && value.matches("[0-9a-f]{128}")
                && MessageDigest.isEqual(expected, HexFormat.of().parseHex(value));
    }

    private static byte[] hmac(String secret, String prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            if (prefix != null) {
                mac.update(prefix.getBytes(StandardCharsets.US_ASCII));
            }
            return mac.doFinal(body);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC SHA-512 is unavailable", error);
        }
    }

    private static JsonNode requireData(JsonNode response) {
        if (response == null || !response.path("status").asBoolean(false) || !response.path("data").isObject()) {
            throw unavailable();
        }
        return response.path("data");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "Paystack could not complete this request. Try again shortly.");
    }

    record VerifiedCharge(long id) {}
}
