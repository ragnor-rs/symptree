package com.symptree.core.db

import com.symptree.core.Fixtures
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.model.IdentityKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Issue #34 — everyone who already has a session or a patient account when
 * `14-migrate-global-patients.sql` applies becomes a patient, keeps their
 * sessions and bookings, and the same messenger id at two clinics becomes one
 * patient.
 *
 * The schema is built up to migration 13, seeded as production stood, and then
 * 14 is applied on top of the data.
 */
class GlobalPatientMigrationIT {

    private val migration = "14-migrate-global-patients.sql"
    private var clinicA = 0L
    private var clinicB = 0L

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchemaBefore(migration)
        val clinics = ClinicRepo(PostgresTestSupport.database())
        clinicA = Fixtures.fixtureClinic(clinics, slug = "mig-a").clinic.id
        clinicB = Fixtures.fixtureClinic(clinics, slug = "mig-b").clinic.id
    }

    @Test
    fun `existing users become patients, keeping their sessions and bookings, one patient per messenger id`() {
        val seeded = PostgresTestSupport.database().getConnection().use { conn ->
            val tgAtA = conn.session(clinicA, "TELEGRAM", "tg-1", status = "concluded")
            val tgAtAActive = conn.session(clinicA, "TELEGRAM", "tg-1")
            val tgAtB = conn.session(clinicB, "TELEGRAM", "tg-1")
            val waAtA = conn.session(clinicA, "WHATSAPP", "tg-1")
            val account = conn.account(clinicA)
            val accountSession = conn.session(clinicA, "PATIENT_ACCOUNT", account.toString())
            val idleAccount = conn.account(clinicB)
            val anonymized = conn.session(clinicA, "TELEGRAM", "anonymized-0")
            val booking = conn.booking(clinicA, tgAtA)
            Seeded(tgAtA, tgAtAActive, tgAtB, waAtA, account, accountSession, idleAccount, anonymized, booking)
        }

        PostgresTestSupport.applyMigration(migration)

        val db = PostgresTestSupport.database()
        val sessions = SessionRepo(db)
        val patients = PatientRepo(db)
        val telegram = assertNotNull(patients.findPatientId(ExternalIdentity(IdentityKind.TELEGRAM, "tg-1")))

        // One patient for the Telegram id, at both clinics, on every one of its sessions.
        assertEquals(telegram, sessions.findById(seeded.tgAtA)?.patientId)
        assertEquals(telegram, sessions.findById(seeded.tgAtAActive)?.patientId)
        assertEquals(telegram, sessions.findById(seeded.tgAtB)?.patientId)
        assertEquals(
            listOf(seeded.tgAtA, seeded.tgAtAActive),
            sessions.listForPatient(clinicA, telegram).map { it.id },
        )
        assertEquals(listOf(seeded.tgAtB), sessions.listForPatient(clinicB, telegram).map { it.id })
        assertEquals(listOf(seeded.booking), BookingRepo(db).listForPatient(clinicA, telegram).map { it.id })

        // The same string on another messenger is another identity, so another patient.
        val whatsapp = assertNotNull(patients.findPatientId(ExternalIdentity(IdentityKind.WHATSAPP, "tg-1")))
        assertNotEquals(telegram, whatsapp)
        assertEquals(whatsapp, sessions.findById(seeded.waAtA)?.patientId)

        // Every account is a patient, whether or not it has a session yet.
        val accountPatient = assertNotNull(
            patients.findPatientId(ExternalIdentity(IdentityKind.PATIENT_ACCOUNT, seeded.account.toString())),
        )
        assertEquals(accountPatient, sessions.findById(seeded.accountSession)?.patientId)
        assertNotNull(
            patients.findPatientId(ExternalIdentity(IdentityKind.PATIENT_ACCOUNT, seeded.idleAccount.toString())),
        )

        // An erased session stays detached: nothing links it back to a person.
        assertNull(sessions.findById(seeded.anonymized)?.patientId)

        // A patient created after the backfill does not collide with a backfilled id.
        val fresh = sessions.insertActive(clinicA, "TELEGRAM", "tg-new", "ru")
        assertEquals(4, setOf(telegram, whatsapp, accountPatient, sessions.findById(fresh)?.patientId).size)
    }

    private data class Seeded(
        val tgAtA: Long,
        val tgAtAActive: Long,
        val tgAtB: Long,
        val waAtA: Long,
        val account: Long,
        val accountSession: Long,
        val idleAccount: Long,
        val anonymized: Long,
        val booking: Long,
    )

    private fun Connection.session(clinicId: Long, platform: String, userId: String, status: String = "active"): Long =
        prepareStatement(
            "INSERT INTO sessions (clinic_id, platform, platform_user_id, language, status) " +
                "VALUES (?, ?, ?, 'ru', ?) RETURNING id",
        ).use { ps ->
            ps.setLong(1, clinicId)
            ps.setString(2, platform)
            ps.setString(3, userId)
            ps.setString(4, status)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    private fun Connection.account(clinicId: Long): Long =
        prepareStatement("INSERT INTO patient_accounts (clinic_id) VALUES (?) RETURNING id").use { ps ->
            ps.setLong(1, clinicId)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    private fun Connection.booking(clinicId: Long, sessionId: Long): Long =
        prepareStatement(
            "INSERT INTO bookings (clinic_id, session_id, source_id, external_doctor_id, specialist_code, " +
                "slot_at, slot_end) VALUES (?, ?, 'internal', 'doc-1', 'therapist', " +
                "'2027-01-10T09:00:00Z'::timestamptz, '2027-01-10T09:30:00Z'::timestamptz) RETURNING id",
        ).use { ps ->
            ps.setLong(1, clinicId)
            ps.setLong(2, sessionId)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
}
