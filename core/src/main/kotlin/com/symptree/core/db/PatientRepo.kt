package com.symptree.core.db

import com.symptree.core.model.IdentityKind
import java.sql.Connection

/** One external identity as stored: its kind and its stored value (an email's is a digest). */
data class ExternalIdentity(
    val kind: IdentityKind,
    val value: String,
)

/** What adding a proven identity to a patient did. */
enum class AddIdentityResult {
    /** The identity was nobody's and is now this patient's. */
    ADDED,

    /** The identity already was this patient's; nothing changed. */
    ALREADY_THIS_PATIENTS,

    /** Another patient holds the identity. Nothing changed: an identity is never moved. */
    HELD_BY_ANOTHER_PATIENT,
}

/**
 * Raw-JDBC access to the global `patients` and `patient_identities` rows (issue #34).
 *
 * These are the platform's only rows with no `clinic_id` (requirements.md § 2.1):
 * a patient is the person, the same at every clinic. The request path touches
 * them in one way only: a first contact resolves its identity to a patient id
 * ([resolveOrCreatePatient]), which stamps the new session or account and is
 * never returned. No clinic-facing route calls this class, and no clinic-facing
 * response carries a patient id or an identity; what a patient did at a clinic
 * is read through that clinic's own sessions and bookings, scoped by `clinic_id`
 * as everything else.
 */
class PatientRepo(private val database: PostgresDatabase) {

    /** The patient holding [identity], or `null` when nobody does. */
    fun findPatientId(identity: ExternalIdentity): Long? =
        database.getConnection().use { conn -> conn.patientHolding(identity.kind.name, identity.value) }

    /** Every identity [patientId] holds, oldest first. */
    fun identitiesOf(patientId: Long): List<ExternalIdentity> {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT kind, value FROM patient_identities WHERE patient_id = ? ORDER BY id",
            ).use { ps ->
                ps.setLong(1, patientId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<ExternalIdentity>()
                    while (rs.next()) {
                        out += ExternalIdentity(IdentityKind.valueOf(rs.getString("kind")), rs.getString("value"))
                    }
                    return out
                }
            }
        }
    }

    /**
     * Add an identity the person has shown they control to [patientId]. The one
     * way a further identity joins an existing patient: a [ProvenIdentity] comes
     * only from a verified challenge (`IdentityProofService.verify`). An identity
     * another patient holds stays where it is.
     */
    fun addIdentity(patientId: Long, proven: ProvenIdentity): AddIdentityResult {
        val identity = proven.identity
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO patient_identities (patient_id, kind, value) VALUES (?, ?, ?) " +
                    "ON CONFLICT (kind, value) DO NOTHING",
            ).use { ps ->
                ps.setLong(1, patientId)
                ps.setString(2, identity.kind.name)
                ps.setString(3, identity.value)
                if (ps.executeUpdate() == 1) return AddIdentityResult.ADDED
            }
            return if (conn.patientHolding(identity.kind.name, identity.value) == patientId) {
                AddIdentityResult.ALREADY_THIS_PATIENTS
            } else {
                AddIdentityResult.HELD_BY_ANOTHER_PATIENT
            }
        }
    }
}

/**
 * An identity a person has shown they control. Minted in two places only:
 * `IdentityProofService.verify` on a matching, live, unused challenge, and
 * `PatientSignInService.poll` on a sign-in the person approved from that
 * identity (issue #35); nothing else in this module constructs one.
 */
class ProvenIdentity internal constructor(val identity: ExternalIdentity)

/**
 * The patient holding `(kind, value)`, creating a patient with that one identity
 * when nobody holds it — a first contact. Runs on [this] connection, which the
 * caller holds in a transaction so the patient and whatever it is created for
 * land together. Two first contacts racing on one identity end at one patient:
 * the loser's insert conflicts, its patient row is rolled back to a savepoint,
 * and it reads the winner's.
 */
internal fun Connection.resolveOrCreatePatient(kind: String, value: String): Long {
    patientHolding(kind, value)?.let { return it }
    val savepoint = setSavepoint()
    val patientId = prepareStatement("INSERT INTO patients DEFAULT VALUES RETURNING id").use { ps ->
        ps.executeQuery().use { rs ->
            check(rs.next()) { "INSERT ... RETURNING produced no row" }
            rs.getLong(1)
        }
    }
    val inserted = prepareStatement(
        "INSERT INTO patient_identities (patient_id, kind, value) VALUES (?, ?, ?) " +
            "ON CONFLICT (kind, value) DO NOTHING",
    ).use { ps ->
        ps.setLong(1, patientId)
        ps.setString(2, kind)
        ps.setString(3, value)
        ps.executeUpdate() == 1
    }
    if (inserted) {
        releaseSavepoint(savepoint)
        return patientId
    }
    rollback(savepoint)
    return checkNotNull(patientHolding(kind, value)) { "identity $kind vanished after a conflicting insert" }
}

/** The identity a session carried before it was anonymized, and the patient it belonged to. */
internal data class ErasedIdentity(val kind: String, val value: String, val patientId: Long?)

/**
 * After a session is anonymized, remove the erased messenger id from the global
 * rows when no session still carries it: its identity row, every challenge for
 * it, and the patient, where that leaves them with no identity and no session.
 * A patient account id is not PII and stays with its account; an id another
 * session still carries stays, that session's own row holding it anyway.
 */
internal fun Connection.forgetErasedIdentity(erased: ErasedIdentity) {
    if (erased.kind == IdentityKind.PATIENT_ACCOUNT.name) return
    val stillCarried = prepareStatement(
        "SELECT 1 FROM sessions WHERE upper(platform) = ? AND platform_user_id = ? LIMIT 1",
    ).use { ps ->
        ps.setString(1, erased.kind)
        ps.setString(2, erased.value)
        ps.executeQuery().use { rs -> rs.next() }
    }
    if (stillCarried) return
    for (table in listOf("patient_identities", "identity_proofs")) {
        prepareStatement("DELETE FROM $table WHERE kind = ? AND value = ?").use { ps ->
            ps.setString(1, erased.kind)
            ps.setString(2, erased.value)
            ps.executeUpdate()
        }
    }
    val patientId = erased.patientId ?: return
    prepareStatement(
        "DELETE FROM patients p WHERE p.id = ? " +
            "AND NOT EXISTS (SELECT 1 FROM patient_identities i WHERE i.patient_id = p.id) " +
            "AND NOT EXISTS (SELECT 1 FROM sessions s WHERE s.patient_id = p.id)",
    ).use { ps ->
        ps.setLong(1, patientId)
        ps.executeUpdate()
    }
}

/** Runs [block] on one connection in one transaction, committing on success and rolling back on failure. */
internal inline fun <T> PostgresDatabase.inTransaction(block: (Connection) -> T): T =
    getConnection().use { conn ->
        conn.autoCommit = false
        try {
            block(conn).also { conn.commit() }
        } catch (e: Exception) {
            conn.rollback()
            throw e
        }
    }

private fun Connection.patientHolding(kind: String, value: String): Long? =
    prepareStatement("SELECT patient_id FROM patient_identities WHERE kind = ? AND value = ?").use { ps ->
        ps.setString(1, kind)
        ps.setString(2, value)
        ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
    }
