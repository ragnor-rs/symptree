package com.symptree.core.validation

import com.symptree.core.model.BRANDING_FIELDS
import com.symptree.core.model.BRANDING_KEY
import com.symptree.core.model.BRANDING_LOGO_URL
import com.symptree.core.model.CreateClinicRequest
import com.symptree.core.model.Languages
import com.symptree.core.model.TELEGRAM_BOT_KEY
import java.net.URI
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Result of validating a [CreateClinicRequest] body.
 *
 * Returned by [ClinicConfigValidator.validate]; consumed by `POST /api/v1/clinics`.
 */
sealed class ValidationResult {
    data object Ok : ValidationResult()
    data class Invalid(val errors: List<String>) : ValidationResult()
}

/**
 * Validates the inbound body of `POST /api/v1/clinics`.
 *
 * Rules (per FR M3WYNS Technical Design + AC-M3WYNS.2):
 *  - `slug` must match `^[a-z0-9-]{3,64}$`
 *  - `name` must be non-blank
 *  - `default_language` must be one of [SUPPORTED_LANGUAGES]
 *  - `allowed_languages` must be a non-empty subset of [SUPPORTED_LANGUAGES]
 *  - `default_language` must appear in `allowed_languages`
 *  - `admin_email`, when supplied (FR-PRVSN2), must match a minimal e-mail shape
 *  - `config.branding`, when supplied (issue #18), must pass [validateBranding]
 *  - `config.telegram_bot`, when supplied (issue #35), must pass [validateTelegramBot]
 */
object ClinicConfigValidator {

    private val SUPPORTED_LANGUAGES = Languages.SUPPORTED
    private val SLUG_REGEX = Regex("^[a-z0-9-]{3,64}$")

    // Minimal e-mail shape check — one local part, one @, a dotted domain. The
    // authoritative validation is deferred to delivery; this only blocks obvious
    // garbage before a clinic row (and a login) is provisioned.
    private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    private val COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    private val TELEGRAM_BOT_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]{4,31}$")

    fun validate(request: CreateClinicRequest): ValidationResult {
        val errors = mutableListOf<String>()

        if (!SLUG_REGEX.matches(request.slug)) {
            errors += "slug must match ^[a-z0-9-]{3,64}$ (got '${request.slug}')"
        }

        if (request.name.isBlank()) {
            errors += "name must be non-blank"
        }

        if (request.allowedLanguages.isEmpty()) {
            errors += "allowed_languages must be a non-empty list"
        }

        val unsupportedAllowed = request.allowedLanguages.filterNot { it in SUPPORTED_LANGUAGES }
        if (unsupportedAllowed.isNotEmpty()) {
            errors += "allowed_languages contains unsupported codes: $unsupportedAllowed " +
                "(supported: $SUPPORTED_LANGUAGES)"
        }

        if (request.defaultLanguage !in SUPPORTED_LANGUAGES) {
            errors += "default_language '${request.defaultLanguage}' is not a supported language code " +
                "(supported: $SUPPORTED_LANGUAGES)"
        } else if (request.defaultLanguage !in request.allowedLanguages) {
            errors += "default_language '${request.defaultLanguage}' must be present in allowed_languages " +
                "${request.allowedLanguages}"
        }

        // AC-PRVSN2.5: an invalid admin_email fails the same validation pass,
        // before any insert, so a bad address never half-provisions a clinic.
        val adminEmail = request.adminEmail
        if (adminEmail != null && !EMAIL_REGEX.matches(adminEmail)) {
            errors += "admin_email is not a valid e-mail address"
        }

        errors += validatePublicConfig(request.config)

        return if (errors.isEmpty()) ValidationResult.Ok else ValidationResult.Invalid(errors)
    }

    /** Every check on the parts of `config` the public clinic profile serves: branding and the Telegram bot. */
    fun validatePublicConfig(config: JsonObject): List<String> = validateBranding(config) + validateTelegramBot(config)

    /**
     * Checks `config.telegram_bot`, the username of the clinic's Telegram bot,
     * which a Telegram sign-in links to (issue #35). Absent or `null` is valid;
     * otherwise a Telegram username without the `@`: 5–32 letters, digits and
     * underscores, starting with a letter.
     */
    fun validateTelegramBot(config: JsonObject): List<String> {
        val value = config[TELEGRAM_BOT_KEY] ?: return emptyList()
        if (value is JsonNull) return emptyList()
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        return if (text != null && TELEGRAM_BOT_REGEX.matches(text)) {
            emptyList()
        } else {
            listOf("config.$TELEGRAM_BOT_KEY must be a Telegram bot username without '@'")
        }
    }

    /**
     * Checks `config.branding`, which the public clinic profile serves (issue #18).
     * Absent is valid. When present it must be an object carrying only
     * [BRANDING_FIELDS]; each field is `null` or a string of its own shape:
     * colours are `#RRGGBB`, the logo is an absolute `https` URL with a host.
     *
     * Returns one message per problem, empty when the branding is valid.
     */
    fun validateBranding(config: JsonObject): List<String> {
        val branding = config[BRANDING_KEY] ?: return emptyList()
        if (branding is JsonNull) return emptyList()
        if (branding !is JsonObject) return listOf("config.branding must be an object")

        val errors = mutableListOf<String>()
        val unknown = branding.keys - BRANDING_FIELDS
        if (unknown.isNotEmpty()) {
            errors += "config.branding has unknown fields: ${unknown.sorted()} (allowed: ${BRANDING_FIELDS.sorted()})"
        }
        for ((key, value) in branding) {
            if (key !in BRANDING_FIELDS || value is JsonNull) continue
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            val valid = when (key) {
                BRANDING_LOGO_URL -> text != null && isHttpsUrl(text)
                else -> text != null && COLOR_REGEX.matches(text)
            }
            if (!valid) {
                errors += if (key == BRANDING_LOGO_URL) {
                    "config.branding.$key must be an absolute https URL"
                } else {
                    "config.branding.$key must be a #RRGGBB colour"
                }
            }
        }
        return errors
    }

    private fun isHttpsUrl(text: String): Boolean {
        val uri = runCatching { URI(text) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
    }
}
