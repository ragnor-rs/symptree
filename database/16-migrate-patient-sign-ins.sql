-- 16-migrate-patient-sign-ins.sql
-- Issue #35 — patient sign-in for on-device clients (FR-TT7WZ2).
--
-- A `patient_sign_ins` row is one sign-in a client started for one clinic. The
-- client holds the request secret and polls with it; the person approves the
-- sign-in through the link secret, which reaches them by email (a magic link)
-- or through the clinic's Telegram bot (a deep link). Only the SHA-256 of each
-- secret is stored, so a row is reachable through its secrets alone.
--
-- `identity_kind` / `identity_value` is the identity the person showed they
-- control: for EMAIL it is set at start (the keyed digest of the address, never
-- the address); for TELEGRAM it is set at approval (the chat id the bot saw).
-- The patient token is minted when the client redeems an approved row and is
-- never stored here; `token_id` points at the `patient_tokens` row it minted,
-- so the person can revoke it from where they approved it.
-- Applies on top of 15.

CREATE TABLE patient_sign_ins (
    id             BIGSERIAL PRIMARY KEY,
    clinic_id      BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    channel        TEXT NOT NULL CHECK (channel IN ('EMAIL', 'TELEGRAM')),
    request_hash   TEXT NOT NULL UNIQUE,
    link_hash      TEXT NOT NULL UNIQUE,
    identity_kind  TEXT,
    identity_value TEXT,
    language       TEXT NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at     TIMESTAMPTZ NOT NULL,
    approved_at    TIMESTAMPTZ,
    redeemed_at    TIMESTAMPTZ,
    cancelled_at   TIMESTAMPTZ,
    token_id       BIGINT REFERENCES patient_tokens(id) ON DELETE SET NULL
);
CREATE INDEX patient_sign_ins_expires ON patient_sign_ins(expires_at);
