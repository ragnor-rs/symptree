package com.symptree.core.patient

import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.ExternalIdentity
import com.symptree.core.db.IdentityProofRepo
import com.symptree.core.db.ProvenIdentity
import com.symptree.core.model.IdentityKind
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration

/** A challenge as it is handed out, once: its id and the code to deliver to the claimed identity. */
data class IssuedProof(
    val proofId: Long,
    val code: String,
)

/**
 * How a person shows they control an identity before it is added to a patient
 * (issue #34).
 *
 * [challenge] mints a one-time code for a claimed identity. The code goes to the
 * identity itself — a message to the Telegram or WhatsApp id, a mail to the
 * address — and never back to whoever made the claim: whoever can quote it back
 * has shown they receive what is sent to that identity. [verify] takes the code
 * back and, on a match, returns the one thing that can add an identity to an
 * existing patient, a [ProvenIdentity]. A claim that is not shown — a wrong,
 * expired, reused or over-tried code — returns nothing, so it adds nothing and
 * moves nothing.
 *
 * Only the code's keyed digest is stored. A challenge is good for [ttl] and for
 * [maxAttempts] wrong codes, whichever ends first, and is spent by its first
 * success; no more than [maxLive] are live for one identity at a time.
 */
class IdentityProofService(
    private val proofs: IdentityProofRepo,
    private val piiCipher: PiiCipher,
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
    private val ttl: Duration = DEFAULT_TTL,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val maxLive: Int = DEFAULT_MAX_LIVE,
) {

    /** The identity as stored for [kind] and the [raw] value a person gave: an email becomes its digest. */
    fun identity(kind: IdentityKind, raw: String): ExternalIdentity = ExternalIdentity(
        kind = kind,
        value = when (kind) {
            IdentityKind.EMAIL -> piiCipher.blindIndex(raw.trim().lowercase())
            else -> raw.trim()
        },
    )

    /**
     * Mint a code for [identity]. The caller delivers it to the identity and to
     * no one else. Returns `null`, minting nothing, while [maxLive] challenges
     * for the same identity are already live: guesses are capped per identity
     * and not only per challenge, and the identity is not flooded with codes.
     */
    fun challenge(identity: ExternalIdentity): IssuedProof? {
        val code = (0 until CODE_DIGITS).joinToString("") { random.nextInt(DECIMAL).toString() }
        val now = clock.instant()
        val proofId = proofs.insertUnlessLive(identity, hash(code), now, now.plus(ttl), maxLive) ?: return null
        return IssuedProof(proofId = proofId, code = code)
    }

    /** The identity [proofId] was minted for, when [code] is its code and the challenge is live; else `null`. */
    fun verify(proofId: Long, code: String): ProvenIdentity? =
        proofs.consume(proofId, hash(code.trim()), clock.instant(), maxAttempts)?.let(::ProvenIdentity)

    /** Keyed, so a reader of `identity_proofs` cannot recover a code by trying every one of them. */
    private fun hash(code: String): String = piiCipher.blindIndex("$CODE_LABEL$code")

    companion object {
        val DEFAULT_TTL: Duration = Duration.ofMinutes(10)
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_MAX_LIVE = 3
        private const val CODE_LABEL = "identity-proof:"
        private const val CODE_DIGITS = 6
        private const val DECIMAL = 10
    }
}
