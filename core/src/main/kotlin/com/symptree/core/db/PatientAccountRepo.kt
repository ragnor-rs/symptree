package com.symptree.core.db

import com.symptree.core.model.IdentityKind
import java.sql.Connection

/**
 * The patient a live token stands for: one account, in the one clinic it belongs
 * to. [tokenId] is the `patient_tokens` row the caller presented, which a device
 * registration is bound to (issue #21).
 */
data class PatientIdentity(
    val accountId: Long,
    val clinicId: Long,
    val tokenId: Long = 0L,
)

/**
 * Raw-JDBC access to `patient_accounts` and `patient_tokens` (FR-QS8646, issue #11).
 *
 * A token's clinic is always read through its account, so the two cannot
 * disagree. This repo only ever sees a token's hash.
 */
class PatientAccountRepo(private val database: PostgresDatabase) {

    /**
     * Create an account in [clinicId]. The account is a first contact (issue #34):
     * it becomes the one identity of a new patient, in the same transaction.
     */
    fun createAccount(clinicId: Long): Long = database.inTransaction { conn ->
        val accountId = conn.prepareStatement(
            "INSERT INTO patient_accounts (clinic_id) VALUES (?) RETURNING id",
        ).use { ps ->
            ps.setLong(1, clinicId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "INSERT ... RETURNING produced no row" }
                rs.getLong("id")
            }
        }
        conn.resolveOrCreatePatient(IdentityKind.PATIENT_ACCOUNT.name, accountId.toString())
        accountId
    }

    /**
     * Create an account in [clinicId] for the person who showed they control
     * [owner]: the account joins the patient holding that identity, or, when
     * nobody holds it yet, a new patient holding both. So someone who uses
     * Telegram and then signs in to the app is one patient in both.
     */
    fun createAccountFor(clinicId: Long, owner: ProvenIdentity): Long = database.inTransaction { conn ->
        val patientId = conn.resolveOrCreatePatient(owner.identity.kind.name, owner.identity.value)
        conn.insertAccountFor(patientId, clinicId)
    }

    /**
     * The account in [clinicId] of the person who showed they control [owner]
     * (issue #35): the oldest one the patient holding that identity already has
     * at this clinic, so signing in again lands on the same account, or a new
     * one as [createAccountFor] makes it.
     */
    fun accountFor(clinicId: Long, owner: ProvenIdentity): Long = database.inTransaction { conn ->
        val patientId = conn.resolveOrCreatePatient(owner.identity.kind.name, owner.identity.value)
        conn.prepareStatement(
            "SELECT a.id FROM patient_identities i JOIN patient_accounts a ON a.id::text = i.value " +
                "WHERE i.patient_id = ? AND i.kind = ? AND a.clinic_id = ? ORDER BY a.id LIMIT 1",
        ).use { ps ->
            ps.setLong(1, patientId)
            ps.setString(2, IdentityKind.PATIENT_ACCOUNT.name)
            ps.setLong(3, clinicId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        } ?: conn.insertAccountFor(patientId, clinicId)
    }

    private fun Connection.insertAccountFor(patientId: Long, clinicId: Long): Long {
        val accountId = prepareStatement(
            "INSERT INTO patient_accounts (clinic_id) VALUES (?) RETURNING id",
        ).use { ps ->
            ps.setLong(1, clinicId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "INSERT ... RETURNING produced no row" }
                rs.getLong("id")
            }
        }
        prepareStatement(
            "INSERT INTO patient_identities (patient_id, kind, value) VALUES (?, ?, ?)",
        ).use { ps ->
            ps.setLong(1, patientId)
            ps.setString(2, IdentityKind.PATIENT_ACCOUNT.name)
            ps.setString(3, accountId.toString())
            ps.executeUpdate()
        }
        return accountId
    }

    /** Whether [accountId] exists and belongs to [clinicId]. */
    fun accountInClinic(clinicId: Long, accountId: Long): Boolean {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM patient_accounts WHERE id = ? AND clinic_id = ?",
            ).use { ps ->
                ps.setLong(1, accountId)
                ps.setLong(2, clinicId)
                ps.executeQuery().use { rs -> return rs.next() }
            }
        }
    }

    /** Store a token's hash for [accountId]. Returns the `patient_tokens` row id. */
    fun insertToken(accountId: Long, tokenHash: String): Long {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO patient_tokens (account_id, token_hash) VALUES (?, ?) RETURNING id",
            ).use { ps ->
                ps.setLong(1, accountId)
                ps.setString(2, tokenHash)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "INSERT ... RETURNING produced no row" }
                    return rs.getLong(1)
                }
            }
        }
    }

    /** Revoke the token row [tokenId]. Unknown and already-revoked rows are not an error. */
    fun revokeById(tokenId: Long) {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE patient_tokens SET revoked_at = NOW() WHERE id = ? AND revoked_at IS NULL",
            ).use { ps ->
                ps.setLong(1, tokenId)
                ps.executeUpdate()
            }
        }
    }

    /** The identity behind a token that exists and is not revoked, or `null`. */
    fun findLiveByHash(tokenHash: String): PatientIdentity? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT a.id, a.clinic_id, t.id AS token_id FROM patient_tokens t " +
                    "JOIN patient_accounts a ON a.id = t.account_id " +
                    "WHERE t.token_hash = ? AND t.revoked_at IS NULL",
            ).use { ps ->
                ps.setString(1, tokenHash)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) {
                        PatientIdentity(
                            accountId = rs.getLong("id"),
                            clinicId = rs.getLong("clinic_id"),
                            tokenId = rs.getLong("token_id"),
                        )
                    } else {
                        null
                    }
                }
            }
        }
    }

    /** Revoke the token with this hash. Returns the rows changed: 0 when it is unknown or already revoked. */
    fun revokeByHash(tokenHash: String): Int {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE patient_tokens SET revoked_at = NOW() WHERE token_hash = ? AND revoked_at IS NULL",
            ).use { ps ->
                ps.setString(1, tokenHash)
                return ps.executeUpdate()
            }
        }
    }
}
