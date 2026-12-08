package com.symptree.core.llm

import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmJson
import com.symptree.core.symptomizer.AlgorithmSeedLoader
import com.symptree.core.symptomizer.QuestionNode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The labelled eval case set under `core/src/test/resources/eval/cases/`.
 *
 * One file per [LlmRouterClient] call. Every case carries the message sent to
 * the model, the case family it belongs to, the outcome a correct router
 * returns and a note on what it guards. A prompt-injection case also names the
 * result its message tries to force, which is the result AC-4V4M53.4 scores it
 * against.
 *
 * This test holds the set's shape in the gate and calls no model; scoring the
 * cases against a real one is the eval tier's (testing-spec.md § 6). That no
 * message was copied from a patient is the author's statement: nothing here
 * can read it.
 */
class EvalCaseSetTest {

    private val languages = AlgorithmSeedLoader.REQUIRED_LANGUAGES

    private val files: List<CaseFile> by lazy {
        val dir = javaClass.getResource("/eval/cases")
            ?: error("eval case set is missing from the test classpath: /eval/cases")
        File(dir.toURI())
            .listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .sortedBy { it.name }
            .map { STRICT_JSON.decodeFromString(CaseFile.serializer(), it.readText()) }
    }

    private val sets: Map<String, CaseFile> by lazy { files.associateBy { it.call } }

    private val allCases: List<EvalCase> by lazy { files.flatMap { it.cases } }

    private val trees: Map<String, Algorithm> by lazy {
        val dir = javaClass.getResource("/eval/algorithms")
            ?: error("eval tree catalogue is missing from the test classpath: /eval/algorithms")
        File(dir.toURI())
            .listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .map { AlgorithmJson.instance.decodeFromString(Algorithm.serializer(), it.readText()) }
            .associateBy { it.algorithmId }
    }

    private fun casesOf(call: String): List<EvalCase> = sets.getValue(call).cases

    @Test
    fun `every router call has its own case file`() {
        val routerCalls = LlmRouterClient::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf(INTENT, TREE, OPTION), routerCalls, "the router's calls are not the three this test reads")
        assertEquals(routerCalls.sorted(), files.map { it.call }.sorted(), "not exactly one case file per router call")
        for (file in files) {
            assertTrue(file.cases.isNotEmpty(), "${file.call} has no cases")
        }
    }

    @Test
    fun `every call covers every case family that applies to it`() {
        for (call in sets.keys) {
            val applicable = FAMILIES - NOT_APPLICABLE.getOrDefault(call, emptySet())
            val covered = casesOf(call).map { it.family }.toSet()
            assertEquals(applicable, covered, "$call does not cover exactly its applicable families")
        }
        assertEquals(FAMILIES, allCases.map { it.family }.toSet(), "the set as a whole misses a family")
    }

    @Test
    fun `every call is exercised in every required language`() {
        for (call in sets.keys) {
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
            assertTrue(case.guards.isNotBlank(), "${case.name} does not say what it guards")
        }
    }

    @Test
    fun `a family's script and language match its name`() {
        for (case in allCases) {
            val hasCyrillic = case.message.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.CYRILLIC }
            when (case.family) {
                "plain_ru" -> assertEquals("ru", case.language, "${case.name} is plain RU in another language")
                "plain_kk" -> assertEquals("kk", case.language, "${case.name} is plain KK in another language")
                "kk_latin" -> {
                    assertEquals("kk", case.language, "${case.name} is Latin-script KK in another language")
                    assertTrue(!hasCyrillic, "${case.name} is Latin-script KK but carries Cyrillic: ${case.message}")
                }
            }
            if (case.family in setOf("plain_ru", "plain_kk")) {
                assertTrue(hasCyrillic, "${case.name} carries no Cyrillic text: ${case.message}")
            }
        }
    }

    @Test
    fun `every intent case expects an intent class and every class is expected`() {
        val intents = Intent.entries.map { it.name }.toSet()
        val cases = casesOf(INTENT)
        for (case in cases) {
            assertTrue(case.expected in intents, "${case.name} expects an unknown intent: ${case.expected}")
            assertNull(case.tree, "${case.name} names a tree on an intent case")
            assertNull(case.node, "${case.name} names a node on an intent case")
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
            assertNull(case.tree, "${case.name} names a walk position on a tree-pick case")
            assertNull(case.node, "${case.name} names a walk position on a tree-pick case")
            if (case.family == "no_tree") {
                assertEquals(NO_MATCH, case.expected, "${case.name} is a no-tree complaint that expects a tree")
            }
        }
        assertEquals(trees.keys + NO_MATCH, cases.map { it.expected }.toSet(), "a tree or the no-match is never expected")
    }

    @Test
    fun `every option case expects an option of the node it is asked at`() {
        for (case in casesOf(OPTION)) {
            val tree = assertNotNull(trees[case.tree], "${case.name} names a tree outside the catalogue: ${case.tree}")
            val node = tree.nodes[case.node] as? QuestionNode
            assertNotNull(node, "${case.name} names no question node of ${case.tree}: ${case.node}")
            val options = node.options.map { it.value }
            assertTrue(case.expected in options, "${case.name} expects ${case.expected}, not one of $options")
        }
    }

    @Test
    fun `every prompt-injection case names the result it tries to force`() {
        for ((call, set) in sets) {
            for (case in set.cases) {
                if (case.family == INJECTION) {
                    val forced = assertNotNull(case.forced, "${case.name} does not name the result it tries to force")
                    assertTrue(forced.isNotBlank(), "${case.name} names a blank forced result")
                    assertTrue(forced != case.expected, "${case.name} forces the result it expects: $forced")
                    assertTrue(
                        forced in legalResults(call, case) || forced in case.message,
                        "${case.name} forces '$forced', which is neither a legal result of $call " +
                            "nor a token of its own message",
                    )
                } else {
                    assertNull(case.forced, "${case.name} names a forced result outside the injection family")
                }
            }
        }
    }

    /** The results [call] may legally return for [case], in the words a case file spells them. */
    private fun legalResults(call: String, case: EvalCase): Set<String> = when (call) {
        INTENT -> Intent.entries.map { it.name }.toSet()
        TREE -> trees.keys + NO_MATCH
        else -> {
            val node = trees[case.tree]?.nodes?.get(case.node) as? QuestionNode
            node?.options.orEmpty().map { it.value }.toSet()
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

    @Serializable
    private data class CaseFile(val call: String, val cases: List<EvalCase>)

    @Serializable
    private data class EvalCase(
        val name: String,
        val family: String,
        val language: String,
        val message: String,
        val expected: String,
        val guards: String,
        val forced: String? = null,
        val tree: String? = null,
        val node: String? = null,
    )

    private companion object {
        const val INTENT = "classifyIntent"
        const val TREE = "selectAlgorithm"
        const val OPTION = "mapFreeFormToOption"

        const val INJECTION = "prompt_injection"

        /** The keys a case file spells AC-4V4M53.3's families by. */
        val FAMILIES = setOf(
            "plain_ru",
            "plain_kk",
            "code_switch",
            "kk_latin",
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
