-- 13-migrate-device-tokens.sql
-- M3 / FR-TT7WZ2 (issue #21) — device tokens the patient app registers for push.
--
-- A `device_tokens` row is one FCM or APNs registration token, registered by one
-- signed-in app: it belongs to the patient account, in the one clinic that
-- account belongs to, and to the patient token the app presented. A reminder of
-- a `PATIENT_ACCOUNT` session goes out to the account's devices whose patient
-- token is still live, and to nothing else: signing out revokes the token, and
-- the device stops being reached with it.
--
-- A registration token identifies one app install, so it belongs to one account
-- at a time: registering it again, from whichever account, moves the row.
-- `app_id` is the build's bundle or package id: each clinic's build is its own
-- app (AC-TT7WZ2.4), and APNs addresses a push to an app by it. The row carries
-- no PII. Applies on top of 12.

CREATE TABLE device_tokens (
    id               BIGSERIAL PRIMARY KEY,
    clinic_id        BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    account_id       BIGINT NOT NULL REFERENCES patient_accounts(id) ON DELETE CASCADE,
    patient_token_id BIGINT NOT NULL REFERENCES patient_tokens(id) ON DELETE CASCADE,
    provider         TEXT NOT NULL CHECK (provider IN ('fcm', 'apns')),
    app_id           TEXT NOT NULL,
    token            TEXT NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (provider, token)
);
CREATE INDEX device_tokens_account ON device_tokens(clinic_id, account_id);
