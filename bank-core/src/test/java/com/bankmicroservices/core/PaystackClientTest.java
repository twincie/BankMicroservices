package com.bankmicroservices.core;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class PaystackClientTest {
    private static final String TEST_KEY = "sk_test_fixture";
    private static final String SIGNING_SECRET = "whsec_fixture";
    private static final String ORIGIN = "https://bank.example.test";
    private static final String REFERENCE = "fb-9bcf39ea-80ea-4da3-b800-e69dec935964";
    private static final byte[] BODY = "{\"event\":\"charge.success\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void refusesLiveKeysAndInsecureCallbackOrigins() {
        assertFalse(new PaystackClient("", "", "").enabled());
        assertThrows(IllegalArgumentException.class, () -> new PaystackClient("sk_live_fixture", "", ORIGIN));
        assertThrows(IllegalArgumentException.class, () -> new PaystackClient(TEST_KEY, "", "http://localhost"));
    }

    @Test
    void validatesTimestampedSignatureOverTheRawBody() throws Exception {
        var paystack = new PaystackClient(TEST_KEY, SIGNING_SECRET, ORIGIN);
        long now = Instant.now().getEpochSecond();
        String signature = header(now, BODY);
        assertTrue(paystack.validSignature(BODY, signature, null));
        assertFalse(paystack.validSignature("{}".getBytes(StandardCharsets.UTF_8), signature, null));
        assertFalse(paystack.validSignature(BODY, header(now - 600, BODY), null));
        assertFalse(paystack.validSignature(BODY, header(now + 600, BODY), null));
        assertFalse(paystack.validSignature(BODY, null, mac(TEST_KEY, BODY)));
    }

    @Test
    void validatesLegacySignatureWhenNoSigningSecretIsConfigured() throws Exception {
        var paystack = new PaystackClient(TEST_KEY, "", ORIGIN);
        assertTrue(paystack.validSignature(BODY, null, mac(TEST_KEY, BODY)));
        assertFalse(paystack.validSignature(BODY, null, mac(SIGNING_SECRET, BODY)));
        assertFalse(paystack.validSignature(BODY, null, null));
    }

    @Test
    void creditsOnlyAMatchingSuccessfulNgnTestPayment() {
        var result = JsonMapper.builder().build().createObjectNode()
                .put("reference", REFERENCE).put("amount", 12345).put("currency", "NGN")
                .put("domain", "test").put("status", "success").put("id", 99);
        assertEquals(99, PaystackClient.verifiedCharge(result, REFERENCE, 12345).id());
        assertThrows(ApiException.class, () -> PaystackClient.verifiedCharge(result, "other", 12345));
        assertThrows(ApiException.class, () -> PaystackClient.verifiedCharge(result, REFERENCE, 12346));
        assertThrows(ApiException.class, () -> PaystackClient.verifiedCharge(
                result.deepCopy().put("currency", "USD"), REFERENCE, 12345));
        assertThrows(ApiException.class, () -> PaystackClient.verifiedCharge(
                result.deepCopy().put("domain", "live"), REFERENCE, 12345));
        assertThrows(ApiException.class, () -> PaystackClient.verifiedCharge(
                result.deepCopy().put("amount", 12345.0), REFERENCE, 12345));
        assertNull(PaystackClient.verifiedCharge(result.deepCopy().put("status", "pending"), REFERENCE, 12345));
    }

    private static String header(long timestamp, byte[] body) throws Exception {
        String signed = timestamp + "." + new String(body, StandardCharsets.UTF_8);
        return "t=" + timestamp + ",v1=whk_fixture:" + mac(SIGNING_SECRET, signed.getBytes(StandardCharsets.UTF_8));
    }

    private static String mac(String key, byte[] value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        return HexFormat.of().formatHex(mac.doFinal(value));
    }
}
