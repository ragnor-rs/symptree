package com.symptree.core.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.PrivateKey
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** A Google service account, as its JSON key file states it. */
data class FcmCredentials(
    val projectId: String,
    val clientEmail: String,
    val privateKeyPem: String,
    val tokenUri: String = DEFAULT_TOKEN_URI,
) {
    companion object {
        const val DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"

        /**
         * Reads the fields FCM needs out of a service-account JSON key file's
         * content. A file that is not JSON is refused with no excerpt of it: the
         * parser's own message quotes the input, which here holds a private key.
         */
        fun fromServiceAccountJson(json: String): FcmCredentials {
            val obj = runCatching { Json.parseToJsonElement(json).jsonObject }
                .getOrElse { throw IllegalArgumentException("FCM service account JSON is not a JSON object") }
            fun field(name: String) = requireNotNull(obj[name]?.jsonPrimitive?.content) {
                "FCM service account JSON has no `$name`"
            }
            return FcmCredentials(
                projectId = field("project_id"),
                clientEmail = field("client_email"),
                privateKeyPem = field("private_key"),
                tokenUri = obj["token_uri"]?.jsonPrimitive?.content ?: DEFAULT_TOKEN_URI,
            )
        }
    }
}

/**
 * Issue #21 — sends a [PushPayload] through Firebase Cloud Messaging's HTTP v1
 * API as a data-only message: the app builds the notification in its own
 * language from `kind`. Authenticates with an OAuth access token exchanged for
 * a service-account JWT, cached until a minute before it expires.
 *
 * A dead token ([tokenGone]) → [PushResult.TOKEN_GONE]. Any other non-2xx
 * throws, so the scheduler marks the reminder `failed`. Every call is bounded by
 * a timeout, so a provider that stops answering cannot stall the scheduler.
 */
class FcmTransport(
    private val credentials: FcmCredentials,
    private val clock: Clock = Clock.systemUTC(),
    private val baseUrl: String = "https://fcm.googleapis.com",
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
) : PushTransport {

    private val key: PrivateKey = ProviderJwt.privateKeyFromPem(credentials.privateKeyPem, "RSA")
    private val tokenLock = Mutex()
    private var accessToken: String? = null
    private var accessTokenExpiresAt: Instant = Instant.EPOCH

    override suspend fun send(device: DeviceToken, payload: PushPayload): PushResult {
        val body = buildJsonObject {
            put("message", message(device, payload))
        }
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$baseUrl/v1/projects/${credentials.projectId}/messages:send"))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${accessToken()}")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()
        val response = withContext(Dispatchers.IO) {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        }
        val status = response.statusCode()
        return when {
            status in HTTP_OK_RANGE -> PushResult.DELIVERED
            tokenGone(status, response.body()) -> PushResult.TOKEN_GONE
            else -> throw PushSendException("FCM send failed: HTTP $status")
        }
    }

    private suspend fun accessToken(): String = tokenLock.withLock {
        val now = clock.instant()
        accessToken?.takeIf { now.isBefore(accessTokenExpiresAt.minusSeconds(REFRESH_MARGIN_SECONDS)) }
            ?: exchange(now)
    }

    private suspend fun exchange(now: Instant): String {
        val claims = buildJsonObject {
            put("iss", JsonPrimitive(credentials.clientEmail))
            put("scope", JsonPrimitive(SCOPE))
            put("aud", JsonPrimitive(credentials.tokenUri))
            put("iat", JsonPrimitive(now.epochSecond))
            put("exp", JsonPrimitive(now.epochSecond + ASSERTION_TTL_SECONDS))
        }
        val assertion = ProviderJwt.sign("""{"alg":"RS256","typ":"JWT"}""", claims.toString(), key, "RS256")
        val form = "grant_type=" + URLEncoder.encode(GRANT_TYPE, Charsets.UTF_8) +
            "&assertion=" + URLEncoder.encode(assertion, Charsets.UTF_8)
        val request = HttpRequest.newBuilder()
            .uri(URI.create(credentials.tokenUri))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val response = withContext(Dispatchers.IO) {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        }
        if (response.statusCode() !in HTTP_OK_RANGE) {
            throw PushSendException("FCM token exchange failed: HTTP ${response.statusCode()}")
        }
        val json = Json.parseToJsonElement(response.body()).jsonObject
        val token = json.getValue("access_token").jsonPrimitive.content
        accessToken = token
        accessTokenExpiresAt = now.plusSeconds(json["expires_in"]?.jsonPrimitive?.long ?: ASSERTION_TTL_SECONDS)
        return token
    }

    internal companion object {
        const val SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
        const val GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer"
        const val ASSERTION_TTL_SECONDS = 3600L
        const val REFRESH_MARGIN_SECONDS = 60L
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_NOT_FOUND = 404
        val HTTP_OK_RANGE = 200..299
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(20)

        /**
         * Whether FCM said the token itself is dead: 404 `UNREGISTERED` (the app was
         * uninstalled or the token expired), or 400 naming the registration token as
         * invalid. A 404 or 400 for any other reason — a wrong project, a bad
         * request — is a failure, and no token is removed for it.
         */
        fun tokenGone(status: Int, body: String): Boolean = when (status) {
            HTTP_NOT_FOUND -> body.contains("UNREGISTERED")
            HTTP_BAD_REQUEST -> body.contains("not a valid FCM registration token")
            else -> false
        }

        /** The `message` object of an FCM v1 send: the token and the payload's data, nothing else. */
        fun message(device: DeviceToken, payload: PushPayload): JsonObject = buildJsonObject {
            put("token", JsonPrimitive(device.token))
            put("data", JsonObject(payload.data().mapValues { JsonPrimitive(it.value) }))
            put("android", buildJsonObject { put("priority", JsonPrimitive("high")) })
        }
    }
}
