CREATE TABLE account_billing (
    account_id bigint PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    stripe_customer_id text NOT NULL UNIQUE,
    paid_until timestamptz,
    checkout_generation bigint NOT NULL DEFAULT 0,
    checkout_url text,
    checkout_expires_at timestamptz,
    CHECK ((checkout_url IS NULL) = (checkout_expires_at IS NULL))
);
