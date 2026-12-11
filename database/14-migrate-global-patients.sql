-- 14-migrate-global-patients.sql
-- Issue #34 — one system patient id per person, across every channel and clinic.
--
-- `patients` and `patient_identities` are GLOBAL rows: they carry no clinic_id
-- (requirements.md § 2.1 records why). A patient is the person; an identity is
-- one way the platform recognises them: a Telegram id, a WhatsApp id, an email,
-- a patient account. UNIQUE (kind, value) makes one identity belong to at most
-- one patient on the platform. An EMAIL identity's value is a keyed digest of
-- the normalised address, never the address itself (requirements.md § 2.5).
--
-- What a patient does at a clinic stays that clinic's: `sessions.patient_id`
-- links a session to its patient, and the session keeps its own clinic_id.
-- An anonymized session (data-subject erasure) is detached from its patient,
-- which is the only state in which `patient_id` is NULL.
--
-- `identity_proofs` holds the one-time challenges by which a person shows they
-- control an identity before it is added to a patient. Only the code's digest
-- is stored.
-- Applies on top of 13.

CREATE TABLE patients (
    id         BIGSERIAL PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE patient_identities (
    id         BIGSERIAL PRIMARY KEY,
    patient_id BIGINT NOT NULL REFERENCES patients(id) ON DELETE CASCADE,
    kind       TEXT NOT NULL,
    value      TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (kind, value)
);
CREATE INDEX patient_identities_patient ON patient_identities(patient_id);

CREATE TABLE identity_proofs (
    id           BIGSERIAL PRIMARY KEY,
    kind         TEXT NOT NULL,
    value        TEXT NOT NULL,
    code_hash    TEXT NOT NULL,
    attempts     INT NOT NULL DEFAULT 0,
    expires_at   TIMESTAMPTZ NOT NULL,
    consumed_at  TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE sessions ADD COLUMN patient_id BIGINT REFERENCES patients(id) ON DELETE RESTRICT;
CREATE INDEX sessions_clinic_patient ON sessions(clinic_id, patient_id);

-- Backfill: every identity already seen becomes one patient. A messenger id is
-- grouped across clinics, so the same Telegram id at two clinics is one patient.
-- Every patient account is an identity of its own patient.
CREATE TEMP TABLE identity_backfill AS
SELECT kind, value, nextval(pg_get_serial_sequence('patients', 'id')) AS patient_id
FROM (
    SELECT upper(platform) AS kind, platform_user_id AS value
    FROM sessions
    WHERE platform_user_id NOT LIKE 'anonymized-%'
    UNION
    SELECT 'PATIENT_ACCOUNT', id::text FROM patient_accounts
) seen;

INSERT INTO patients (id) SELECT patient_id FROM identity_backfill;
INSERT INTO patient_identities (patient_id, kind, value)
SELECT patient_id, kind, value FROM identity_backfill;

UPDATE sessions s SET patient_id = b.patient_id
FROM identity_backfill b
WHERE b.kind = upper(s.platform) AND b.value = s.platform_user_id;

ALTER TABLE sessions ADD CONSTRAINT sessions_patient_unless_anonymized
    CHECK (patient_id IS NOT NULL OR platform_user_id LIKE 'anonymized-%');

DROP TABLE identity_backfill;
