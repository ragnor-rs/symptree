-- 17-migrate-drop-kk-language.sql
-- Issue #49 — the platform offers Russian and English only; Kazakh is gone.
--
-- A clinic's languages must be a subset of {ru, en} (ClinicConfigValidator), so
-- every clinic row still naming `kk` is rewritten:
--   - `kk` is removed from `allowed_languages`;
--   - a `default_language` of `kk` becomes `ru`, the platform fallback;
--   - a set left empty becomes `{ru}`;
--   - a clinic whose default became `ru` gets `ru` back in its set if missing.
-- No clinic gains `en` here: enabling English is the clinic's own setting.
-- A session or a sign-in still in `kk` is moved to `ru`, so nothing reads
-- a `kk` text a stored tree may still carry.
-- Applies on top of 16.

UPDATE clinics
SET default_language = 'ru'
WHERE default_language = 'kk';

UPDATE clinics
SET allowed_languages = array_remove(allowed_languages, 'kk')
WHERE 'kk' = ANY (allowed_languages);

UPDATE clinics
SET allowed_languages = ARRAY['ru']::TEXT[]
WHERE cardinality(allowed_languages) = 0;

UPDATE clinics
SET allowed_languages = array_prepend('ru', allowed_languages)
WHERE default_language = 'ru' AND NOT ('ru' = ANY (allowed_languages));

UPDATE sessions
SET language = 'ru'
WHERE language = 'kk';

UPDATE patient_sign_ins
SET language = 'ru'
WHERE language = 'kk';
