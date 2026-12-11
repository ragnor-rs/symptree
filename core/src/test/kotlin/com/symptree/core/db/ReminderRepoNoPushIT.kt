package com.symptree.core.db

import com.symptree.core.Fixtures
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.scheduler.ReminderKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals

/**
 * AC-QS8646.14 — a reminder of a session on a platform with no push through
 * `messaging` never reaches `messaging`. A patient account has no chat, and its
 * id sent there would be read as a messenger user id. Its reminder is scheduled
 * all the same and goes out as device push (issue #21, `PushReminderIT`).
 */
class ReminderRepoNoPushIT {

    private lateinit var sessionRepo: SessionRepo
    private lateinit var reminderRepo: ReminderRepo
    private var clinicId: Long = 0L

    private val slotAt = Instant.parse("2026-07-07T10:00:00Z")

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        sessionRepo = SessionRepo(db)
        reminderRepo = ReminderRepo(db)
        clinicId = Fixtures.fixtureClinic(ClinicRepo(db), slug = "no-push").clinic.id
    }

    private fun scheduleFor(sessionId: Long) {
        ReminderRepo.sink(reminderRepo, clinicId).insert(
            sessionId = sessionId,
            clinicId = clinicId,
            kind = ReminderKind.PRE_VISIT_24H,
            dueAt = slotAt.minusSeconds(86_400),
            doctorName = "Доктор Иванова",
            slotAt = slotAt,
            clinicZone = "UTC",
        )
    }

    private fun remindersFor(sessionId: Long): Int =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM reminders WHERE session_id = ?").use { ps ->
                ps.setLong(1, sessionId)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }

    @Test
    fun `a patient-account session's reminder is scheduled but never claimed for messaging`() {
        val messenger = sessionRepo.insertActive(clinicId, "TELEGRAM", "tg-1", "ru")
        val account = sessionRepo.insertActive(clinicId, "PATIENT_ACCOUNT", "1", "ru")

        scheduleFor(messenger)
        scheduleFor(account)

        assertEquals(1, remindersFor(messenger))
        assertEquals(1, remindersFor(account))
        val claimed = reminderRepo.claimDueBatch(slotAt, limit = 50)
        assertEquals(listOf("tg-1"), claimed.map { it.payload.platformUserId })
    }

    @Test
    fun `a reminder row of a patient-account session is never claimed for dispatch`() {
        val messenger = sessionRepo.insertActive(clinicId, "TELEGRAM", "7", "ru")
        val account = sessionRepo.insertActive(clinicId, "PATIENT_ACCOUNT", "7", "ru")
        // Written through the overload that takes the user id as given, so the row exists.
        val due = slotAt.minusSeconds(86_400)
        val forMessenger = reminderRepo.insert(
            clinicId, messenger, ReminderKind.PRE_VISIT_24H, due, "Доктор Иванова", slotAt, "UTC", "7", "ru",
        )
        val forAccount = reminderRepo.insert(
            clinicId, account, ReminderKind.PRE_VISIT_24H, due, "Доктор Иванова", slotAt, "UTC", "7", "ru",
        )

        val claimed = reminderRepo.claimDueBatch(slotAt, limit = 50).map { it.id }

        assertEquals(listOf(forMessenger), claimed)
        assertEquals("pending", reminderRepo.statusOf(forAccount), "the account's row must stay unclaimed")
    }
}
