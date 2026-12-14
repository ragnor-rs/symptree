package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.AlgorithmRepo
import com.symptree.core.db.GrantedConsents
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.llm.FakeLlmRouterClient
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.symptomizer.SessionService
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * FR-QS8646, issue #11 — patient identity for non-messenger channels.
 *
 * Driven through the HTTP surface a channel server uses: the patient-token
 * routes and `/bot/ingress` with `platform = PATIENT_ACCOUNT`, against Postgres.
 */
class PatientIdentityRoutesTest {

    private lateinit var clinicRepo: ClinicRepo
    private lateinit var sessionRepo: SessionRepo
    private lateinit var patientTokens: PatientTokenService

    private val secret = "bot_test"

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        clinicRepo = ClinicRepo(db)
        sessionRepo = SessionRepo(db)
        patientTokens = PatientTokenService(PatientAccountRepo(db))
    }

    private fun ApplicationTestBuilder.installApp() {
        val service = SessionService(
            clinicRepo = clinicRepo,
            algorithmRepo = AlgorithmRepo(PostgresTestSupport.database()),
            sessionRepo = sessionRepo,
            llm = FakeLlmRouterClient(),
            piiCipher = PiiCipher(ByteArray(32) { it.toByte() }),
            consents = GrantedConsents,
        )
        application {
            configureSerialization()
            configureStatusPages()
            routing {
                botIngressRoutes(clinicRepo, service, secret, patientTokens::resolve)
                patientTokenRoutes(clinicRepo, patientTokens, secret)
            }
        }
    }

    private data class Issued(val accountId: String, val token: String)

    private suspend fun ApplicationTestBuilder.issue(slug: String, body: String? = null): HttpResponse =
        client.post("/api/v1/clinics/$slug/patient-tokens") {
            header("X-API-Key", secret)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    private suspend fun ApplicationTestBuilder.issued(slug: String, body: String? = null): Issued {
        val resp = issue(slug, body)
        assertEquals(HttpStatusCode.Created, resp.status, "issue must return 201; got ${resp.bodyAsText()}")
        val json = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        return Issued(
            accountId = json.getValue("account_id").jsonPrimitive.content,
            token = json.getValue("token").jsonPrimitive.content,
        )
    }

    private suspend fun ApplicationTestBuilder.ingress(
        slug: String,
        accountId: String,
        token: String?,
        text: String = "/start",
        platform: String = "PATIENT_ACCOUNT",
    ): HttpResponse = client.post("/api/v1/clinics/$slug/bot/ingress") {
        contentType(ContentType.Application.Json)
        header("X-API-Key", secret)
        if (token != null) header("Authorization", "Bearer $token")
        setBody("""{"user":{"platform":"$platform","id":"$accountId","languageCode":"ru"},"text":"$text"}""")
    }

    private suspend fun ApplicationTestBuilder.tokenCall(path: String, token: String): HttpResponse =
        client.post("/api/v1/patient-tokens/$path") {
            header("X-API-Key", secret)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$token"}""")
        }

    private fun activeSessionCount(clinicId: Long): Int =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM sessions WHERE clinic_id = ? AND status = 'active'").use { ps ->
                ps.setLong(1, clinicId)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }

    // ---------- a new platform value; ingress accepts sessions keyed on a patient account ----------

    @Test
    fun `ingress opens a session keyed on the patient account behind a live token`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-open").clinic
        val patient = issued(clinic.slug)

        val resp = ingress(clinic.slug, patient.accountId, patient.token)

        assertEquals(HttpStatusCode.OK, resp.status, "got ${resp.bodyAsText()}")
        assertTrue(resp.bodyAsText().contains("\"Welcome\""), "got ${resp.bodyAsText()}")
        val session = sessionRepo.findActiveSession(clinic.id, "PATIENT_ACCOUNT", patient.accountId)
        assertNotNull(session, "the session must be keyed on (PATIENT_ACCOUNT, account id, clinic)")
    }

    @Test
    fun `ingress refuses a platform value core does not define`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-unknown").clinic

        val resp = ingress(clinic.slug, "someone", token = null, platform = "CARRIER_PIGEON")

        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("unknown_platform"), "got ${resp.bodyAsText()}")
        assertEquals(0, activeSessionCount(clinic.id))
    }

    @Test
    fun `a patient-account turn with no token or an unknown token gets nothing`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-notoken").clinic
        val patient = issued(clinic.slug)

        assertEquals(HttpStatusCode.Unauthorized, ingress(clinic.slug, patient.accountId, token = null).status)
        assertEquals(HttpStatusCode.Unauthorized, ingress(clinic.slug, patient.accountId, token = "made-up").status)
        assertEquals(0, activeSessionCount(clinic.id), "a refused turn must not open a session")
    }

    // ---------- core issues a token scoped to exactly one clinic, and can revoke it ----------

    @Test
    fun `issuing needs the channel secret and an existing clinic`() = testApplication {
        installApp()
        Fixtures.fixtureClinic(clinicRepo, slug = "pa-issue")

        val noSecret = client.post("/api/v1/clinics/pa-issue/patient-tokens")
        val wrongSecret = client.post("/api/v1/clinics/pa-issue/patient-tokens") { header("X-API-Key", "nope") }

        assertEquals(HttpStatusCode.Unauthorized, noSecret.status)
        assertEquals(HttpStatusCode.Unauthorized, wrongSecret.status)
        assertEquals(HttpStatusCode.NotFound, issue("no-such-clinic").status)
    }

    @Test
    fun `introspection names the one clinic and account a live token stands for`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-introspect").clinic
        val patient = issued(clinic.slug)

        val live = Json.parseToJsonElement(tokenCall("introspect", patient.token).bodyAsText()).jsonObject
        val unknown = Json.parseToJsonElement(tokenCall("introspect", "made-up").bodyAsText()).jsonObject

        assertEquals("true", live.getValue("active").jsonPrimitive.content)
        assertEquals("pa-introspect", live.getValue("clinic_slug").jsonPrimitive.content)
        assertEquals(patient.accountId, live.getValue("account_id").jsonPrimitive.content)
        // technical-spec.md § 3.1: an inactive token is `{active: false}` and nothing else.
        assertEquals(Json.parseToJsonElement("""{"active":false}"""), unknown)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/api/v1/patient-tokens/introspect") {
                contentType(ContentType.Application.Json)
                setBody("""{"token":"${patient.token}"}""")
            }.status,
            "introspection without the channel secret must be refused",
        )
    }

    @Test
    fun `a second token for the same account is a different secret for the same patient`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-second").clinic
        val first = issued(clinic.slug)

        val second = issued(clinic.slug, """{"account_id":"${first.accountId}"}""")

        assertEquals(first.accountId, second.accountId)
        assertNotEquals(first.token, second.token)
        // Revoking one leaves the other live.
        assertEquals(HttpStatusCode.NoContent, tokenCall("revoke", first.token).status)
        assertEquals(HttpStatusCode.Unauthorized, ingress(clinic.slug, first.accountId, first.token).status)
        assertEquals(HttpStatusCode.OK, ingress(clinic.slug, second.accountId, second.token).status)
    }

    @Test
    fun `a token cannot be issued in one clinic for another clinic's account`() = testApplication {
        installApp()
        val a = Fixtures.fixtureClinic(clinicRepo, slug = "pa-own-a").clinic
        val b = Fixtures.fixtureClinic(clinicRepo, slug = "pa-own-b").clinic
        val patientOfA = issued(a.slug)

        val resp = issue(b.slug, """{"account_id":"${patientOfA.accountId}"}""")

        assertEquals(HttpStatusCode.NotFound, resp.status, "got ${resp.bodyAsText()}")
    }

    @Test
    fun `a misnamed account key is refused, not read as a request for a new account`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-strict").clinic
        val patient = issued(clinic.slug)

        val resp = issue(clinic.slug, """{"accountId":"${patient.accountId}"}""")

        assertEquals(HttpStatusCode.BadRequest, resp.status, "got ${resp.bodyAsText()}")
        val accounts = PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM patient_accounts").use { ps ->
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }
        assertEquals(1, accounts, "a refused request must not create an account")
    }

    @Test
    fun `the token itself is never stored`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-hash").clinic
        val patient = issued(clinic.slug)

        val stored = PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT token_hash FROM patient_tokens").use { ps ->
                ps.executeQuery().use { rs -> val o = mutableListOf<String>(); while (rs.next()) o += rs.getString(1); o }
            }
        }

        assertEquals(1, stored.size)
        assertFalse(stored.single().contains(patient.token), "patient_tokens must hold a hash, not the token")
    }

    // ---------- a token for clinic A gets nothing from clinic B; a revoked token gets nothing ----------

    @Test
    fun `a token for clinic A gets nothing from clinic B`() = testApplication {
        installApp()
        val a = Fixtures.fixtureClinic(clinicRepo, slug = "pa-iso-a").clinic
        val b = Fixtures.fixtureClinic(clinicRepo, slug = "pa-iso-b").clinic
        val patientOfA = issued(a.slug)

        val resp = ingress(b.slug, patientOfA.accountId, patientOfA.token)

        assertEquals(HttpStatusCode.Forbidden, resp.status, "got ${resp.bodyAsText()}")
        assertFalse(resp.bodyAsText().contains("outcomes"), "no outcome may be served; got ${resp.bodyAsText()}")
        assertEquals(0, activeSessionCount(b.id), "nothing may be opened in clinic B")
        // The same token still works where it was issued.
        assertEquals(HttpStatusCode.OK, ingress(a.slug, patientOfA.accountId, patientOfA.token).status)
    }

    @Test
    fun `a token speaks only for its own account`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-own").clinic
        val one = issued(clinic.slug)
        val other = issued(clinic.slug)

        val resp = ingress(clinic.slug, other.accountId, one.token)

        assertEquals(HttpStatusCode.Forbidden, resp.status)
        assertNull(sessionRepo.findActiveSession(clinic.id, "PATIENT_ACCOUNT", other.accountId))
    }

    @Test
    fun `a revoked token gets nothing`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-revoke").clinic
        val patient = issued(clinic.slug)
        assertEquals(HttpStatusCode.OK, ingress(clinic.slug, patient.accountId, patient.token).status)

        assertEquals(HttpStatusCode.NoContent, tokenCall("revoke", patient.token).status)

        assertEquals(HttpStatusCode.Unauthorized, ingress(clinic.slug, patient.accountId, patient.token).status)
        val introspected = Json.parseToJsonElement(tokenCall("introspect", patient.token).bodyAsText()).jsonObject
        assertEquals(Json.parseToJsonElement("""{"active":false}"""), introspected)
        // Revoking again, or revoking a token that never existed, is not an error.
        assertEquals(HttpStatusCode.NoContent, tokenCall("revoke", patient.token).status)
        assertEquals(HttpStatusCode.NoContent, tokenCall("revoke", "made-up").status)
    }

    // ---------- one active session per platform-user-clinic (FR-PWVTT4) holds for the new platform ----------

    @Test
    fun `a patient account has one active session per clinic`() = testApplication {
        installApp()
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = "pa-one").clinic
        val patient = issued(clinic.slug)

        ingress(clinic.slug, patient.accountId, patient.token)
        val first = sessionRepo.findActiveSession(clinic.id, "PATIENT_ACCOUNT", patient.accountId)!!
        ingress(clinic.slug, patient.accountId, patient.token, text = "/language")
        val second = sessionRepo.findActiveSession(clinic.id, "PATIENT_ACCOUNT", patient.accountId)!!

        assertEquals(first.id, second.id, "a second turn must resume the session, not open another")
        assertEquals(1, activeSessionCount(clinic.id))
        // The partial unique index refuses a second active row for the same key.
        assertFailsWith<Exception> {
            sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", patient.accountId, "ru")
        }
        assertEquals(1, activeSessionCount(clinic.id))
    }
}
