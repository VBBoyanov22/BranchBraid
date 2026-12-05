ALTER TABLE accounts
    ADD COLUMN email_verified_at timestamptz,
    ADD COLUMN verification_token_hash varchar(64),
    ADD COLUMN verification_expires_at timestamptz;

-- Accounts created before the verification requirement retain access.
UPDATE accounts SET email_verified_at = now();

CREATE UNIQUE INDEX accounts_verification_token_hash_idx
    ON accounts (verification_token_hash)
    WHERE verification_token_hash IS NOT NULL;
