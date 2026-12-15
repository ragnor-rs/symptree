package com.symptree.core.routes

import com.symptree.core.auth.SlidingWindowRateLimiter
import com.symptree.core.db.ClinicRepo
import com.symptree.core.mail.SignInTexts
import com.symptree.core.patient.PatientSignInService
import com.symptree.core.patient.SignInResult
import com.symptree.core.patient.SignInStart
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant

@Serializable
private data class StartSignInRequest(
    val email: String? = null,
    val channel: String? = null,
    val language: String? = null,
)

@Serializable
private data class StartSignInResponse(
    @SerialName("request_id") val requestId: String,
    @SerialName("expires_in") val expiresIn: Long,
    @SerialName("telegram_link") val telegramLink: String? = null,
)

@Serializable
private data class SignInPendingResponse(val status: String = "pending")

@Serializable
private data class SignInIssuedResponse(
    @SerialName("account_id") val accountId: String,
    val token: String,
)

@Serializable
private data class SignInErrorResponse(val error: String)

@Serializable
private data class PollSignInRequest(@SerialName("request_id") val requestId: String)

/** The limits on the public sign-in surface (issue #35). */
class SignInLimits(
    /** Starts per client address. */
    val startPerClient: SlidingWindowRateLimiter = SlidingWindowRateLimiter(START_PER_CLIENT, Duration.ofMinutes(10)),
    /** Starts per email address: one a minute, so nobody's inbox can be flooded. */
    val startPerEmail: SlidingWindowRateLimiter = SlidingWindowRateLimiter(1, Duration.ofSeconds(60)),
    /** Polls and link confirmations per client address. */
    val readsPerClient: SlidingWindowRateLimiter = SlidingWindowRateLimiter(READS_PER_CLIENT, Duration.ofMinutes(1)),
    /**
     * The proxies whose `X-Real-IP` names the client (`TRUSTED_PROXIES`: host
     * names or addresses, the admin panel's nginx). Any other peer is the client
     * itself, so a caller reaching `core` directly cannot name another client.
     */
    val trustedProxies: TrustedProxies = TrustedProxies(emptyList()),
) {
    private companion object {
        const val START_PER_CLIENT = 20
        const val READS_PER_CLIENT = 120
    }
}

/**
 * The peers allowed to name the client in `X-Real-IP`, as host names or
 * addresses. A name is resolved again at most once a minute, since a proxy
 * container's address changes when it is recreated.
 */
class TrustedProxies(private val names: List<String>, private val clock: Clock = Clock.systemUTC()) {
    @Volatile private var resolved: Pair<Instant, Set<String>> = Instant.EPOCH to emptySet()

    fun contains(peer: String): Boolean {
        if (names.isEmpty()) return false
        val now = clock.instant()
        val (at, addresses) = resolved
        val current = if (Duration.between(at, now) < RESOLVE_EVERY) {
            addresses
        } else {
            names.flatMap { name ->
                runCatching { InetAddress.getAllByName(name).map { it.hostAddress } }.getOrDefault(emptyList())
            }.toSet().also { resolved = now to it }
        }
        return peer in current
    }

    private companion object {
        val RESOLVE_EVERY: Duration = Duration.ofMinutes(1)
    }
}

private val strictJson = Json { ignoreUnknownKeys = false }

private const val CHANNEL_TELEGRAM = "telegram"

/**
 * Issue #35 — patient sign-in for an on-device client. Public: no ingress
 * secret, no admin credential.
 *
 *  - `POST /api/v1/clinics/{slug}/patient-sign-in` `{email, language?}` or
 *    `{channel: "telegram", language?}` → 202 `{request_id, expires_in}`, plus
 *    `telegram_link` for Telegram, which the client opens. Any address gets the
 *    same 202, the mail going out off the request, so the answer says nothing
 *    of who is known. 400 `invalid_body` / `invalid_email`; 404 `not_found` for
 *    an unknown or disabled clinic alike, as its public profile answers; 503
 *    `email_sign_in_unavailable` where the deployment sends no email; 409
 *    `telegram_sign_in_unavailable` where the clinic has no Telegram bot.
 *  - `POST /api/v1/patient-sign-in/poll` `{request_id}` → 200 `{status:
 *    "pending"}` until the person approves, then 201 `{account_id, token}`
 *    once; 410 `sign_in_gone` for an unknown, expired, cancelled or redeemed
 *    request. The request id is a secret, so it travels in the body and never
 *    in a URL, which access logs keep.
 *  - `GET /api/v1/patient-sign-in-link?t=…` → the page an emailed link opens,
 *    with one button; only the `POST` it makes to the same address approves,
 *    since mail scanners open links by themselves. An unknown or expired link
 *    gets the same page.
 *
 * Every route answers 429 `rate_limited` with `Retry-After` past its limit.
 */
fun Route.patientSignInRoutes(
    clinicRepo: ClinicRepo,
    signIn: PatientSignInService,
    limits: SignInLimits = SignInLimits(),
) {
    post("/api/v1/clinics/{slug}/patient-sign-in") {
        if (!call.withinLimit(limits.startPerClient, call.clientKey(limits.trustedProxies))) return@post
        val request = runCatching {
            strictJson.decodeFromString(StartSignInRequest.serializer(), call.receiveText())
        }.getOrNull()
        val email = request?.email
        val telegram = request?.channel == CHANNEL_TELEGRAM
        if (request == null || (email == null) == !telegram || (request.channel != null && !telegram)) {
            call.respond(HttpStatusCode.BadRequest, SignInErrorResponse("invalid_body"))
            return@post
        }
        val clinic = clinicRepo.findBySlug(call.parameters["slug"].orEmpty())
        if (clinic == null || !clinic.isActive) {
            call.respond(HttpStatusCode.NotFound, SignInErrorResponse("not_found"))
            return@post
        }
        if (email != null && !call.withinLimit(limits.startPerEmail, signIn.emailLimitKey(email))) {
            return@post
        }
        val started = if (email != null) {
            signIn.startEmail(clinic, email, request.language)
        } else {
            signIn.startTelegram(clinic, request.language)
        }
        when (started) {
            is SignInStart.Started -> call.respond(
                HttpStatusCode.Accepted,
                StartSignInResponse(started.requestId, started.expiresIn.seconds, started.telegramLink),
            )
            SignInStart.InvalidEmail ->
                call.respond(HttpStatusCode.BadRequest, SignInErrorResponse("invalid_email"))
            SignInStart.Unavailable -> if (telegram) {
                call.respond(HttpStatusCode.Conflict, SignInErrorResponse("telegram_sign_in_unavailable"))
            } else {
                call.respond(HttpStatusCode.ServiceUnavailable, SignInErrorResponse("email_sign_in_unavailable"))
            }
        }
    }

    post("/api/v1/patient-sign-in/poll") {
        if (!call.withinLimit(limits.readsPerClient, call.clientKey(limits.trustedProxies))) return@post
        val requestId = runCatching {
            strictJson.decodeFromString(PollSignInRequest.serializer(), call.receiveText()).requestId
        }.getOrDefault("")
        when (val result = signIn.poll(requestId)) {
            SignInResult.Pending -> call.respond(HttpStatusCode.OK, SignInPendingResponse())
            SignInResult.Gone -> call.respond(HttpStatusCode.Gone, SignInErrorResponse("sign_in_gone"))
            is SignInResult.Issued -> call.respond(
                HttpStatusCode.Created,
                SignInIssuedResponse(result.token.accountId.toString(), result.token.token),
            )
        }
    }

    get(PatientSignInService.EMAIL_LINK_PATH) {
        if (!call.withinLimit(limits.readsPerClient, call.clientKey(limits.trustedProxies))) return@get
        val secret = call.request.queryParameters["t"].orEmpty()
        val row = signIn.emailLink(secret)
        val clinic = row?.let { clinicRepo.findById(it.clinicId) }
        val page = if (row == null || clinic == null) {
            expiredPage(SignInTexts.forLanguage(row?.language ?: ""))
        } else {
            confirmPage(SignInTexts.forLanguage(row.language), clinic.name, secret)
        }
        call.respondPage(page)
    }

    post(PatientSignInService.EMAIL_LINK_PATH) {
        if (!call.withinLimit(limits.readsPerClient, call.clientKey(limits.trustedProxies))) return@post
        val form = runCatching { call.receiveParameters() }.getOrNull()
        val secret = form?.get("t").orEmpty()
        val row = signIn.emailLink(secret)
        val texts = SignInTexts.forLanguage(row?.language ?: form?.get("lang").orEmpty())
        val page = if (row != null && signIn.approveEmail(secret)) donePage(texts) else expiredPage(texts)
        call.respondPage(page)
    }
}

/** Counts this call against [limiter] under [key]; answers 429 and returns `false` past the limit. */
private suspend fun ApplicationCall.withinLimit(limiter: SlidingWindowRateLimiter, key: String): Boolean {
    val retryAfter = limiter.tryAcquire(key) ?: return true
    response.header(HttpHeaders.RetryAfter, retryAfter.seconds.toString())
    respond(HttpStatusCode.TooManyRequests, SignInErrorResponse("rate_limited"))
    return false
}

/**
 * The client a limit counts against: the peer address, or, where the peer is
 * one of the [trusted] proxies, the `X-Real-IP` it sets.
 */
private fun ApplicationCall.clientKey(trusted: TrustedProxies): String {
    val peer = request.origin.remoteAddress
    val client = request.headers["X-Real-IP"]?.takeIf { it.isNotBlank() && trusted.contains(peer) } ?: peer
    return "client:$client"
}

private suspend fun ApplicationCall.respondPage(html: String) {
    response.header("Cache-Control", "no-store")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Frame-Options", "DENY")
    respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"))
}

private fun confirmPage(texts: SignInTexts, clinicName: String, secret: String): String = page(
    texts.pageTitle,
    "<p>${escape(texts.pageConfirm.replace("{clinic}", clinicName))}</p>" +
        "<form method=\"post\">" +
        "<input type=\"hidden\" name=\"t\" value=\"${escape(secret)}\">" +
        "<button type=\"submit\">${escape(texts.pageButton)}</button></form>",
)

private fun donePage(texts: SignInTexts): String = page(texts.pageTitle, "<p>${escape(texts.pageDone)}</p>")

private fun expiredPage(texts: SignInTexts): String = page(texts.pageTitle, "<p>${escape(texts.pageExpired)}</p>")

private fun page(title: String, body: String): String =
    "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<title>${escape(title)}</title></head><body>$body</body></html>"

private fun escape(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&#39;")
