-- V20: Industry-standard Google OAuth 2.0 / OIDC sign-in, sign-up, and account linking

ALTER TABLE users
    ADD COLUMN IF NOT EXISTS google_sub    VARCHAR(128),
    ADD COLUMN IF NOT EXISTS google_email  VARCHAR(255),
    ADD COLUMN IF NOT EXISTS avatar_url    VARCHAR(500),
    ADD COLUMN IF NOT EXISTS auth_provider VARCHAR(32) NOT NULL DEFAULT 'LOCAL',
    ADD COLUMN IF NOT EXISTS has_password  BOOLEAN     NOT NULL DEFAULT TRUE;

CREATE UNIQUE INDEX IF NOT EXISTS uq_users_google_sub
    ON users (google_sub) WHERE google_sub IS NOT NULL;
