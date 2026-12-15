package com.symptree.core.routes

import com.symptree.core.auth.PatientTokenService
import com.symptree.core.db.ClinicRepo
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

@Serializable
private data class PatientTokenErrorResponse(val error: String)

@Serializable
private data class IssuePatientTokenRequest(
    @SerialName("account_id") val accountId: String? = null,
)

@Serializable
private data class IssuePatientTokenResponse(
    @SerialName("account_id") val accountId: String,
    val token: String,
)

@Serializable
private data class PatientTokenRequest(val token: String)

@Serializable
private data class ActivePatientTokenResponse(
    val active: Boolean,
    @SerialName("clinic_slug") val clinicSlug: String,
    @SerialName("account_id") val accountId: String,
)

/** An unknown or revoked token: `{active: false}` and nothing else (technical-spec.md § 3.1). */
@Serializable
private data class InactivePatientTokenResponse(val active: Boolean = false)

private const val CHANNEL_SECRET_HEADER = "X-API-Key"

/** Strict on purpose: a misnamed `account_id` must be refused, not read as a request for a new account. */
private val strictJson = Json { ignoreUnknownKeys = false }

/**
 * FR-QS8646 (issue #11) — the patient-token surface a channel server (the MCP
 * gateway) calls. Issue and introspect are authenticated with the ingress
 * shared secret in `X-API-Key`; revoke needs none, the token being its own
 * proof, so the patient's app signs out with it (issue #35). The app gets its
 * token from the public sign-in instead ([patientSignInRoutes]).
 *
 *  - `POST /api/v1/clinics/{slug}/patient-tokens` — issue a token in that clinic.
 *    No body (or `{}`) creates a new patient account; `{"account_id": "…"}` issues
 *    another token for an existing account of the same clinic (an account of
 *    another clinic → 404 `account_not_found`, as an unknown one). Any other key
 *    in the body → 400 `invalid_body`.
 *    → 201 `{account_id, token}`. The token is shown here and never again.
 *  - `POST /api/v1/patient-tokens/introspect` `{token}` → 200 `{active: true,
 *    clinic_slug, account_id}` for a live token, `{active: false}` for an unknown
 *    or revoked one. This is how a channel server learns the clinic from the token.
 *  - `POST /api/v1/patient-tokens/revoke` `{token}` → 204, whether or not the
 *    token was live. No secret.
 */
fun Route.patientTokenRoutes(
    clinicRepo: ClinicRepo,
    patientTokens: PatientTokenService,
    channelSharedSecret: String,
) {
    post("/api/v1/clinics/{slug}/patient-tokens") {
        if (!call.channelAuthorized(channelSharedSecret)) return@post
        val clinic = clinicRepo.findBySlug(call.parameters["slug"].orEmpty())
        if (clinic == null) {
            call.respond(HttpStatusCode.NotFound, PatientTokenErrorResponse("clinic_not_found"))
            return@post
        }
        // A body is optional here: none at all means a new account.
        val raw = call.receiveText()
        val request = if (raw.isBlank()) {
            IssuePatientTokenRequest()
        } else {
            runCatching { strictJson.decodeFromString(IssuePatientTokenRequest.serializer(), raw) }
                .getOrNull()
        }
        if (request == null) {
            call.respond(HttpStatusCode.BadRequest, PatientTokenErrorResponse("invalid_body"))
            return@post
        }
        val issued = when (request.accountId) {
            null -> patientTokens.issue(clinic.id)
            else -> request.accountId.toLongOrNull()?.let { patientTokens.issue(clinic.id, it) }
        }
        if (issued == null) {
            call.respond(HttpStatusCode.NotFound, PatientTokenErrorResponse("account_not_found"))
            return@post
        }
        call.respond(
            HttpStatusCode.Created,
            IssuePatientTokenResponse(accountId = issued.accountId.toString(), token = issued.token),
        )
    }

    post("/api/v1/patient-tokens/introspect") {
        if (!call.channelAuthorized(channelSharedSecret)) return@post
        val request = call.receiveOrNull<PatientTokenRequest>() ?: return@post
        val identity = patientTokens.resolve(request.token)
        val clinic = identity?.let { clinicRepo.findById(it.clinicId) }
        if (identity == null || clinic == null) {
            call.respond(HttpStatusCode.OK, InactivePatientTokenResponse())
        } else {
            call.respond(
                HttpStatusCode.OK,
                ActivePatientTokenResponse(
                    active = true,
                    clinicSlug = clinic.slug,
                    accountId = identity.accountId.toString(),
                ),
            )
        }
    }

    // Issue #35 — no secret: presenting the token is the proof of holding it,
    // so the patient's own app can sign out, and revoking can only end access.
    post("/api/v1/patient-tokens/revoke") {
        val request = call.receiveOrNull<PatientTokenRequest>() ?: return@post
        patientTokens.revoke(request.token)
        call.respond(HttpStatusCode.NoContent)
    }
}

/** Responds 401 and returns `false` unless the caller presents the channel secret. */
private suspend fun ApplicationCall.channelAuthorized(secret: String): Boolean {
    val presented = request.headers[CHANNEL_SECRET_HEADER].orEmpty()
    val ok = presented.isNotBlank() && secret.isNotBlank() &&
        MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), secret.toByteArray(Charsets.UTF_8))
    if (!ok) respond(HttpStatusCode.Unauthorized, PatientTokenErrorResponse("unauthorized"))
    return ok
}

/** Decodes the body, or responds 400 `invalid_body` and returns `null`. */
private suspend inline fun <reified T : Any> ApplicationCall.receiveOrNull(): T? =
    try {
        receive<T>()
    } catch (_: Exception) {
        respond(HttpStatusCode.BadRequest, PatientTokenErrorResponse("invalid_body"))
        null
    }
