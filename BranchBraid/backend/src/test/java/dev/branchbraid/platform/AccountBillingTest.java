package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AccountBillingTest {
    @Test
    void trialAndSubscriptionExpireAtTheirExactDeadlines() {
        var now = Instant.parse("2026-11-25T10:00:00Z");
        var trial = now.plus(Duration.ofDays(30));
        var paid = trial.plus(Duration.ofDays(5));
        assertEquals("trial", AccountBilling.Status.at(trial, null, false, false, now).plan());
        assertTrue(AccountBilling.Status.at(trial, null, false, false, trial.minusNanos(1)).privateAccess());
        assertFalse(AccountBilling.Status.at(trial, null, false, false, trial).privateAccess());
        assertEquals("subscribed", AccountBilling.Status.at(trial, paid, true, true, trial).plan());
        assertFalse(AccountBilling.Status.at(trial, paid, true, true, paid).privateAccess());
    }

    @Test
    void webhookRequiresAnAuthenticFreshSignatureForTheExactPayload() throws Exception {
        var now = Instant.parse("2026-11-25T10:00:00Z");
        var body = "{ \"type\":\"customer.subscription.updated\" }".getBytes(StandardCharsets.UTF_8);
        var secret = "whsec_example_for_test";
        String timestamp = Long.toString(now.getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
        String signature = "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(body));
        assertDoesNotThrow(() -> BillingController.verifySignature(signature, body, secret, now));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> BillingController.verifySignature(
            signature, "{}".getBytes(StandardCharsets.UTF_8), secret, now)).getStatusCode().value());
        assertThrows(ResponseStatusException.class, () -> BillingController.verifySignature(
            signature, body, secret, now.plusSeconds(301)));
    }
}
