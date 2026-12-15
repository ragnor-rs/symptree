package com.symptree.core.mail

import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.time.Duration
import java.util.Properties

/** Sends a sign-in link to an email address (issue #35). */
fun interface SignInMailer {
    /** Mail [link], good for [validFor], to [to] for signing in to [clinicName]'s app, worded in [language]. */
    fun send(to: String, clinicName: String, link: String, language: String, validFor: Duration)
}

/** SMTP settings, all of which `CoreConfig.fromEnv` reads together or not at all. */
data class SmtpSettings(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val from: String,
    val startTls: Boolean = true,
)

/** A [SignInMailer] over SMTP (Jakarta Mail). STARTTLS is required unless [SmtpSettings.startTls] is off. */
class SmtpSignInMailer(private val settings: SmtpSettings) : SignInMailer {

    private val session: Session = Session.getInstance(
        Properties().apply {
            put("mail.smtp.host", settings.host)
            put("mail.smtp.port", settings.port.toString())
            put("mail.smtp.auth", "true")
            put("mail.smtp.starttls.enable", settings.startTls.toString())
            put("mail.smtp.starttls.required", settings.startTls.toString())
            put("mail.smtp.connectiontimeout", TIMEOUT_MS)
            put("mail.smtp.timeout", TIMEOUT_MS)
            put("mail.smtp.writetimeout", TIMEOUT_MS)
        },
        object : Authenticator() {
            override fun getPasswordAuthentication() = PasswordAuthentication(settings.username, settings.password)
        },
    )

    override fun send(to: String, clinicName: String, link: String, language: String, validFor: Duration) {
        val text = SignInTexts.forLanguage(language)
        val body = text.mailBody
            .replace("{clinic}", clinicName)
            .replace("{link}", link)
            .replace("{minutes}", validFor.toMinutes().toString())
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(settings.from))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(to, true))
            setSubject(text.mailSubject.replace("{clinic}", clinicName), Charsets.UTF_8.name())
            setText(body, Charsets.UTF_8.name())
        }
        Transport.send(message)
    }

    private companion object {
        const val TIMEOUT_MS = "10000"
    }
}
