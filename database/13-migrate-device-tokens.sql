-- 13-migrate-device-tokens.sql
-- M3 / FR-TT7WZ2 (issue #21) — device tokens the patient app registers for push.
--
-- A `device_tokens` row is one FCM or APNs registration token of one patient
-- account, in the one clinic that account belongs to. A reminder of a
-- `PATIENT_ACCOUNT` session goes out to the tokens of that session's account and
-- to nothing else. `app_id` is the build's bundle or package id: each clinic's
-- build is its own app (AC-TT7WZ2.4), and APNs addresses a push to an app by it.
-- The row carries no PII: a registration token identifies an app install, not a
-- person, and is removed when the app asks or the provider reports it dead.
-- Applies on top of 12.

CREATE TABLE device_tokens (
    id         BIGSERIAL PRIMARY KEY,
    clinic_id  BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES patient_accounts(id) ON DELETE CASCADE,
    provider   TEXT NOT NULL CHECK (provider IN ('fcm', 'apns')),
    app_id     TEXT NOT NULL,
    token      TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (account_id, provider, token)
);
CREATE INDEX device_tokens_account ON device_tokens(clinic_id, account_id);
