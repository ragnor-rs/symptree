package com.symptree.core.patient

import com.symptree.core.auth.IssuedPatientToken
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.db.ExternalIdentity
import com.symptree.core.db.PatientSignInRepo
import com.symptree.core.db.ProvenIdentity
import com.symptree.core.db.SignInChannel
import com.symptree.core.db.SignInPoll
import com.symptree.core.db.SignInRow
import com.symptree.core.mail.SignInMailer
import com.symptree.core.model.Clinic
import com.symptree.core.model.IdentityKind
import com.symptree.core.model.telegramBot
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

/** What starting a sign-in gave the client. */
sealed interface SignInStart {
    /** Started: the client polls with [requestId]; a Telegram sign-in also gets the [telegramLink] to open. */
    data class Started(val requestId: String, val expiresIn: Duration, val telegramLink: String? = null) : SignInStart

    /** This clinic or this deployment cannot reach the person over the asked channel. */
    data object Unavailable : SignInStart

    /** The address given is not one an email can be sent to. */
    data object InvalidEmail : SignInStart
}

/** What a client's poll gets. */
sealed interface SignInResult {
    data object Pending : SignInResult

    data class Issued(val token: IssuedPatientToken) : SignInResult

    /** Unknown, expired, cancelled or already redeemed: one answer, so a poll learns nothing else. */
    data object Gone : SignInResult
}

/**
 * Patient sign-in for an on-device client (issue #35, FR-TT7WZ2).
 *
 * The client starts a sign-in and keeps the request id, a secret it polls with.
 * The person approves it with a second secret that only reaches them: in an
 * email's magic link, whose page approves on a press and never on the load
 * (mail scanners open links before delivery), or in the clinic's Telegram bot
 * deep link, where the bot seeing `/start signin_<secret>` from the person's own
 * Telegram id is the approval. Either way the person has shown they control an
 * identity, and the next poll mints a patient token for the patient holding
 * that identity, on their existing account at the clinic. The token is minted
 * once and stored nowhere but as its hash.
 *
 * Every secret is 256 random bits and stored as its SHA-256, so an unknown,
 * expired and spent secret all cost one indexed read and get one answer.
 */
@Suppress("LongParameterList")
class PatientSignInService(
    private val signIns: PatientSignInRepo,
    private val tokens: PatientTokenService,
    private val emailIdentity: (String) -> ExternalIdentity,
    private val mailer: SignInMailer?,
    private val publicBaseUrl: String?,
    private val sendInBackground: (() -> Unit) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
    private val ttl: Duration = DEFAULT_TTL,
) {

    /** Whether this deployment can send sign-in email at all. */
    val emailAvailable: Boolean get() = mailer != null && publicBaseUrl != null

    /** Start an email sign-in at [clinic] for [email], worded in [language]. The link is mailed off this thread. */
    fun startEmail(clinic: Clinic, email: String, language: String?): SignInStart {
        if (mailer == null || publicBaseUrl == null) return SignInStart.Unavailable
        val address = email.trim()
        if (!looksLikeEmail(address)) return SignInStart.InvalidEmail
        val lang = languageAt(clinic, language)
        val (requestId, linkSecret) = start(clinic, SignInChannel.EMAIL, emailIdentity(address), lang)
        val link = "${publicBaseUrl.trimEnd('/')}$EMAIL_LINK_PATH?t=$linkSecret"
        sendInBackground { mailer.send(address, clinic.name, link, lang, ttl) }
        return SignInStart.Started(requestId, ttl)
    }

    /** Start a Telegram sign-in at [clinic]: the client opens the returned deep link to the clinic's bot. */
    fun startTelegram(clinic: Clinic, language: String?): SignInStart {
        val bot = clinic.telegramBot ?: return SignInStart.Unavailable
        val (requestId, linkSecret) = start(clinic, SignInChannel.TELEGRAM, null, languageAt(clinic, language))
        return SignInStart.Started(requestId, ttl, "https://t.me/$bot?start=$TELEGRAM_START_PREFIX$linkSecret")
    }

    /** The pending email sign-in an emailed link's secret stands for, or `null`; reading it approves nothing. */
    fun emailLink(linkSecret: String): SignInRow? =
        signIns.findPendingByLink(hash(linkSecret), SignInChannel.EMAIL, clock.instant())

    /** Approve the email sign-in whose link secret is [linkSecret]. `false` when it is unknown, expired or spent. */
    fun approveEmail(linkSecret: String): Boolean =
        signIns.approve(hash(linkSecret), SignInChannel.EMAIL, null, null, clock.instant()) != null

    /**
     * Approve the Telegram sign-in at [clinicId] whose deep link carried
     * [startPayload] (`signin_<secret>`), as the Telegram user [telegramId].
     * Returns the approved row, or `null` when there was nothing to approve.
     */
    fun approveTelegram(startPayload: String, clinicId: Long, telegramId: String): SignInRow? {
        if (!isPrivateChat(telegramId)) return null
        val secret = startPayload.removePrefix(TELEGRAM_START_PREFIX)
        val identity = ExternalIdentity(IdentityKind.TELEGRAM, telegramId)
        return signIns.approve(hash(secret), SignInChannel.TELEGRAM, clinicId, identity, clock.instant())
    }

    /**
     * The Telegram user [telegramId] takes back sign-in [signInId] at
     * [clinicId] that they approved: its token is revoked, or, not yet minted,
     * never will be. `false` when they approved no such sign-in.
     */
    fun cancelFromTelegram(signInId: Long, clinicId: Long, telegramId: String): Boolean {
        if (!isPrivateChat(telegramId)) return false
        val tokenId = signIns.cancelFromTelegram(signInId, clinicId, telegramId, clock.instant()) ?: return false
        if (tokenId != 0L) tokens.revokeById(tokenId)
        return true
    }

    /** A client's poll with [requestId]: the token once the person approved, and only once. */
    fun poll(requestId: String): SignInResult =
        when (val polled = signIns.poll(hash(requestId), clock.instant())) {
            SignInPoll.Pending -> SignInResult.Pending
            SignInPoll.Gone -> SignInResult.Gone
            is SignInPoll.Redeemed -> {
                val identity = checkNotNull(polled.row.identity) { "approved sign-in ${polled.row.id} has no identity" }
                // The approval is the proof of control, so this is the one place
                // besides IdentityProofService.verify that mints a ProvenIdentity.
                val issued = tokens.issueFor(polled.row.clinicId, ProvenIdentity(identity))
                if (signIns.attachToken(polled.row.id, issued.tokenId)) {
                    SignInResult.Issued(issued)
                } else {
                    // Taken back between the redeem and now: the token never leaves.
                    tokens.revokeById(issued.tokenId)
                    SignInResult.Gone
                }
            }
        }

    /** The key a per-address limit counts under: the address's keyed digest, never the address. */
    fun emailLimitKey(email: String): String = "email:${emailIdentity(email.trim()).value}"

    private fun start(
        clinic: Clinic,
        channel: SignInChannel,
        identity: ExternalIdentity?,
        language: String,
    ): Pair<String, String> {
        val now = clock.instant()
        signIns.purgeExpiredBefore(now.minus(PURGE_AFTER))
        val requestId = secret()
        val linkSecret = secret()
        signIns.insert(clinic.id, channel, hash(requestId), hash(linkSecret), identity, language, now.plus(ttl))
        return requestId to linkSecret
    }

    private fun languageAt(clinic: Clinic, language: String?): String =
        language?.takeIf { it in clinic.allowedLanguages } ?: clinic.defaultLanguage

    private fun secret(): String {
        val bytes = ByteArray(SECRET_BYTES).also { random.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun hash(secret: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        val DEFAULT_TTL: Duration = Duration.ofMinutes(10)

        /** The path an emailed link opens, under the deployment's public base URL (under `/api/`, which the proxy routes). */
        const val EMAIL_LINK_PATH = "/api/v1/patient-sign-in-link"

        /** What a Telegram `/start` payload opens with when it carries a sign-in. */
        const val TELEGRAM_START_PREFIX = "signin_"

        private val PURGE_AFTER: Duration = Duration.ofDays(1)
        private const val SECRET_BYTES = 32
        private const val MAX_EMAIL_LENGTH = 254
        private val EMAIL_SHAPE = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

        /**
         * `messaging` sends a Telegram turn's chat id as `user.id`. A private
         * chat's id is the person's own, a positive number; a group's is
         * negative and stands for everyone in it, so it proves nobody's identity.
         */
        private fun isPrivateChat(telegramId: String): Boolean =
            telegramId.isNotEmpty() && telegramId.all { it.isDigit() }

        private fun looksLikeEmail(address: String): Boolean =
            address.length <= MAX_EMAIL_LENGTH && EMAIL_SHAPE.matches(address)
    }
}
