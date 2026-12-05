package dev.branchbraid.platform;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
class RegistrationCaptcha {
    private static final String VERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";
    private static final String TEST_SITE_KEY = "1x00000000000000000000AA";
    private static final String TEST_SECRET_KEY = "1x0000000000000000000000000000000AA";

    private final RestClient client;
    private final String siteKey;
    private final String secret;
    private final String hostname;
    private final boolean testMode;

    RegistrationCaptcha(@Value("${branchbraid.turnstile.site-key}") String siteKey,
                        @Value("${branchbraid.turnstile.secret-key}") String secret,
                        @Value("${branchbraid.turnstile.test-mode}") boolean testMode,
                        @Value("${branchbraid.registration.public-origin}") String publicOrigin) {
        this.hostname = URI.create(publicOrigin).getHost();
        this.testMode = testMode;
        if (testMode && !("localhost".equals(hostname) || "127.0.0.1".equals(hostname))) {
            throw new IllegalArgumentException("Turnstile test mode requires a loopback public origin");
        }
        this.siteKey = testMode ? TEST_SITE_KEY : siteKey;
        this.secret = testMode ? TEST_SECRET_KEY : secret;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    String siteKey() {
        return secret.isBlank() || hostname == null ? "" : siteKey;
    }

    void verify(String token) {
        if (siteKey().isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (token.isBlank() || token.length() > 2048
                || (testMode && !"XXXX.DUMMY.TOKEN.XXXX".equals(token))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        var body = new LinkedMultiValueMap<String, String>();
        body.add("secret", secret);
        body.add("response", token);
        SiteVerification result;
        try {
            result = client.post().uri(VERIFY_URL)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(body).retrieve().body(SiteVerification.class);
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (result == null || !result.success()
                || (!testMode && !(hostname.equals(result.hostname()) && "register".equals(result.action())))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
    }

    record SiteVerification(boolean success, String hostname, String action) {}
}
