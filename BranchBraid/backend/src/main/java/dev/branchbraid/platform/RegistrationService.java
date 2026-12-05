package dev.branchbraid.platform;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class RegistrationService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final JavaMailSender mail;
    private final String from;
    private final URI origin;

    RegistrationService(JdbcClient jdbc, PasswordEncoder passwords, ObjectProvider<JavaMailSender> mail,
                        @Value("${branchbraid.registration.from}") String from,
                        @Value("${branchbraid.registration.public-origin}") String origin) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.mail = mail.getIfAvailable();
        this.from = from;
        this.origin = URI.create(origin);
    }

    boolean mailConfigured() {
        boolean loopback = "localhost".equals(origin.getHost()) || "127.0.0.1".equals(origin.getHost());
        return mail != null && !from.isBlank() && origin.getHost() != null
            && ("https".equals(origin.getScheme()) || (loopback && "http".equals(origin.getScheme())))
            && origin.getUserInfo() == null && origin.getQuery() == null && origin.getFragment() == null
            && ("".equals(origin.getPath()) || "/".equals(origin.getPath()));
    }

    @Transactional
    public void register(String email, String password) {
        if (!mailConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        int updated = jdbc.sql("""
                INSERT INTO accounts (email, password_hash, verification_token_hash, verification_expires_at)
                VALUES (:email, :password, :token, now() + interval '24 hours')
                ON CONFLICT (email) DO UPDATE SET
                    password_hash = EXCLUDED.password_hash,
                    verification_token_hash = EXCLUDED.verification_token_hash,
                    verification_expires_at = EXCLUDED.verification_expires_at
                WHERE accounts.email_verified_at IS NULL
                    AND accounts.verification_expires_at <= now() + interval '23 hours 59 minutes'
                """)
            .param("email", email)
            .param("password", passwords.encode(password))
            .param("token", digest(token))
            .update();
        if (updated == 0) {
            return;
        }

        var message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject("Verify your BranchBraid email");
        message.setText("""
            If you created a BranchBraid account, open this link to confirm your email:

            %s

            The link expires in 24 hours. If you did not sign up, ignore this message.
            """.formatted(origin.resolve("/verify-email#" + token)));
        try {
            mail.send(message);
        } catch (MailException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    boolean verify(String token) {
        return TOKEN.matcher(token).matches() && jdbc.sql("""
                UPDATE accounts
                SET email_verified_at = now(), verification_token_hash = NULL, verification_expires_at = NULL
                WHERE verification_token_hash = :token
                    AND verification_expires_at > now() AND email_verified_at IS NULL
                """)
            .param("token", digest(token))
            .update() == 1;
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
