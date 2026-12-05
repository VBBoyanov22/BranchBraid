ALTER TABLE accounts
    ALTER COLUMN password_hash DROP NOT NULL,
    ADD COLUMN github_user_id bigint UNIQUE,
    ADD CONSTRAINT accounts_have_credentials CHECK (password_hash IS NOT NULL OR github_user_id IS NOT NULL);
