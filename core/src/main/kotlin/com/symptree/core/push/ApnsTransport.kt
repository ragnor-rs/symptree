package com.symptree.core.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.PrivateKey
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** An APNs token-auth signing key (`.p8`) and the ids Apple issued with it. */
data class ApnsCredentials(
    val keyId: String,
    val teamId: String,
    val privateKeyPem: String,
)

/**
 * Issue #21 — sends a [PushPayload] to an iOS device through APNs over HTTP/2,
 * addressed to the build's app by `apns-topic` = the device's app id (each
 * clinic's build is its own app). The alert names the reminder kind as its
 * `loc-key`, so iOS shows the app's own wording for it; the kind is the
 * semantic token, not a key `core` owns.
 *
 * 410, or 400 `BadDeviceToken` / `DeviceTokenNotForTopic`, means the token is
 * dead for this app → [PushResult.TOKEN_GONE]. Any other non-2xx throws, so the
 * scheduler marks the reminder `failed`. Every call is bounded by a timeout, so
 * a provider that stops answering cannot stall the scheduler.
 */
class ApnsTransport(
    private val credentials: ApnsCredentials,
    private val clock: Clock = Clock.systemUTC(),
    private val baseUrl: String = PRODUCTION_URL,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(CONNECT_TIMEOUT)
        .build(),
) : PushTransport {

    private val key: PrivateKey = ProviderJwt.privateKeyFromPem(credentials.privateKeyPem, "EC")
    private val tokenLock = Mutex()
    private var providerToken: String? = null
    private var providerTokenIssuedAt: Instant = Instant.EPOCH

    override suspend fun send(device: DeviceToken, payload: PushPayload): PushResult {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("$baseUrl/3/device/${device.token}"))
            .timeout(REQUEST_TIMEOUT)
            .header("authorization", "bearer ${providerToken()}")
            .header("apns-topic", device.appId)
            .header("apns-push-type", "alert")
            .header("apns-priority", "10")
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body(payload).toString()))
            .build()
        val response = withContext(Dispatchers.IO) {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        }
        val status = response.statusCode()
        return when {
            status in HTTP_OK_RANGE -> PushResult.DELIVERED
            status == HTTP_GONE -> PushResult.TOKEN_GONE
            status == HTTP_BAD_REQUEST && DEAD_TOKEN_REASONS.any { response.body().contains(it) } ->
                PushResult.TOKEN_GONE
            else -> throw PushSendException("APNs send failed: HTTP $status")
        }
    }

    // Apple refuses a provider token older than an hour and throttles one
    // refreshed more often than every 20 minutes; 50 minutes sits between.
    private suspend fun providerToken(): String = tokenLock.withLock {
        val now = clock.instant()
        providerToken?.takeIf { now.isBefore(providerTokenIssuedAt.plusSeconds(TOKEN_TTL_SECONDS)) }
            ?: sign(now).also {
                providerToken = it
                providerTokenIssuedAt = now
            }
    }

    private fun sign(now: Instant): String {
        val header = buildJsonObject {
            put("alg", JsonPrimitive("ES256"))
            put("kid", JsonPrimitive(credentials.keyId))
        }
        val claims = buildJsonObject {
            put("iss", JsonPrimitive(credentials.teamId))
            put("iat", JsonPrimitive(now.epochSecond))
        }
        return ProviderJwt.sign(header.toString(), claims.toString(), key, "ES256")
    }

    internal companion object {
        const val PRODUCTION_URL = "https://api.push.apple.com"
        const val SANDBOX_URL = "https://api.sandbox.push.apple.com"
        const val TOKEN_TTL_SECONDS = 50L * 60L
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_GONE = 410
        val HTTP_OK_RANGE = 200..299
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(20)

        /** The 400 reasons that mean the token will never work for this app. */
        val DEAD_TOKEN_REASONS = listOf("BadDeviceToken", "DeviceTokenNotForTopic")

        /** The APNs request body: the `aps` envelope and the payload's data, nothing else. */
        fun body(payload: PushPayload): JsonObject = buildJsonObject {
            put(
                "aps",
                buildJsonObject {
                    put("alert", buildJsonObject { put("loc-key", JsonPrimitive(payload.kind.wire)) })
                    put("sound", JsonPrimitive("default"))
                },
            )
            for ((name, value) in payload.data()) put(name, JsonPrimitive(value))
        }
    }
}
