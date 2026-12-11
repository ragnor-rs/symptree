---
title: Clinic-scoped white-label patient app for Android, iOS and web
milestone: M3
status: active
archived_at: null
id: fr_01M9FSFNVE3ASRQW2X7CTT7WZ2
created_at: 2026-12-10T10:55:16Z
---

## Requirement

A clinic can offer its patients an app of its own, on Android, iOS and the web, that takes the patient through that clinic's triage and books an appointment. The app is one more client of core's ingress endpoint, beside `messaging` and the MCP gateway (FR-QS8646): the tree decides, the booking engine books, the app renders. It is a third channel beside the Telegram and WhatsApp bots, which stay. Until direct booking (FR-KYKC8T) and service info (FR-6AXT7Z) ship, the app offers what the bot offers: symptom consultation.

The app is white-label and clinic-scoped. Each build is made for one clinic: its slug is fixed when the build is made, and the build takes its name, branding, languages and timezone from that clinic's public profile. Everything the app does happens inside that clinic. An app that reaches patients with no clinic behind it stays out of scope (requirements.md § 5).

The app holds no clinic data of its own and no deployment secret:

| Concern | Who owns it |
|---------|-------------|
| The walk, the conclusion, urgency, specialist, slots, bookings | `core`, exactly as for the Telegram bot |
| Who the patient is | `core`: one global patient (issue #34), signed in to one clinic with a patient token (issues #11, #35) |
| Consent | `core` (issue #12); the app shows the consent outcome |
| Export and delete of the patient's data | `core` (issue #22); the app is where the patient asks |
| Reminders | `core`, through push (issue #21) |
| Name, branding, languages, timezone of the build's clinic | `core`'s public clinic profile (issue #18) |
| Every word the patient reads except tree text: chrome, labels, the consent wording, date and slot formatting | the app's own RU + KK catalogue (issue #19) |
| Screens | the app (issue #20) |
| Per-clinic builds and their distribution | issue #23 |

References: requirements.md § 2.1 (multi-tenancy), § 2.2 (localization), § 2.4 (retention), § 2.5 (encryption, TLS 1.3), NFR-2 (consent, export and delete), § 5 (scope); technical-spec.md § 3.1 and § 3.2 (ingress, patient tokens, semantic outcomes and golden fixtures), Architecture Decision Records (KMP, Compose Multiplatform, app authentication); contracts/README.md; FR-VWRNDR (semantic wire contract, frontend-owned chrome), FR-QS8646 (the other `PATIENT_ACCOUNT` channel), FR-W03362 (booking engine).

## Acceptance Criteria

- AC-TT7WZ2.1: Every ingress outcome variant under `contracts/ingress/outcomes/` maps to a screen of the app, and a test in the app's module fails for a variant that maps to none. A variant added in `core` therefore fails the app's build until it has a screen.
- AC-TT7WZ2.2: An emergency conclusion has a screen of its own, the most prominent the app has. It offers no booking and tells the patient to seek immediate care.
- AC-TT7WZ2.3: The app owns its chrome. `core` sends it semantic outcomes only (FR-VWRNDR) and gains no app-specific text. Every string the app shows, other than the tree text `core` localizes, comes from the app's own catalogue, and a parity test holds RU and KK to the same keys.
- AC-TT7WZ2.4: A build is made for one clinic. Its slug is fixed at build time; its display name, branding, default and allowed languages and timezone come from that clinic's public profile. A build holds no admin credential and no ingress secret.
- AC-TT7WZ2.5: The app reads and writes clinic data only through `core`'s HTTP surface, over TLS 1.3 minimum, as a `PATIENT_ACCOUNT` client holding one patient token for the build's clinic. It takes ingress turns with that token alone (issue #35). A revoked token gets nothing, and a token for another clinic gets nothing from this one.
- AC-TT7WZ2.6: No symptom question is shown before the patient is signed in and consent is recorded for the patient and the clinic (issue #12).
- AC-TT7WZ2.7: Nothing PII-bearing is stored on the device outside the platform's secure storage (Keystore-backed storage on Android, the Keychain on iOS), and the patient token is kept there. The web has no such storage, so on the web neither the token nor anything PII-bearing outlives the tab's session. Complaint text, conclusions, bookings, name and phone are fetched over TLS and held in memory, never written to a plain file, a database or browser storage.
- AC-TT7WZ2.8: Push notifications carry no PII. A payload carries the reminder's semantic `kind` (technical-spec.md § 4.5) and a booking id and nothing else, so `core` still emits no localization key and the app picks its own wording for the kind; the details are fetched over TLS when the patient opens the notification (issue #21).
- AC-TT7WZ2.9: A signed-in patient can ask, from the app, for an export of their data at the build's clinic and receive it, and can delete their data at that clinic. Neither reaches another patient's data or another clinic's (issue #22).
- AC-TT7WZ2.10: The demo tree walks end to end in the app, in RU and in KK, to a conclusion and a confirmed booking, on Android, iOS and web. The booking appears in the admin panel.

## Technical Design

- **One more ingress client.** The app posts to `POST /api/v1/clinics/{slug}/bot/ingress` with `platform: PATIENT_ACCOUNT`, as the MCP gateway does, and mirrors the outcome DTOs by hand in a Kotlin Multiplatform module. It shares no code with `core` or `messaging`; the golden fixtures keep the mirror honest, and the shared module decodes every one of them strictly (issue #19).
- **Where it lives.** A Kotlin Multiplatform project under `mobile-app/` at the repository root: a shared module (`commonMain`: the Ktor client, the mirrored DTOs, session state, the catalogue and slot formatting) and Compose Multiplatform screens for Android, iOS and web. Like `admin-panel`, it has no compile-time dependency on another module and joins the gate through tasks `./gradlew detekt test` runs.
- **Authentication.** The app runs on the patient's device, so it cannot hold the deployment-wide ingress secret: anyone could extract it from a build. `core` therefore accepts a `PATIENT_ACCOUNT` turn on the patient token alone, and issues the token through a public sign-in endpoint once the person shows they control an identity (issue #35, owner decision 2026-12-10). The token's clinic must equal the build's slug; `core` refuses any other, exactly as it does for the gateway (technical-spec.md § 3.2).
- **Identity.** A signed-in patient is the one global patient of issue #34. The patient account and its token stay per clinic; a patient who uses two clinics' apps signs in to each, and neither clinic learns of the other.
- **Chrome.** The app maps each semantic outcome to its own catalogue keys, formats dates and slots in the clinic's timezone, and picks urgency styling, as `messaging`'s `IngressRenderer` does for Telegram. The consent wording is in the app's catalogue, in RU and KK.
- **Push.** The app registers a device token with `core` for the signed-in patient account, with the build's app id, and can remove it (issue #21; technical-spec.md § 3.1). A reminder for a `PATIENT_ACCOUNT` session goes out through FCM or APNs to the device tokens registered for that session's account, and to nothing else. This is a dispatcher beside the `messaging` path, not that path: `Platform.push` stays false for `PATIENT_ACCOUNT`, because it says whether `core` may message the patient through `messaging` (technical-spec.md § 4.5). The MCP gateway registers no device token, so a booking made through it still gets no reminder and no cancel notice (AC-QS8646.14).
- **Retention.** The device keeps no history, so requirements.md § 2.4 is enforced in `core` alone. Signing out revokes the token in `core`, by presenting it (issue #35), then removes it from secure storage and clears the session state in memory, so a copy of the token stops working when the patient signs out.

## Testing

Per testing-spec.md. Specifically:

- The shared module's tests run on the Android, iOS and web targets, decode every golden ingress fixture, and run against a fake core; no test needs a live core, a model key or a database.
- The outcome-to-screen mapping (AC-TT7WZ2.1) and catalogue parity (AC-TT7WZ2.3) are tests in the app's module.
- The no-PII push payload (AC-TT7WZ2.8) is a test in `core` (issue #21).
- AC-TT7WZ2.10 is a manual walk against the demo clinic on each platform, recorded where it is run; it is not a gate test.

## Notes

- Recorded under GitHub issue #17. The parts are tracked separately: #18 (public clinic profile), #19 (KMP shared core), #20 (screens), #21 (push), #22 (export and delete), #23 (per-clinic builds and distribution), #35 (patient sign-in and token-only ingress), with #11 (patient accounts, built), #12 (consent) and #34 (global patient) underneath.
- This file, the scope change in requirements.md § 5 and the ADR rows in technical-spec.md put the channel in scope on paper. Nothing of the app is built. `core`'s push half of AC-TT7WZ2.8 is built (issue #21): device-token registration, the push dispatcher over FCM and APNs, and the booking read a notification opens (technical-spec.md § 3.1, § 4.5).
- #19 and #20 are written by hand by the owner, to learn KMP; an agent session reviews them and wires CI, and does not author them.
