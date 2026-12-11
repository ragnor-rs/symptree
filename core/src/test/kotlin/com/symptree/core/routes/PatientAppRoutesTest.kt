package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.auth.IssuedPatientToken
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.db.BookingRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.DeviceTokenRepo
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.model.Clinic
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.push.DeviceToken
import com.symptree.core.push.PushProvider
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Timestamp
import java.time.Instant
import kotlin.test.assertEquals

/**
 * FR-TT7WZ2, issue #21 — the patient app registers and removes device tokens for
 * its signed-in account, and fetches a booking's details when a push is opened.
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
                patientAppRoutes(clinicRepo, deviceTokens, BookingRepo(PostgresTestSupport.database()), patientTokens::resolve)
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

    private fun insertBooking(clinicId: Long, sessionId: Long): Long =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO bookings (clinic_id, session_id, source_id, external_doctor_id, specialist_code, " +
                    "slot_at, slot_end) VALUES (?, ?, 'internal', 'dr-1', 'therapist', ?, ?) RETURNING id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.setTimestamp(3, Timestamp.from(slotAt))
                ps.setTimestamp(4, Timestamp.from(slotAt.plusSeconds(1800)))
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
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
}
