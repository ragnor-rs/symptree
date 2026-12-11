package com.symptree.core.db

import com.symptree.core.model.IdentityKind
import java.sql.Timestamp
import java.time.Instant

/**
 * Raw-JDBC access to `identity_proofs` (issue #34): the one-time challenges by
 * which a person shows they control an identity. Global, like the identities
 * they prove. Only a code's digest is ever stored or compared.
 */
class IdentityProofRepo(private val database: PostgresDatabase) {

    fun insert(identity: ExternalIdentity, codeHash: String, expiresAt: Instant): Long {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO identity_proofs (kind, value, code_hash, expires_at) VALUES (?, ?, ?, ?) RETURNING id",
            ).use { ps ->
                ps.setString(1, identity.kind.name)
                ps.setString(2, identity.value)
                ps.setString(3, codeHash)
                ps.setTimestamp(4, Timestamp.from(expiresAt))
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "INSERT ... RETURNING produced no row" }
                    return rs.getLong(1)
                }
            }
        }
    }

    /**
     * One attempt at challenge [proofId] with [codeHash], at [now]. Counts the
     * attempt, and spends the challenge when the code matches. Returns the
     * identity it was minted for on a match against a live, unspent challenge
     * with fewer than [maxAttempts] attempts behind it, else `null`. The single
     * UPDATE holds the row lock, so two racing right answers spend it once.
     */
    fun consume(proofId: Long, codeHash: String, now: Instant, maxAttempts: Int): ExternalIdentity? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE identity_proofs SET attempts = attempts + 1, " +
                    "consumed_at = CASE WHEN code_hash = ? THEN ?::timestamptz ELSE NULL END " +
                    "WHERE id = ? AND consumed_at IS NULL AND expires_at > ? AND attempts < ? " +
                    "RETURNING kind, value, consumed_at IS NOT NULL AS matched",
            ).use { ps ->
                val at = Timestamp.from(now)
                ps.setString(1, codeHash)
                ps.setTimestamp(2, at)
                ps.setLong(3, proofId)
                ps.setTimestamp(4, at)
                ps.setInt(5, maxAttempts)
                ps.executeQuery().use { rs ->
                    if (!rs.next() || !rs.getBoolean("matched")) return null
                    return ExternalIdentity(IdentityKind.valueOf(rs.getString("kind")), rs.getString("value"))
                }
            }
        }
    }
}
