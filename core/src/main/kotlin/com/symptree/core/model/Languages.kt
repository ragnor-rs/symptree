package com.symptree.core.model

/**
 * The languages the platform offers, and the one it falls back to (issue #49).
 *
 * The single place `core` states them: a clinic's `allowed_languages` must be a subset of
 * [SUPPORTED], every shipped algorithm must carry text in each of them, and text missing in a
 * session's language is read in [FALLBACK]. Each frontend states its own catalogue's set.
 */
object Languages {
    const val FALLBACK = "ru"

    val SUPPORTED: Set<String> = setOf(FALLBACK, "en")

    /** [texts] in [lang], else in [FALLBACK], else in whatever language it carries, else empty. */
    fun pick(texts: Map<String, String>, lang: String): String =
        texts[lang] ?: texts[FALLBACK] ?: texts.values.firstOrNull() ?: ""
}
