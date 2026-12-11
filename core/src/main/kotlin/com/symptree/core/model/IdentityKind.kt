package com.symptree.core.model

/**
 * The kinds of external identity a patient can hold (issue #34).
 *
 * A messenger kind's value is the messenger's user id, and a [PATIENT_ACCOUNT]'s
 * is the `patient_accounts` id: each is the same string a session carries as
 * `platform_user_id`, so the kind of a session's identity is its platform's name.
 * An [EMAIL]'s value is a keyed digest of the normalised address, because the
 * address is PII (requirements.md § 2.5).
 */
enum class IdentityKind {
    TELEGRAM,
    WHATSAPP,
    EMAIL,
    PATIENT_ACCOUNT,
    ;

    companion object {
        /** The identity kind a session on [platform] is recognised by. */
        fun of(platform: Platform): IdentityKind = valueOf(platform.name)
    }
}
