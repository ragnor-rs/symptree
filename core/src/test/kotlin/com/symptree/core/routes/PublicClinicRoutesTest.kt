package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.PostgresDatabase
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Issue #18 — the public clinic profile a per-clinic app build configures itself from. */
class PublicClinicRoutesTest {

    private lateinit var db: PostgresDatabase
    private lateinit var repo: ClinicRepo

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        db = PostgresTestSupport.database()
        repo = ClinicRepo(db)
    }

    private fun ApplicationTestBuilder.installApp() {
        application {
            configureSerialization()
            configureStatusPages()
            routing { publicClinicRoutes(repo) }
        }
    }

    private val brandedConfig = buildJsonObject {
        put("branding", buildJsonObject {
            put("primary_color", JsonPrimitive("#0A6EBD"))
            put("accent_color", JsonPrimitive("#F2A900"))
            put("logo_url", JsonPrimitive("https://cdn.example.com/alpha/logo.png"))
        })
        put("preferences", buildJsonObject {
            put("timezone", JsonPrimitive("Asia/Almaty"))
            put("min_lead_hours", JsonPrimitive(12))
        })
        put("sources", buildJsonObject { put("internal", JsonPrimitive("secret-connection-string")) })
        put("telegram_bot", JsonPrimitive("alpha_clinic_bot"))
    }

    @Test
    fun `returns slug, name, branding, languages and timezone with no key`() = testApplication {
        installApp()
        Fixtures.fixtureClinic(
            repo,
            slug = "clinic-alpha",
            name = "Alpha Clinic",
            defaultLanguage = "kk",
            allowedLanguages = listOf("ru", "kk"),
            config = brandedConfig,
        )

        val response = client.get("/api/v1/clinics/clinic-alpha/profile")

        assertEquals(HttpStatusCode.OK, response.status)
        val expected = buildJsonObject {
            put("slug", JsonPrimitive("clinic-alpha"))
            put("name", JsonPrimitive("Alpha Clinic"))
            put("branding", buildJsonObject {
                put("primary_color", JsonPrimitive("#0A6EBD"))
                put("accent_color", JsonPrimitive("#F2A900"))
                put("logo_url", JsonPrimitive("https://cdn.example.com/alpha/logo.png"))
            })
            put("default_language", JsonPrimitive("kk"))
            put("allowed_languages", JsonArray(listOf(JsonPrimitive("ru"), JsonPrimitive("kk"))))
            put("timezone", JsonPrimitive("Asia/Almaty"))
            put("telegram_bot", JsonPrimitive("alpha_clinic_bot"))
        }
        // Whole-body equality: any extra field (id, config, api_key_hash,
        // is_active, preferences, sources) fails this, not just a named one.
        assertEquals(expected, Json.parseToJsonElement(response.bodyAsText()))
    }

    @Test
    fun `carries no admin-only field even when an admin key header is sent`() = testApplication {
        installApp()
        val fixture = Fixtures.fixtureClinic(repo, slug = "clinic-alpha", config = brandedConfig)

        val response = client.get("/api/v1/clinics/clinic-alpha/profile") {
            header("X-API-Key", fixture.apiKey)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val text = response.bodyAsText()
        for (leak in listOf("api_key_hash", "config", "is_active", "\"id\"", "sources", "secret-connection-string",
            "min_lead_hours")) {
            assertFalse(leak in text, "profile leaked '$leak': $text")
        }
    }

    @Test
    fun `unset branding is null and unset timezone is UTC`() = testApplication {
        installApp()
        Fixtures.fixtureClinic(repo, slug = "clinic-plain")

        val response = client.get("/api/v1/clinics/clinic-plain/profile")

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val nullBranding = JsonObject(
            mapOf("primary_color" to JsonNull, "accent_color" to JsonNull, "logo_url" to JsonNull),
        )
        assertEquals(nullBranding, body["branding"])
        assertEquals(JsonPrimitive("UTC"), body["timezone"])
    }

    @Test
    fun `unknown clinic returns 404`() = testApplication {
        installApp()

        val response = client.get("/api/v1/clinics/no-such-clinic/profile")

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `disabled clinic returns the same 404 as an unknown one`() = testApplication {
        installApp()
        Fixtures.fixtureClinic(repo, slug = "clinic-off", config = brandedConfig)
        db.getConnection().use { conn ->
            conn.prepareStatement("UPDATE clinics SET is_active = FALSE WHERE slug = ?").use { ps ->
                ps.setString(1, "clinic-off")
                assertEquals(1, ps.executeUpdate())
            }
        }

        val disabled = client.get("/api/v1/clinics/clinic-off/profile")
        val unknown = client.get("/api/v1/clinics/no-such-clinic/profile")

        assertEquals(HttpStatusCode.NotFound, disabled.status)
        assertEquals(unknown.bodyAsText(), disabled.bodyAsText())
    }
}
