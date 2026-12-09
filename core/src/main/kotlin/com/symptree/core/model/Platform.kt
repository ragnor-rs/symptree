package com.symptree.core.model

/**
 * The values of the `platform` field ingress accepts (FR-QS8646, issue #11).
 *
 * The wire value is the constant's name, which is what `messaging` already sends
 * for its two messengers. [PATIENT_ACCOUNT] is the one value for every channel
 * with no messenger identity (the MCP gateway, the app): its `platform_user_id`
 * is a `patient_accounts` id, proven by a patient token rather than taken on the
 * client's word.
 *
 * [push] says whether `core` may send the patient a message later through
 * `messaging`. A patient account has no chat to send to (AC-QS8646.14).
 */
enum class Platform(val push: Boolean) {
    TELEGRAM(push = true),
    WHATSAPP(push = true),
    PATIENT_ACCOUNT(push = false),
    ;

    companion object {
        fun fromWire(value: String): Platform? = entries.firstOrNull { it.name == value }
    }
}
