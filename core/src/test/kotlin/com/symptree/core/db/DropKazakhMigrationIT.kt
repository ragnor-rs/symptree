package com.symptree.core.db

import com.symptree.core.integration.PostgresTestSupport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Issue #49 — `17-migrate-drop-kk-language.sql` leaves no clinic naming Kazakh:
 * `kk` leaves `allowed_languages`, a `kk` default becomes `ru`, and a clinic that
 * allowed only `kk` ends up allowing `ru`. A clinic that never named `kk` is
 * untouched, and no clinic gains English. A session or a sign-in still in `kk`
 * moves to `ru`.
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

    @Test
    fun `sessions and sign-ins still in kk move to Russian and the rest keep their language`() {
        val clinicId = insertClinic("lang-rows", "ru", listOf("ru", "kk", "en"))
        val sessions = SessionRepo(PostgresTestSupport.database())
        val kkSession = sessions.insertActive(clinicId, "TELEGRAM", "tg-kk", "kk")
        val enSession = sessions.insertActive(clinicId, "TELEGRAM", "tg-en", "en")
        insertSignIn(clinicId, "kk-sign-in", "kk")
        insertSignIn(clinicId, "en-sign-in", "en")

        PostgresTestSupport.applyMigration(migration)

        assertEquals("ru", sessions.findById(kkSession)?.language)
        assertEquals("en", sessions.findById(enSession)?.language)
        assertEquals("ru", signInLanguage("kk-sign-in"))
        assertEquals("en", signInLanguage("en-sign-in"))
    }

    private fun insertSignIn(clinicId: Long, hash: String, language: String) {
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO patient_sign_ins (clinic_id, channel, request_hash, link_hash, language, expires_at) " +
                    "VALUES (?, 'EMAIL', ?, ?, ?, NOW() + INTERVAL '10 minutes')",
            ).use { st ->
                st.setLong(1, clinicId)
                st.setString(2, "req-$hash")
                st.setString(3, "link-$hash")
                st.setString(4, language)
                st.executeUpdate()
            }
        }
    }

    private fun signInLanguage(hash: String): String =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement("SELECT language FROM patient_sign_ins WHERE request_hash = ?").use { st ->
                st.setString(1, "req-$hash")
                st.executeQuery().use { rs ->
                    check(rs.next()) { "no sign-in $hash" }
                    rs.getString(1)
                }
            }
        }

    private fun insertClinic(slug: String, default: String, allowed: List<String>): Long =
        PostgresTestSupport.database().getConnection().use { conn ->
            conn.prepareStatement(
                "INSERT INTO clinics (slug, name, default_language, allowed_languages) VALUES (?, ?, ?, ?) RETURNING id",
            ).use { st ->
                st.setString(1, slug)
                st.setString(2, slug)
                st.setString(3, default)
                st.setArray(4, conn.createArrayOf("text", allowed.toTypedArray()))
                st.executeQuery().use { rs ->
                    check(rs.next()) { "no clinic id returned for $slug" }
                    rs.getLong(1)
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
