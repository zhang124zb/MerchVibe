CREATE TABLE studio_account (
    id uuid PRIMARY KEY,
    email text NOT NULL UNIQUE CHECK (length(email) BETWEEN 3 AND 254),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    password_hash text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE studio_admin_account (
    id uuid PRIMARY KEY,
    email text NOT NULL UNIQUE CHECK (length(email) BETWEEN 3 AND 254),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 80),
    password_hash text NOT NULL,
    role text NOT NULL DEFAULT 'ADMIN' CHECK (role = 'ADMIN'),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE studio_user_session (
    token_hash bytea PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    account_id uuid NOT NULL REFERENCES studio_account(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);

CREATE INDEX studio_user_session_expiry ON studio_user_session(expires_at);
CREATE INDEX studio_user_session_account ON studio_user_session(account_id);

CREATE TABLE studio_admin_session (
    token_hash bytea PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    account_id uuid NOT NULL REFERENCES studio_admin_account(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);

CREATE INDEX studio_admin_session_expiry ON studio_admin_session(expires_at);
CREATE INDEX studio_admin_session_account ON studio_admin_session(account_id);

CREATE TABLE studio_auth_rate_limit (
    bucket_hash bytea PRIMARY KEY CHECK (octet_length(bucket_hash) = 32),
    attempts integer NOT NULL CHECK (attempts > 0),
    expires_at timestamptz NOT NULL
);

CREATE INDEX studio_auth_rate_limit_expiry ON studio_auth_rate_limit(expires_at);
