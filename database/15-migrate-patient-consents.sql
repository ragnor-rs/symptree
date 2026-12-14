-- 15-migrate-patient-consents.sql
-- Issue #12 — consent to process health-related data (requirements.md NFR-2).
--
-- A `patient_consents` row is one decision one patient made at one clinic:
-- consent given (`granted`) or refused / withdrawn (`NOT granted`), with the
-- moment it was made. A decision is never changed, only followed by a newer row;
-- the one in force for a patient at a clinic is the newest.
-- No row means the patient has never been asked there, which the ingress
-- endpoint treats as no consent.
--
-- The patient is the global one (14): consent given in one channel covers every
-- channel the same person uses at that clinic, and says nothing about another
-- clinic. The row carries no PII. An erasure removes a clinic's rows for a
-- patient once no session of theirs is left at that clinic.
-- Applies on top of 14.

CREATE TABLE patient_consents (
    id         BIGSERIAL PRIMARY KEY,
    clinic_id  BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    patient_id BIGINT NOT NULL REFERENCES patients(id) ON DELETE CASCADE,
    granted    BOOLEAN NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX patient_consents_latest ON patient_consents(clinic_id, patient_id, id DESC);
