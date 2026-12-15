package com.symptree.core.routes

import com.symptree.core.db.BookingListRow
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.BookingRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.ConsentRepo
import com.symptree.core.db.DeviceTokenRepo
import com.symptree.core.db.PatientIdentity
import com.symptree.core.db.SessionRepo
import com.symptree.core.model.Clinic
import com.symptree.core.push.DeviceToken
import com.symptree.core.push.PushProvider
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
private data class PatientAppErrorResponse(val error: String)

@Serializable
private data class RegisterDeviceRequest(
    val provider: String,
    @SerialName("app_id") val appId: String,
    val token: String,
)

@Serializable
private data class RemoveDeviceRequest(
    val provider: String,
    val token: String,
)

@Serializable
private data class PatientBookingResponse(
    val id: Long,
    val status: String,
    @SerialName("doctor_name") val doctorName: String,
    @Serializable(with = InstantEpochSerializer::class) @SerialName("slot_at") val slotAt: Instant,
    @Serializable(with = InstantEpochSerializer::class) @SerialName("slot_end") val slotEnd: Instant,
    @SerialName("clinic_zone") val clinicZone: String,
)

@Serializable
private data class PatientBookingsResponse(val bookings: List<PatientBookingResponse>)

@Serializable
private data class PatientBookingCancelledResponse(val id: Long, val status: String)

/** Issue #22 — one of the patient's sessions at the clinic, its free text decrypted. */
@Serializable
private data class PatientSessionExport(
    val id: Long,
    val platform: String,
    @SerialName("platform_user_id") val platformUserId: String,
    val language: String,
    val status: String,
    val history: List<SessionTurnResponse>,
)

/** Issue #22 — one consent decision the patient made at the clinic. */
@Serializable
private data class PatientConsentExport(
    val granted: Boolean,
    @Serializable(with = InstantEpochSerializer::class) @SerialName("decided_at") val decidedAt: Instant,
)

/** Issue #22 — everything the patient did at the clinic: their sessions, bookings and consent decisions. */
@Serializable
private data class PatientDataExportResponse(
    val sessions: List<PatientSessionExport>,
    val bookings: List<PatientBookingResponse>,
    val consents: List<PatientConsentExport>,
)

private const val PATIENT_BEARER_PREFIX = "Bearer "

/** Longer than any FCM or APNs registration token or app id; a longer value is refused. */
private const val MAX_DEVICE_FIELD_LENGTH = 4096

/**
 * The characters an FCM token (`[A-Za-z0-9_:-]`) or an APNs token (hex) is made of.
 * The token goes into the APNs request path, so nothing that could change the URL
 * is accepted.
 */
private val DEVICE_TOKEN_CHARS = Regex("[A-Za-z0-9_:-]+")

/** A bundle or package id. It goes into the `apns-topic` header, so nothing else is accepted. */
private val APP_ID_CHARS = Regex("[A-Za-z0-9._-]+")

/**
 * FR-TT7WZ2 (issue #21) — what the patient app calls about its own patient,
 * authenticated by the patient token alone in `Authorization: Bearer`. A token
 * that is unknown or revoked gets 401 `patient_token_invalid`; a token of another
 * clinic gets 403 `patient_token_forbidden`.
 *
 *  - `POST /api/v1/clinics/{slug}/patient/device-tokens` `{provider, app_id, token}`
 *    → 204. Registers an FCM or APNs token for the token's account, bound to the
 *    patient token presented; reminders of that account's bookings go out to it
 *    as push until that patient token is revoked. A device token already
 *    registered moves to this account.
 *  - `POST /api/v1/clinics/{slug}/patient/device-tokens/remove` `{provider, token}`
 *    → 204, whether or not it was registered.
 *  - `GET /api/v1/clinics/{slug}/patient/bookings` → 200 `{bookings: [...]}`, every
 *    booking the token's patient made at this clinic, on any channel, oldest slot
 *    first (issue #14).
 *  - `GET /api/v1/clinics/{slug}/patient/bookings/{id}` → 200 with one of those
 *    bookings' details, which a push leaves out (AC-TT7WZ2.8). A booking of another
 *    patient or clinic → 404 `booking_not_found`, as an absent one.
 *  - `POST /api/v1/clinics/{slug}/patient/bookings/{id}/cancel` → 200
 *    `{id, status: "cancelled"}`, through the admin cancel's own update, so the
 *    slot is freed and its reminders reach nobody (issue #14). A booking of another
 *    patient or clinic → 404 `booking_not_found`; one that is not confirmed → 409
 *    `not_cancellable`.
 *  - `GET /api/v1/clinics/{slug}/patient/data` → 200 `{sessions, bookings, consents}`:
 *    the patient's export of their data at this clinic (NFR-2, issue #22) — every
 *    session of theirs here on any channel, its free text decrypted, every booking
 *    of theirs here, and every consent decision they made here. Nothing of another
 *    patient or another clinic.
 *  - `POST /api/v1/clinics/{slug}/patient/data/delete` → 204: erases the patient's
 *    data at this clinic in one transaction, anonymizing each of those sessions
 *    with the admin delete's own body (`SessionRepo.anonymizeForPatientAccount`),
 *    so the two cannot differ. Bookings stay in force, detached from the patient,
 *    as after the admin delete. The patient's sessions at other clinics are untouched.
 */
fun Route.patientAppRoutes(
    clinicRepo: ClinicRepo,
    deviceTokens: DeviceTokenRepo,
    bookings: BookingRepo,
    sessions: SessionRepo,
    consents: ConsentRepo,
    piiCipher: PiiCipher,
    resolvePatient: (String) -> PatientIdentity?,
) {
    get("/api/v1/clinics/{slug}/patient/data") {
        val (clinic, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@get
        val zone = clinicZone(clinic)
        val own = sessions.listForPatientAccount(patient.clinicId, patient.accountId)
        call.respond(
            HttpStatusCode.OK,
            PatientDataExportResponse(
                sessions = own.map {
                    PatientSessionExport(
                        id = it.id,
                        platform = it.platform,
                        platformUserId = it.platformUserId,
                        language = it.language,
                        status = it.status,
                        history = decryptTurns(piiCipher, it.history),
                    )
                },
                bookings = bookings.listForPatientAccount(patient.clinicId, patient.accountId)
                    .map { it.toResponse(zone) },
                consents = consents.listForPatientAccount(patient.clinicId, patient.accountId)
                    .map { PatientConsentExport(granted = it.granted, decidedAt = it.decidedAt) },
            ),
        )
    }

    post("/api/v1/clinics/{slug}/patient/data/delete") {
        val (_, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@post
        sessions.anonymizeForPatientAccount(patient.clinicId, patient.accountId)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/v1/clinics/{slug}/patient/device-tokens") {
        val (_, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@post
        val request = call.receiveOrRefuse<RegisterDeviceRequest>() ?: return@post
        val provider = PushProvider.fromWire(request.provider)
        if (provider == null || !validField(request.token, DEVICE_TOKEN_CHARS) ||
            !validField(request.appId, APP_ID_CHARS)
        ) {
            call.respond(HttpStatusCode.BadRequest, PatientAppErrorResponse("invalid_body"))
            return@post
        }
        deviceTokens.register(
            patient.clinicId,
            patient.accountId,
            patient.tokenId,
            DeviceToken(provider, request.appId, request.token),
        )
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/v1/clinics/{slug}/patient/device-tokens/remove") {
        val (_, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@post
        val request = call.receiveOrRefuse<RemoveDeviceRequest>() ?: return@post
        val provider = PushProvider.fromWire(request.provider)
        if (provider == null || !validField(request.token, DEVICE_TOKEN_CHARS)) {
            call.respond(HttpStatusCode.BadRequest, PatientAppErrorResponse("invalid_body"))
            return@post
        }
        deviceTokens.remove(patient.clinicId, patient.accountId, provider, request.token)
        call.respond(HttpStatusCode.NoContent)
    }

    get("/api/v1/clinics/{slug}/patient/bookings/{id}") {
        val (clinic, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@get
        val booking = call.parameters["id"]?.toLongOrNull()
            ?.let { bookings.findForPatientAccount(patient.clinicId, patient.accountId, it) }
        if (booking == null) {
            call.respond(HttpStatusCode.NotFound, PatientAppErrorResponse("booking_not_found"))
            return@get
        }
        call.respond(HttpStatusCode.OK, booking.toResponse(clinicZone(clinic)))
    }

    get("/api/v1/clinics/{slug}/patient/bookings") {
        val (clinic, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@get
        val zone = clinicZone(clinic)
        val own = bookings.listForPatientAccount(patient.clinicId, patient.accountId)
        call.respond(HttpStatusCode.OK, PatientBookingsResponse(own.map { it.toResponse(zone) }))
    }

    post("/api/v1/clinics/{slug}/patient/bookings/{id}/cancel") {
        val (_, patient) = call.signedInPatient(clinicRepo, resolvePatient) ?: return@post
        val own = call.parameters["id"]?.toLongOrNull()
            ?.let { bookings.findForPatientAccount(patient.clinicId, patient.accountId, it) }
        if (own == null) {
            call.respond(HttpStatusCode.NotFound, PatientAppErrorResponse("booking_not_found"))
            return@post
        }
        if (bookings.cancelById(patient.clinicId, own.id) == null) {
            call.respond(HttpStatusCode.Conflict, PatientAppErrorResponse("not_cancellable"))
            return@post
        }
        call.respond(HttpStatusCode.OK, PatientBookingCancelledResponse(id = own.id, status = "cancelled"))
    }
}

private fun BookingListRow.toResponse(clinicZone: String) = PatientBookingResponse(
    id = id,
    status = status,
    doctorName = doctorName,
    slotAt = slotAt,
    slotEnd = slotEnd,
    clinicZone = clinicZone,
)

private fun validField(value: String, chars: Regex): Boolean =
    value.length <= MAX_DEVICE_FIELD_LENGTH && chars.matches(value)

/**
 * The `{slug}` clinic and the patient its bearer token stands for, or `null`
 * after responding: 404 for an unknown clinic, 401 for an unknown or revoked
 * token, 403 for a token of another clinic.
 */
private suspend fun ApplicationCall.signedInPatient(
    clinicRepo: ClinicRepo,
    resolvePatient: (String) -> PatientIdentity?,
): Pair<Clinic, PatientIdentity>? {
    val clinic = clinicRepo.findBySlug(parameters["slug"].orEmpty())
    if (clinic == null) {
        respond(HttpStatusCode.NotFound, PatientAppErrorResponse("clinic_not_found"))
        return null
    }
    val identity = request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith(PATIENT_BEARER_PREFIX, ignoreCase = true) }
        ?.substring(PATIENT_BEARER_PREFIX.length)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(resolvePatient)
    if (identity == null) {
        respond(HttpStatusCode.Unauthorized, PatientAppErrorResponse("patient_token_invalid"))
        return null
    }
    if (identity.clinicId != clinic.id) {
        respond(HttpStatusCode.Forbidden, PatientAppErrorResponse("patient_token_forbidden"))
        return null
    }
    return clinic to identity
}

/** Decodes the body, or responds 400 `invalid_body` and returns `null`. */
private suspend inline fun <reified T : Any> ApplicationCall.receiveOrRefuse(): T? =
    try {
        receive<T>()
    } catch (_: Exception) {
        respond(HttpStatusCode.BadRequest, PatientAppErrorResponse("invalid_body"))
        null
    }
