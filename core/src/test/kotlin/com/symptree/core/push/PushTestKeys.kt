package com.symptree.core.push

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Throwaway signing keys for the transport tests, and a check of a JWT against one. */
internal object PushTestKeys {

    fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    fun pem(keys: KeyPair): String =
        "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"

    /** The decoded header and claims of [jwt], after checking its signature with [publicKey]. */
    fun verify(jwt: String, publicKey: PublicKey, jcaAlgorithm: String): Pair<String, String> {
        val (header, claims, signature) = jwt.split(".")
        val ok = Signature.getInstance(jcaAlgorithm).run {
            initVerify(publicKey)
            update("$header.$claims".toByteArray(Charsets.US_ASCII))
            verify(Base64.getUrlDecoder().decode(signature))
        }
        check(ok) { "JWT signature does not verify" }
        val decoder = Base64.getUrlDecoder()
        return String(decoder.decode(header)) to String(decoder.decode(claims))
    }
}
