package com.symptree.core.validation

import com.symptree.core.model.CreateClinicRequest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClinicConfigValidatorTest {

    private fun req(
        slug: String = "clinic-alpha",
        name: String = "Alpha Clinic",
        defaultLanguage: String = "ru",
        allowedLanguages: List<String> = listOf("ru", "en"),
        config: JsonObject = JsonObject(emptyMap()),
    ) = CreateClinicRequest(
        slug = slug,
        name = name,
        defaultLanguage = defaultLanguage,
        allowedLanguages = allowedLanguages,
        config = config,
    )

    @Test
    fun `valid request passes`() {
        val result = ClinicConfigValidator.validate(req())
        assertEquals(ValidationResult.Ok, result)
    }

    @Test
    fun `valid request with en default and ru en allowed passes`() {
        val r = req(defaultLanguage = "en", allowedLanguages = listOf("ru", "en"))
        assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(r))
    }

    @Test
    fun `slug too short fails`() {
        val r = req(slug = "ab")
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid, "expected Invalid but got $result")
        assertTrue(result.errors.any { it.contains("slug", ignoreCase = true) },
            "expected slug error in $result")
    }

    @Test
    fun `slug too long fails`() {
        val r = req(slug = "a".repeat(65))
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
        assertTrue(result.errors.any { it.contains("slug", ignoreCase = true) })
    }

    @Test
    fun `slug with uppercase fails`() {
        val r = req(slug = "Clinic-A")
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
        assertTrue(result.errors.any { it.contains("slug", ignoreCase = true) })
    }

    @Test
    fun `slug with underscore fails`() {
        val r = req(slug = "clinic_a")
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
    }

    @Test
    fun `slug with space fails`() {
        val r = req(slug = "clinic a")
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
    }

    @Test
    fun `slug min length 3 passes`() {
        val r = req(slug = "abc")
        assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(r))
    }

    @Test
    fun `slug max length 64 passes`() {
        val r = req(slug = "a".repeat(64))
        assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(r))
    }

    @Test
    fun `default language must be in allowed languages`() {
        val r = req(defaultLanguage = "ru", allowedLanguages = listOf("en"))
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
        assertTrue(result.errors.any { it.contains("default_language", ignoreCase = true) })
    }

    @Test
    fun `unknown default language fails`() {
        val r = req(defaultLanguage = "fr", allowedLanguages = listOf("fr"))
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
    }

    @Test
    fun `unknown allowed language fails`() {
        val r = req(defaultLanguage = "ru", allowedLanguages = listOf("ru", "fr"))
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
        assertTrue(result.errors.any { it.contains("allowed_languages", ignoreCase = true) })
    }

    @Test
    fun `empty allowed languages fails`() {
        val r = req(defaultLanguage = "ru", allowedLanguages = emptyList())
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
    }

    @Test
    fun `blank name fails`() {
        val r = req(name = "")
        val result = ClinicConfigValidator.validate(r)
        assertTrue(result is ValidationResult.Invalid)
        assertTrue(result.errors.any { it.contains("name", ignoreCase = true) })
    }

    @Test
    fun `ru and en are the supported language codes`() {
        for (code in listOf("ru", "en")) {
            val r = req(defaultLanguage = code, allowedLanguages = listOf(code))
            assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(r),
                "language code $code should be accepted")
        }
    }

    @Test
    fun `a language other than ru and en is rejected, kk included`() {
        for (code in listOf("kk", "tr", "uz", "kg", "ka")) {
            val asDefault = ClinicConfigValidator.validate(req(defaultLanguage = code, allowedLanguages = listOf("ru", code)))
            assertTrue(asDefault is ValidationResult.Invalid, "language code $code must be rejected")
            val asAllowed = ClinicConfigValidator.validate(req(defaultLanguage = "ru", allowedLanguages = listOf("ru", code)))
            assertTrue(asAllowed is ValidationResult.Invalid, "allowed language $code must be rejected")
        }
    }

    @Test
    fun `config with arbitrary keys is allowed`() {
        val cfg = buildJsonObject {
            put("specialists", JsonPrimitive("ignored"))
        }
        val r = req(config = cfg)
        assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(r))
    }

    // ---- issue #18: config.branding, served by the public clinic profile ----

    private fun branding(vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) =
        buildJsonObject { put("branding", JsonObject(fields.toMap())) }

    @Test
    fun `complete valid branding passes`() {
        val cfg = branding(
            "primary_color" to JsonPrimitive("#0a6ebd"),
            "accent_color" to JsonPrimitive("#F2A900"),
            "logo_url" to JsonPrimitive("https://cdn.example.com/logo.png"),
        )
        assertEquals(ValidationResult.Ok, ClinicConfigValidator.validate(req(config = cfg)))
    }

    @Test
    fun `null and absent branding fields pass`() {
        val cfg = branding("primary_color" to JsonNull)
        assertEquals(emptyList(), ClinicConfigValidator.validateBranding(cfg))
        assertEquals(emptyList(), ClinicConfigValidator.validateBranding(JsonObject(emptyMap())))
    }

    @Test
    fun `malformed colour fails`() {
        for (bad in listOf("0A6EBD", "#0A6EB", "#0A6EBDFF", "red", "#GGGGGG")) {
            val errors = ClinicConfigValidator.validateBranding(branding("primary_color" to JsonPrimitive(bad)))
            assertEquals(1, errors.size, "colour '$bad' should be refused, got $errors")
            assertTrue("primary_color" in errors.single())
        }
    }

    @Test
    fun `colour given as a number fails`() {
        val errors = ClinicConfigValidator.validateBranding(branding("accent_color" to JsonPrimitive(123456)))
        assertEquals(1, errors.size)
    }

    @Test
    fun `logo url that is not absolute https fails`() {
        for (bad in listOf("http://cdn.example.com/logo.png", "/logo.png", "javascript:alert(1)", "https://", "not a url")) {
            val errors = ClinicConfigValidator.validateBranding(branding("logo_url" to JsonPrimitive(bad)))
            assertEquals(1, errors.size, "logo_url '$bad' should be refused, got $errors")
        }
    }

    @Test
    fun `unknown branding field fails`() {
        val errors = ClinicConfigValidator.validateBranding(branding("font" to JsonPrimitive("Inter")))
        assertEquals(1, errors.size)
        assertTrue("font" in errors.single())
    }

    @Test
    fun `branding that is not an object fails the create request`() {
        val cfg = buildJsonObject { put("branding", JsonPrimitive("#0A6EBD")) }
        val result = ClinicConfigValidator.validate(req(config = cfg))
        assertTrue(result is ValidationResult.Invalid, "expected Invalid, got $result")
    }

    // ---- issue #35: config.telegram_bot, which a Telegram sign-in links to ----

    @Test
    fun `a Telegram bot username passes, and so does none`() {
        for (ok in listOf("clinic_test_bot", "SymptreeBot", "abcde")) {
            val cfg = buildJsonObject { put("telegram_bot", JsonPrimitive(ok)) }
            assertEquals(emptyList(), ClinicConfigValidator.validateTelegramBot(cfg), "'$ok' should pass")
        }
        assertEquals(emptyList(), ClinicConfigValidator.validateTelegramBot(JsonObject(emptyMap())))
        assertEquals(emptyList(), ClinicConfigValidator.validateTelegramBot(buildJsonObject { put("telegram_bot", JsonNull) }))
    }

    @Test
    fun `a malformed Telegram bot username fails the create request`() {
        for (bad in listOf("@clinic_bot", "abc", "1clinic_bot", "clinic bot", "a".repeat(33))) {
            val cfg = buildJsonObject { put("telegram_bot", JsonPrimitive(bad)) }
            assertEquals(1, ClinicConfigValidator.validateTelegramBot(cfg).size, "'$bad' should be refused")
            assertTrue(ClinicConfigValidator.validate(req(config = cfg)) is ValidationResult.Invalid)
        }
    }
}
