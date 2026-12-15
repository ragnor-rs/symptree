package com.symptree.core.mail

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The words of the sign-in email and of the page its link opens (issue #35),
 * one set per language, read from `mail/sign-in-texts.json`. They are `core`'s
 * own because `core` sends the email and serves the page itself, outside every
 * frontend; they are held as a resource rather than as Kotlin literals, so no
 * presentation string lives in `core`'s code. `{clinic}` and `{link}` are filled in.
 */
@Serializable
data class SignInTexts(
    val mailSubject: String,
    val mailBody: String,
    val pageTitle: String,
    val pageConfirm: String,
    val pageButton: String,
    val pageDone: String,
    val pageExpired: String,
) {
    companion object {
        private const val RESOURCE = "/mail/sign-in-texts.json"
        private const val FALLBACK_LANGUAGE = "ru"

        private val byLanguage: Map<String, SignInTexts> by lazy {
            val text = checkNotNull(SignInTexts::class.java.getResource(RESOURCE)) { "missing resource $RESOURCE" }
                .readText(Charsets.UTF_8)
            Json.decodeFromString<Map<String, SignInTexts>>(text).also {
                check(FALLBACK_LANGUAGE in it) { "$RESOURCE has no '$FALLBACK_LANGUAGE' texts" }
            }
        }

        /** The texts in [language], or in Russian where `core` has none in it. */
        fun forLanguage(language: String): SignInTexts =
            byLanguage[language] ?: byLanguage.getValue(FALLBACK_LANGUAGE)
    }
}
