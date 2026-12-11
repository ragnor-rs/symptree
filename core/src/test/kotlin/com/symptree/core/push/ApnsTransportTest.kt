package com.symptree.core.push

import com.symptree.core.scheduler.ReminderKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.http.HttpClient
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Issue #21 — [ApnsTransport] signs an ES256 provider token, addresses the push
 * to the build's app by `apns-topic`, and reads 410 or `BadDeviceToken` as a
 * dead token.
 */
class ApnsTransportTest {

    private lateinit var server: MockWebServer
    private val keys = PushTestKeys.ec()
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val device = DeviceToken(PushProvider.APNS, "kz.clinic.app", "apns-token-1")
    private val payload = PushPayload(ReminderKind.POST_VISIT_FEEDBACK, bookingId = 7L)

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun transport() = ApnsTransport(
        credentials = ApnsCredentials(keyId = "KEY123", teamId = "TEAM456", privateKeyPem = PushTestKeys.pem(keys)),
        clock = Clock.fixed(now, ZoneOffset.UTC),
        baseUrl = server.url("").toString().trimEnd('/'),
        httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
    )

    @Test
    fun `sends the payload to the device under the build's topic with a signed provider token`() {
        server.enqueue(MockResponse().setResponseCode(200))

        val result = runBlocking { transport().send(device, payload) }

        assertEquals(PushResult.DELIVERED, result)
        val request = server.takeRequest()
        assertEquals("/3/device/apns-token-1", request.path)
        assertEquals("kz.clinic.app", request.getHeader("apns-topic"))
        assertEquals("alert", request.getHeader("apns-push-type"))
        val jwt = request.getHeader("authorization").orEmpty().removePrefix("bearer ")
        val (header, claims) = PushTestKeys.verify(jwt, keys.public, "SHA256withECDSAinP1363Format")
        assertEquals("KEY123", Json.parseToJsonElement(header).jsonObject["kid"]?.jsonPrimitive?.content)
        assertEquals("TEAM456", Json.parseToJsonElement(claims).jsonObject["iss"]?.jsonPrimitive?.content)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("post_visit_feedback", body["kind"]?.jsonPrimitive?.content)
        assertEquals("7", body["booking_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a 410 reads as a dead token`() {
        server.enqueue(MockResponse().setResponseCode(410).setBody("""{"reason":"Unregistered"}"""))

        assertEquals(PushResult.TOKEN_GONE, runBlocking { transport().send(device, payload) })
    }

    @Test
    fun `a BadDeviceToken refusal reads as a dead token`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"reason":"BadDeviceToken"}"""))

        assertEquals(PushResult.TOKEN_GONE, runBlocking { transport().send(device, payload) })
    }

    @Test
    fun `a token for another app reads as a dead token`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"reason":"DeviceTokenNotForTopic"}"""))

        assertEquals(PushResult.TOKEN_GONE, runBlocking { transport().send(device, payload) })
    }

    @Test
    fun `any other failure throws`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"reason":"TopicDisallowed"}"""))

        assertFailsWith<PushSendException> { runBlocking { transport().send(device, payload) } }
    }
}
