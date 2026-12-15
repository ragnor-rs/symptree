package com.symptree.core.db

import com.symptree.core.model.IdentityKind
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

/** How a sign-in reaches the person: a magic link by email, or the clinic's Telegram bot. */
enum class SignInChannel { EMAIL, TELEGRAM }

/** A sign-in row as the procedures that act on it read it. */
data class SignInRow(
    val id: Long,
    val clinicId: Long,
    val channel: SignInChannel,
    val identity: ExternalIdentity?,
    val language: String,
)

/** What a client's poll found. */
sealed interface SignInPoll {
    /** Started and not yet approved. */
    data object Pending : SignInPoll

    /** Approved and now spent by this poll: the caller mints the token for [row]. */
    data class Redeemed(val row: SignInRow) : SignInPoll

    /** Unknown, expired, cancelled or already redeemed: one answer for all of them. */
    data object Gone : SignInPoll
}

/**
 * Raw-JDBC access to `patient_sign_ins` (issue #35). A row is reached only
 * through the SHA-256 of one of its two secrets, so every lookup is one indexed
 * read whether the secret is known or not.
 */
class PatientSignInRepo(private val database: PostgresDatabase) {

    @Suppress("LongParameterList")
    fun insert(
        clinicId: Long,
        channel: SignInChannel,
        requestHash: String,
        linkHash: String,
        identity: ExternalIdentity?,
        language: String,
        expiresAt: Instant,
    ): Long = database.getConnection().use { conn ->
        conn.prepareStatement(
            "INSERT INTO patient_sign_ins " +
                "(clinic_id, channel, request_hash, link_hash, identity_kind, identity_value, language, expires_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
        ).use { ps ->
            ps.setLong(1, clinicId)
            ps.setString(2, channel.name)
            ps.setString(3, requestHash)
            ps.setString(4, linkHash)
            ps.setString(5, identity?.kind?.name)
            ps.setString(6, identity?.value)
            ps.setString(7, language)
            ps.setTimestamp(8, Timestamp.from(expiresAt))
            ps.executeQuery().use { rs ->
                check(rs.next()) { "INSERT ... RETURNING produced no row" }
                rs.getLong(1)
            }
        }
    }

    /** Delete rows that expired before [cutoff]: a sign-in is only ever useful for minutes. */
    fun purgeExpiredBefore(cutoff: Instant) {
        database.getConnection().use { conn ->
            conn.prepareStatement("DELETE FROM patient_sign_ins WHERE expires_at < ?").use { ps ->
                ps.setTimestamp(1, Timestamp.from(cutoff))
                ps.executeUpdate()
            }
        }
    }

    /** The pending, unexpired sign-in of [channel] whose link secret hashes to [linkHash], or `null`. */
    fun findPendingByLink(linkHash: String, channel: SignInChannel, now: Instant): SignInRow? =
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT $COLUMNS FROM patient_sign_ins WHERE link_hash = ? AND channel = ? AND $PENDING",
            ).use { ps ->
                ps.setString(1, linkHash)
                ps.setString(2, channel.name)
                ps.setTimestamp(3, Timestamp.from(now))
                ps.executeQuery().use { rs -> if (rs.next()) rs.toRow() else null }
            }
        }

    /**
     * Approve the pending, unexpired sign-in of [channel] whose link secret
     * hashes to [linkHash] and that belongs to [clinicId] (any clinic when
     * `null`). A Telegram sign-in learns its identity here, as [identity]; an
     * email sign-in already carries its own and [identity] is ignored. Returns
     * the approved row, or `null` when there was nothing pending to approve.
     */
    fun approve(
        linkHash: String,
        channel: SignInChannel,
        clinicId: Long?,
        identity: ExternalIdentity?,
        now: Instant,
    ): SignInRow? = database.getConnection().use { conn ->
        conn.prepareStatement(
            "UPDATE patient_sign_ins SET approved_at = ?, " +
                "identity_kind = COALESCE(identity_kind, ?), identity_value = COALESCE(identity_value, ?) " +
                "WHERE link_hash = ? AND channel = ? AND (?::bigint IS NULL OR clinic_id = ?) AND $PENDING " +
                "RETURNING $COLUMNS",
        ).use { ps ->
            val at = Timestamp.from(now)
            ps.setTimestamp(1, at)
            ps.setString(2, identity?.kind?.name)
            ps.setString(3, identity?.value)
            ps.setString(4, linkHash)
            ps.setString(5, channel.name)
            ps.setObject(6, clinicId)
            ps.setObject(7, clinicId)
            ps.setTimestamp(8, at)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toRow() else null }
        }
    }

    /**
     * A client's poll with the request secret hashing to [requestHash]. An
     * approved row is spent by the single UPDATE, so two racing polls redeem it
     * once; anything else reads as pending or gone.
     */
    fun poll(requestHash: String, now: Instant): SignInPoll = database.getConnection().use { conn ->
        val at = Timestamp.from(now)
        val redeemed = conn.prepareStatement(
            "UPDATE patient_sign_ins SET redeemed_at = ? WHERE request_hash = ? AND approved_at IS NOT NULL " +
                "AND redeemed_at IS NULL AND cancelled_at IS NULL AND expires_at > ? RETURNING $COLUMNS",
        ).use { ps ->
            ps.setTimestamp(1, at)
            ps.setString(2, requestHash)
            ps.setTimestamp(3, at)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toRow() else null }
        }
        if (redeemed != null) return@use SignInPoll.Redeemed(redeemed)
        val pending = conn.prepareStatement(
            "SELECT 1 FROM patient_sign_ins WHERE request_hash = ? AND $PENDING",
        ).use { ps ->
            ps.setString(1, requestHash)
            ps.setTimestamp(2, at)
            ps.executeQuery().use { rs -> rs.next() }
        }
        if (pending) SignInPoll.Pending else SignInPoll.Gone
    }

    /**
     * Record the token [tokenId] minted when sign-in [id] was redeemed, unless
     * the person cancelled it meanwhile. `false` means it was cancelled before
     * the token could be recorded, and the caller revokes the token: the row
     * lock orders this against [cancelFromTelegram], so a cancel either sees
     * the token id or makes this return `false`.
     */
    fun attachToken(id: Long, tokenId: Long): Boolean = database.getConnection().use { conn ->
        conn.prepareStatement(
            "UPDATE patient_sign_ins SET token_id = ? WHERE id = ? AND cancelled_at IS NULL",
        ).use { ps ->
            ps.setLong(1, tokenId)
            ps.setLong(2, id)
            ps.executeUpdate() == 1
        }
    }

    /**
     * Cancel Telegram sign-in [id] at [clinicId] on behalf of the Telegram user
     * [telegramId] who approved it. Returns `null` when no such sign-in was
     * approved by that user, else the id of the token it minted (`0` when none
     * was minted yet, in which case cancelling stops it from ever minting one).
     */
    fun cancelFromTelegram(id: Long, clinicId: Long, telegramId: String, now: Instant): Long? =
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE patient_sign_ins SET cancelled_at = COALESCE(cancelled_at, ?) " +
                    "WHERE id = ? AND clinic_id = ? AND channel = 'TELEGRAM' " +
                    "AND identity_kind = 'TELEGRAM' AND identity_value = ? RETURNING token_id",
            ).use { ps ->
                ps.setTimestamp(1, Timestamp.from(now))
                ps.setLong(2, id)
                ps.setLong(3, clinicId)
                ps.setString(4, telegramId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }
        }

    private fun ResultSet.toRow(): SignInRow {
        val kind = getString("identity_kind")
        val value = getString("identity_value")
        return SignInRow(
            id = getLong("id"),
            clinicId = getLong("clinic_id"),
            channel = SignInChannel.valueOf(getString("channel")),
            identity = if (kind != null && value != null) ExternalIdentity(IdentityKind.valueOf(kind), value) else null,
            language = getString("language"),
        )
    }

    private companion object {
        const val COLUMNS = "id, clinic_id, channel, identity_kind, identity_value, language"

        /** Not yet approved, not cancelled, not expired at the next `?` parameter. */
        const val PENDING = "approved_at IS NULL AND cancelled_at IS NULL AND expires_at > ?"
    }
}
