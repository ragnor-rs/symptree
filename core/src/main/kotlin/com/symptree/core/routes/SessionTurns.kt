package com.symptree.core.routes

import com.symptree.core.crypto.PiiCipher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** One decrypted Q→A step of a session, as the admin detail and both exports return it. */
@Serializable
internal data class SessionTurnResponse(
    @SerialName("node_id") val nodeId: String? = null,
    @SerialName("user_text") val userText: String? = null,
    @SerialName("picked_option") val pickedOption: String? = null,
    val ts: String? = null,
)

/**
 * Decrypts each history turn's `user_text_encrypted` server-side into a plaintext
 * `user_text`. Callers have already scoped the session to the clinic (admin detail
 * and export, AC-MG7TSR.6/.8) or to the signed-in patient at it (issue #22).
 */
internal fun decryptTurns(piiCipher: PiiCipher, history: List<JsonElement>): List<SessionTurnResponse> =
    history.map { element ->
        val obj = element as? JsonObject ?: JsonObject(emptyMap())
        val encrypted = obj["user_text_encrypted"]?.jsonPrimitive?.contentOrNull
        SessionTurnResponse(
            nodeId = obj["node_id"]?.jsonPrimitive?.contentOrNull,
            userText = encrypted?.let { piiCipher.decrypt(it) },
            pickedOption = obj["picked_option"]?.jsonPrimitive?.contentOrNull,
            ts = obj["ts"]?.jsonPrimitive?.contentOrNull,
        )
    }
