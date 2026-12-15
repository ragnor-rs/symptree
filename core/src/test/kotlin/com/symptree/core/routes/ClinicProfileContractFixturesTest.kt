package com.symptree.core.routes

import com.symptree.core.model.ClinicBranding
import com.symptree.core.model.ClinicProfile
import com.symptree.core.plugins.WireJson
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.fail

/**
 * Keeps the golden public-profile fixtures under `contracts/clinic-profile/`
 * equal to what `GET /api/v1/clinics/{slug}/profile` emits (issue #18, see
 * `contracts/README.md`). One file per shape worth decoding: every branding
 * field set, and every optional field at its default.
 */
class ClinicProfileContractFixturesTest {

    /** The server's own wire settings ([WireJson]), pretty-printed for readable diffs. */
    private val json = Json(WireJson) { prettyPrint = true }

    private val fixturesDir: Path = Path.of(
        System.getProperty("symptree.contracts.dir")
            ?: error("symptree.contracts.dir is not set; run the tests through Gradle"),
    ).resolve("clinic-profile")

    private val samples: Map<String, ClinicProfile> = mapOf(
        "branded" to ClinicProfile(
            slug = "demo-clinic",
            name = "Demo Clinic",
            branding = ClinicBranding(
                primaryColor = "#0A6EBD",
                accentColor = "#F2A900",
                logoUrl = "https://cdn.example.com/demo-clinic/logo.png",
            ),
            defaultLanguage = "ru",
            allowedLanguages = listOf("ru", "en"),
            timezone = "Asia/Almaty",
            telegramBot = "demo_clinic_bot",
        ),
        "unbranded" to ClinicProfile(
            slug = "plain-clinic",
            name = "Plain Clinic",
            branding = ClinicBranding(),
            defaultLanguage = "en",
            allowedLanguages = listOf("en"),
            timezone = "UTC",
        ),
    )

    @Test
    fun `committed fixtures are what core emits`() {
        Files.createDirectories(fixturesDir)
        val expected = samples.entries.associate { (name, profile) ->
            "$name.json" to json.encodeToString(ClinicProfile.serializer(), profile) + "\n"
        }

        val stale = expected.filter { (file, text) ->
            val path = fixturesDir.resolve(file)
            !path.exists() || path.readText() != text
        }
        val orphaned = fixturesDir.listDirectoryEntries("*.json").filter { it.name !in expected }

        stale.forEach { (file, text) -> fixturesDir.resolve(file).writeText(text) }
        orphaned.forEach { it.deleteExisting() }

        if (stale.isNotEmpty() || orphaned.isNotEmpty()) {
            fail(
                "The clinic profile wire contract changed. Rewrote ${stale.keys.sorted()} and deleted " +
                    "${orphaned.map { it.name }.sorted()} under $fixturesDir. Review the diff, update " +
                    "every client that mirrors ClinicProfile, and commit the fixtures.",
            )
        }
    }
}
