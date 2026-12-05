package dev.branchbraid.platform;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class AuthSecurity {
    @Bean
    PasswordEncoder passwordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    UserDetailsService accountDetails(JdbcClient jdbc) {
        return email -> jdbc.sql("""
                SELECT email, password_hash FROM accounts
                WHERE email = :email AND email_verified_at IS NOT NULL AND password_hash IS NOT NULL
                """)
            .param("email", AuthController.normalizeEmail(email))
            .query((row, index) -> User.withUsername(row.getString("email"))
                .password(row.getString("password_hash")).roles("USER").build())
            .optional()
            .orElseThrow(() -> new UsernameNotFoundException("Account not found"));
    }

    @Bean
    SecurityFilterChain authChain(HttpSecurity http) throws Exception {
        return http
            .csrf(csrf -> csrf.ignoringRequestMatchers("/v1/billing/stripe/webhook", "/v1/project-setup/proposals"))
            .authorizeHttpRequests(requests -> requests
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/v1/auth/csrf", "/v1/auth/registration-config",
                    "/v1/github/callback", "/project-setup", "/v1/project-setup/manifest",
                    HelperDownloads.PROJECT_PATH, HelperDownloads.MCP_PATH).permitAll()
                .requestMatchers(HttpMethod.HEAD, HelperDownloads.PROJECT_PATH, HelperDownloads.MCP_PATH).permitAll()
                .requestMatchers(HttpMethod.POST, "/v1/auth/register", "/v1/auth/verify-email", "/v1/auth/login",
                    "/v1/github/sign-in", "/v1/billing/stripe/webhook", "/v1/project-setup/proposals").permitAll()
                .anyRequest().authenticated())
            .requestCache(cache -> cache.disable())
            .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, error) ->
                response.setStatus(401)))
            .formLogin(login -> login.loginProcessingUrl("/v1/auth/login")
                .usernameParameter("email")
                .successHandler((request, response, authentication) -> response.setStatus(204))
                .failureHandler((request, response, error) -> response.setStatus(401)))
            .logout(logout -> logout.logoutUrl("/v1/auth/logout")
                .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
            .build();
    }
}
