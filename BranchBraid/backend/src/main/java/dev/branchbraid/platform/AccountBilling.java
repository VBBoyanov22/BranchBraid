package dev.branchbraid.platform;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class AccountBilling {
    private final JdbcClient jdbc;
    private final StripeBilling stripe;

    AccountBilling(JdbcClient jdbc, StripeBilling stripe) {
        this.jdbc = jdbc;
        this.stripe = stripe;
    }

    Status status(String email) {
        return jdbc.sql("""
                SELECT a.created_at + interval '720 hours' AS trial_ends_at, b.paid_until, b.stripe_customer_id
                FROM accounts a LEFT JOIN account_billing b ON b.account_id = a.id
                WHERE a.email = :email AND a.email_verified_at IS NOT NULL
                """)
            .param("email", email)
            .query((row, index) -> Status.at(instant(row, "trial_ends_at"), instant(row, "paid_until"),
                stripe.configured(), row.getString("stripe_customer_id") != null, Instant.now()))
            .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    boolean privateAccess(String email) {
        return status(email).privateAccess();
    }

    @Transactional
    public String checkout(String email) {
        requireStripe();
        long accountId = jdbc.sql("""
                SELECT id FROM accounts WHERE email = :email AND email_verified_at IS NOT NULL FOR UPDATE
                """)
            .param("email", email).query(Long.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var connection = jdbc.sql("""
                SELECT stripe_customer_id, checkout_url, checkout_expires_at, checkout_generation FROM account_billing
                WHERE account_id = :account
                """)
            .param("account", accountId)
            .query((row, index) -> new CheckoutConnection(row.getString("stripe_customer_id"),
                row.getString("checkout_url"), instant(row, "checkout_expires_at"), row.getLong("checkout_generation")))
            .optional();
        String customer;
        if (connection.isPresent()) {
            customer = connection.get().customer();
            var subscription = stripe.subscription(customer);
            updatePaidUntil(accountId, subscription.paidUntil());
            if (subscription.manage()) {
                return stripe.portal(customer);
            }
            if (connection.get().expires() != null && connection.get().expires().isAfter(Instant.now())) {
                return connection.get().url();
            }
        } else {
            customer = stripe.customer(accountId, email);
            jdbc.sql("""
                    INSERT INTO account_billing (account_id, stripe_customer_id) VALUES (:account, :customer)
                    """)
                .param("account", accountId).param("customer", customer).update();
        }

        long generation = connection.map(CheckoutConnection::generation).orElse(0L);
        var checkout = stripe.checkout(accountId, customer, generation);
        jdbc.sql("""
                UPDATE account_billing
                SET checkout_url = :url, checkout_expires_at = :expires, checkout_generation = checkout_generation + 1
                WHERE account_id = :account
                """)
            .param("url", checkout.url()).param("expires", utc(checkout.expires()))
            .param("account", accountId).update();
        return checkout.url();
    }

    String portal(String email) {
        requireStripe();
        String customer = jdbc.sql("""
                SELECT b.stripe_customer_id FROM account_billing b JOIN accounts a ON a.id = b.account_id
                WHERE a.email = :email AND a.email_verified_at IS NOT NULL
                """)
            .param("email", email).query(String.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return stripe.portal(customer);
    }

    @Transactional
    public void sync(String customer) {
        var accountId = jdbc.sql("""
                SELECT a.id FROM accounts a JOIN account_billing b ON b.account_id = a.id
                WHERE b.stripe_customer_id = :customer FOR UPDATE OF a
                """)
            .param("customer", customer).query(Long.class).optional();
        if (accountId.isPresent()) {
            updatePaidUntil(accountId.get(), stripe.subscription(customer).paidUntil());
        }
    }

    private void updatePaidUntil(long accountId, Instant paidUntil) {
        jdbc.sql("""
                UPDATE account_billing
                SET paid_until = :paidUntil,
                    checkout_url = CASE WHEN CAST(:paidUntil AS timestamptz) > now() THEN NULL ELSE checkout_url END,
                    checkout_expires_at = CASE WHEN CAST(:paidUntil AS timestamptz) > now() THEN NULL ELSE checkout_expires_at END
                WHERE account_id = :account
                """)
            .param("paidUntil", paidUntil == null ? null : utc(paidUntil), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
            .param("account", accountId).update();
    }

    private void requireStripe() {
        if (!stripe.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private static OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }

    record Status(String plan, boolean privateAccess, Instant trialEndsAt, Instant paidUntil,
                  boolean checkoutAvailable, boolean portalAvailable) {
        static Status at(Instant trial, Instant paid, boolean configured, boolean customer, Instant now) {
            boolean subscribed = paid != null && paid.isAfter(now);
            boolean trialActive = trial.isAfter(now);
            return new Status(subscribed ? "subscribed" : trialActive ? "trial" : "free",
                subscribed || trialActive, trial, paid, configured, configured && customer);
        }
    }

    private record CheckoutConnection(String customer, String url, Instant expires, long generation) {}
}
