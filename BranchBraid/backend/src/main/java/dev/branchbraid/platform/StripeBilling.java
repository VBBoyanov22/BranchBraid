package dev.branchbraid.platform;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@Component
class StripeBilling {
    private final RestClient client;
    private final String key;
    private final String webhookSecret;
    private final String price;
    private final URI origin;

    StripeBilling(@Value("${branchbraid.billing.stripe-key}") String key,
                  @Value("${branchbraid.billing.webhook-secret}") String webhookSecret,
                  @Value("${branchbraid.billing.price}") String price,
                  @Value("${branchbraid.billing.origin}") String origin) {
        this.key = key;
        this.webhookSecret = webhookSecret;
        this.price = price;
        this.origin = URI.create(origin);
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.client = RestClient.builder().baseUrl("https://api.stripe.com")
            .requestFactory(factory)
            .defaultHeader("Stripe-Version", "2025-03-31.basil")
            .defaultHeaders(headers -> headers.setBearerAuth(key))
            .build();
    }

    boolean configured() {
        String host = origin.getHost();
        boolean local = "127.0.0.1".equals(host) || "localhost".equals(host);
        return (key.startsWith("sk_") || key.startsWith("rk_")) && webhookSecret.startsWith("whsec_")
            && price.matches("price_[A-Za-z0-9]+") && host != null
            && origin.getUserInfo() == null && origin.getQuery() == null && origin.getFragment() == null
            && (origin.getPath().isEmpty() || "/".equals(origin.getPath()))
            && ("https".equals(origin.getScheme()) || (local && "http".equals(origin.getScheme())
                && (key.startsWith("sk_test_") || key.startsWith("rk_test_"))));
    }

    String webhookSecret() {
        return webhookSecret;
    }

    String customer(long accountId, String email) {
        var fields = new LinkedMultiValueMap<String, String>();
        fields.add("email", email);
        return required(post("/v1/customers", fields, "branchbraid-account-" + accountId), "id");
    }

    Checkout checkout(long accountId, String customer, long generation) {
        var fields = new LinkedMultiValueMap<String, String>();
        fields.add("mode", "subscription");
        fields.add("customer", customer);
        fields.add("line_items[0][price]", price);
        fields.add("line_items[0][quantity]", "1");
        fields.add("payment_method_types[0]", "card");
        fields.add("success_url", origin.resolve("/account?billing=checkout#billing").toString());
        fields.add("cancel_url", origin.resolve("/account").toString());
        // Stable parameters allow retries when Stripe responded but the database write did not commit.
        long hour = Instant.now().getEpochSecond() / 3600;
        fields.add("expires_at", Long.toString((hour + 2) * 3600));
        JsonNode response = post("/v1/checkout/sessions", fields, "branchbraid-checkout-" + accountId + "-"
            + price + "-" + generation + "-" + hour);
        String url = required(response, "url");
        Instant expires = Instant.ofEpochSecond(response.path("expires_at").asLong(0));
        if (!expires.isAfter(Instant.now())) throw unavailable();
        return new Checkout(url, expires);
    }

    String portal(String customer) {
        var fields = new LinkedMultiValueMap<String, String>();
        fields.add("customer", customer);
        fields.add("return_url", origin.resolve("/account").toString());
        return required(post("/v1/billing_portal/sessions", fields, null), "url");
    }

    Subscription subscription(String customer) {
        try {
            var subscriptions = client.get().uri("/v1/subscriptions?customer={customer}&status=all&limit=100",
                customer).retrieve().body(JsonNode.class);
            if (subscriptions == null || !subscriptions.path("data").isArray()
                    || subscriptions.path("has_more").asBoolean(false)) throw unavailable();
            Instant latest = null;
            boolean manage = false;
            for (JsonNode subscription : subscriptions.path("data")) {
                String status = subscription.path("status").asString();
                for (JsonNode item : subscription.path("items").path("data")) {
                    if (!price.equals(item.path("price").path("id").asString())) continue;
                    if (switch (status) {
                        case "active", "past_due", "unpaid", "paused", "trialing" -> true;
                        default -> false;
                    }) manage = true;
                    if (!"active".equals(status)) continue;
                    long epoch = item.path("current_period_end").asLong(0);
                    if (epoch <= 0) throw unavailable();
                    Instant end = Instant.ofEpochSecond(epoch);
                    if (latest == null || end.isAfter(latest)) latest = end;
                }
            }
            return new Subscription(latest, manage);
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    private JsonNode post(String path, LinkedMultiValueMap<String, String> fields, String idempotencyKey) {
        try {
            var request = client.post().uri(path).contentType(MediaType.APPLICATION_FORM_URLENCODED);
            if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
            return request.body(fields).retrieve().body(JsonNode.class);
        } catch (RestClientException failure) {
            throw unavailable();
        }
    }

    private static String required(JsonNode response, String field) {
        if (response == null || !response.path(field).isString() || response.path(field).asString().isBlank()) {
            throw unavailable();
        }
        return response.path(field).asString();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Billing provider unavailable");
    }

    record Checkout(String url, Instant expires) {}
    record Subscription(Instant paidUntil, boolean manage) {}
}
