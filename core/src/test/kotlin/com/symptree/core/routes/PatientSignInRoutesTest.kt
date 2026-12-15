package com.symptree.core.routes

import com.symptree.core.Fixtures
import com.symptree.core.auth.PatientTokenService
import com.symptree.core.auth.SlidingWindowRateLimiter
import com.symptree.core.crypto.PiiCipher
import com.symptree.core.db.AlgorithmRepo
import com.symptree.core.db.ClinicRepo
import com.symptree.core.db.ExternalIdentity
import com.symptree.core.db.GrantedConsents
import com.symptree.core.db.IdentityProofRepo
import com.symptree.core.db.PatientAccountRepo
import com.symptree.core.db.PatientRepo
import com.symptree.core.db.PatientSignInRepo
import com.symptree.core.db.SessionRepo
import com.symptree.core.integration.PostgresTestSupport
import com.symptree.core.llm.FakeLlmRouterClient
import com.symptree.core.mail.SignInMailer
import com.symptree.core.model.Clinic
import com.symptree.core.model.IdentityKind
import com.symptree.core.patient.IdentityProofService
import com.symptree.core.patient.PatientSignInService
import com.symptree.core.plugins.configureSerialization
import com.symptree.core.plugins.configureStatusPages
import com.symptree.core.symptomizer.SessionService
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Issue #35 — patient sign-in and token-only ingress for on-device clients,
 * driven through the HTTP surface the app and the Telegram bot use, against
 * Postgres. The mailer is a fake that records what it was asked to send.
 */
class PatientSignInRoutesTest {

    private data class Sent(val to: String, val clinicName: String, val link: String, val language: String)

    private lateinit var clinicRepo: ClinicRepo
    private lateinit var sessionRepo: SessionRepo
    private lateinit var patientTokens: PatientTokenService
    private lateinit var patients: PatientRepo
    private lateinit var proofs: IdentityProofService
    private val sent = mutableListOf<Sent>()

    private val secret = "bot_test"
    private val piiCipher = PiiCipher(ByteArray(32) { it.toByte() })

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchema()
        val db = PostgresTestSupport.database()
        clinicRepo = ClinicRepo(db)
        sessionRepo = SessionRepo(db)
        patientTokens = PatientTokenService(PatientAccountRepo(db))
        patients = PatientRepo(db)
        proofs = IdentityProofService(IdentityProofRepo(db), piiCipher)
        sent.clear()
    }

    private fun signInService(
        mail: Boolean = true,
        clock: Clock = Clock.systemUTC(),
    ) = PatientSignInService(
        signIns = PatientSignInRepo(PostgresTestSupport.database()),
        tokens = patientTokens,
        emailIdentity = { proofs.identity(IdentityKind.EMAIL, it) },
        mailer = if (mail) SignInMailer { to, clinic, link, lang, _ -> sent += Sent(to, clinic, link, lang) } else null,
        publicBaseUrl = if (mail) "https://public.test" else null,
        sendInBackground = { it() },
        clock = clock,
    )

    private fun ApplicationTestBuilder.installApp(
        signIn: PatientSignInService = signInService(),
        limits: SignInLimits = SignInLimits(),
    ) {
        val service = SessionService(
            clinicRepo = clinicRepo,
            algorithmRepo = AlgorithmRepo(PostgresTestSupport.database()),
            sessionRepo = sessionRepo,
            llm = FakeLlmRouterClient(),
            piiCipher = piiCipher,
            consents = GrantedConsents,
        )
        application {
            configureSerialization()
            configureStatusPages()
            routing {
                botIngressRoutes(clinicRepo, service, secret, patientTokens::resolve, signIn)
                patientTokenRoutes(clinicRepo, patientTokens, secret)
                patientSignInRoutes(clinicRepo, signIn, limits)
            }
        }
    }

    private fun clinic(slug: String, telegramBot: String? = null): Clinic {
        val config = if (telegramBot == null) JsonObject(emptyMap()) else buildJsonObject { put("telegram_bot", telegramBot) }
        return Fixtures.fixtureClinic(clinicRepo, slug = slug, config = config).clinic
    }

    private suspend fun ApplicationTestBuilder.start(slug: String, body: String): HttpResponse =
        client.post("/api/v1/clinics/$slug/patient-sign-in") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun ApplicationTestBuilder.started(slug: String, body: String): JsonObject {
        val resp = start(slug, body)
        assertEquals(HttpStatusCode.Accepted, resp.status, "start must return 202; got ${resp.bodyAsText()}")
        return Json.parseToJsonElement(resp.bodyAsText()).jsonObject
    }

    private suspend fun ApplicationTestBuilder.poll(requestId: String): HttpResponse =
        client.post("/api/v1/patient-sign-in/poll") {
            contentType(ContentType.Application.Json)
            setBody("""{"request_id":"$requestId"}""")
        }

    private data class Token(val accountId: String, val token: String)

    private suspend fun ApplicationTestBuilder.redeemed(requestId: String): Token {
        val resp = poll(requestId)
        assertEquals(HttpStatusCode.Created, resp.status, "an approved sign-in must issue a token; got ${resp.bodyAsText()}")
        val json = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        return Token(json.getValue("account_id").jsonPrimitive.content, json.getValue("token").jsonPrimitive.content)
    }

    private suspend fun ApplicationTestBuilder.confirmLink(linkSecret: String): HttpResponse =
        client.submitForm(PatientSignInService.EMAIL_LINK_PATH, parameters { append("t", linkSecret) })

    /** Start an email sign-in, press the button its link opens, and redeem it. */
    private suspend fun ApplicationTestBuilder.emailSignIn(slug: String, email: String): Token {
        val requestId = started(slug, """{"email":"$email"}""").getValue("request_id").jsonPrimitive.content
        confirmLink(sent.last().link.substringAfter("t="))
        return redeemed(requestId)
    }

    private suspend fun ApplicationTestBuilder.appTurn(
        slug: String,
        accountId: String,
        token: String?,
        withSecret: String? = null,
        platform: String = "PATIENT_ACCOUNT",
    ): HttpResponse = client.post("/api/v1/clinics/$slug/bot/ingress") {
        contentType(ContentType.Application.Json)
        if (withSecret != null) header("X-API-Key", withSecret)
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        setBody("""{"user":{"platform":"$platform","id":"$accountId","languageCode":"ru"},"text":"/start"}""")
    }

    private suspend fun ApplicationTestBuilder.telegramTurn(
        slug: String,
        telegramId: String,
        text: String? = null,
        callback: String? = null,
    ): HttpResponse = client.post("/api/v1/clinics/$slug/bot/ingress") {
        contentType(ContentType.Application.Json)
        header("X-API-Key", secret)
        val payload = buildJsonObject {
            put("user", buildJsonObject { put("platform", "TELEGRAM"); put("id", telegramId); put("languageCode", "ru") })
            if (text != null) put("text", text)
            if (callback != null) put("callbackData", callback)
        }
        setBody(payload.toString())
    }

    // ---------- core accepts a PATIENT_ACCOUNT turn on its patient token alone ----------

    @Test
    fun `a patient-account turn with a live token and no ingress secret is accepted`() = testApplication {
        installApp()
        val c = clinic("si-token-only")
        val patient = emailSignIn(c.slug, "a@example.com")

        val resp = appTurn(c.slug, patient.accountId, patient.token)

        assertEquals(HttpStatusCode.OK, resp.status, "got ${resp.bodyAsText()}")
        assertNotNull(sessionRepo.findActiveSession(c.id, "PATIENT_ACCOUNT", patient.accountId))
    }

    @Test
    fun `without the secret a missing, unknown or revoked token gets 401`() = testApplication {
        installApp()
        val c = clinic("si-401")
        val patient = emailSignIn(c.slug, "b@example.com")

        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, patient.accountId, token = null).status)
        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, patient.accountId, token = "made-up").status)
        patientTokens.revoke(patient.token)
        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, patient.accountId, patient.token).status)
    }

    @Test
    fun `without the secret a token for another clinic or another account gets 403`() = testApplication {
        installApp()
        val a = clinic("si-403-a")
        val b = clinic("si-403-b")
        val patientOfA = emailSignIn(a.slug, "c@example.com")
        val otherOfA = emailSignIn(a.slug, "d@example.com")

        assertEquals(HttpStatusCode.Forbidden, appTurn(b.slug, patientOfA.accountId, patientOfA.token).status)
        assertEquals(HttpStatusCode.Forbidden, appTurn(a.slug, otherOfA.accountId, patientOfA.token).status)
    }

    @Test
    fun `a turn for any other platform still needs the ingress secret`() = testApplication {
        installApp()
        val c = clinic("si-other")

        val noSecret = appTurn(c.slug, "555", token = null, platform = "TELEGRAM")
        val wrongSecret = appTurn(c.slug, "555", token = null, withSecret = "nope", platform = "TELEGRAM")
        val rightSecret = appTurn(c.slug, "555", token = null, withSecret = secret, platform = "TELEGRAM")

        assertEquals(HttpStatusCode.Unauthorized, noSecret.status)
        assertEquals(HttpStatusCode.Unauthorized, wrongSecret.status)
        assertEquals(HttpStatusCode.OK, rightSecret.status, "got ${rightSecret.bodyAsText()}")
    }

    @Test
    fun `a wrong secret is refused even beside a live patient token`() = testApplication {
        installApp()
        val c = clinic("si-wrong")
        val patient = emailSignIn(c.slug, "e@example.com")

        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, patient.accountId, patient.token, withSecret = "nope").status)
    }

    // ---------- the email magic link ----------

    @Test
    fun `an email sign-in mails a link, opening it approves nothing, pressing its button does`() = testApplication {
        installApp()
        val c = clinic("si-mail")
        val requestId = started(c.slug, """{"email":"Pat@Example.com","language":"en"}""")
            .getValue("request_id").jsonPrimitive.content

        val mail = sent.single()
        assertEquals("Pat@Example.com", mail.to)
        assertEquals(c.name, mail.clinicName)
        assertEquals("en", mail.language)
        assertTrue(mail.link.startsWith("https://public.test${PatientSignInService.EMAIL_LINK_PATH}?t="), mail.link)
        val linkSecret = mail.link.substringAfter("t=")

        val page = client.get("${PatientSignInService.EMAIL_LINK_PATH}?t=$linkSecret")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue(page.bodyAsText().contains("<form method=\"post\">"), page.bodyAsText())
        assertEquals(HttpStatusCode.OK, poll(requestId).status, "opening the link must not approve the sign-in")
        assertTrue(poll(requestId).bodyAsText().contains("pending"))

        assertEquals(HttpStatusCode.OK, confirmLink(linkSecret).status)
        val token = redeemed(requestId)
        assertNotNull(patientTokens.resolve(token.token), "the issued token must be live")
        assertEquals(c.id, patientTokens.resolve(token.token)?.clinicId)
    }

    @Test
    fun `a sign-in issues its token once and is gone after`() = testApplication {
        installApp()
        val c = clinic("si-once")
        val requestId = started(c.slug, """{"email":"once@example.com"}""").getValue("request_id").jsonPrimitive.content
        confirmLink(sent.last().link.substringAfter("t="))

        redeemed(requestId)
        val second = poll(requestId)

        assertEquals(HttpStatusCode.Gone, second.status)
        assertEquals(poll("never-issued").bodyAsText(), second.bodyAsText(), "spent and unknown must read the same")
    }

    @Test
    fun `an unknown link and a used one get the same page and approve nothing`() = testApplication {
        installApp()
        val c = clinic("si-same")
        started(c.slug, """{"email":"same@example.com"}""")
        val linkSecret = sent.last().link.substringAfter("t=")
        confirmLink(linkSecret)

        val used = confirmLink(linkSecret).bodyAsText()
        val unknown = confirmLink("made-up").bodyAsText()
        val unknownGet = client.get("${PatientSignInService.EMAIL_LINK_PATH}?t=made-up").bodyAsText()

        assertEquals(unknown, used)
        assertFalse(unknownGet.contains("<form"), "an unknown link must offer nothing to press")
    }

    @Test
    fun `an expired sign-in can be neither approved nor redeemed`() = testApplication {
        val clock = MutableClock(Instant.parse("2026-12-15T10:00:00Z"))
        installApp(signIn = signInService(clock = clock))
        val c = clinic("si-expired")
        val requestId = started(c.slug, """{"email":"late@example.com"}""").getValue("request_id").jsonPrimitive.content

        clock.now = clock.now.plus(PatientSignInService.DEFAULT_TTL).plusSeconds(1)
        val pressed = confirmLink(sent.last().link.substringAfter("t=")).bodyAsText()

        assertEquals(confirmLink("made-up").bodyAsText(), pressed, "pressing an expired link is refused as an unknown one is")
        assertEquals(null, approvedAt(requestId), "the expired sign-in must not have been approved")
        assertEquals(HttpStatusCode.Gone, poll(requestId).status)
    }

    private fun approvedAt(requestId: String): java.sql.Timestamp? {
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(requestId.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT approved_at FROM patient_sign_ins WHERE request_hash = ?").use { ps ->
                ps.setString(1, hash)
                ps.executeQuery().use { rs -> rs.next(); rs.getTimestamp(1) }
            }
        }
    }

    @Test
    fun `signing in again by email lands on the same account`() = testApplication {
        installApp(limits = SignInLimits(startPerEmail = SlidingWindowRateLimiter(10, Duration.ofMinutes(1))))
        val c = clinic("si-again")

        val first = emailSignIn(c.slug, "again@example.com")
        val second = emailSignIn(c.slug, "AGAIN@example.com ")

        assertEquals(first.accountId, second.accountId)
        assertNotEquals(first.token, second.token)
    }

    @Test
    fun `an email sign-in answers 400 for a malformed body and 503 where no email is configured`() = testApplication {
        installApp(signIn = signInService(mail = false))
        val c = clinic("si-nomail")

        val noMail = start(c.slug, """{"email":"x@example.com"}""")
        assertEquals(HttpStatusCode.ServiceUnavailable, noMail.status)
        assertTrue(noMail.bodyAsText().contains("email_sign_in_unavailable"), noMail.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, start(c.slug, """{"email":"x@example.com","channel":"telegram"}""").status)
        assertEquals(HttpStatusCode.BadRequest, start(c.slug, """{}""").status)
    }

    @Test
    fun `an unknown and a disabled clinic get the same 404 and nothing is sent`() = testApplication {
        installApp()
        val c = clinic("si-disabled", telegramBot = "clinic_test_bot")
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("UPDATE clinics SET is_active = false WHERE id = ?").use { ps ->
                ps.setLong(1, c.id)
                ps.executeUpdate()
            }
        }

        val disabled = start(c.slug, """{"email":"x@example.com"}""")
        val unknown = start("no-such-clinic", """{"email":"x@example.com"}""")
        val disabledTelegram = start(c.slug, """{"channel":"telegram"}""")

        assertEquals(HttpStatusCode.NotFound, disabled.status)
        assertEquals(unknown.bodyAsText(), disabled.bodyAsText())
        assertEquals(HttpStatusCode.NotFound, disabledTelegram.status)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a malformed email address is refused`() = testApplication {
        installApp()
        val c = clinic("si-bad-mail")

        val resp = start(c.slug, """{"email":"not-an-address"}""")

        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("invalid_email"))
        assertTrue(sent.isEmpty())
    }

    // ---------- Telegram: tapping the deep link signs in ----------

    @Test
    fun `a Telegram sign-in is approved by the bot seeing its deep link, and the app gets the token`() = testApplication {
        installApp()
        val c = clinic("si-tg", telegramBot = "clinic_test_bot")
        val start = started(c.slug, """{"channel":"telegram"}""")
        val requestId = start.getValue("request_id").jsonPrimitive.content
        val link = start.getValue("telegram_link").jsonPrimitive.content
        assertTrue(link.startsWith("https://t.me/clinic_test_bot?start=signin_"), link)
        assertTrue(link.substringAfter("start=").length <= 64, "a Telegram start payload is at most 64 characters")

        val turn = telegramTurn(c.slug, "777", text = "/start ${link.substringAfter("start=")}")

        assertEquals(HttpStatusCode.OK, turn.status)
        assertTrue(turn.bodyAsText().contains("\"SignedIn\""), turn.bodyAsText())
        assertTrue(turn.bodyAsText().contains(c.name), turn.bodyAsText())
        val token = redeemed(requestId)
        assertEquals(HttpStatusCode.OK, appTurn(c.slug, token.accountId, token.token).status)
        assertEquals(null, sessionRepo.findActiveSession(c.id, "TELEGRAM", "777"), "a sign-in opens no session")
    }

    @Test
    fun `someone who already uses the Telegram bot signs in to the app as the same patient`() = testApplication {
        installApp()
        val c = clinic("si-tg-one", telegramBot = "clinic_test_bot")
        // A real Telegram patient first: an ordinary turn opens a session, which
        // makes the patient through SessionRepo, not through the sign-in.
        assertEquals(HttpStatusCode.OK, telegramTurn(c.slug, "888", text = "/start").status)
        assertNotNull(sessionRepo.findActiveSession(c.id, "TELEGRAM", "888"), "the Telegram turn must open a session")
        val before = patients.findPatientId(ExternalIdentity(IdentityKind.TELEGRAM, "888"))
        assertNotNull(before, "the session must have made the Telegram patient")

        val start = started(c.slug, """{"channel":"telegram"}""")
        telegramTurn(c.slug, "888", text = "/start ${start.getValue("telegram_link").jsonPrimitive.content.substringAfter("start=")}")
        val token = redeemed(start.getValue("request_id").jsonPrimitive.content)

        assertEquals(before, patients.findPatientId(ExternalIdentity(IdentityKind.PATIENT_ACCOUNT, token.accountId)))
    }

    @Test
    fun `a group chat can neither approve a sign-in nor take one back`() = testApplication {
        installApp()
        val c = clinic("si-tg-group", telegramBot = "clinic_test_bot")
        val start = started(c.slug, """{"channel":"telegram"}""")
        val payload = start.getValue("telegram_link").jsonPrimitive.content.substringAfter("start=")

        val fromGroup = telegramTurn(c.slug, "-100123", text = "/start $payload")

        assertTrue(fromGroup.bodyAsText().contains("\"SignInExpired\""), fromGroup.bodyAsText())
        assertTrue(poll(start.getValue("request_id").jsonPrimitive.content).bodyAsText().contains("pending"))
    }

    @Test
    fun `a revoke that lands before the token is recorded wins, and the poll gets nothing`() {
        val db = PostgresTestSupport.database()
        val signIns = PatientSignInRepo(db)
        val c = clinic("si-race")
        val now = Instant.now()
        val id = signIns.insert(
            c.id, com.symptree.core.db.SignInChannel.TELEGRAM, "req-hash", "link-hash", null, "ru", now.plusSeconds(600),
        )
        signIns.approve("link-hash", com.symptree.core.db.SignInChannel.TELEGRAM, c.id, ExternalIdentity(IdentityKind.TELEGRAM, "42"), now)
        assertTrue(signIns.poll("req-hash", now) is com.symptree.core.db.SignInPoll.Redeemed)

        assertEquals(0L, signIns.cancelFromTelegram(id, c.id, "42", now), "no token recorded yet")

        assertFalse(signIns.attachToken(id, tokenId = 1), "a cancelled sign-in must not take the token")
    }

    @Test
    fun `the person can take a Telegram sign-in back, which signs the app out`() = testApplication {
        installApp()
        val c = clinic("si-tg-revoke", telegramBot = "clinic_test_bot")
        val start = started(c.slug, """{"channel":"telegram"}""")
        val signedIn = telegramTurn(c.slug, "999", text = "/start ${start.getValue("telegram_link").jsonPrimitive.content.substringAfter("start=")}")
        val signInId = Json.parseToJsonElement(signedIn.bodyAsText()).jsonObject.getValue("outcomes").toString()
            .substringAfter("\"signInId\":").takeWhile { it.isDigit() }
        val token = redeemed(start.getValue("request_id").jsonPrimitive.content)

        val bySomeoneElse = telegramTurn(c.slug, "111", callback = "signin:revoke:$signInId")
        assertTrue(bySomeoneElse.bodyAsText().contains("\"SignInExpired\""), "only the approver can take it back")
        assertEquals(HttpStatusCode.OK, appTurn(c.slug, token.accountId, token.token).status)

        val revoked = telegramTurn(c.slug, "999", callback = "signin:revoke:$signInId")
        assertTrue(revoked.bodyAsText().contains("\"SignInRevoked\""), revoked.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, token.accountId, token.token).status)
    }

    @Test
    fun `a used, unknown or other clinic's deep link signs in nothing`() = testApplication {
        installApp()
        val a = clinic("si-tg-a", telegramBot = "clinic_a_bot")
        val b = clinic("si-tg-b", telegramBot = "clinic_b_bot")
        val start = started(a.slug, """{"channel":"telegram"}""")
        val payload = start.getValue("telegram_link").jsonPrimitive.content.substringAfter("start=")

        val atOtherClinic = telegramTurn(b.slug, "123", text = "/start $payload")
        val unknown = telegramTurn(a.slug, "123", text = "/start signin_made-up")
        telegramTurn(a.slug, "123", text = "/start $payload")
        val used = telegramTurn(a.slug, "123", text = "/start $payload")

        for (resp in listOf(atOtherClinic, unknown, used)) {
            assertTrue(resp.bodyAsText().contains("\"SignInExpired\""), resp.bodyAsText())
        }
    }

    @Test
    fun `a clinic with no Telegram bot offers no Telegram sign-in`() = testApplication {
        installApp()
        val c = clinic("si-tg-none")

        val resp = start(c.slug, """{"channel":"telegram"}""")

        assertEquals(HttpStatusCode.Conflict, resp.status)
        assertTrue(resp.bodyAsText().contains("telegram_sign_in_unavailable"))
    }

    @Test
    fun `without the secret an unknown clinic answers as the token does, telling nothing of the clinic`() = testApplication {
        installApp()
        val c = clinic("si-noclinic")
        val patient = emailSignIn(c.slug, "nc@example.com")

        assertEquals(HttpStatusCode.Unauthorized, appTurn("no-such-clinic", patient.accountId, token = null).status)
        assertEquals(HttpStatusCode.Forbidden, appTurn("no-such-clinic", patient.accountId, patient.token).status)
        assertEquals(HttpStatusCode.NotFound, appTurn("no-such-clinic", "555", token = null, withSecret = secret, platform = "TELEGRAM").status)
    }

    @Test
    fun `X-Real-IP names the client only when the peer is a trusted proxy`() = testApplication {
        val limits = SignInLimits(readsPerClient = SlidingWindowRateLimiter(1, Duration.ofMinutes(1)))
        installApp(limits = limits)

        client.post("/api/v1/patient-sign-in/poll") { header("X-Real-IP", "203.0.113.1"); setBody("{}") }
        val forged = client.post("/api/v1/patient-sign-in/poll") { header("X-Real-IP", "203.0.113.2"); setBody("{}") }

        assertEquals(HttpStatusCode.TooManyRequests, forged.status, "an untrusted peer's X-Real-IP must not open a new bucket")
    }

    // ---------- rate limits ----------

    @Test
    fun `a second start for one address within the minute is refused with 429`() = testApplication {
        installApp()
        val c = clinic("si-rate")

        started(c.slug, """{"email":"flood@example.com"}""")
        val second = start(c.slug, """{"email":"FLOOD@example.com"}""")

        assertEquals(HttpStatusCode.TooManyRequests, second.status)
        assertNotNull(second.headers[HttpHeaders.RetryAfter])
        assertEquals(1, sent.size, "the refused start must send no mail")
    }

    @Test
    fun `polls past the per-client limit are refused with 429`() = testApplication {
        installApp(limits = SignInLimits(readsPerClient = SlidingWindowRateLimiter(2, Duration.ofMinutes(1))))

        poll("a")
        poll("b")

        assertEquals(HttpStatusCode.TooManyRequests, poll("c").status)
    }

    // ---------- revoking by presenting the token ----------

    @Test
    fun `the token holder revokes it by presenting it, with no ingress secret`() = testApplication {
        installApp()
        val c = clinic("si-signout")
        val patient = emailSignIn(c.slug, "out@example.com")

        val resp = client.post("/api/v1/patient-tokens/revoke") {
            contentType(ContentType.Application.Json)
            setBody("""{"token":"${patient.token}"}""")
        }

        assertEquals(HttpStatusCode.NoContent, resp.status)
        assertEquals(HttpStatusCode.Unauthorized, appTurn(c.slug, patient.accountId, patient.token).status)
    }

    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }
}
