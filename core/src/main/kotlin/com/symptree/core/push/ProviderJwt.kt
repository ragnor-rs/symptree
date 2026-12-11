package com.symptree.core.push

import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The signed JWTs the push providers authenticate with: RS256 for a Google
 * service account (FCM's OAuth exchange) and ES256 for an APNs token-auth key.
 * Hand-rolled on the JDK, as `TokenService` is, so push adds no dependency.
 */
internal object ProviderJwt {

    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    /** A compact JWT over [headerJson] and [claimsJson], signed with [key] by [algorithm]. */
    fun sign(headerJson: String, claimsJson: String, key: PrivateKey, algorithm: String): String {
        val signingInput = encode(headerJson) + "." + encode(claimsJson)
        val signature = Signature.getInstance(jcaName(algorithm)).run {
            initSign(key)
            update(signingInput.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return signingInput + "." + urlEncoder.encodeToString(signature)
    }

    /** Reads a PKCS#8 PEM private key (`-----BEGIN PRIVATE KEY-----`) for [keyAlgorithm] (`RSA` or `EC`). */
    fun privateKeyFromPem(pem: String, keyAlgorithm: String): PrivateKey {
        val body = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\n", "")
            .filterNot { it.isWhitespace() }
        val der = Base64.getDecoder().decode(body)
        return KeyFactory.getInstance(keyAlgorithm).generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun encode(json: String): String = urlEncoder.encodeToString(json.toByteArray(Charsets.UTF_8))

    // ES256 wants the raw R||S signature (RFC 7518 § 3.4), which the P1363 form is.
    private fun jcaName(algorithm: String): String = when (algorithm) {
        "RS256" -> "SHA256withRSA"
        "ES256" -> "SHA256withECDSAinP1363Format"
        else -> error("unsupported JWT algorithm $algorithm")
    }
}
