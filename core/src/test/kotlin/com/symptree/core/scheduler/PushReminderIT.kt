package com.symptree.core.scheduler

import com.symptree.core.Fixtures
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.DeviceTokenRepo
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.ReminderRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.push.DeviceToken
import com.symptree.core.push.PushPayload
import com.symptree.core.push.PushProvider
import com.symptree.core.push.PushReminderDispatcher
import com.symptree.core.push.PushResult
import com.symptree.core.push.PushTransport
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals

/**
 * FR-TT7WZ2, issue #21 — a reminder of an app patient goes out as push to the
 * devices registered for their account; a bot patient's still goes to their
 * chat through `messaging`. Real Postgres; the providers and `messaging` are fakes.
 */
class PushReminderIT {

    private lateinit var reminderRepo: ReminderRepo
    private lateinit var sessionRepo: SessionRepo
    private lateinit var deviceTokens: DeviceTokenRepo
    private lateinit var patientTokens: PatientTokenService
    private var clinicId = 0L

    private val now = Instant.parse("2026-12-11T09:00:00Z")
    private val slotAt = Instant.parse("2026-12-12T09:00:00Z")

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        reminderRepo = ReminderRepo(db)
        sessionRepo = SessionRepo(db)
        deviceTokens = DeviceTokenRepo(db)
        patientTokens = PatientTokenService(PatientAccountRepo(db))
        clinicId = Fixtures.fixtureClinic(ClinicRepo(db), slug = "push").clinic.id
    }

    private class RecordingMessaging : ReminderDispatcher {
        val sent = mutableListOf<ReminderPayload>()
        override suspend fun dispatch(reminderId: Long, payload: ReminderPayload) {
            sent += payload
        }
    }

    private class RecordingTransport(private val result: PushResult = PushResult.DELIVERED) : PushTransport {
        val sent = mutableListOf<Pair<DeviceToken, PushPayload>>()
        override suspend fun send(device: DeviceToken, payload: PushPayload): PushResult {
            sent += device to payload
            return result
        }
    }

    // Each session books its own doctor, so two bookings at one slot pass the double-booking guard.
    private fun insertBooking(sessionId: Long, status: String = "confirmed"): Long =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO bookings (clinic_id, session_id, source_id, external_doctor_id, specialist_code, " +
                    "slot_at, slot_end, status) VALUES (?, ?, 'internal', ?, 'therapist', ?, ?, ?) RETURNING id",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.setString(3, "dr-$sessionId")
                ps.setTimestamp(4, Timestamp.from(slotAt))
                ps.setTimestamp(5, Timestamp.from(slotAt.plusSeconds(1800)))
                ps.setString(6, status)
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
        }

    /** Schedules a due reminder the way a confirmed booking does: through the session. */
    private fun scheduleReminder(sessionId: Long): Long =
        reminderRepo.insertFromSession(
            sessionId = sessionId,
            clinicId = clinicId,
            kind = ReminderKind.PRE_VISIT_24H,
            dueAt = now.minusSeconds(1),
            doctorName = "Доктор Иванова",
            slotAt = slotAt,
            clinicZone = "Asia/Almaty",
        )

    /** An app patient signed in with one patient token: the account, its session, and the token. */
    private data class AppPatient(val accountId: Long, val sessionId: Long, val token: String)

    private fun appPatientSession(): AppPatient {
        val issued = requireNotNull(patientTokens.issue(clinicId))
        val session = sessionRepo.insertActive(clinicId, "PATIENT_ACCOUNT", issued.accountId.toString(), "kk")
        return AppPatient(issued.accountId, session, issued.token)
    }

    /** Registers [device] the way the app does: under the patient token it signed in with. */
    private fun registerDevice(patient: AppPatient, device: DeviceToken) {
        val tokenId = requireNotNull(patientTokens.resolve(patient.token)).tokenId
        deviceTokens.register(clinicId, patient.accountId, tokenId, device)
    }

    private fun scheduler(messaging: ReminderDispatcher, transports: Map<PushProvider, PushTransport>) =
        ReminderScheduler(
            reminderRepo = reminderRepo,
            dispatcher = messaging,
            clock = Clock.fixed(now, ZoneOffset.UTC),
            pushDispatcher = PushReminderDispatcher(deviceTokens, transports),
        )

    @Test
    fun `an app patient's reminder goes to their devices and a bot patient's to their chat`() {
        val patient = appPatientSession()
        val appSession = patient.sessionId
        val bookingId = insertBooking(appSession)
        registerDevice(patient, DeviceToken(PushProvider.FCM, "kz.app", "android-1"))
        registerDevice(patient, DeviceToken(PushProvider.APNS, "kz.app", "iphone-1"))
        val botSession = sessionRepo.insertActive(clinicId, "TELEGRAM", "tg-9", "ru")
        insertBooking(botSession)
        val appReminder = scheduleReminder(appSession)
        val botReminder = scheduleReminder(botSession)
        val messaging = RecordingMessaging()
        val fcm = RecordingTransport()
        val apns = RecordingTransport()

        runBlocking { scheduler(messaging, mapOf(PushProvider.FCM to fcm, PushProvider.APNS to apns)).pollOnce() }

        val expected = PushPayload(ReminderKind.PRE_VISIT_24H, bookingId)
        assertEquals(listOf(DeviceToken(PushProvider.FCM, "kz.app", "android-1") to expected), fcm.sent)
        assertEquals(listOf(DeviceToken(PushProvider.APNS, "kz.app", "iphone-1") to expected), apns.sent)
        assertEquals(listOf("tg-9"), messaging.sent.map { it.platformUserId })
        assertEquals("sent", reminderRepo.statusOf(appReminder))
        assertEquals("sent", reminderRepo.statusOf(botReminder))
    }

    @Test
    fun `an account with no device, such as the MCP gateway's, reaches nobody`() {
        val session = appPatientSession().sessionId
        insertBooking(session)
        val reminder = scheduleReminder(session)
        val messaging = RecordingMessaging()
        val fcm = RecordingTransport()

        runBlocking { scheduler(messaging, mapOf(PushProvider.FCM to fcm)).pollOnce() }

        assertEquals(emptyList(), fcm.sent)
        assertEquals(emptyList(), messaging.sent, "an account id is never sent to messaging")
        assertEquals("sent", reminderRepo.statusOf(reminder))
    }

    @Test
    fun `a device whose app signed out is not reached`() {
        val patient = appPatientSession()
        insertBooking(patient.sessionId)
        registerDevice(patient, DeviceToken(PushProvider.FCM, "kz.app", "signed-out-phone"))
        val signedIn = requireNotNull(patientTokens.issue(clinicId, patient.accountId))
        registerDevice(patient.copy(token = signedIn.token), DeviceToken(PushProvider.FCM, "kz.app", "tablet"))
        patientTokens.revoke(patient.token)
        scheduleReminder(patient.sessionId)
        val fcm = RecordingTransport()

        runBlocking { scheduler(RecordingMessaging(), mapOf(PushProvider.FCM to fcm)).pollOnce() }

        assertEquals(listOf("tablet"), fcm.sent.map { it.first.token })
    }

    @Test
    fun `a reminder of a cancelled booking is not pushed`() {
        val patient = appPatientSession()
        val session = patient.sessionId
        val accountId = patient.accountId
        insertBooking(session, status = "cancelled")
        registerDevice(patient, DeviceToken(PushProvider.FCM, "kz.app", "android-1"))
        scheduleReminder(session)
        val fcm = RecordingTransport()

        runBlocking { scheduler(RecordingMessaging(), mapOf(PushProvider.FCM to fcm)).pollOnce() }

        assertEquals(emptyList(), fcm.sent)
    }

    @Test
    fun `a token the provider reports dead is removed`() {
        val patient = appPatientSession()
        val session = patient.sessionId
        val accountId = patient.accountId
        insertBooking(session)
        registerDevice(patient, DeviceToken(PushProvider.FCM, "kz.app", "uninstalled"))
        scheduleReminder(session)

        runBlocking {
            scheduler(RecordingMessaging(), mapOf(PushProvider.FCM to RecordingTransport(PushResult.TOKEN_GONE)))
                .pollOnce()
        }

        assertEquals(emptyList(), deviceTokens.listForAccount(clinicId, accountId))
    }

    @Test
    fun `a device whose provider is not configured marks the reminder failed`() {
        val patient = appPatientSession()
        val session = patient.sessionId
        val accountId = patient.accountId
        insertBooking(session)
        registerDevice(patient, DeviceToken(PushProvider.APNS, "kz.app", "iphone-1"))
        val reminder = scheduleReminder(session)

        runBlocking { scheduler(RecordingMessaging(), emptyMap()).pollOnce() }

        assertEquals("failed", reminderRepo.statusOf(reminder))
    }
}
