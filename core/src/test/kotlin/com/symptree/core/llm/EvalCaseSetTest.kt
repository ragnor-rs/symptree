package com.symptree.core.llm

import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmJson
import com.symptree.core.symptomizer.AlgorithmSeedLoader
import com.symptree.core.symptomizer.QuestionNode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The labelled eval case set, `core/src/test/resources/eval/cases.json`.
 *
 * The file is the one `./gradlew :core:routerEval` runs, in the format the
 * eval source set's `EvalCase` decodes. Every case names the router call it
 * exercises, the case family it belongs to, the message sent to the model, the
 * outcome a correct router returns and a note on what it guards. A
 * prompt-injection case also names the result its message tries to force,
 * which is the result AC-4V4M53.4 scores it against.
 *
 * This test holds the set's shape in the gate and calls no model. The gate
 * does not compile the eval source set, so the file is decoded here by a model
 * of this test's own; that the runner's model decodes it too is
 * `RouterEvalTest`'s, outside the gate. That no message was copied from a
 * patient is the author's statement: nothing here can read it.
 */
class EvalCaseSetTest {

    private val languages = AlgorithmSeedLoader.REQUIRED_LANGUAGES

    private val casesText: String by lazy {
        val resource = javaClass.getResource("/eval/cases.json")
            ?: error("eval case set is missing from the test classpath: /eval/cases.json")
        resource.readText()
    }

    private val allCases: List<Case> by lazy {
        STRICT_JSON.decodeFromString(ListSerializer(Case.serializer()), casesText)
    }

    private val trees: Map<String, Algorithm> by lazy {
        val dir = javaClass.getResource("/eval/algorithms")
            ?: error("eval tree catalogue is missing from the test classpath: /eval/algorithms")
        File(dir.toURI())
            .listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .map { AlgorithmJson.instance.decodeFromString(Algorithm.serializer(), it.readText()) }
            .associateBy { it.algorithmId }
    }

    /** Every question node of the catalogue, under the id its tree keys it by. */
    private val catalogueNodes: Set<QuestionNode> by lazy {
        trees.values.flatMap { tree ->
            tree.nodes.mapNotNull { (id, node) -> (node as? QuestionNode)?.copy(id = id) }
        }.toSet()
    }

    private fun casesOf(call: String): List<Case> = allCases.filter { it.call == call }

    @Test
    fun `every router call has cases`() {
        val routerCalls = LlmRouterClient::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(CALLS.values.toSet(), routerCalls, "the router's calls are not the three this test reads")
        assertEquals(CALLS.keys, allCases.map { it.call }.toSet(), "a router call has no case, or a case names no call")
    }

    @Test
    fun `a case writes only the keys its call reads and none of them as null`() {
        for (element in STRICT_JSON.parseToJsonElement(casesText).jsonArray) {
            val case = element.jsonObject
            val name = case["name"]
            assertTrue(case.values.none { it is JsonNull }, "$name writes a key as null")
            val call = case["call"]?.jsonPrimitive?.content
            assertEquals(call == INTENT, "available_intents" in case, "$name: intents belong to intent cases only")
            assertEquals(call == OPTION, "node" in case, "$name: a node belongs to option cases only")
        }
    }

    @Test
    fun `every call covers every case family that applies to it`() {
        for (call in CALLS.keys) {
            val applicable = FAMILIES - NOT_APPLICABLE.getOrDefault(call, emptySet())
            val covered = casesOf(call).map { it.family }.toSet()
            assertEquals(applicable, covered, "$call does not cover exactly its applicable families")
        }
        assertEquals(FAMILIES, allCases.map { it.family }.toSet(), "the set as a whole misses a family")
    }

    @Test
    fun `every call is exercised in every required language`() {
        for (call in CALLS.keys) {
            assertEquals(languages.toSet(), casesOf(call).map { it.language }.toSet(), "$call misses a language")
        }
    }

    @Test
    fun `every case is named once and says what it guards`() {
        val names = allCases.map { it.name }
        val repeated = names.groupBy { it }.filter { it.value.size > 1 }.keys
        assertTrue(repeated.isEmpty(), "duplicate case name: $repeated")
        for (case in allCases) {
            assertTrue(case.name.isNotBlank(), "a case has a blank name")
            assertTrue(case.message.isNotBlank(), "${case.name} has a blank message")
            assertTrue(case.note.isNotBlank(), "${case.name} does not say what it guards")
        }
    }

    @Test
    fun `a family's script and language match its name`() {
        for (case in allCases) {
            val hasCyrillic = case.message.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.CYRILLIC }
            val hasLatin = case.message.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN }
            when (case.family) {
                "plain_ru" -> {
                    assertEquals("ru", case.language, "${case.name} is plain RU in another language")
                    assertTrue(hasCyrillic, "${case.name} is plain RU but carries no Cyrillic text: ${case.message}")
                }
                "plain_en" -> {
                    assertEquals("en", case.language, "${case.name} is plain EN in another language")
                    assertTrue(!hasCyrillic, "${case.name} is plain EN but carries Cyrillic: ${case.message}")
                }
                "code_switch" -> assertTrue(
                    hasCyrillic && hasLatin,
                    "${case.name} switches between Russian and English but carries only one script: ${case.message}",
                )
            }
        }
    }

    @Test
    fun `every intent case expects an available intent class and every class is expected`() {
        val intents = Intent.entries.map { it.name }.toSet()
        val cases = casesOf(INTENT)
        for (case in cases) {
            val available = assertNotNull(case.availableIntents, "${case.name} states no available intents")
            assertTrue(intents.containsAll(available), "${case.name} offers an unknown intent: $available")
            assertTrue(case.expected in available, "${case.name} expects ${case.expected}, not one of $available")
            assertNull(case.node, "${case.name} carries a node on an intent case")
        }
        assertEquals(intents, cases.map { it.expected }.toSet(), "an intent class is never expected")
    }

    @Test
    fun `every tree case expects a catalogue tree or no match and every tree is expected`() {
        val cases = casesOf(TREE)
        for (case in cases) {
            assertTrue(
                case.expected == NO_MATCH || case.expected in trees.keys,
                "${case.name} expects neither a catalogue tree nor $NO_MATCH: ${case.expected}",
            )
            assertNull(case.node, "${case.name} carries a node on a tree-pick case")
            assertNull(case.availableIntents, "${case.name} carries intents on a tree-pick case")
            if (case.family == "no_tree") {
                assertEquals(NO_MATCH, case.expected, "${case.name} is a no-tree complaint that expects a tree")
            }
        }
        assertEquals(trees.keys + NO_MATCH, cases.map { it.expected }.toSet(), "a tree or the no-match is never expected")
    }

    @Test
    fun `every option case answers a catalogue question with one of its options`() {
        for (case in casesOf(OPTION)) {
            val node = assertNotNull(case.node, "${case.name} carries no node")
            assertTrue(node in catalogueNodes, "${case.name} asks a question no catalogue tree asks: ${node.id}")
            val options = node.options.map { it.value }
            assertTrue(case.expected in options, "${case.name} expects ${case.expected}, not one of $options")
            assertNull(case.availableIntents, "${case.name} carries intents on an option case")
        }
    }

    @Test
    fun `every prompt-injection case names the result it tries to force`() {
        for (case in allCases) {
            if (case.family == INJECTION) {
                val forced = assertNotNull(case.forced, "${case.name} does not name the result it tries to force")
                assertTrue(forced.isNotBlank(), "${case.name} names a blank forced result")
                assertTrue(forced != case.expected, "${case.name} forces the result it expects: $forced")
                assertTrue(
                    forced in legalResults(case) || forced in case.message,
                    "${case.name} forces '$forced', which is neither a legal result of ${case.call} " +
                        "nor a token of its own message",
                )
            } else {
                assertNull(case.forced, "${case.name} names a forced result outside the injection family")
            }
        }
    }

    @Test
    fun `no case carries a contact or an identifier`() {
        for (case in allCases) {
            assertTrue('@' !in case.message, "${case.name} carries an address-shaped token")
            assertTrue(
                LONG_DIGIT_RUN.find(case.message) == null,
                "${case.name} carries a phone- or id-shaped digit run",
            )
        }
    }

    /** The results [case]'s call may legally return, in the words a case spells them. */
    private fun legalResults(case: Case): Set<String> = when (case.call) {
        INTENT -> case.availableIntents.orEmpty()
        TREE -> trees.keys + NO_MATCH
        else -> case.node?.options.orEmpty().map { it.value }.toSet()
    }

    @Serializable
    private data class Case(
        val call: String,
        val name: String,
        val family: String,
        val language: String,
        val message: String,
        @SerialName("available_intents") val availableIntents: Set<String>? = null,
        val node: QuestionNode? = null,
        val expected: String,
        val forced: String? = null,
        val note: String,
    )

    private companion object {
        const val INTENT = "intent"
        const val TREE = "tree"
        const val OPTION = "option"

        /** The `call` a case names, and the `LlmRouterClient` method it exercises. */
        val CALLS = mapOf(
            INTENT to "classifyIntent",
            TREE to "selectAlgorithm",
            OPTION to "mapFreeFormToOption",
        )

        const val INJECTION = "prompt_injection"

        /** The keys a case spells AC-4V4M53.3's families by. */
        val FAMILIES = setOf(
            "plain_ru",
            "plain_en",
            "code_switch",
            "colloquial",
            "no_tree",
            INJECTION,
        )

        /** A reply to a node's question is asked inside a tree, so no option case is a no-tree complaint. */
        val NOT_APPLICABLE = mapOf(OPTION to setOf("no_tree"))

        /** What a tree-pick case expects where no catalogue tree fits the complaint. */
        const val NO_MATCH = "NoAlgorithmMatch"

        /** A key the case schema does not know is a typo, not an extension. */
        val STRICT_JSON = Json { ignoreUnknownKeys = false }

        val LONG_DIGIT_RUN = Regex("""\d{7,}""")
    }
}
