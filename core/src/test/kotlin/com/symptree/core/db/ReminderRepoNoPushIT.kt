package com.symptree.core.db

import com.symptree.core.Fixtures
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.scheduler.ReminderKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals

/**
 * AC-QS8646.14 — no reminder is scheduled for a session on a platform with no
 * push. A patient account has no chat, and its id sent to `messaging` would be
 * read as a messenger user id.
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
    fun `a messenger session gets its reminder and a patient-account session gets none`() {
        val messenger = sessionRepo.insertActive(clinicId, "TELEGRAM", "tg-1", "ru")
        val account = sessionRepo.insertActive(clinicId, "PATIENT_ACCOUNT", "1", "ru")

        scheduleFor(messenger)
        scheduleFor(account)

        assertEquals(1, remindersFor(messenger))
        assertEquals(0, remindersFor(account))
    }
}
