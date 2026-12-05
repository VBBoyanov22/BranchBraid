CREATE TABLE account_avatars (
    account_id bigint PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    version varchar(64) NOT NULL,
    image bytea NOT NULL CHECK (octet_length(image) BETWEEN 1 AND 65536)
);
