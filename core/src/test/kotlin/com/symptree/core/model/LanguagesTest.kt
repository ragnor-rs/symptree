package com.symptree.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

/** Issue #49 — the platform offers ru and en, and Russian is the fallback, not English. */
class LanguagesTest {

    private val both = linkedMapOf("en" to "Does it hurt now?", "ru" to "Болит сейчас?")

    @Test
    fun `the platform offers exactly ru and en`() {
        assertEquals(setOf("ru", "en"), Languages.SUPPORTED)
    }

    @Test
    fun `text in the session language is read as is`() {
        assertEquals("Does it hurt now?", Languages.pick(both, "en"))
        assertEquals("Болит сейчас?", Languages.pick(both, "ru"))
    }

    @Test
    fun `a language with no text reads Russian even where English is first`() {
        assertEquals("Болит сейчас?", Languages.pick(both, "kk"))
    }

    @Test
    fun `text with neither the language nor Russian reads whatever it carries, else nothing`() {
        assertEquals("Tut es weh?", Languages.pick(mapOf("de" to "Tut es weh?"), "en"))
        assertEquals("", Languages.pick(emptyMap(), "en"))
    }
}
