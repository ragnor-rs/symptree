package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.auth.IssuedPatientToken
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.BookingRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.ConsentRepo
import com.symptree.core.db.DeviceTokenRepo
import com.symptree.core.db.ExternalIdentity
import com.symptree.core.db.IdentityProofRepo
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.ReminderRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.model.Clinic
import com.symptree.core.model.IdentityKind
import com.symptree.core.patient.IdentityProofService
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.push.DeviceToken
import com.symptree.core.push.PushProvider
import com.symptree.core.scheduler.ReminderKind
import io.ktor.client.request.get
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * FR-TT7WZ2, issue #21 — the patient app registers and removes device tokens for
 * its signed-in account, and fetches a booking's details when a push is opened.
 * Issue #14 — the signed-in patient lists and cancels their own bookings at the
 * clinic, and nobody else's.
 * Authenticated by the patient token alone; driven over HTTP against Postgres.
 */
class PatientAppRoutesTest {

    private lateinit var clinicRepo: ClinicRepo
    private lateinit var sessionRepo: SessionRepo
    private lateinit var deviceTokens: DeviceTokenRepo
    private lateinit var patientTokens: PatientTokenService
    private lateinit var clinic: Clinic
    private lateinit var otherClinic: Clinic

    private val slotAt = Instant.parse("2026-12-20T06:00:00Z")
    private val cipher = PiiCipher("0123456789abcdef0123456789abcdef".toByteArray())

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        clinicRepo = ClinicRepo(db)
        sessionRepo = SessionRepo(db)
        deviceTokens = DeviceTokenRepo(db)
        patientTokens = PatientTokenService(PatientAccountRepo(db))
        clinic = Fixtures.fixtureClinic(clinicRepo, slug = "app-clinic").clinic
        otherClinic = Fixtures.fixtureClinic(clinicRepo, slug = "other-clinic").clinic
    }

    private fun ApplicationTestBuilder.installApp() {
        application {
            configureSerialization()
            configureStatusPages()
            routing {
                patientAppRoutes(
                    clinicRepo,
                    deviceTokens,
                    BookingRepo(PostgresTestSupport.database()),
                    sessionRepo,
                    ConsentRepo(PostgresTestSupport.database()),
                    cipher,
                    patientTokens::resolve,
                )
            }
        }
    }

    private fun issue(clinicId: Long): IssuedPatientToken = requireNotNull(patientTokens.issue(clinicId))

    private suspend fun ApplicationTestBuilder.postJson(path: String, token: String?, body: String): HttpResponse =
        client.post(path) {
            if (token != null) header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private fun insertBooking(clinicId: Long, sessionId: Long, at: Instant = slotAt, doctor: String = "dr-1"): Long =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO bookings (clinic_id, session_id, source_id, external_doctor_id, specialist_code, " +
                    "slot_at, slot_end) VALUES (?, ?, 'internal', ?, 'therapist', ?, ?) RETURNING id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.setString(3, doctor)
                ps.setTimestamp(4, Timestamp.from(at))
                ps.setTimestamp(5, Timestamp.from(at.plusSeconds(1800)))
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
        }

    private fun statusOf(bookingId: Long): String =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT status FROM bookings WHERE id = ?").use { ps ->
                ps.setLong(1, bookingId)
                ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }

    /** A token for an account at [clinicId] of the person who showed they control the Telegram id [telegramId]. */
    private fun issueForTelegramUser(clinicId: Long, telegramId: String): IssuedPatientToken {
        val db = PostgresTestSupport.database()
        val proofs = IdentityProofService(
            IdentityProofRepo(db),
            PiiCipher("0123456789abcdef0123456789abcdef".toByteArray()),
            Clock.systemUTC(),
        )
        val challenge = assertNotNull(proofs.challenge(ExternalIdentity(IdentityKind.TELEGRAM, telegramId)))
        val proven = assertNotNull(proofs.verify(challenge.proofId, challenge.code))
        val account = PatientAccountRepo(db).createAccountFor(clinicId, proven)
        return requireNotNull(patientTokens.issue(clinicId, account))
    }

    private suspend fun ApplicationTestBuilder.listedIds(slug: String, token: String): List<Long> {
        val response = client.get("/api/v1/clinics/$slug/patient/bookings") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("bookings").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.long }
    }

    private suspend fun ApplicationTestBuilder.cancel(slug: String, token: String?, bookingId: Long): HttpResponse =
        client.post("/api/v1/clinics/$slug/patient/bookings/$bookingId/cancel") {
            if (token != null) header("Authorization", "Bearer $token")
        }

    @Test
    fun `a signed-in patient registers a device token and removes it`() = testApplication {
        installApp()
        val patient = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"

        val registered = postJson(path, patient.token, """{"provider":"fcm","app_id":"kz.app","token":"t-1"}""")
        postJson(path, patient.token, """{"provider":"apns","app_id":"kz.app","token":"t-2"}""")

        assertEquals(HttpStatusCode.NoContent, registered.status)
        assertEquals(
            listOf(DeviceToken(PushProvider.FCM, "kz.app", "t-1"), DeviceToken(PushProvider.APNS, "kz.app", "t-2")),
            deviceTokens.listForAccount(clinic.id, patient.accountId),
        )

        val removed = postJson("$path/remove", patient.token, """{"provider":"fcm","token":"t-1"}""")

        assertEquals(HttpStatusCode.NoContent, removed.status)
        assertEquals(
            listOf(DeviceToken(PushProvider.APNS, "kz.app", "t-2")),
            deviceTokens.listForAccount(clinic.id, patient.accountId),
        )
    }

    @Test
    fun `registering the same token twice keeps one row`() = testApplication {
        installApp()
        val patient = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"

        postJson(path, patient.token, """{"provider":"fcm","app_id":"kz.app","token":"t-1"}""")
        postJson(path, patient.token, """{"provider":"fcm","app_id":"kz.app","token":"t-1"}""")

        assertEquals(1, deviceTokens.listForAccount(clinic.id, patient.accountId).size)
    }

    @Test
    fun `no token, a revoked token or another clinic's token registers nothing`() = testApplication {
        installApp()
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"
        val body = """{"provider":"fcm","app_id":"kz.app","token":"t-1"}"""
        val revoked = issue(clinic.id).also { patientTokens.revoke(it.token) }
        val foreign = issue(otherClinic.id)

        assertEquals(HttpStatusCode.Unauthorized, postJson(path, null, body).status)
        assertEquals(HttpStatusCode.Unauthorized, postJson(path, revoked.token, body).status)
        assertEquals(HttpStatusCode.Forbidden, postJson(path, foreign.token, body).status)
        assertEquals(emptyList(), deviceTokens.listForAccount(clinic.id, revoked.accountId))
        assertEquals(emptyList(), deviceTokens.listForAccount(otherClinic.id, foreign.accountId))
    }

    @Test
    fun `an unknown provider or a blank token is refused`() = testApplication {
        installApp()
        val patient = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"

        assertEquals(
            HttpStatusCode.BadRequest,
            postJson(path, patient.token, """{"provider":"sms","app_id":"kz.app","token":"t-1"}""").status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            postJson(path, patient.token, """{"provider":"fcm","app_id":"kz.app","token":" "}""").status,
        )
    }

    @Test
    fun `a token or app id that could change the provider's URL or headers is refused`() = testApplication {
        installApp()
        val patient = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"

        for (body in listOf(
            """{"provider":"apns","app_id":"kz.app","token":"abc/../../x"}""",
            """{"provider":"apns","app_id":"kz.app","token":"abc?x=1"}""",
            """{"provider":"apns","app_id":"kz.app\r\nx-evil: 1","token":"abc"}""",
        )) {
            assertEquals(HttpStatusCode.BadRequest, postJson(path, patient.token, body).status, body)
        }
        assertEquals(emptyList(), deviceTokens.listForAccount(clinic.id, patient.accountId))
    }

    @Test
    fun `a device token registered by a second account moves to it`() = testApplication {
        installApp()
        val first = issue(clinic.id)
        val second = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"
        val body = """{"provider":"fcm","app_id":"kz.app","token":"shared-phone"}"""

        postJson(path, first.token, body)
        postJson(path, second.token, body)

        assertEquals(emptyList(), deviceTokens.listForAccount(clinic.id, first.accountId))
        assertEquals(
            listOf(DeviceToken(PushProvider.FCM, "kz.app", "shared-phone")),
            deviceTokens.listForAccount(clinic.id, second.accountId),
        )
    }

    @Test
    fun `a patient removing another patient's token removes nothing`() = testApplication {
        installApp()
        val owner = issue(clinic.id)
        val other = issue(clinic.id)
        val path = "/api/v1/clinics/app-clinic/patient/device-tokens"
        postJson(path, owner.token, """{"provider":"fcm","app_id":"kz.app","token":"t-1"}""")

        postJson("$path/remove", other.token, """{"provider":"fcm","token":"t-1"}""")

        assertEquals(1, deviceTokens.listForAccount(clinic.id, owner.accountId).size)
    }

    @Test
    fun `a patient fetches the details of their own booking and nobody else's`() = testApplication {
        installApp()
        val owner = issue(clinic.id)
        val other = issue(clinic.id)
        val session = sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru")
        val bookingId = insertBooking(clinic.id, session)
        val path = "/api/v1/clinics/app-clinic/patient/bookings/$bookingId"

        val own = client.get(path) { header("Authorization", "Bearer ${owner.token}") }
        val foreign = client.get(path) { header("Authorization", "Bearer ${other.token}") }

        assertEquals(HttpStatusCode.OK, own.status)
        val json = Json.parseToJsonElement(own.bodyAsText()).jsonObject
        assertEquals(bookingId, json.getValue("id").jsonPrimitive.long)
        assertEquals("dr-1", json.getValue("doctor_name").jsonPrimitive.content)
        assertEquals(slotAt.toEpochMilli(), json.getValue("slot_at").jsonPrimitive.long)
        assertEquals("confirmed", json.getValue("status").jsonPrimitive.content)
        assertEquals(HttpStatusCode.NotFound, foreign.status)
    }

    @Test
    fun `a messenger user's booking is not reachable through a patient token`() = testApplication {
        installApp()
        val patient = issue(clinic.id)
        // Same id string, but a messenger session: a booking of a Telegram user "1".
        val session = sessionRepo.insertActive(clinic.id, "TELEGRAM", patient.accountId.toString(), "ru")
        val bookingId = insertBooking(clinic.id, session)

        val response = client.get("/api/v1/clinics/app-clinic/patient/bookings/$bookingId") {
            header("Authorization", "Bearer ${patient.token}")
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    // --- Issue #14: the patient's own bookings ---

    @Test
    fun `a patient lists their own bookings at the clinic, from every channel, oldest slot first`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val viaApp = sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru")
        val viaTelegram = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru")
        val later = insertBooking(clinic.id, viaApp, at = slotAt.plusSeconds(7200))
        val earlier = insertBooking(clinic.id, viaTelegram)

        val response = client.get("/api/v1/clinics/app-clinic/patient/bookings") {
            header("Authorization", "Bearer ${owner.token}")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val rows = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("bookings").jsonArray
        assertEquals(listOf(earlier, later), rows.map { it.jsonObject.getValue("id").jsonPrimitive.long })
        val first = rows.first().jsonObject
        assertEquals(
            setOf("id", "status", "doctor_name", "slot_at", "slot_end", "clinic_zone"),
            first.keys,
        )
        assertEquals("confirmed", first.getValue("status").jsonPrimitive.content)
        assertEquals(slotAt.toEpochMilli(), first.getValue("slot_at").jsonPrimitive.long)
    }

    @Test
    fun `the list holds nothing of another patient or of the same person at another clinic`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val stranger = issue(clinic.id)
        val own = insertBooking(clinic.id, sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru"))
        insertBooking(
            clinic.id,
            sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", stranger.accountId.toString(), "ru"),
            doctor = "dr-2",
        )
        insertBooking(clinic.id, sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-stranger", "ru"), doctor = "dr-3")
        // The same person, known by the same Telegram id, booked at another clinic too.
        val elsewhere = insertBooking(
            otherClinic.id,
            sessionRepo.insertActive(otherClinic.id, "TELEGRAM", "tg-owner", "ru"),
            doctor = "dr-elsewhere",
        )
        val ownerElsewhere = issueForTelegramUser(otherClinic.id, "tg-owner")

        assertEquals(listOf(own), listedIds("app-clinic", owner.token))
        assertEquals(listOf(elsewhere), listedIds("other-clinic", ownerElsewhere.token))
        assertEquals(emptyList(), listedIds("app-clinic", issue(clinic.id).token))
    }

    @Test
    fun `the list is refused without a live token of this clinic`() = testApplication {
        installApp()
        val path = "/api/v1/clinics/app-clinic/patient/bookings"
        val revoked = issue(clinic.id).also { patientTokens.revoke(it.token) }
        val foreign = issue(otherClinic.id)

        assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get(path) { header("Authorization", "Bearer ${revoked.token}") }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get(path) { header("Authorization", "Bearer ${foreign.token}") }.status,
        )
    }

    @Test
    fun `a patient fetches a booking they made on another channel`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val bookingId = insertBooking(clinic.id, sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru"))

        val response = client.get("/api/v1/clinics/app-clinic/patient/bookings/$bookingId") {
            header("Authorization", "Bearer ${owner.token}")
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `a patient cancels their own confirmed booking, which frees the slot`() = testApplication {
        installApp()
        val owner = issue(clinic.id)
        val session = sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru")
        val bookingId = insertBooking(clinic.id, session)

        val response = cancel("app-clinic", owner.token, bookingId)

        assertEquals(HttpStatusCode.OK, response.status)
        val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(bookingId, json.getValue("id").jsonPrimitive.long)
        assertEquals("cancelled", json.getValue("status").jsonPrimitive.content)
        assertEquals("cancelled", statusOf(bookingId))
        // The double-booking guard holds confirmed rows only, so the same doctor and slot book again.
        val again = insertBooking(clinic.id, session)
        assertEquals("confirmed", statusOf(again))
    }

    private fun remind(reminders: ReminderRepo, session: Long, at: Instant): Long = reminders.insertFromSession(
        session, clinic.id, ReminderKind.PRE_VISIT_24H, at.minusSeconds(86_400), "dr", at, "Asia/Almaty",
    )

    private fun execute(sql: String, id: Long) {
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                ps.setLong(1, id)
                ps.executeUpdate()
            }
        }
    }

    @Test
    fun `a cancel cancels that booking's pending reminders on every channel, and no other reminder`() = testApplication {
        installApp()
        val reminders = ReminderRepo(PostgresTestSupport.database())
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val viaApp = sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru")
        val viaTelegram = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru")
        val strangerSession = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-stranger", "ru")
        val keptSlot = slotAt.plusSeconds(7200)
        val appBooking = insertBooking(clinic.id, viaApp)
        val telegramBooking = insertBooking(clinic.id, viaTelegram, doctor = "dr-2")
        insertBooking(clinic.id, viaTelegram, at = keptSlot)
        insertBooking(clinic.id, strangerSession, doctor = "dr-3")
        val ofApp = remind(reminders, viaApp, slotAt)
        val ofTelegram = remind(reminders, viaTelegram, slotAt)
        val alreadySent = remind(reminders, viaTelegram, slotAt)
        execute("UPDATE reminders SET status = 'sent' WHERE id = ?", alreadySent)
        val ofKept = remind(reminders, viaTelegram, keptSlot)
        // Another patient's visit at the very same slot of the same clinic.
        val ofStranger = remind(reminders, strangerSession, slotAt)

        assertEquals(HttpStatusCode.OK, cancel("app-clinic", owner.token, appBooking).status)
        assertEquals(HttpStatusCode.OK, cancel("app-clinic", owner.token, telegramBooking).status)

        assertEquals("cancelled", reminders.statusOf(ofApp))
        assertEquals("cancelled", reminders.statusOf(ofTelegram))
        assertEquals("sent", reminders.statusOf(alreadySent))
        assertEquals("pending", reminders.statusOf(ofKept))
        assertEquals("pending", reminders.statusOf(ofStranger))
        assertEquals(setOf(ofKept, ofStranger), reminders.claimDueBatch(keptSlot, limit = 50).map { it.id }.toSet())
        assertEquals(emptyList(), reminders.claimDuePushBatch(keptSlot, limit = 50).map { it.id })
    }

    @Test
    fun `cancelling one of two bookings a session holds at one slot keeps the reminders of the other`() = testApplication {
        installApp()
        val reminders = ReminderRepo(PostgresTestSupport.database())
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val session = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru")
        val first = insertBooking(clinic.id, session)
        insertBooking(clinic.id, session, doctor = "dr-2")
        val reminder = remind(reminders, session, slotAt)

        assertEquals(HttpStatusCode.OK, cancel("app-clinic", owner.token, first).status)

        assertEquals("pending", reminders.statusOf(reminder))
        assertEquals(listOf(reminder), reminders.claimDueBatch(slotAt, limit = 50).map { it.id })
    }

    @Test
    fun `a reminder with an unreadable payload does not stop the cancel`() = testApplication {
        installApp()
        val reminders = ReminderRepo(PostgresTestSupport.database())
        val owner = issue(clinic.id)
        val session = sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru")
        val bookingId = insertBooking(clinic.id, session)
        val odd = remind(reminders, session, slotAt)
        execute("""UPDATE reminders SET payload = '{"slot_at": "tomorrow"}'::jsonb WHERE id = ?""", odd)

        assertEquals(HttpStatusCode.OK, cancel("app-clinic", owner.token, bookingId).status)

        assertEquals("cancelled", statusOf(bookingId))
        assertEquals("pending", reminders.statusOf(odd))
    }

    @Test
    fun `a reminder a cancel missed is not sent to the chat either`() = testApplication {
        installApp()
        val reminders = ReminderRepo(PostgresTestSupport.database())
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val session = sessionRepo.insertActive(clinic.id, "TELEGRAM", "tg-owner", "ru")
        val bookingId = insertBooking(clinic.id, session)
        assertEquals(HttpStatusCode.OK, cancel("app-clinic", owner.token, bookingId).status)
        // Written after the cancel, as a booking's reminders are when a cancel lands between the two writes.
        val late = remind(reminders, session, slotAt)

        assertEquals(emptyList(), reminders.claimDueBatch(slotAt, limit = 50).map { it.id })
        assertEquals("pending", reminders.statusOf(late))

        // The same slot booked again: the visit is on, and its reminders go out.
        insertBooking(clinic.id, session)
        assertEquals(listOf(late), reminders.claimDueBatch(slotAt, limit = 50).map { it.id })
    }

    @Test
    fun `a patient cannot cancel another patient's booking or one at another clinic`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val stranger = issue(clinic.id)
        val strangers = insertBooking(
            clinic.id,
            sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", stranger.accountId.toString(), "ru"),
        )
        // The owner's own booking, but at another clinic: out of reach of this clinic's token.
        val elsewhere = insertBooking(
            otherClinic.id,
            sessionRepo.insertActive(otherClinic.id, "TELEGRAM", "tg-owner", "ru"),
            doctor = "dr-elsewhere",
        )

        assertEquals(HttpStatusCode.NotFound, cancel("app-clinic", owner.token, strangers).status)
        assertEquals(HttpStatusCode.NotFound, cancel("app-clinic", owner.token, elsewhere).status)
        assertEquals(HttpStatusCode.Forbidden, cancel("other-clinic", owner.token, elsewhere).status)
        assertEquals(HttpStatusCode.Unauthorized, cancel("app-clinic", null, strangers).status)
        assertEquals(HttpStatusCode.NotFound, cancel("app-clinic", owner.token, 999_999).status)
        assertEquals("confirmed", statusOf(strangers))
        assertEquals("confirmed", statusOf(elsewhere))
    }

    @Test
    fun `a booking that is not confirmed cannot be cancelled`() = testApplication {
        installApp()
        val owner = issue(clinic.id)
        val bookingId = insertBooking(
            clinic.id,
            sessionRepo.insertActive(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "ru"),
        )
        cancel("app-clinic", owner.token, bookingId)

        val second = cancel("app-clinic", owner.token, bookingId)

        assertEquals(HttpStatusCode.Conflict, second.status)
        assertEquals(
            "not_cancellable",
            Json.parseToJsonElement(second.bodyAsText()).jsonObject.getValue("error").jsonPrimitive.content,
        )
    }

    /** A session at [clinicId] whose one turn carries [text] encrypted, as the bot ingress writes it. */
    private fun sessionSaying(clinicId: Long, platform: String, userId: String, text: String): Long {
        val id = sessionRepo.insertActive(clinicId, platform, userId, "ru")
        sessionRepo.replaceHistory(
            id,
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("node_id", JsonPrimitive("q1"))
                        put("user_text_encrypted", JsonPrimitive(cipher.encrypt(text)))
                        put("ts", JsonPrimitive("2026-12-01T10:00:00Z"))
                    },
                )
            },
        )
        return id
    }

    private suspend fun ApplicationTestBuilder.export(slug: String, token: String?): HttpResponse =
        client.get("/api/v1/clinics/$slug/patient/data") { if (token != null) header("Authorization", "Bearer $token") }

    private suspend fun ApplicationTestBuilder.eraseData(slug: String, token: String?): HttpResponse =
        postJson("/api/v1/clinics/$slug/patient/data/delete", token, "")

    private fun platformUserIdOf(sessionId: Long): String = requireNotNull(sessionRepo.findById(sessionId)).platformUserId

    @Test
    fun `a patient exports their own sessions from every channel, with their words, and their bookings`() =
        testApplication {
            installApp()
            val owner = issueForTelegramUser(clinic.id, "tg-owner")
            val viaTelegram = sessionSaying(clinic.id, "TELEGRAM", "tg-owner", "headache since monday")
            val viaApp = sessionSaying(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "still dizzy")
            val booking = insertBooking(clinic.id, viaApp)
            val patientId = requireNotNull(requireNotNull(sessionRepo.findById(viaApp)).patientId)
            ConsentRepo(PostgresTestSupport.database()).record(clinic.id, patientId, granted = true)
            ConsentRepo(PostgresTestSupport.database()).record(otherClinic.id, patientId, granted = false)

            val response = export("app-clinic", owner.token)

            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val sessions = json.getValue("sessions").jsonArray.map { it.jsonObject }
            assertEquals(setOf(viaTelegram, viaApp), sessions.map { it.getValue("id").jsonPrimitive.long }.toSet())
            val said = sessions.flatMap { s ->
                s.getValue("history").jsonArray.map { it.jsonObject.getValue("user_text").jsonPrimitive.content }
            }
            assertEquals(setOf("headache since monday", "still dizzy"), said.toSet())
            assertEquals(
                listOf(booking),
                json.getValue("bookings").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.long },
            )
            assertEquals(
                listOf(true),
                json.getValue("consents").jsonArray.map { it.jsonObject.getValue("granted").jsonPrimitive.content.toBoolean() },
            )
            assertFalse(response.bodyAsText().contains("patient_id"), "no patient id leaves core")
        }

    @Test
    fun `the export holds nothing of another patient or of the same person at another clinic`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val own = sessionSaying(clinic.id, "TELEGRAM", "tg-owner", "mine")
        sessionSaying(clinic.id, "TELEGRAM", "tg-stranger", "a stranger's words")
        insertBooking(clinic.id, sessionSaying(clinic.id, "TELEGRAM", "tg-stranger-2", "another stranger"))
        val elsewhere = sessionSaying(otherClinic.id, "TELEGRAM", "tg-owner", "said at the other clinic")
        insertBooking(otherClinic.id, elsewhere, doctor = "dr-elsewhere")

        val body = export("app-clinic", owner.token).bodyAsText()

        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals(listOf(own), json.getValue("sessions").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.long })
        assertEquals(0, json.getValue("bookings").jsonArray.size)
        assertFalse(body.contains("stranger"))
        assertFalse(body.contains("other clinic"))
    }

    @Test
    fun `a patient deletes their data at the clinic, as the admin delete would, and nothing else`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-owner")
        val viaTelegram = sessionSaying(clinic.id, "TELEGRAM", "tg-owner", "headache")
        val viaApp = sessionSaying(clinic.id, "PATIENT_ACCOUNT", owner.accountId.toString(), "dizzy")
        val strangers = sessionSaying(clinic.id, "TELEGRAM", "tg-stranger", "not theirs")
        val elsewhere = sessionSaying(otherClinic.id, "TELEGRAM", "tg-owner", "other clinic")
        val patientId = requireNotNull(requireNotNull(sessionRepo.findById(viaApp)).patientId)
        val consents = ConsentRepo(PostgresTestSupport.database())
        consents.record(clinic.id, patientId, granted = true)
        consents.record(otherClinic.id, patientId, granted = true)
        val booking = insertBooking(clinic.id, viaApp)

        assertEquals(HttpStatusCode.NoContent, eraseData("app-clinic", owner.token).status)

        for (id in listOf(viaTelegram, viaApp)) {
            val erased = requireNotNull(sessionRepo.findById(id))
            assertEquals("anonymized-$id", erased.platformUserId)
            assertEquals(null, erased.patientId)
            assertFalse(erased.history.toString().contains("user_text_encrypted"))
        }
        assertEquals("tg-stranger", platformUserIdOf(strangers))
        assertEquals("tg-owner", platformUserIdOf(elsewhere))
        assertTrue(requireNotNull(sessionRepo.findById(elsewhere)).history.toString().contains("user_text_encrypted"))
        // As the admin delete: the clinic's consent record goes with the last session there, the
        // other clinic's stays; the Telegram id stays in the global identities because the other
        // clinic's session still carries it; the booking stands, detached from the patient.
        assertEquals(null, consents.latest(clinic.id, patientId))
        assertNotNull(consents.latest(otherClinic.id, patientId))
        assertEquals(1, identityRows("TELEGRAM", "tg-owner"))
        assertEquals("confirmed", statusOf(booking))
        val after = Json.parseToJsonElement(export("app-clinic", owner.token).bodyAsText()).jsonObject
        assertEquals(0, after.getValue("sessions").jsonArray.size)
        assertEquals(0, after.getValue("bookings").jsonArray.size)
        assertEquals(0, after.getValue("consents").jsonArray.size)
    }

    @Test
    fun `a messenger id no session carries any more leaves the global identities on delete`() = testApplication {
        installApp()
        val owner = issueForTelegramUser(clinic.id, "tg-only-here")
        sessionSaying(clinic.id, "TELEGRAM", "tg-only-here", "headache")

        assertEquals(HttpStatusCode.NoContent, eraseData("app-clinic", owner.token).status)

        assertEquals(0, identityRows("TELEGRAM", "tg-only-here"))
    }

    private fun identityRows(kind: String, value: String): Int =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT count(*) FROM patient_identities WHERE kind = ? AND value = ?").use { ps ->
                ps.setString(1, kind)
                ps.setString(2, value)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }

    @Test
    fun `export and delete are refused without a live token of this clinic`() = testApplication {
        installApp()
        val revoked = issue(clinic.id).also { patientTokens.revoke(it.token) }
        val foreign = issue(otherClinic.id)

        for (call in listOf<suspend (String?) -> HttpResponse>({ export("app-clinic", it) }, { eraseData("app-clinic", it) })) {
            assertEquals(HttpStatusCode.Unauthorized, call(null).status)
            assertEquals(HttpStatusCode.Unauthorized, call(revoked.token).status)
            assertEquals(HttpStatusCode.Forbidden, call(foreign.token).status)
        }
    }
}
