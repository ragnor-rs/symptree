package com.symptree.core.db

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

    private fun ResultSet.toDecision() = ConsentDecision(
        granted = getBoolean("granted"),
        decidedAt = getTimestamp("decided_at").toInstant(),
    )
}
