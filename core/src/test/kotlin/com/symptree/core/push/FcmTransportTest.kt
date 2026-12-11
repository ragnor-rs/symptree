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
import java.net.URLDecoder
import java.net.http.HttpClient
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Issue #21 — [FcmTransport] exchanges a service-account JWT for an access token,
 * sends a data-only FCM v1 message with it, and reads a 404 as a dead token.
 */
class FcmTransportTest {

    private lateinit var server: MockWebServer
    private val keys = PushTestKeys.rsa()
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val device = DeviceToken(PushProvider.FCM, "kz.clinic.app", "fcm-token-1")
    private val payload = PushPayload(ReminderKind.SAME_DAY, bookingId = 42L)

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun transport(): FcmTransport {
        val base = server.url("").toString().trimEnd('/')
        return FcmTransport(
            credentials = FcmCredentials(
                projectId = "clinic-project",
                clientEmail = "push@clinic-project.iam.gserviceaccount.com",
                privateKeyPem = PushTestKeys.pem(keys),
                tokenUri = "$base/token",
            ),
            clock = Clock.fixed(now, ZoneOffset.UTC),
            baseUrl = base,
            httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
        )
    }

    private fun enqueueAccessToken() {
        server.enqueue(MockResponse().setBody("""{"access_token":"ya29.test","expires_in":3600}"""))
    }

    @Test
    fun `sends the payload as a data-only message with an exchanged access token`() {
        enqueueAccessToken()
        server.enqueue(MockResponse().setBody("""{"name":"projects/clinic-project/messages/1"}"""))

        val result = runBlocking { transport().send(device, payload) }

        assertEquals(PushResult.DELIVERED, result)
        val exchange = server.takeRequest()
        assertEquals("/token", exchange.path)
        val form = exchange.body.readUtf8().split("&").associate {
            val (k, v) = it.split("=", limit = 2)
            k to URLDecoder.decode(v, Charsets.UTF_8)
        }
        assertEquals(FcmTransport.GRANT_TYPE, form["grant_type"])
        val (_, claims) = PushTestKeys.verify(form.getValue("assertion"), keys.public, "SHA256withRSA")
        val claimJson = Json.parseToJsonElement(claims).jsonObject
        assertEquals("push@clinic-project.iam.gserviceaccount.com", claimJson["iss"]?.jsonPrimitive?.content)
        assertEquals(FcmTransport.SCOPE, claimJson["scope"]?.jsonPrimitive?.content)

        val send = server.takeRequest()
        assertEquals("/v1/projects/clinic-project/messages:send", send.path)
        assertEquals("Bearer ya29.test", send.getHeader("Authorization"))
        val message = Json.parseToJsonElement(send.body.readUtf8()).jsonObject.getValue("message").jsonObject
        assertEquals("fcm-token-1", message["token"]?.jsonPrimitive?.content)
        val data = message.getValue("data").jsonObject
        assertEquals("same_day", data["kind"]?.jsonPrimitive?.content)
        assertEquals("42", data["booking_id"]?.jsonPrimitive?.content)
        assertTrue("notification" !in message, "a data-only message carries no notification text")
    }

    @Test
    fun `reuses the access token for a second send`() {
        enqueueAccessToken()
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("{}"))
        val fcm = transport()

        runBlocking {
            fcm.send(device, payload)
            fcm.send(device, payload)
        }

        assertEquals(3, server.requestCount, "one exchange and two sends")
    }

    @Test
    fun `a 404 UNREGISTERED reads as a dead token`() {
        enqueueAccessToken()
        server.enqueue(
            MockResponse().setResponseCode(404)
                .setBody("""{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}"""),
        )

        assertEquals(PushResult.TOKEN_GONE, runBlocking { transport().send(device, payload) })
    }

    @Test
    fun `a 400 naming the token invalid reads as a dead token`() {
        enqueueAccessToken()
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"error":{"status":"INVALID_ARGUMENT","message":"The registration token is not a valid FCM registration token"}}""",
            ),
        )

        assertEquals(PushResult.TOKEN_GONE, runBlocking { transport().send(device, payload) })
    }

    @Test
    fun `a 404 for any other reason throws and keeps the token`() {
        enqueueAccessToken()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"status":"NOT_FOUND"}}"""))

        assertFailsWith<PushSendException> { runBlocking { transport().send(device, payload) } }
    }

    @Test
    fun `a malformed service-account file is refused without quoting it`() {
        val secret = "-----BEGIN PRIVATE KEY-----SECRETKEYMATERIAL"
        val error = assertFailsWith<IllegalArgumentException> {
            FcmCredentials.fromServiceAccountJson("""{"private_key":"$secret" "project_id":}""")
        }
        assertTrue("SECRETKEYMATERIAL" !in error.message.orEmpty(), "the error quotes the key: ${error.message}")
    }

    @Test
    fun `any other failure throws`() {
        enqueueAccessToken()
        server.enqueue(MockResponse().setResponseCode(503))

        assertFailsWith<PushSendException> { runBlocking { transport().send(device, payload) } }
    }

    @Test
    fun `reads the fields it needs from a service-account key file`() {
        val json = """{"type":"service_account","project_id":"p1","client_email":"a@b","private_key":"k"}"""
        assertEquals(
            FcmCredentials("p1", "a@b", "k", FcmCredentials.DEFAULT_TOKEN_URI),
            FcmCredentials.fromServiceAccountJson(json),
        )
    }
}
