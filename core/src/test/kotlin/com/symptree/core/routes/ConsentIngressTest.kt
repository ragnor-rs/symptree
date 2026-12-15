package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.AlgorithmRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.ClinicUserRepo
import com.symptree.core.db.ConsentRepo
import com.symptree.core.db.DoctorRepo
import com.symptree.core.db.ExternalIdentity
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.PatientRepo
import com.symptree.core.db.PendingBookingRepo
import com.symptree.core.db.ProvenIdentity
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.llm.FakeLlmRouterClient
import com.symptree.core.model.Clinic
import com.symptree.core.model.IdentityKind
import com.symptree.core.model.NewDoctor
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.routes.admin.AdminFixtures
import com.symptree.core.routes.admin.AdminTestApp
import com.symptree.core.routes.admin.adminRoutes
import com.symptree.core.source.DoctorRef
import com.symptree.core.source.Slot
import com.symptree.core.source.SourceId
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmMetadata
import com.symptree.core.symptomizer.ClinicAction
import com.symptree.core.symptomizer.ConclusionNode
import com.symptree.core.symptomizer.Option
import com.symptree.core.symptomizer.QuestionNode
import com.symptree.core.symptomizer.SessionService
import com.symptree.core.symptomizer.Urgency
import io.ktor.client.request.delete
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
import kotlinx.serialization.json.JsonElement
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
    private lateinit var pendingRepo: PendingBookingRepo
    private lateinit var patientTokens: PatientTokenService
    private lateinit var llm: FakeLlmRouterClient

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        clinicRepo = ClinicRepo(db)
        algorithmRepo = AlgorithmRepo(db)
        sessionRepo = SessionRepo(db)
        consentRepo = ConsentRepo(db)
        pendingRepo = PendingBookingRepo(db)
        patientTokens = PatientTokenService(PatientAccountRepo(db))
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
            pendingBookingRepo = pendingRepo,
        )
        application {
            configureSerialization()
            configureStatusPages()
            routing {
                botIngressRoutes(clinicRepo, service, "bot_test", patientTokens::resolve)
                adminRoutes(AdminTestApp.deps())
            }
        }
    }

    /** The one tree every clinic in these tests enables; inserted once per test. */
    private val treeId: Long by lazy { algorithmRepo.insert(oneQuestionAlgorithm(), ingestedBy = "test") }

    private fun clinicWithTree(slug: String, name: String = "Клиника $slug"): Clinic {
        val clinic = Fixtures.fixtureClinic(clinicRepo, slug = slug, name = name).clinic
        clinicRepo.setAlgorithmEnabled(clinic.id, treeId, enabled = true)
        return clinic
    }

    /** One ingress turn; returns the response envelope. */
    private suspend fun ApplicationTestBuilder.turn(
        clinic: Clinic,
        userId: String,
        text: String? = null,
        callback: String? = null,
        platform: String = "TELEGRAM",
        patientToken: String? = null,
    ): JsonObject {
        val payload = buildString {
            append("""{"user": {"platform":"$platform","id":"$userId","languageCode":"ru"}""")
            if (text != null) append(""", "text": "$text"""")
            if (callback != null) append(""", "callbackData": "$callback"""")
            append("}")
        }
        val response = client.post("/api/v1/clinics/${clinic.slug}/bot/ingress") {
            contentType(ContentType.Application.Json)
            header("X-API-Key", "bot_test")
            if (patientToken != null) header("Authorization", "Bearer $patientToken")
            setBody(payload)
        }
        assertEquals(HttpStatusCode.OK, response.status, "turn text=$text callback=$callback: ${response.bodyAsText()}")
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun JsonObject.outcomeTypes(): List<String> =
        getValue("outcomes").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content }

    private fun JsonObject.lang(): String = getValue("lang").jsonPrimitive.content

    private fun llmCalls(): Int =
        llm.classifyIntentCallCount + llm.selectAlgorithmCallCount + llm.mapFreeFormToOptionCallCount

    private fun latestSession(clinic: Clinic, userId: String) =
        sessionRepo.findLatestSession(clinic.id, "TELEGRAM", userId)

    private fun patientOf(clinic: Clinic, userId: String): Long =
        latestSession(clinic, userId)?.patientId ?: fail("no session with a patient for $userId")

    /** A slot held for confirmation on [sessionId], as the walk leaves one at a booking conclusion. */
    private fun holdSlot(clinic: Clinic, sessionId: Long) {
        val doctor = DoctorRepo(PostgresTestSupport.database()).insert(
            NewDoctor(clinic.id, "internal", "doc-${clinic.slug}", "Dr Pending", listOf("therapist"), 30, true),
        )
        pendingRepo.propose(
            clinic.id,
            sessionId,
            Slot(
                DoctorRef(SourceId("internal"), "doc-${clinic.slug}", doctor.identityId, "Dr Pending", listOf("therapist")),
                Instant.parse("2027-01-11T05:00:00Z"),
                Instant.parse("2027-01-11T05:30:00Z"),
            ),
            "therapist",
        )
    }

    // ---------- the consent outcome comes before the first symptom question ----------

    @Test
    fun `a first complaint is answered with the consent request, naming the clinic, and nothing of it is kept`() =
        testApplication {
            val clinic = clinicWithTree("consent-first", name = "Клиника Здоровье")
            installApp()

            val reply = turn(clinic, "tg-new", text = "у меня болит голова")

            assertEquals(listOf("ConsentRequest"), reply.outcomeTypes())
            val request = reply.getValue("outcomes").jsonArray.single().jsonObject
            assertEquals("Клиника Здоровье", request.getValue("clinicName").jsonPrimitive.content)
            assertEquals(0, llmCalls(), "a complaint sent before consent must not reach the LLM")
            assertNull(latestSession(clinic, "tg-new"), "a complaint sent before consent must not be stored anywhere")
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
        assertEquals(0, llmCalls())
        assertNull(latestSession(clinic, "tg-gate"), "no session, so no tree, before consent")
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
            val session = latestSession(clinic, "tg-no") ?: fail("the refusal is recorded on a session")
            assertEquals("cancelled", session.status, "the refused session is over")
            assertFalse(session.history.toString().contains("user_text_encrypted"), "no complaint text is stored")
            assertEquals(0, llmCalls())

            val again = turn(clinic, "tg-no", text = "всё же болит голова")
            assertEquals(listOf("ConsentRequest"), again.outcomeTypes(), "a refusal is not consent")
            assertEquals(session.id, latestSession(clinic, "tg-no")?.id, "being asked again opens no new session")
            assertEquals(0, llmCalls())
        }

    @Test
    fun `a refusal releases the slot the session was holding for confirmation`() = testApplication {
        val clinic = clinicWithTree("consent-refuse-slot")
        installApp()
        turn(clinic, "tg-slot", callback = "consent:give")
        turn(clinic, "tg-slot", text = "болит голова")
        val session = latestSession(clinic, "tg-slot") ?: fail("session")
        holdSlot(clinic, session.id)

        turn(clinic, "tg-slot", text = "/consent")
        assertEquals(listOf("ConsentRefused"), turn(clinic, "tg-slot", callback = "consent:refuse").outcomeTypes())

        assertNull(pendingRepo.find(clinic.id, session.id), "a withdrawn patient holds no slot")
        assertEquals("cancelled", sessionRepo.findById(session.id)?.status)
    }

    // ---------- persisted per patient and clinic, with its timestamp ----------

    @Test
    fun `consent is stored with its timestamp for that patient at that clinic only`() = testApplication {
        val clinicA = clinicWithTree("consent-a")
        val clinicB = clinicWithTree("consent-b")
        installApp()

        turn(clinicA, "tg-p1", callback = "consent:give")

        val patientId = patientOf(clinicA, "tg-p1")
        val first = assertNotNull(consentRepo.latest(clinicA.id, patientId), "the decision is stored")
        assertTrue(first.granted)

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

        // Each decision carries the moment it was made: a later one is later.
        turn(clinicA, "tg-p1", callback = "consent:refuse")
        val second = assertNotNull(consentRepo.latest(clinicA.id, patientId))
        assertFalse(second.granted)
        assertTrue(second.decidedAt > first.decidedAt, "${second.decidedAt} must follow ${first.decidedAt}")
    }

    @Test
    fun `consent given on one identity covers another identity of the same patient at that clinic`() =
        testApplication {
            val clinic = clinicWithTree("consent-identities")
            installApp()
            turn(clinic, "tg-both", callback = "consent:give")
            val added = PatientRepo(PostgresTestSupport.database()).addIdentity(
                patientOf(clinic, "tg-both"),
                ProvenIdentity(ExternalIdentity(IdentityKind.WHATSAPP, "wa-both")),
            )
            assertEquals(com.symptree.core.db.AddIdentityResult.ADDED, added)

            val onWhatsApp = turn(clinic, "wa-both", text = "болит голова", platform = "WHATSAPP")

            assertEquals(listOf("NextQuestion"), onWhatsApp.outcomeTypes(), "the same person is not asked twice")
        }

    @Test
    fun `a patient account is asked for consent like any other channel`() = testApplication {
        val clinic = clinicWithTree("consent-account")
        installApp()
        val issued = patientTokens.issue(clinic.id) ?: fail("a patient token must be issued")
        val account = issued.accountId.toString()
        suspend fun appTurn(text: String? = null, callback: String? = null) =
            turn(clinic, account, text, callback, platform = "PATIENT_ACCOUNT", patientToken = issued.token)

        assertEquals(listOf("ConsentRequest"), appTurn(text = "болит голова").outcomeTypes())
        assertEquals(0, llmCalls())
        assertEquals(listOf("Welcome"), appTurn(callback = "consent:give").outcomeTypes())
        assertEquals(listOf("NextQuestion"), appTurn(text = "болит голова").outcomeTypes())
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
        val patientId = patientOf(clinic, "tg-re")
        assertEquals(false, consentRepo.latest(clinic.id, patientId)?.granted, "the newest decision is the withdrawal")
        assertEquals(
            listOf("ConsentRequest"),
            turn(clinic, "tg-re", text = "болит голова").outcomeTypes(),
            "no symptom question after a withdrawal",
        )

        assertEquals(listOf("Welcome"), turn(clinic, "tg-re", callback = "consent:give").outcomeTypes())
        assertEquals(true, consentRepo.latest(clinic.id, patientId)?.granted, "and it can be given again")
    }

    @Test
    fun `confirming consent mid-walk ends the walk the welcome menu replaces`() = testApplication {
        val clinic = clinicWithTree("consent-midwalk")
        installApp()
        turn(clinic, "tg-mid", callback = "consent:give")
        assertEquals(listOf("NextQuestion"), turn(clinic, "tg-mid", text = "болит голова").outcomeTypes())
        val walking = latestSession(clinic, "tg-mid") ?: fail("session")
        holdSlot(clinic, walking.id)

        turn(clinic, "tg-mid", text = "/consent")
        assertEquals(listOf("Welcome"), turn(clinic, "tg-mid", callback = "consent:give").outcomeTypes())

        assertNull(
            sessionRepo.findActiveSession(clinic.id, "TELEGRAM", "tg-mid"),
            "the patient sees the welcome menu, so no walk is left waiting behind it",
        )
        assertNull(pendingRepo.find(clinic.id, walking.id), "nor a slot proposal")
    }

    @Test
    fun `asking again after a finished session does not start a new one`() = testApplication {
        val clinic = clinicWithTree("consent-concluded")
        installApp()
        turn(clinic, "tg-done", callback = "consent:give")
        turn(clinic, "tg-done", text = "болит голова")
        assertEquals(listOf("Conclusion"), turn(clinic, "tg-done", callback = "yes").outcomeTypes())
        val concluded = latestSession(clinic, "tg-done") ?: fail("session")
        val callsBefore = llmCalls()

        assertEquals(listOf("ConsentRequest"), turn(clinic, "tg-done", text = "/consent").outcomeTypes())

        assertEquals(concluded.id, latestSession(clinic, "tg-done")?.id, "asking opens no session")
        assertEquals(
            listOf("Welcome"),
            turn(clinic, "tg-done", text = "спасибо").outcomeTypes(),
            "free text after a finished session still returns to the welcome menu",
        )
        assertEquals(callsBefore, llmCalls(), "and is not routed as a new complaint")
    }

    // ---------- language first ----------

    @Test
    fun `a patient can switch language before consenting and is then asked in that language`() = testApplication {
        val clinic = clinicWithTree("consent-lang")
        installApp()

        assertEquals(listOf("LanguagePicker"), turn(clinic, "tg-en", text = "/language").outcomeTypes())
        val switched = turn(clinic, "tg-en", callback = "lang:en")

        assertEquals(listOf("LanguageChanged", "ConsentRequest"), switched.outcomeTypes())
        assertEquals("en", switched.lang())
        val next = turn(clinic, "tg-en", text = "my head hurts")
        assertEquals(listOf("ConsentRequest"), next.outcomeTypes())
        assertEquals("en", next.lang(), "the request stays in the chosen language")
    }

    @Test
    fun `a language turn from a patient with no consent reaches nothing but the language`() = testApplication {
        val clinic = clinicWithTree("consent-lang-slot")
        installApp()
        // A session that was awaiting a booking confirmation before consent existed.
        val sessionId = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-old", "ru")
        holdSlot(clinic, sessionId)

        val smuggled = turn(clinic, "tg-old", text = "/language", callback = "booking:confirm")
        assertEquals(listOf("ConsentRequest"), smuggled.outcomeTypes(), "a booking callback is not a language turn")

        val tap = turn(clinic, "tg-old", callback = "lang:en")
        assertEquals(listOf("LanguageChanged", "ConsentRequest"), tap.outcomeTypes())

        assertNotNull(pendingRepo.find(clinic.id, sessionId), "the held slot was neither confirmed nor shown")
        assertEquals("active", sessionRepo.findById(sessionId)?.status)
    }

    // ---------- visible on the session in the admin surface ----------

    private fun adminToken(clinic: Clinic): String = AdminFixtures.tokenFor(
        AdminFixtures.tokenService(),
        AdminFixtures.seedUser(
            ClinicUserRepo(PostgresTestSupport.database()), clinic.id, "admin@${clinic.slug}.io", role = "admin",
        ),
    )

    @Test
    fun `the admin session detail shows the patient's consent and when it was decided`() = testApplication {
        val clinic = clinicWithTree("consent-admin")
        installApp()
        val token = adminToken(clinic)
        suspend fun consentOnSession(sessionId: Long): JsonElement? {
            val response = client.get("/api/v1/admin/sessions/$sessionId") { header("Authorization", "Bearer $token") }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject["consent"]
        }

        val undecided = consentOnSession(sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-asked", "ru"))
        assertTrue(undecided == null || undecided is JsonNull, "no decision yet; got $undecided")

        turn(clinic, "tg-yes", callback = "consent:give")
        val yes = latestSession(clinic, "tg-yes") ?: fail("session")
        val given = consentOnSession(yes.id)?.jsonObject ?: fail("consent must be on the session detail")
        assertTrue(given.getValue("granted").jsonPrimitive.boolean)
        assertEquals(
            consentRepo.latest(clinic.id, patientOf(clinic, "tg-yes"))?.decidedAt,
            Instant.parse(given.getValue("decided_at").jsonPrimitive.content),
            "decided_at is the stored moment of the decision",
        )

        turn(clinic, "tg-refused", callback = "consent:refuse")
        val no = latestSession(clinic, "tg-refused") ?: fail("session")
        val refused = consentOnSession(no.id)?.jsonObject ?: fail("a refusal is a decision too")
        assertFalse(refused.getValue("granted").jsonPrimitive.boolean)
    }

    // ---------- erasure ----------

    @Test
    fun `erasing a patient's last session at a clinic removes that clinic's consent record only`() = testApplication {
        val clinicA = clinicWithTree("consent-erase-a")
        val clinicB = clinicWithTree("consent-erase-b")
        installApp()
        turn(clinicA, "tg-erase", callback = "consent:give")
        turn(clinicB, "tg-erase", callback = "consent:give")
        val patientId = patientOf(clinicA, "tg-erase")
        val sessionA = latestSession(clinicA, "tg-erase") ?: fail("session")

        val erased = client.delete("/api/v1/admin/sessions/${sessionA.id}") {
            header("Authorization", "Bearer ${adminToken(clinicA)}")
        }
        assertTrue(erased.status.value in 200..299, "erasure must succeed; got ${erased.status}")

        assertNull(consentRepo.latest(clinicA.id, patientId), "clinic A keeps no record of the erased patient")
        assertEquals(true, consentRepo.latest(clinicB.id, patientId)?.granted, "clinic B's record is untouched")
        assertEquals(
            listOf("ConsentRequest"),
            turn(clinicA, "tg-erase", text = "болит голова").outcomeTypes(),
            "the patient is asked again when they come back to clinic A",
        )
    }

    private fun oneQuestionAlgorithm(): Algorithm = Algorithm(
        algorithmId = "consent_simple",
        version = "1.0.0",
        metadata = AlgorithmMetadata(
            name = mapOf("ru" to "Тест", "en" to "Test"),
            category = "general",
            ageGroup = "adult",
            estimatedTimeMinutes = 1,
        ),
        entryPoint = "q1",
        nodes = mapOf(
            "q1" to QuestionNode(
                id = "q1",
                text = mapOf("ru" to "Болит сейчас?", "en" to "Does it hurt now?"),
                options = listOf(
                    Option("yes", mapOf("ru" to "Да", "en" to "Yes"), next = "c1"),
                    Option("no", mapOf("ru" to "Нет", "en" to "No"), next = "c1"),
                ),
            ),
            "c1" to ConclusionNode(
                id = "c1",
                urgency = Urgency.ROUTINE,
                diagnosis = mapOf("ru" to "Нужна консультация", "en" to "A consultation is needed"),
                action = mapOf("ru" to "Запишитесь к терапевту", "en" to "Book a therapist"),
                specialist = "therapist",
                clinicAction = ClinicAction.RECOMMEND_SELF_CARE,
                followUpDays = 7,
            ),
        ),
    )
}
