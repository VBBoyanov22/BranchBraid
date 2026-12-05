package dev.branchbraid.platform;

import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/auth")
class AuthController {
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern UPPERCASE = Pattern.compile("\\p{Lu}");
    private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
    private static final Pattern SYMBOL = Pattern.compile("[\\p{P}\\p{S}]");
    private final RegistrationService registration;
    private final RegistrationCaptcha captcha;

    AuthController(RegistrationService registration, RegistrationCaptcha captcha) {
        this.registration = registration;
        this.captcha = captcha;
    }

    @GetMapping("/csrf")
    CsrfResponse csrf(CsrfToken csrf) {
        return new CsrfResponse(csrf.getHeaderName(), csrf.getToken());
    }

    @GetMapping("/registration-config")
    RegistrationConfig registrationConfig() {
        return new RegistrationConfig(registration.mailConfigured() ? captcha.siteKey() : "");
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void register(@RequestParam String email, @RequestParam String password,
                  @RequestParam String passwordConfirmation, @RequestParam String captchaToken) {
        String normalized = normalizeEmail(email);
        if (!validEmail(normalized)
                || !validNewPassword(password)
                || !password.equals(passwordConfirmation)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        captcha.verify(captchaToken);
        registration.register(normalized, password);
    }

    @PostMapping("/verify-email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verifyEmail(@RequestParam String token) {
        if (!registration.verify(token)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    static boolean validEmail(String email) {
        return email.length() <= 254 && EMAIL.matcher(email).matches();
    }

    static boolean validNewPassword(String password) {
        return password.length() >= 12 && password.length() <= 256
            && UPPERCASE.matcher(password).find()
            && DIGIT.matcher(password).find()
            && SYMBOL.matcher(password).find();
    }

    record CsrfResponse(String headerName, String token) {}
    record RegistrationConfig(String captchaSiteKey) {}
}
