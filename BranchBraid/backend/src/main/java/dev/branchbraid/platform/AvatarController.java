package dev.branchbraid.platform;

import java.io.IOException;
import java.security.Principal;
import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/auth/account/avatar")
class AvatarController {
    private final JdbcClient jdbc;

    AvatarController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping(produces = MediaType.IMAGE_JPEG_VALUE)
    ResponseEntity<byte[]> avatar(Principal principal, @RequestParam String v) {
        byte[] image = jdbc.sql("""
                SELECT avatar.image FROM account_avatars avatar
                JOIN accounts account ON account.id = avatar.account_id
                WHERE account.email = :email AND account.email_verified_at IS NOT NULL AND avatar.version = :version
                """)
            .param("email", principal.getName())
            .param("version", v)
            .query((row, index) -> row.getBytes("image"))
            .optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok()
            .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
            .varyBy(HttpHeaders.COOKIE)
            .eTag("\"" + v + "\"")
            .contentType(MediaType.IMAGE_JPEG)
            .body(image);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    AvatarVersion upload(Principal principal, @RequestParam MultipartFile photo) {
        AvatarImage avatar;
        try (var source = photo.getInputStream()) {
            avatar = AvatarImage.process(source);
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid profile photo");
        }

        long accountId = jdbc.sql("SELECT id FROM accounts WHERE email = :email AND email_verified_at IS NOT NULL")
            .param("email", principal.getName())
            .query(Long.class)
            .optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        jdbc.sql("""
                INSERT INTO account_avatars (account_id, version, image)
                VALUES (:account, :version, :image)
                ON CONFLICT (account_id) DO UPDATE SET version = EXCLUDED.version, image = EXCLUDED.image
                WHERE account_avatars.version <> EXCLUDED.version
                """)
            .param("account", accountId)
            .param("version", avatar.version())
            .param("image", avatar.bytes())
            .update();
        return new AvatarVersion(avatar.version());
    }

    @PostMapping("/remove")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Principal principal) {
        jdbc.sql("""
                DELETE FROM account_avatars avatar
                USING accounts account
                WHERE avatar.account_id = account.id AND account.email = :email AND account.email_verified_at IS NOT NULL
                """)
            .param("email", principal.getName())
            .update();
    }

    record AvatarVersion(String avatarVersion) {}
}
