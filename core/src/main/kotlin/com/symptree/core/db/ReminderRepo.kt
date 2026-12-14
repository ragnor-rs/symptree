package com.symptree.core.db

import com.symptree.core.booking.ReminderSink
import com.symptree.core.model.Platform
import com.symptree.core.scheduler.ReminderKind
import com.symptree.core.scheduler.ReminderPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.postgresql.util.PGobject
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

private val logger = LoggerFactory.getLogger("com.symptree.core.db.ReminderRepo")

/**
 * A reminder row claimed by [claimDueBatch], carrying its id alongside the
 * already-assembled [ReminderPayload] read from the `payload` JSONB column.
 */
data class ClaimedReminder(val id: Long, val payload: ReminderPayload)

/**
 * A reminder of a `PATIENT_ACCOUNT` session claimed by [ReminderRepo.claimDuePushBatch]
 * (issue #21): who it is for and what it is about, and nothing a push could leak.
 * [bookingId] is `null` when the booking it was scheduled for is gone, or was
 * cancelled while this reminder was not there to be cancelled with it.
 */
data class ClaimedPushReminder(
    val id: Long,
    val clinicId: Long,
    val accountId: Long,
    val kind: ReminderKind,
    val bookingId: Long?,
)

/**
 * Raw-JDBC repository for the `reminders` table.
 *
 * FR-VWRNDR — the `payload` JSONB column stores **semantic** fields only:
 * `platform_user_id`, `language`, `kind`, `doctor_name`, `slot_at` (epoch millis)
 * and `clinic_zone`. No `catalog_key`, no view format — the `messaging` frontend
 * maps `kind` to its own catalog key and formats `slot_at` at dispatch time. The
 * payload is self-contained so the every-60s poll builds the outbound message
 * without re-reading the session. `kind` is also a top-level column for
 * filtering/auditing.
 */
class ReminderRepo(private val database: PostgresDatabase) {

    @Suppress("LongParameterList")
    fun insert(
        clinicId: Long,
        sessionId: Long,
        kind: ReminderKind,
        dueAt: Instant,
        doctorName: String,
        slotAt: Instant,
        clinicZone: String,
        platformUserId: String,
        language: String,
    ): Long {
        database.getConnection().use { conn ->
            return insert(
                conn, clinicId, sessionId, kind, dueAt, doctorName, slotAt, clinicZone, platformUserId, language,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun insert(
        conn: Connection,
        clinicId: Long,
        sessionId: Long,
        kind: ReminderKind,
        dueAt: Instant,
        doctorName: String,
        slotAt: Instant,
        clinicZone: String,
        platformUserId: String,
        language: String,
    ): Long {
        val payload = buildJsonObject {
            put("platform_user_id", JsonPrimitive(platformUserId))
            put("language", JsonPrimitive(language))
            put("kind", JsonPrimitive(kind.wire))
            put("doctor_name", JsonPrimitive(doctorName))
            put("slot_at", JsonPrimitive(slotAt.toEpochMilli()))
            put("clinic_zone", JsonPrimitive(clinicZone))
        }
        val sql = """
            INSERT INTO reminders (clinic_id, session_id, kind, due_at, payload)
            VALUES (?, ?, ?, ?, ?::jsonb)
            RETURNING id
        """.trimIndent()
        conn.prepareStatement(sql).use { ps ->
            ps.setLong(1, clinicId)
            ps.setLong(2, sessionId)
            ps.setString(3, kind.wire)
            ps.setTimestamp(4, Timestamp.from(dueAt))
            ps.setString(5, payload.toString())
            ps.executeQuery().use { rs ->
                check(rs.next()) { "INSERT ... RETURNING produced no row" }
                return rs.getLong("id")
            }
        }
    }

    /**
     * Claim up to [limit] due `pending` reminders for delivery, atomically
     * flipping each to `sent` and returning its [ReminderPayload].
     *
     * The claim is one statement: a `FOR UPDATE SKIP LOCKED` sub-select feeds an
     * `UPDATE ... RETURNING`, so a row locked by one poller is skipped by the
     * other and, once this transaction commits, is no longer `pending`. That
     * gives exactly-once dispatch across concurrent scheduler instances. Dispatch
     * failures are reconciled by [markFailed] (`sent` -> `failed`).
     *
     * AC-QS8646.14 — a reminder of a session on a platform with no push through
     * `messaging` is never claimed here: the dispatcher sends a bare
     * `platform_user_id`, and `messaging` would read an account id as a chat id.
     * Those rows are [claimDuePushBatch]'s.
     *
     * A reminder of a visit that is off is never claimed: one whose session has a
     * cancelled booking at the reminder's slot and no other booking there. A
     * cancel marks its pending reminders `cancelled` itself
     * (`BookingRepo.cancelById`); this covers a reminder written after the
     * cancel, and one of a booking cancelled before cancels did that.
     */
    fun claimDueBatch(nowPlusWindow: Instant, limit: Int): List<ClaimedReminder> {
        val sql = """
            UPDATE reminders SET status = 'sent', sent_at = NOW()
            WHERE id IN (
                SELECT id FROM reminders
                WHERE status = 'pending' AND due_at < ?
                  AND session_id NOT IN (SELECT id FROM sessions WHERE platform = ANY (?))
                  AND NOT EXISTS (
                      SELECT 1 FROM bookings b
                      WHERE b.session_id = reminders.session_id AND b.status = 'cancelled'
                        AND ((EXTRACT(EPOCH FROM b.slot_at) * 1000)::bigint)::text = reminders.payload ->> 'slot_at'
                        AND NOT EXISTS (
                            SELECT 1 FROM bookings live
                            WHERE live.session_id = b.session_id AND live.slot_at = b.slot_at
                              AND live.status <> 'cancelled'
                        )
                  )
                ORDER BY due_at ASC
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            RETURNING id, payload
        """.trimIndent()
        database.getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                ps.setTimestamp(1, Timestamp.from(nowPlusWindow))
                ps.setArray(2, conn.createArrayOf("text", NO_PUSH_PLATFORMS))
                ps.setInt(3, limit)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<ClaimedReminder>()
                    while (rs.next()) {
                        val id = rs.getLong("id")
                        // A single unparseable payload (e.g. a pre-FR-VWRNDR row
                        // still carrying the legacy `catalog_key` shape) must not
                        // abort the whole batch — the atomic claim already flipped
                        // every matched row to `sent`, so a throw here would
                        // silently consume the good rows too. Skip + log; the bad
                        // row stays `sent` (consumed once, never re-polled).
                        val payload = try {
                            rs.toReminderPayload()
                        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                            logger.warn("skipping reminder {} with unparseable payload: {}", id, e.message)
                            continue
                        }
                        out += ClaimedReminder(id, payload)
                    }
                    return out
                }
            }
        }
    }

    /**
     * Issue #21 — claim up to [limit] due `pending` reminders of `PATIENT_ACCOUNT`
     * sessions for device push, atomically flipping each to `sent`, exactly as
     * [claimDueBatch] does for the messaging path. These are the rows that path
     * never claims, so each reminder goes out through exactly one channel.
     *
     * The booking a reminder is about is the session's booking at the reminder's
     * slot, and is read here rather than stored. A cancel marks its pending
     * reminders `cancelled`, so they are not claimed at all; a reminder that a
     * cancel missed (written after it, or from before cancels did that) is
     * claimed with a `null` booking and pushed to nobody.
     */
    fun claimDuePushBatch(nowPlusWindow: Instant, limit: Int): List<ClaimedPushReminder> {
        val sql = """
            UPDATE reminders r SET status = 'sent', sent_at = NOW()
            FROM sessions s
            WHERE s.id = r.session_id AND r.id IN (
                SELECT r2.id FROM reminders r2
                JOIN sessions s2 ON s2.id = r2.session_id
                WHERE r2.status = 'pending' AND r2.due_at < ? AND s2.platform = ?
                ORDER BY r2.due_at ASC
                FOR UPDATE OF r2 SKIP LOCKED
                LIMIT ?
            )
            RETURNING r.id, r.clinic_id, r.kind, s.platform_user_id, (
                SELECT b.id FROM bookings b
                WHERE b.clinic_id = r.clinic_id AND b.session_id = r.session_id
                  AND b.status <> 'cancelled'
                  AND (EXTRACT(EPOCH FROM b.slot_at) * 1000)::bigint = (r.payload ->> 'slot_at')::bigint
                ORDER BY b.id DESC LIMIT 1
            ) AS booking_id
        """.trimIndent()
        database.getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                ps.setTimestamp(1, Timestamp.from(nowPlusWindow))
                ps.setString(2, Platform.PATIENT_ACCOUNT.name)
                ps.setInt(3, limit)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<ClaimedPushReminder>()
                    while (rs.next()) {
                        val id = rs.getLong("id")
                        val accountId = rs.getString("platform_user_id").toLongOrNull()
                        val kind = runCatching { ReminderKind.fromWire(rs.getString("kind")) }.getOrNull()
                        if (accountId == null || kind == null) {
                            logger.warn("skipping push reminder {}: unreadable account id or kind", id)
                            continue
                        }
                        val bookingId = rs.getLong("booking_id").takeUnless { rs.wasNull() }
                        out += ClaimedPushReminder(id, rs.getLong("clinic_id"), accountId, kind, bookingId)
                    }
                    return out
                }
            }
        }
    }

    fun markFailed(id: Long) {
        update("UPDATE reminders SET status = 'failed' WHERE id = ?", id)
    }

    private fun update(sql: String, id: Long) {
        database.getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                ps.setLong(1, id)
                ps.executeUpdate()
            }
        }
    }

    fun statusOf(id: Long): String? {
        database.getConnection().use { conn ->
            conn.prepareStatement("SELECT status FROM reminders WHERE id = ?").use { ps ->
                ps.setLong(1, id)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) rs.getString("status") else null
                }
            }
        }
    }

    /**
     * Insert a reminder whose `platform_user_id`/`language` are resolved from the
     * owning session (the [ReminderSink] adapter path: callers only hold a
     * `sessionId`). Joins `sessions` so the `payload` JSONB is self-contained.
     *
     * A reminder is inserted for a session on every platform. Which channel
     * delivers it is decided when it is claimed: [claimDueBatch] takes a
     * messenger session's row to `messaging`, and [claimDuePushBatch] takes a
     * patient account's row to the account's devices (issue #21), so a row of a
     * patient account with no device registered reaches nobody.
     */
    @Suppress("LongParameterList")
    internal fun insertFromSession(
        sessionId: Long,
        clinicId: Long,
        kind: ReminderKind,
        dueAt: Instant,
        doctorName: String,
        slotAt: Instant,
        clinicZone: String,
    ): Long {
        database.getConnection().use { conn ->
            val (platformUserId, language) = conn.prepareStatement(
                "SELECT platform_user_id, language FROM sessions WHERE id = ?",
            ).use { ps ->
                ps.setLong(1, sessionId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "session $sessionId not found for reminder insert" }
                    rs.getString("platform_user_id") to rs.getString("language")
                }
            }
            return insert(
                conn, clinicId, sessionId, kind, dueAt, doctorName, slotAt, clinicZone, platformUserId, language,
            )
        }
    }

    private fun ResultSet.toReminderPayload(): ReminderPayload {
        val raw = when (val obj = getObject("payload")) {
            is PGobject -> obj.value ?: "{}"
            is String -> obj
            null -> "{}"
            else -> obj.toString()
        }
        val json = Json.parseToJsonElement(raw).jsonObject
        return ReminderPayload(
            platformUserId = json.getValue("platform_user_id").jsonPrimitive.content,
            language = json.getValue("language").jsonPrimitive.content,
            kind = ReminderKind.fromWire(json.getValue("kind").jsonPrimitive.content),
            doctorName = json.getValue("doctor_name").jsonPrimitive.content,
            slotAt = Instant.ofEpochMilli(json.getValue("slot_at").jsonPrimitive.long),
            clinicZone = json.getValue("clinic_zone").jsonPrimitive.content,
        )
    }

    companion object {
        private val NO_PUSH_PLATFORMS: Array<String> =
            Platform.entries.filter { !it.push }.map { it.name }.toTypedArray()

        /** Adapts a [ReminderRepo] into a [ReminderSink] bound to one clinic. */
        fun sink(repo: ReminderRepo, clinicId: Long): ReminderSink =
            object : ReminderSink {
                override fun insert(
                    sessionId: Long,
                    clinicId: Long,
                    kind: ReminderKind,
                    dueAt: Instant,
                    doctorName: String,
                    slotAt: Instant,
                    clinicZone: String,
                ) {
                    repo.insertFromSession(sessionId, clinicId, kind, dueAt, doctorName, slotAt, clinicZone)
                }
            }
    }
}
