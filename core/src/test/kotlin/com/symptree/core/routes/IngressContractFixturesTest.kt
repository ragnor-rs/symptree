package com.symptree.core.routes

import com.symptree.core.plugins.WireJson
import com.symptree.core.symptomizer.ClinicAction
import com.symptree.core.symptomizer.Urgency
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Keeps the golden ingress fixtures under `contracts/ingress/outcomes/` equal to
 * what `core` emits (see `contracts/README.md`). One file per outcome variant,
 * each a full response envelope. Every client that mirrors the DTOs by hand
 * decodes these files in its own tests, so a wire change in `core` rewrites a
 * fixture here and breaks the client's build instead of production.
 */
class IngressContractFixturesTest {

    /** The server's own wire settings ([WireJson]), pretty-printed for readable diffs. */
    private val json = Json(WireJson) { prettyPrint = true }

    private val fixturesDir: Path = Path.of(
        System.getProperty("symptree.contracts.dir")
            ?: error("symptree.contracts.dir is not set; run the tests through Gradle"),
    ).resolve("ingress/outcomes")

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `every outcome variant has a sample`() {
        val variants = IngressOutcomeDto.serializer().descriptor
            .getElementDescriptor(1).elementNames.toSet()

        assertEquals(variants, samples.keys)
        samples.forEach { (variant, outcomes) ->
            val emitted = outcomes.map(::wireType).toSet()
            assertEquals(setOf(variant), emitted, "samples filed under $variant")
        }
    }

    @Test
    fun `committed fixtures are what core emits`() {
        Files.createDirectories(fixturesDir)
        val expected = samples.mapKeys { "${it.key}.json" }.mapValues { (_, outcomes) ->
            json.encodeToString(
                IngressResponseDto.serializer(),
                IngressResponseDto(lang = "ru", outcomes = outcomes),
            ) + "\n"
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
                "The ingress wire contract changed. Rewrote ${stale.keys.sorted()} and deleted " +
                    "${orphaned.map { it.name }.sorted()} under $fixturesDir. Review the diff, update " +
                    "every client that mirrors the DTOs, and commit the fixtures.",
            )
        }
    }

    /** The `type` discriminator [outcome] goes out under. */
    private fun wireType(outcome: IngressOutcomeDto): String =
        json.encodeToJsonElement(IngressOutcomeDto.serializer(), outcome)
            .jsonObject.getValue("type").jsonPrimitive.content

    private val options = listOf(
        OptionDto(value = "yes", label = "Да"),
        OptionDto(value = "no", label = "Нет"),
    )

    private fun body(urgency: Urgency) = ConclusionBodyDto(
        urgency = urgency,
        diagnosis = "Головная боль напряжения",
        action = "Запишитесь к неврологу",
        tests = listOf(
            TestItemDto(name = "Общий анализ крови", prep = "Натощак"),
            TestItemDto(name = "МРТ головного мозга"),
        ),
    )

    private val slotAt = Instant.parse("2026-03-02T04:00:00Z")
    private val slotEnd = Instant.parse("2026-03-02T04:30:00Z")

    /** Every variant, every enum token, and both shapes of each optional field. */
    private val samples: Map<String, List<IngressOutcomeDto>> = mapOf(
        "Welcome" to listOf(IngressOutcomeDto.Welcome(goals = GoalKey.entries)),
        "ConsentRequest" to listOf(IngressOutcomeDto.ConsentRequest(clinicName = "Клиника Здоровье")),
        "ConsentRefused" to listOf(IngressOutcomeDto.ConsentRefused),
        "SignedIn" to listOf(IngressOutcomeDto.SignedIn(clinicName = "Клиника Здоровье", signInId = 42)),
        "SignInExpired" to listOf(IngressOutcomeDto.SignInExpired),
        "SignInRevoked" to listOf(IngressOutcomeDto.SignInRevoked),
        "LanguagePicker" to listOf(IngressOutcomeDto.LanguagePicker(allowed = listOf("ru", "en"))),
        "GoalPrompt" to GoalPromptKind.entries.map { IngressOutcomeDto.GoalPrompt(prompt = it) },
        "NextQuestion" to listOf(
            IngressOutcomeDto.NextQuestion(nodeId = "q1", text = "Есть ли температура?", options = options),
        ),
        "Reprompt" to RejectReason.entries.map {
            IngressOutcomeDto.Reprompt(reason = it, text = "Есть ли температура?", options = options)
        } + IngressOutcomeDto.Reprompt(reason = RejectReason.NON_SYMPTOM_INTENT),
        "ButtonOnly" to listOf(
            IngressOutcomeDto.ButtonOnly(nodeId = "q1", text = "Есть ли температура?", options = options),
        ),
        "TreePicker" to listOf(
            IngressOutcomeDto.TreePicker(
                options = listOf(
                    OptionDto(value = "tree:1", label = "Головная боль"),
                    OptionDto(value = "tree:2", label = "Боль в горле"),
                ),
            ),
        ),
        "Conclusion" to ClinicAction.entries.map {
            IngressOutcomeDto.Conclusion(body = body(Urgency.ROUTINE), clinicAction = it)
        } + Urgency.entries.map {
            IngressOutcomeDto.Conclusion(body = body(it), clinicAction = ClinicAction.BOOK_APPOINTMENT)
        },
        "ConfirmSlot" to listOf(
            IngressOutcomeDto.ConfirmSlot(
                body = body(Urgency.URGENT),
                doctorName = "Айгуль Сериковна",
                slotAt = slotAt,
                slotEnd = slotEnd,
                clinicZone = "Asia/Almaty",
            ),
            IngressOutcomeDto.ConfirmSlot(
                doctorName = "Айгуль Сериковна",
                slotAt = slotAt,
                slotEnd = slotEnd,
                clinicZone = "Asia/Almaty",
            ),
        ),
        "NoSlots" to listOf(
            IngressOutcomeDto.NoSlots(body = body(Urgency.URGENT)),
            IngressOutcomeDto.NoSlots(body = body(Urgency.URGENT).copy(tests = emptyList())),
        ),
        "BookingConfirmed" to listOf(
            IngressOutcomeDto.BookingConfirmed(
                doctorName = "Айгуль Сериковна",
                slotAt = slotAt,
                clinicZone = "Asia/Almaty",
            ),
        ),
        "BookingContactClinic" to listOf(IngressOutcomeDto.BookingContactClinic),
        "NoAlgorithmMatch" to listOf(IngressOutcomeDto.NoAlgorithmMatch),
        "LanguageChanged" to listOf(IngressOutcomeDto.LanguageChanged(language = "en")),
        "LanguageNotAllowed" to listOf(IngressOutcomeDto.LanguageNotAllowed(requested = "en")),
    )
}
