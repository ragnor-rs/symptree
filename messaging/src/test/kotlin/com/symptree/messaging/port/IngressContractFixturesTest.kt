package com.symptree.messaging.port

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.test.assertEquals

/**
 * Decodes the golden ingress fixtures `core` emits (`contracts/README.md`) into
 * this module's hand-written mirror. The decode is strict and the result is
 * re-encoded and compared, so a field `core` adds, removes or renames fails here
 * even when the mirror would have tolerated it at runtime.
 */
class IngressContractFixturesTest {

    /** Strict on purpose: the production client ignores unknown keys, this test must not. */
    private val json = Json { encodeDefaults = true }

    private val fixtures: List<Path> = Path.of(
        System.getProperty("symptree.contracts.dir")
            ?: error("symptree.contracts.dir is not set; run the tests through Gradle"),
    ).resolve("ingress/outcomes").listDirectoryEntries("*.json").sortedBy { it.name }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `there is one fixture per mirrored outcome variant`() {
        val variants = IngressOutcome.serializer().descriptor
            .getElementDescriptor(1).elementNames.toSet()

        assertEquals(variants, fixtures.map { it.nameWithoutExtension }.toSet())
    }

    @Test
    fun `every fixture decodes into the mirror and encodes back unchanged`() {
        fixtures.forEach { fixture ->
            val wire = json.parseToJsonElement(fixture.readText())

            val decoded = json.decodeFromJsonElement(IngressResponse.serializer(), wire)

            assertEquals(wire, json.encodeToJsonElement(IngressResponse.serializer(), decoded), fixture.name)
        }
    }
}
