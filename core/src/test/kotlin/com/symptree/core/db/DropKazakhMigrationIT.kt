package com.symptree.core.db

import com.symptree.core.integration.PostgresTestSupport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Issue #49 — `17-migrate-drop-kk-language.sql` leaves no clinic naming Kazakh:
 * `kk` leaves `allowed_languages`, a `kk` default becomes `ru`, and a clinic that
 * allowed only `kk` ends up allowing `ru`. A clinic that never named `kk` is
 * untouched, and no clinic gains English.
 *
 * The schema is built up to migration 16, clinics are inserted as they could
 * stand there, and then 17 is applied on top of the data.
 */
class DropKazakhMigrationIT {

    private val migration = "17-migrate-drop-kk-language.sql"

    @BeforeEach
    fun setUp() {
        PostgresTestSupport.freshSchemaBefore(migration)
    }

    @Test
    fun `every clinic naming kk is rewritten to Russian and the rest are left alone`() {
        insertClinic("kk-default", "kk", listOf("ru", "kk"))
        insertClinic("kk-only", "kk", listOf("kk"))
        insertClinic("kk-allowed", "ru", listOf("kk", "ru"))
        insertClinic("ru-en", "en", listOf("ru", "en"))
        insertClinic("kk-en", "kk", listOf("kk", "en"))

        PostgresTestSupport.applyMigration(migration)

        assertEquals("ru" to listOf("ru"), languagesOf("kk-default"))
        assertEquals("ru" to listOf("ru"), languagesOf("kk-only"))
        assertEquals("ru" to listOf("ru"), languagesOf("kk-allowed"))
        assertEquals("en" to listOf("ru", "en"), languagesOf("ru-en"))
        assertEquals("ru" to listOf("ru", "en"), languagesOf("kk-en"))
    }

    private fun insertClinic(slug: String, default: String, allowed: List<String>) {
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO clinics (slug, name, default_language, allowed_languages) VALUES (?, ?, ?, ?)",
            ).use { st ->
                st.setString(1, slug)
                st.setString(2, slug)
                st.setString(3, default)
                st.setArray(4, conn.createArrayOf("text", allowed.toTypedArray()))
                st.executeUpdate()
            }
        }
    }

    private fun languagesOf(slug: String): Pair<String, List<String>> =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT default_language, allowed_languages FROM clinics WHERE slug = ?").use { st ->
                st.setString(1, slug)
                st.executeQuery().use { rs ->
                    check(rs.next()) { "no clinic $slug" }
                    @Suppress("UNCHECKED_CAST")
                    val allowed = (rs.getArray(2).array as Array<String>).toList()
                    rs.getString(1) to allowed
                }
            }
        }
}
