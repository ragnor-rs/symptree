-- 12-migrate-patient-accounts.sql
-- M3 / FR-QS8646 (issue #11) — patient identity for non-messenger channels.
--
-- A `patient_accounts` row is a patient's identity in ONE clinic on a channel
-- that has no messenger identity (the MCP gateway, the app). It carries no PII:
-- the row is the identity, and a session is keyed on it as
-- (platform = 'PATIENT_ACCOUNT', platform_user_id = <account id>, clinic_id).
--
-- A `patient_tokens` row is one bearer credential for one account. The token's
-- clinic is the account's clinic and is stored nowhere else, so a token cannot
-- name a clinic its account does not belong to. Only the SHA-256 of the token is
-- stored; the token itself is shown once, at issue. `revoked_at` non-NULL means
-- the token resolves to nothing.
-- Applies on top of 11.

CREATE TABLE patient_accounts (
    id         BIGSERIAL PRIMARY KEY,
    clinic_id  BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX patient_accounts_clinic ON patient_accounts(clinic_id);

CREATE TABLE patient_tokens (
    id         BIGSERIAL PRIMARY KEY,
    account_id BIGINT NOT NULL REFERENCES patient_accounts(id) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at TIMESTAMPTZ
);
CREATE INDEX patient_tokens_account ON patient_tokens(account_id);
