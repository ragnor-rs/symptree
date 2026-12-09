package com.symptree.core.auth

import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.PatientIdentity
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** A token as it is handed out, once: the account it stands for and the secret itself. */
data class IssuedPatientToken(
    val accountId: Long,
    val token: String,
)

/**
 * Issues, resolves and revokes patient tokens (FR-QS8646, issue #11).
 *
 * A patient token is an opaque random bearer secret for one patient account, and
 * through the account for exactly one clinic. It is looked up, not verified by
 * signature, so that revoking it takes effect on the next request. Only its
 * SHA-256 is stored: the token is 256 random bits, so a fast hash is enough and
 * keeps the lookup a single indexed read.
 */
class PatientTokenService(
    private val accounts: PatientAccountRepo,
    private val random: SecureRandom = SecureRandom(),
) {

    /**
     * Issue a token in [clinicId]. With no [accountId] a new account is created;
     * with one, the token is for that account, and `null` comes back when the
     * account is not one of this clinic's.
     */
    fun issue(clinicId: Long, accountId: Long? = null): IssuedPatientToken? {
        val account = when {
            accountId == null -> accounts.createAccount(clinicId)
            accounts.accountInClinic(clinicId, accountId) -> accountId
            else -> return null
        }
        val bytes = ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        accounts.insertToken(account, hash(token))
        return IssuedPatientToken(accountId = account, token = token)
    }

    /** The identity a token stands for, or `null` when it is unknown or revoked. */
    fun resolve(token: String): PatientIdentity? =
        if (token.isBlank()) null else accounts.findLiveByHash(hash(token))

    /** Revoke a token. Unknown and already-revoked tokens are not an error. */
    fun revoke(token: String) {
        if (token.isNotBlank()) accounts.revokeByHash(hash(token))
    }

    private fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val TOKEN_BYTES = 32
    }
}
