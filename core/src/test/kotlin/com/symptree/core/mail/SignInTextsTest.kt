package com.symptree.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Issue #35 — the sign-in email and page texts load from their resource, whole, in every language. */
class SignInTextsTest {

    @Test
    fun `ru and en each name the clinic and the mail carries the link`() {
        for (lang in listOf("ru", "en")) {
            val t = SignInTexts.forLanguage(lang)
            assertTrue("{clinic}" in t.mailSubject, "$lang subject names the clinic")
            assertTrue("{clinic}" in t.mailBody && "{link}" in t.mailBody, "$lang body names the clinic and the link")
            assertTrue("{minutes}" in t.mailBody, "$lang body takes the link's life from the service, never restates it")
            assertTrue(t.mailBody.none { it.isDigit() }, "$lang body carries no number of its own")
            assertTrue("{clinic}" in t.pageConfirm, "$lang page names the clinic")
            for (field in listOf(t.pageTitle, t.pageButton, t.pageDone, t.pageExpired)) {
                assertTrue(field.isNotBlank(), "$lang has every page text")
            }
        }
    }

    @Test
    fun `a language with no texts falls back to Russian`() {
        assertEquals(SignInTexts.forLanguage("ru"), SignInTexts.forLanguage("uz"))
    }

    @Test
    fun `kk has no texts of its own and gets Russian`() {
        assertEquals(SignInTexts.forLanguage("ru"), SignInTexts.forLanguage("kk"))
    }
}
