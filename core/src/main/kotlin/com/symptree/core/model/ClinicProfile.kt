package com.symptree.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The public profile of one clinic, served without credentials by
 * `GET /api/v1/clinics/{slug}/profile` (issue #18, AC-TT7WZ2.4).
 *
 * A per-clinic app build configures itself from this. It is an allowlist: every
 * field is named here, so nothing else in `clinics.config` (the API key hash,
 * source connection config, scheduling preferences) can reach the wire.
 */
@Serializable
data class ClinicProfile(
    val slug: String,
    val name: String,
    val branding: ClinicBranding,
    @SerialName("default_language") val defaultLanguage: String,
    @SerialName("allowed_languages") val allowedLanguages: List<String>,
    val timezone: String,
    /** Issue #35 — the clinic's Telegram bot username, or `null`: whether the app offers Telegram sign-in. */
    @SerialName(TELEGRAM_BOT_KEY) val telegramBot: String? = null,
)

/** The `config` key holding the username of the clinic's Telegram bot (issue #35), without the `@`. */
const val TELEGRAM_BOT_KEY = "telegram_bot"

/** The clinic's Telegram bot username, or `null` when it has set none. */
val Clinic.telegramBot: String?
    get() = (config[TELEGRAM_BOT_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/**
 * The clinic's branding, read from `config.branding`. Every field is optional and
 * is `null` where the clinic has not set it.
 */
@Serializable
data class ClinicBranding(
    @SerialName(BRANDING_PRIMARY_COLOR) val primaryColor: String? = null,
    @SerialName(BRANDING_ACCENT_COLOR) val accentColor: String? = null,
    @SerialName(BRANDING_LOGO_URL) val logoUrl: String? = null,
)

/** The `config` key holding a clinic's branding object. */
const val BRANDING_KEY = "branding"
const val BRANDING_PRIMARY_COLOR = "primary_color"
const val BRANDING_ACCENT_COLOR = "accent_color"
const val BRANDING_LOGO_URL = "logo_url"

/** Every key `config.branding` may carry. */
val BRANDING_FIELDS = setOf(BRANDING_PRIMARY_COLOR, BRANDING_ACCENT_COLOR, BRANDING_LOGO_URL)

/** Projects a clinic onto its public profile. */
fun Clinic.toPublicProfile(): ClinicProfile {
    val branding = config[BRANDING_KEY] as? JsonObject
    return ClinicProfile(
        slug = slug,
        name = name,
        branding = ClinicBranding(
            primaryColor = branding?.stringField(BRANDING_PRIMARY_COLOR),
            accentColor = branding?.stringField(BRANDING_ACCENT_COLOR),
            logoUrl = branding?.stringField(BRANDING_LOGO_URL),
        ),
        defaultLanguage = defaultLanguage,
        allowedLanguages = allowedLanguages,
        timezone = timezone,
        telegramBot = telegramBot,
    )
}

private fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
