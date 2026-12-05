package dev.branchbraid.platform;

import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/auth")
class AccountController {
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;

    AccountController(JdbcClient jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    @GetMapping("/session")
    ResponseEntity<Account> session(Principal principal) {
        Account account = jdbc.sql("""
                SELECT email, display_name, email_verified_at IS NOT NULL AS email_verified,
                    github_user_id IS NOT NULL AS github_linked, password_hash IS NOT NULL AS has_password,
                    avatar.version AS avatar_version
                FROM accounts LEFT JOIN account_avatars avatar ON avatar.account_id = accounts.id
                WHERE email = :email AND email_verified_at IS NOT NULL
                """)
            .param("email", principal.getName())
            .query((row, index) -> new Account(row.getString("email"), row.getString("display_name"),
                row.getBoolean("email_verified"), row.getBoolean("github_linked"), row.getBoolean("has_password"),
                row.getString("avatar_version")))
            .optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(account);
    }

    @PostMapping("/account/profile")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateProfile(Principal principal, @RequestParam String displayName) {
        String name = displayName.strip();
        if (name.length() > 80 || name.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        int updated = jdbc.sql("""
                UPDATE accounts SET display_name = NULLIF(:name, '')
                WHERE email = :email AND email_verified_at IS NOT NULL
                """)
            .param("name", name)
            .param("email", principal.getName())
            .update();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    @PostMapping("/account/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changePassword(Principal principal, @RequestParam String currentPassword,
                        @RequestParam String password, @RequestParam String passwordConfirmation) {
        if (currentPassword.isEmpty() || currentPassword.length() > 256
                || !AuthController.validNewPassword(password) || !password.equals(passwordConfirmation)
                || currentPassword.equals(password)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        String owner = principal.getName();
        String hash = jdbc.sql("""
                SELECT password_hash FROM accounts
                WHERE email = :email AND email_verified_at IS NOT NULL AND password_hash IS NOT NULL
                """)
            .param("email", owner)
            .query(String.class)
            .optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        if (!passwords.matches(currentPassword, hash)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT);
        }

        int updated = jdbc.sql("""
                UPDATE accounts SET password_hash = :replacement
                WHERE email = :email AND password_hash = :previous AND email_verified_at IS NOT NULL
                """)
            .param("replacement", passwords.encode(password))
            .param("email", owner)
            .param("previous", hash)
            .update();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    record Account(String email, String displayName, boolean emailVerified, boolean githubLinked, boolean hasPassword,
                   String avatarVersion) {}
}
