package dev.branchbraid.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/v1/billing")
class BillingController {
    private static final int MAX_EVENT_BYTES = 256 * 1024;
    private static final Set<String> SYNC_EVENTS = Set.of("customer.subscription.created",
        "customer.subscription.updated", "customer.subscription.deleted",
        "customer.subscription.paused", "customer.subscription.resumed", "checkout.session.completed");
    private final AccountBilling billing;
    private final StripeBilling stripe;
    private final ObjectMapper json;

    BillingController(AccountBilling billing, StripeBilling stripe, ObjectMapper json) {
        this.billing = billing;
        this.stripe = stripe;
        this.json = json;
    }

    @GetMapping
    ResponseEntity<AccountBilling.Status> status(Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(billing.status(principal.getName()));
    }

    @PostMapping("/checkout")
    ResponseEntity<Redirect> checkout(Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new Redirect(billing.checkout(principal.getName())));
    }

    @PostMapping("/portal")
    ResponseEntity<Redirect> portal(Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new Redirect(billing.portal(principal.getName())));
    }

    @PostMapping("/stripe/webhook")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void webhook(HttpServletRequest request, @RequestHeader("Stripe-Signature") String signature) throws IOException {
        if (!stripe.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        byte[] body = request.getInputStream().readNBytes(MAX_EVENT_BYTES + 1);
        if (body.length > MAX_EVENT_BYTES) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        verifySignature(signature, body, stripe.webhookSecret(), Instant.now());

        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (JacksonException invalid) {
            throw invalidEvent();
        }
        if (event == null || !event.isObject()) throw invalidEvent();
        if (SYNC_EVENTS.contains(event.path("type").asString())) {
            String customer = event.path("data").path("object").path("customer").asString();
            if (!customer.matches("cus_[A-Za-z0-9]+")) throw invalidEvent();
            billing.sync(customer);
        }
    }

    static void verifySignature(String header, byte[] body, String secret, Instant now) {
        String timestamp = null;
        var signatures = new ArrayList<byte[]>();
        for (String part : header.split(",")) {
            String field = part.trim();
            if (field.startsWith("t=")) {
                if (timestamp != null) throw invalidEvent();
                timestamp = field.substring(2);
            } else if (field.startsWith("v1=") && field.length() == 67) {
                try {
                    signatures.add(HexFormat.of().parseHex(field.substring(3)));
                } catch (IllegalArgumentException invalid) {
                    throw invalidEvent();
                }
            }
        }
        if (timestamp == null || !timestamp.matches("[0-9]{1,12}") || signatures.isEmpty()) throw invalidEvent();
        Instant eventTime = Instant.ofEpochSecond(Long.parseLong(timestamp));
        if (Duration.between(eventTime, now).abs().compareTo(Duration.ofMinutes(5)) > 0) throw invalidEvent();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            byte[] expected = mac.doFinal(body);
            if (signatures.stream().noneMatch(provided -> MessageDigest.isEqual(expected, provided))) throw invalidEvent();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static ResponseStatusException invalidEvent() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Stripe event");
    }

    record Redirect(String url) {}
}
