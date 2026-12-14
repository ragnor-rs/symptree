package com.symptree.core.db

import com.symptree.core.booking.FeedbackSink
import com.symptree.core.booking.SlotTakenException
import com.symptree.core.source.PatientRef
import com.symptree.core.source.Slot
import org.postgresql.util.PSQLException
import java.sql.Timestamp
import java.time.Instant

/** A persisted `bookings` row (the subset the booking flow reads back). */
data class Booking(
    val id: Long,
    val clinicId: Long,
    val sessionId: Long,
    val sourceId: String,
    val externalDoctorId: String,
    val slotAt: Instant,
    val slotEnd: Instant,
    val externalAppointmentId: String?,
    val status: String,
)

/** AC-MG7TSR.7 — one admin-list booking row (doctor display name + slot + status + feedback). */
data class BookingListRow(
    val id: Long,
    val doctorName: String,
    val slotAt: Instant,
    val slotEnd: Instant,
    val status: String,
    val feedbackScore: Int?,
)

/** AC-MG7TSR.7 — the bits of a just-cancelled booking the notifier needs. */
data class CancelledBooking(
    val sessionId: Long,
    val doctorName: String,
    val slotAt: Instant,
)

/**
 * Raw-JDBC repository for the source-agnostic `bookings` table.
 *
 * Per technical-spec.md § 4.4 every tenant-scoped function takes `clinicId: Long`
 * first. The internal-source double-booking guard (migration 07's partial
 * `EXCLUDE USING gist`) raises Postgres SQLState `23P01` (exclusion_violation) on
 * a racing overlap; [insert] maps that to the typed [SlotTakenException].
 */
class BookingRepo(private val database: PostgresDatabase) {

    /** Postgres SQLState for an `EXCLUDE` (exclusion) constraint violation. */
    private val exclusionViolation = "23P01"

    /**
     * Insert a confirmed booking row for [slot], owned by the session [patient]
     * names within [clinicId] (or, where it names none, its most recent one). `external_appointment_id` is NULL for the
     * internal source (symptree is the calendar of record). A racing overlap on
     * the internal `EXCLUDE` guard surfaces as [SlotTakenException].
     */
    fun insert(clinicId: Long, slot: Slot, patient: PatientRef): Booking {
        val sessionId = patient.sessionId?.also { requireSessionInClinic(clinicId, it) }
            ?: resolveSessionId(clinicId, patient)
        val sql = """
            INSERT INTO bookings
                (clinic_id, session_id, source_id, external_doctor_id, doctor_identity_id,
                 specialist_code, slot_at, slot_end, external_appointment_id, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, 'confirmed')
            RETURNING id, clinic_id, session_id, source_id, external_doctor_id,
                      slot_at, slot_end, external_appointment_id, status
        """.trimIndent()
        database.getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.setString(3, slot.doctorRef.sourceId.value)
                ps.setString(4, slot.doctorRef.externalId)
                ps.setLong(5, slot.doctorRef.identityId)
                ps.setString(6, slot.doctorRef.specialistCodes.firstOrNull() ?: "")
                ps.setTimestamp(7, Timestamp.from(slot.start))
                ps.setTimestamp(8, Timestamp.from(slot.end))
                try {
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "INSERT ... RETURNING produced no row" }
                        return rs.toBooking()
                    }
                } catch (e: PSQLException) {
                    if (e.sqlState == exclusionViolation) {
                        throw SlotTakenException(slot.doctorRef.externalId, slot.start, slot.end)
                    }
                    throw e
                }
            }
        }
    }

    /** The session a booking names must be one of [clinicId]'s. */
    private fun requireSessionInClinic(clinicId: Long, sessionId: Long) {
        database.getConnection().use { conn ->
            conn.prepareStatement("SELECT 1 FROM sessions WHERE id = ? AND clinic_id = ?").use { ps ->
                ps.setLong(1, sessionId)
                ps.setLong(2, clinicId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "session $sessionId is not a session of clinic=$clinicId" }
                }
            }
        }
    }

    /**
     * Resolve the most-recent active session for the patient's external id within
     * the clinic. Only for a [PatientRef] that names no session: the id alone is
     * ambiguous across platforms, so every caller that has the session passes it.
     */
    private fun resolveSessionId(clinicId: Long, patient: PatientRef): Long {
        val externalId = patient.externalId
            ?: error("internal booking requires a patient externalId to bind the session")
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT id FROM sessions WHERE clinic_id = ? AND platform_user_id = ? " +
                    "ORDER BY (status = 'active') DESC, updated_at DESC LIMIT 1",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setString(2, externalId)
                ps.executeQuery().use { rs ->
                    check(rs.next()) { "no session for clinic=$clinicId patient=$externalId" }
                    return rs.getLong("id")
                }
            }
        }
    }

    /** Mark the matching confirmed internal booking row cancelled. */
    fun cancel(clinicId: Long, externalDoctorId: String, slotAt: Instant) {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE bookings SET status = 'cancelled', updated_at = NOW() " +
                    "WHERE clinic_id = ? AND source_id = 'internal' AND external_doctor_id = ? " +
                    "AND slot_at = ? AND status = 'confirmed'",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setString(2, externalDoctorId)
                ps.setTimestamp(3, Timestamp.from(slotAt))
                ps.executeUpdate()
            }
        }
    }

    fun confirmedBookings(clinicId: Long, externalDoctorId: String): List<Booking> {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT id, clinic_id, session_id, source_id, external_doctor_id, " +
                    "slot_at, slot_end, external_appointment_id, status FROM bookings " +
                    "WHERE clinic_id = ? AND source_id = 'internal' AND external_doctor_id = ? " +
                    "AND status = 'confirmed' ORDER BY slot_at",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setString(2, externalDoctorId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<Booking>()
                    while (rs.next()) out += rs.toBooking()
                    return out
                }
            }
        }
    }

    /**
     * AC-MG7TSR.7 — clinic-scoped booking list for the admin panel. Joins the
     * doctor display name (`doctor_identity.display_name`, falling back to the
     * booking's `external_doctor_id` when no identity is attached) and carries
     * slot window, status and feedback score. Filterable by [status] and a
     * `slot_at` window (`[from, to)`).
     */
    fun listForClinic(
        clinicId: Long,
        status: String? = null,
        from: Instant? = null,
        to: Instant? = null,
    ): List<BookingListRow> {
        val sql = buildString {
            append(
                "SELECT b.id, b.status, b.slot_at, b.slot_end, b.feedback_score, " +
                    "COALESCE(di.display_name, b.external_doctor_id) AS doctor_name " +
                    "FROM bookings b " +
                    "LEFT JOIN doctor_identity di ON di.id = b.doctor_identity_id " +
                    "WHERE b.clinic_id = ?",
            )
            if (status != null) append(" AND b.status = ?")
            if (from != null) append(" AND b.slot_at >= ?")
            if (to != null) append(" AND b.slot_at < ?")
            append(" ORDER BY b.slot_at ASC, b.id ASC")
        }
        database.getConnection().use { conn ->
            conn.prepareStatement(sql).use { ps ->
                var i = 1
                ps.setLong(i++, clinicId)
                if (status != null) ps.setString(i++, status)
                if (from != null) ps.setTimestamp(i++, Timestamp.from(from))
                if (to != null) ps.setTimestamp(i++, Timestamp.from(to))
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<BookingListRow>()
                    while (rs.next()) out += rs.toBookingListRow()
                    return out
                }
            }
        }
    }

    /**
     * Issue #34 — the bookings [patientId] made at [clinicId], on every channel,
     * oldest slot first. A booking belongs to the patient through its session;
     * both rows must be [clinicId]'s, so another clinic's bookings never appear.
     */
    fun listForPatient(clinicId: Long, patientId: Long): List<Booking> {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT b.id, b.clinic_id, b.session_id, b.source_id, b.external_doctor_id, " +
                    "b.slot_at, b.slot_end, b.external_appointment_id, b.status " +
                    "FROM bookings b JOIN sessions s ON s.id = b.session_id " +
                    "WHERE b.clinic_id = ? AND s.clinic_id = ? AND s.patient_id = ? " +
                    "ORDER BY b.slot_at ASC, b.id ASC",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, clinicId)
                ps.setLong(3, patientId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<Booking>()
                    while (rs.next()) out += rs.toBooking()
                    return out
                }
            }
        }
    }

    /**
     * AC-MG7TSR.7 — admin cancel. Flips a `'confirmed'` booking (scoped to
     * [clinicId]) to `'cancelled'` so the internal `EXCLUDE` guard releases the
     * slot, returning the cancelled row's session id, doctor display name and
     * slot start for the patient notification. Returns null when no confirmed
     * row matched (already-cancelled / completed) — the caller answers 409.
     *
     * The same statement marks as `cancelled` the session's reminders for that
     * slot that are still `pending`, unless the session holds another booking at
     * the same slot that is not cancelled (a reminder names a session and a slot,
     * not a booking). The slot is compared as text, so a reminder whose payload
     * is not the usual shape is left alone rather than failing the cancel. A
     * patient's own cancel (issue #14) runs through here too.
     */
    fun cancelById(clinicId: Long, bookingId: Long): CancelledBooking? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "WITH off AS (" +
                    "UPDATE bookings b SET status = 'cancelled', updated_at = NOW() " +
                    "FROM (SELECT id, doctor_identity_id, external_doctor_id, session_id, slot_at " +
                    "      FROM bookings WHERE id = ? AND clinic_id = ?) src " +
                    "LEFT JOIN doctor_identity di ON di.id = src.doctor_identity_id " +
                    "WHERE b.id = src.id AND b.status = 'confirmed' " +
                    "RETURNING b.id, b.clinic_id, b.session_id, " +
                    "COALESCE(di.display_name, src.external_doctor_id) AS doctor_name, b.slot_at" +
                    "), silenced AS (" +
                    "UPDATE reminders r SET status = 'cancelled' FROM off " +
                    "WHERE r.clinic_id = off.clinic_id AND r.session_id = off.session_id " +
                    "AND r.status = 'pending' " +
                    "AND r.payload ->> 'slot_at' = ((EXTRACT(EPOCH FROM off.slot_at) * 1000)::bigint)::text " +
                    "AND NOT EXISTS (SELECT 1 FROM bookings o WHERE o.session_id = off.session_id " +
                    "AND o.slot_at = off.slot_at AND o.status <> 'cancelled' AND o.id <> off.id)" +
                    ") SELECT session_id, doctor_name, slot_at FROM off",
            ).use { ps ->
                ps.setLong(1, bookingId)
                ps.setLong(2, clinicId)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) {
                        CancelledBooking(
                            sessionId = rs.getLong("session_id"),
                            doctorName = rs.getString("doctor_name"),
                            slotAt = rs.getTimestamp("slot_at").toInstant(),
                        )
                    } else {
                        null
                    }
                }
            }
        }
    }

    /**
     * AC-MG7TSR.3 — tenancy guard for the admin REST surface: true iff a booking
     * row with [bookingId] exists AND belongs to [clinicId]. A foreign or absent
     * id is indistinguishable (both false), so the caller answers 403 either way
     * and never leaks existence as a 404.
     */
    fun existsForClinic(clinicId: Long, bookingId: Long): Boolean {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM bookings WHERE id = ? AND clinic_id = ?",
            ).use { ps ->
                ps.setLong(1, bookingId)
                ps.setLong(2, clinicId)
                ps.executeQuery().use { rs -> return rs.next() }
            }
        }
    }

    /**
     * Issue #14 — every booking at [clinicId] of the patient who holds the
     * account [accountId], oldest slot first, whichever channel made it. A
     * booking belongs to a patient through its session; the patient is the one
     * holding the account as an identity, and is never returned.
     */
    fun listForPatientAccount(clinicId: Long, accountId: Long): List<BookingListRow> {
        database.getConnection().use { conn ->
            conn.prepareStatement("$PATIENT_ACCOUNT_BOOKINGS ORDER BY b.slot_at ASC, b.id ASC").use { ps ->
                ps.setString(1, accountId.toString())
                ps.setLong(2, clinicId)
                ps.setLong(3, clinicId)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<BookingListRow>()
                    while (rs.next()) out += rs.toBookingListRow()
                    return out
                }
            }
        }
    }

    /**
     * Issues #21, #14 — the booking [bookingId] as its patient sees it, or `null`
     * unless it is one of [listForPatientAccount]'s. A booking of another patient
     * or clinic is indistinguishable from an absent one.
     */
    fun findForPatientAccount(clinicId: Long, accountId: Long, bookingId: Long): BookingListRow? {
        database.getConnection().use { conn ->
            conn.prepareStatement("$PATIENT_ACCOUNT_BOOKINGS AND b.id = ?").use { ps ->
                ps.setString(1, accountId.toString())
                ps.setLong(2, clinicId)
                ps.setLong(3, clinicId)
                ps.setLong(4, bookingId)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) rs.toBookingListRow() else null
                }
            }
        }
    }

    fun latestForSession(clinicId: Long, sessionId: Long): Booking? {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "SELECT id, clinic_id, session_id, source_id, external_doctor_id, " +
                    "slot_at, slot_end, external_appointment_id, status FROM bookings " +
                    "WHERE clinic_id = ? AND session_id = ? ORDER BY created_at DESC, id DESC LIMIT 1",
            ).use { ps ->
                ps.setLong(1, clinicId)
                ps.setLong(2, sessionId)
                ps.executeQuery().use { rs ->
                    return if (rs.next()) rs.toBooking() else null
                }
            }
        }
    }

    private fun java.sql.ResultSet.toBooking(): Booking = Booking(
        id = getLong("id"),
        clinicId = getLong("clinic_id"),
        sessionId = getLong("session_id"),
        sourceId = getString("source_id"),
        externalDoctorId = getString("external_doctor_id"),
        slotAt = getTimestamp("slot_at").toInstant(),
        slotEnd = getTimestamp("slot_end").toInstant(),
        externalAppointmentId = getString("external_appointment_id"),
        status = getString("status"),
    )

    private fun java.sql.ResultSet.toBookingListRow(): BookingListRow = BookingListRow(
        id = getLong("id"),
        doctorName = getString("doctor_name"),
        slotAt = getTimestamp("slot_at").toInstant(),
        slotEnd = getTimestamp("slot_end").toInstant(),
        status = getString("status"),
        feedbackScore = getInt("feedback_score").takeUnless { wasNull() },
    )

    companion object {
        /**
         * The bookings of the patient holding one patient account, in one clinic.
         * Parameters: the account id as text, then the clinic id twice. Both the
         * booking and its session must be the clinic's.
         */
        private const val PATIENT_ACCOUNT_BOOKINGS =
            "SELECT b.id, b.status, b.slot_at, b.slot_end, b.feedback_score, " +
                "COALESCE(di.display_name, b.external_doctor_id) AS doctor_name " +
                "FROM bookings b " +
                "JOIN sessions s ON s.id = b.session_id " +
                "JOIN patient_identities pi ON pi.patient_id = s.patient_id " +
                "AND pi.kind = 'PATIENT_ACCOUNT' AND pi.value = ? " +
                "LEFT JOIN doctor_identity di ON di.id = b.doctor_identity_id " +
                "WHERE b.clinic_id = ? AND s.clinic_id = ?"

        /** Adapts a [BookingRepo] into a [FeedbackSink] bound to one clinic. */
        fun feedbackSink(repo: BookingRepo, clinicId: Long): FeedbackSink =
            object : FeedbackSink {
                override fun recordScore(bookingId: Long, score: Int, text: String?) {
                    repo.recordScore(clinicId, bookingId, score, text)
                }
            }
    }

    private fun recordScore(clinicId: Long, bookingId: Long, score: Int, text: String?) {
        database.getConnection().use { conn ->
            conn.prepareStatement(
                "UPDATE bookings SET feedback_score = ?, feedback_text = ?, updated_at = NOW() " +
                    "WHERE clinic_id = ? AND id = ?",
            ).use { ps ->
                ps.setInt(1, score)
                ps.setString(2, text)
                ps.setLong(3, clinicId)
                ps.setLong(4, bookingId)
                ps.executeUpdate()
            }
        }
    }
}
