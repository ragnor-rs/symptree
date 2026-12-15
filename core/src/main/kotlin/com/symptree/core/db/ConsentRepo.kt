package com.symptree.core.db

import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

/** One decision a patient made about consent at a clinic, and when. */
data class ConsentDecision(
    /** `true` — consent given; `false` — refused or withdrawn. */
    val granted: Boolean,
    val decidedAt: Instant,
)

/**
 * Where a patient's consent to process health-related data is kept, per patient
 * and clinic (issue #12, requirements.md NFR-2). The decision in force is the
 * newest one; none at all means the patient was never asked at this clinic.
 */
interface ConsentLedger {

    /** The newest decision [patientId] made at [clinicId], or `null` when there is none. */
    fun latest(clinicId: Long, patientId: Long): ConsentDecision?

    /**
     * The newest decision made at [clinicId] by the patient holding the identity
     * `(kind, value)`, or `null` when nobody holds it or they made none. Answers
     * for a first contact, before any session exists.
     */
    fun latestForIdentity(clinicId: Long, kind: String, value: String): ConsentDecision?

    /** Add a decision for [patientId] at [clinicId] and return it as stored. */
    fun record(clinicId: Long, patientId: Long, granted: Boolean): ConsentDecision
}

/** Raw-JDBC [ConsentLedger] over the add-only `patient_consents` table. */
class ConsentRepo(private val database: PostgresDatabase) : ConsentLedger {

    override fun latest(clinicId: Long, patientId: Long): ConsentDecision? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT granted, decided_at FROM patient_consents " +
                    "WHERE clinic_id = ? AND patient_id = ? ORDER BY id DESC LIMIT 1",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, patientId)
                ps.executeQuery().use { rs -> return if (rs.next()) rs.toDecision() else null }
            }
        }
    }

    override fun latestForIdentity(clinicId: Long, kind: String, value: String): ConsentDecision? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT c.granted, c.decided_at FROM patient_consents c " +
                    "JOIN patient_identities i ON i.patient_id = c.patient_id " +
                    "WHERE c.clinic_id = ? AND i.kind = ? AND i.value = ? ORDER BY c.id DESC LIMIT 1",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setString(2, kind)
                ps.setString(3, value)
                ps.executeQuery().use { rs -> return if (rs.next()) rs.toDecision() else null }
            }
        }
    }

    override fun record(clinicId: Long, patientId: Long, granted: Boolean): ConsentDecision {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO patient_consents (clinic_id, patient_id, granted) VALUES (?, ?, ?) " +
                    "RETURNING granted, decided_at",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, patientId)
                ps.setBoolean(3, granted)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "INSERT ... RETURNING produced no row" }
                    return rs.toDecision()
                }
            }
        }
    }

    /**
     * Issue #22 — every decision made at [clinicId] by the patient holding the
     * account [accountId] as an identity, oldest first: what the signed-in patient
     * exports.
     */
    fun listForPatientAccount(clinicId: Long, accountId: Long): List<ConsentDecision> {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT c.granted, c.decided_at FROM patient_consents c " +
                    "JOIN patient_identities i ON i.patient_id = c.patient_id " +
                    "AND i.kind = 'PATIENT_ACCOUNT' AND i.value = ? " +
                    "WHERE c.clinic_id = ? ORDER BY c.id ASC",
            ).use { ps ->
                ps.setString(1, accountId.toString())
                ps.setLong(2, clinicId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<ConsentDecision>()
                    while (rs.next()) out += rs.toDecision()
                    return out
                }
            }
        }
    }

    private fun ResultSet.toDecision() = ConsentDecision(
        granted = getBoolean("granted"),
        decidedAt = getTimestamp("decided_at").toInstant(),
    )
}

/**
 * After a session is anonymized, remove the clinic's consent decisions for its
 * patient when no session of theirs is left at that clinic: with nothing of the
 * patient's kept there, the clinic keeps no record that they were its patient,
 * and they are asked again if they come back. Runs on [this] connection, in the
 * erasure's transaction.
 */
internal fun Connection.forgetConsentWithNoSessionLeft(clinicId: Long, patientId: Long) {
    prepareStatement(
        "DELETE FROM patient_consents c WHERE c.clinic_id = ? AND c.patient_id = ? AND NOT EXISTS " +
            "(SELECT 1 FROM sessions s WHERE s.clinic_id = c.clinic_id AND s.patient_id = c.patient_id)",
    ).use { ps ->
        ps.setLong(1, clinicId)
        ps.setLong(2, patientId)
        ps.executeUpdate()
    }
}
