package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.AlgorithmRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.ClinicUserRepo
import com.symptree.core.db.ConsentRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.llm.FakeLlmRouterClient
import com.symptree.core.model.Clinic
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.routes.admin.AdminFixtures
import com.symptree.core.routes.admin.AdminTestApp
import com.symptree.core.routes.admin.adminRoutes
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmMetadata
import com.symptree.core.symptomizer.ClinicAction
import com.symptree.core.symptomizer.ConclusionNode
import com.symptree.core.symptomizer.Option
import com.symptree.core.symptomizer.QuestionNode
import com.symptree.core.symptomizer.SessionService
import com.symptree.core.symptomizer.Urgency
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Issue #12 — consent is captured before the first symptom question, per patient
 * and clinic, through `/bot/ingress`. Runs against the real consent store: what
 * is asserted is what a later request and the admin surface read back.
 */
class ConsentIngressTest {

    private lateinit var clinicRepo: ClinicRepo
    private lateinit var algorithmRepo: AlgorithmRepo
    private lateinit var sessionRepo: SessionRepo
    private lateinit var consentRepo: ConsentRepo
    private lateinit var llm: FakeLlmRouterClient

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        clinicRepo = ClinicRepo(db)
        algorithmRepo = AlgorithmRepo(db)
        sessionRepo = SessionRepo(db)
        consentRepo = ConsentRepo(db)
        llm = FakeLlmRouterClient()
    }

    private fun ApplicationTestBuilder.installApp() {
        val service = SessionService(
            clinicRepo = clinicRepo,
            algorithmRepo = algorithmRepo,
            sessionRepo = sessionRepo,
            llm = llm,
            piiCipher = PiiCipher(ByteArray(32) { it.toByte() }),
            consents = consentRepo,
        )
        application {
            configureSerialization()
            configureStatusPages()
            routing {
                botIngressRoutes(clinicRepo, service, "bot_test")
                adminRoutes(AdminTestApp.deps())
            }
        }
    }

    private fun clinicWithTree(slug: String, name: String = "Клиника $slug"): Clinic {
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = slug, name = name).clinic
        clinicRepo.setAlgorithmEnabled(clinic.id, treeId, enabled = true)
        return clinic
    }

    /** The one tree every clinic in these tests enables; inserted once per test. */
    private val treeId: Long by lazy { algorithmRepo.insert(oneQuestionAlgorithm(), ingestedBy = "test") }

    /** One ingress turn; returns the response envelope. */
    private suspend fun ApplicationTestBuilder.turn(
        clinic: Clinic,
        userId: String,
        text: String? = null,
        callback: String? = null,
    ): JsonObject {
        val payload = buildString {
            append("""{"user": {"platform":"TELEGRAM","id":"$userId","languageCode":"ru"}""")
            if (text != null) append(""", "text": "$text"""")
            if (callback != null) append(""", "callbackData": "$callback"""")
            append("}")
        }
        val response = client.post("/api/v1/clinics/${clinic.slug}/bot/ingress") {
            contentType(ContentType.Application.Json)
            header("X-API-Key", "bot_test")
            setBody(payload)
        }
        assertEquals(HttpStatusCode.OK, response.status, "turn text=$text callback=$callback: ${response.bodyAsText()}")
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun JsonObject.outcomeTypes(): List<String> =
        getValue("outcomes").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content }

    private fun llmCalls(): Int =
        llm.classifyIntentCallCount + llm.selectAlgorithmCallCount + llm.mapFreeFormToOptionCallCount

    private fun historyOf(clinic: Clinic, userId: String): String =
        (sessionRepo.findLatestSession(clinic.id, "TELEGRAM", userId) ?: fail("a session must exist")).history.toString()

    // ---------- the consent outcome comes before the first symptom question ----------

    @Test
    fun `a first complaint is answered with the consent request, naming the clinic, and is not stored or routed`() =
        testApplication {
            val clinic = clinicWithTree("consent-first", name = "Клиника Здоровье")
            installApp()

            val reply = turn(clinic, "tg-new", text = "у меня болит голова")

            assertEquals(listOf("ConsentRequest"), reply.outcomeTypes())
            val request = reply.getValue("outcomes").jsonArray.single().jsonObject
            assertEquals("Клиника Здоровье", request.getValue("clinicName").jsonPrimitive.content)
            assertEquals(0, llmCalls(), "a complaint sent before consent must not reach the LLM")
            assertFalse(
                historyOf(clinic, "tg-new").contains("user_text_encrypted"),
                "a complaint sent before consent must not be stored",
            )
        }

    @Test
    fun `every way into the walk is answered with the consent request until consent is given`() = testApplication {
        val clinic = clinicWithTree("consent-gate")
        installApp()

        val entries: List<Pair<String?, String?>> = listOf(
            "/start" to null,
            null to "goal:symptom_consultation",
            null to "tree:$treeId",
            "болит горло" to null,
            null to "yes",
        )
        for ((text, callback) in entries) {
            val types = turn(clinic, "tg-gate", text = text, callback = callback).outcomeTypes()
            assertEquals(listOf("ConsentRequest"), types, "text=$text callback=$callback")
        }
        val session = sessionRepo.findLatestSession(clinic.id, "TELEGRAM", "tg-gate") ?: fail("session")
        assertNull(session.currentAlgorithmId, "no tree may be entered before consent")
    }

    @Test
    fun `giving consent opens the welcome menu, and the next complaint gets its symptom question`() = testApplication {
        val clinic = clinicWithTree("consent-give")
        installApp()
        turn(clinic, "tg-give", text = "/start")

        val given = turn(clinic, "tg-give", callback = "consent:give")
        assertEquals(listOf("Welcome"), given.outcomeTypes())

        val question = turn(clinic, "tg-give", text = "у меня болит голова")
        assertEquals(listOf("NextQuestion"), question.outcomeTypes())
    }

    // ---------- refusal ----------

    @Test
    fun `a refusal ends the session with no complaint text stored, and the next contact is asked again`() =
        testApplication {
            val clinic = clinicWithTree("consent-refuse")
            installApp()
            turn(clinic, "tg-no", text = "у меня болит голова")

            val refused = turn(clinic, "tg-no", callback = "consent:refuse")

            assertEquals(listOf("ConsentRefused"), refused.outcomeTypes())
            val session = sessionRepo.findLatestSession(clinic.id, "TELEGRAM", "tg-no") ?: fail("session")
            assertEquals("cancelled", session.status, "the refused session is over")
            assertFalse(session.history.toString().contains("user_text_encrypted"), "no complaint text is stored")
            assertEquals(0, llmCalls())

            val again = turn(clinic, "tg-no", text = "всё же болит голова")
            assertEquals(listOf("ConsentRequest"), again.outcomeTypes(), "a refusal is not consent")
            assertFalse(historyOf(clinic, "tg-no").contains("user_text_encrypted"))
        }

    // ---------- persisted per patient and clinic, with its timestamp ----------

    @Test
    fun `consent is stored with its timestamp for that patient at that clinic only`() = testApplication {
        val clinicA = clinicWithTree("consent-a")
        val clinicB = clinicWithTree("consent-b")
        installApp()

        val before = Instant.now().minusSeconds(5)
        turn(clinicA, "tg-p1", callback = "consent:give")
        val after = Instant.now().plusSeconds(5)

        val patientId = sessionRepo.findLatestSession(clinicA.id, "TELEGRAM", "tg-p1")?.patientId ?: fail("patient")
        val stored = assertNotNull(consentRepo.latest(clinicA.id, patientId), "the decision is stored")
        assertTrue(stored.granted)
        assertTrue(stored.decidedAt in before..after, "decided at ${stored.decidedAt}, outside $before..$after")

        assertNull(consentRepo.latest(clinicB.id, patientId), "consent at clinic A says nothing about clinic B")
        assertEquals(
            listOf("ConsentRequest"),
            turn(clinicB, "tg-p1", text = "болит голова").outcomeTypes(),
            "the same person is asked at another clinic",
        )
        assertEquals(
            listOf("ConsentRequest"),
            turn(clinicA, "tg-p2", text = "болит голова").outcomeTypes(),
            "another person at the same clinic is asked",
        )
        assertEquals(
            listOf("NextQuestion"),
            turn(clinicA, "tg-p1", text = "болит голова").outcomeTypes(),
            "the patient who consented at clinic A walks there",
        )
    }

    // ---------- can be asked again ----------

    @Test
    fun `the consent command asks again, and withdrawing there stops the questions`() = testApplication {
        val clinic = clinicWithTree("consent-again")
        installApp()
        turn(clinic, "tg-re", callback = "consent:give")

        val asked = turn(clinic, "tg-re", text = "/consent")
        assertEquals(listOf("ConsentRequest"), asked.outcomeTypes(), "consent can be asked again once given")
        assertEquals(
            listOf("NextQuestion"),
            turn(clinic, "tg-re", text = "болит голова").outcomeTypes(),
            "being asked again changes nothing until the patient answers",
        )

        assertEquals(listOf("ConsentRefused"), turn(clinic, "tg-re", callback = "consent:refuse").outcomeTypes())
        val patientId = sessionRepo.findLatestSession(clinic.id, "TELEGRAM", "tg-re")?.patientId ?: fail("patient")
        assertEquals(false, consentRepo.latest(clinic.id, patientId)?.granted, "the newest decision is the withdrawal")
        assertEquals(
            listOf("ConsentRequest"),
            turn(clinic, "tg-re", text = "болит голова").outcomeTypes(),
            "no symptom question after a withdrawal",
        )

        assertEquals(listOf("Welcome"), turn(clinic, "tg-re", callback = "consent:give").outcomeTypes())
        assertEquals(true, consentRepo.latest(clinic.id, patientId)?.granted, "and it can be given again")
    }

    // ---------- language first ----------

    @Test
    fun `a patient can switch language before consenting and is then asked in that language`() = testApplication {
        val clinic = clinicWithTree("consent-lang")
        installApp()

        assertEquals(listOf("LanguagePicker"), turn(clinic, "tg-kk", text = "/language").outcomeTypes())
        val switched = turn(clinic, "tg-kk", callback = "lang:kk")

        assertEquals(listOf("LanguageChanged", "ConsentRequest"), switched.outcomeTypes())
        assertEquals("kk", switched.getValue("lang").jsonPrimitive.content)
    }

    // ---------- visible on the session in the admin surface ----------

    @Test
    fun `the admin session detail shows the patient's consent and when it was decided`() = testApplication {
        val clinic = clinicWithTree("consent-admin")
        installApp()
        val users = ClinicUserRepo(PostgresTestSupport.database())
        val token = AdminFixtures.tokenFor(
            AdminFixtures.tokenService(),
            AdminFixtures.seedUser(users, clinic.id, "admin@consent.io", role = "admin"),
        )
        suspend fun consentOnSession(userId: String): kotlinx.serialization.json.JsonElement? {
            val sessionId = sessionRepo.findLatestSession(clinic.id, "TELEGRAM", userId)?.id ?: fail("session")
            val response = client.get("/api/v1/admin/sessions/$sessionId") { header("Authorization", "Bearer $token") }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject["consent"]
        }

        turn(clinic, "tg-asked", text = "/start")
        val undecided = consentOnSession("tg-asked")
        assertTrue(undecided == null || undecided is JsonNull, "no decision yet; got $undecided")

        val before = Instant.now().minusSeconds(5)
        turn(clinic, "tg-yes", callback = "consent:give")
        val given = consentOnSession("tg-yes")?.jsonObject ?: fail("consent must be on the session detail")
        assertTrue(given.getValue("granted").jsonPrimitive.boolean)
        val decidedAt = Instant.parse(given.getValue("decided_at").jsonPrimitive.content)
        assertTrue(decidedAt in before..Instant.now().plusSeconds(5), "decided_at $decidedAt is the moment of consent")

        turn(clinic, "tg-refused", callback = "consent:refuse")
        val refused = consentOnSession("tg-refused")?.jsonObject ?: fail("a refusal is a decision too")
        assertFalse(refused.getValue("granted").jsonPrimitive.boolean)
    }

    private fun oneQuestionAlgorithm(): Algorithm = Algorithm(
        algorithmId = "consent_simple",
        version = "1.0.0",
        metadata = AlgorithmMetadata(
            name = mapOf("ru" to "Тест", "kk" to "Тест"),
            category = "general",
            ageGroup = "adult",
            estimatedTimeMinutes = 1,
        ),
        entryPoint = "q1",
        nodes = mapOf(
            "q1" to QuestionNode(
                id = "q1",
                text = mapOf("ru" to "Болит сейчас?", "kk" to "Қазір ауырады ма?"),
                options = listOf(
                    Option("yes", mapOf("ru" to "Да", "kk" to "Иә"), next = "c1"),
                    Option("no", mapOf("ru" to "Нет", "kk" to "Жоқ"), next = "c1"),
                ),
            ),
            "c1" to ConclusionNode(
                id = "c1",
                urgency = Urgency.ROUTINE,
                diagnosis = mapOf("ru" to "Нужна консультация", "kk" to "Кеңес алу керек"),
                action = mapOf("ru" to "Запишитесь к терапевту", "kk" to "Терапевтке жазылыңыз"),
                specialist = "therapist",
                clinicAction = ClinicAction.RECOMMEND_SELF_CARE,
                followUpDays = 7,
            ),
        ),
    )
}
