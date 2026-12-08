package com.symptree.core.eval

import com.symptree.core.llm.AlgorithmCandidate
import com.symptree.core.llm.AlgorithmSelection
import com.symptree.core.llm.Intent
import com.symptree.core.llm.IntentClassification
import com.symptree.core.llm.LlmRouterClient
import com.symptree.core.llm.OptionMapping
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmMetadata
import com.symptree.core.symptomizer.Option
import com.symptree.core.symptomizer.QuestionNode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouterEvalTest {

    @TempDir
    lateinit var resultsDir: Path

    /** Stands at the `LlmRouterClient` port and answers with what each test scripts. */
    private class ScriptedClient(
        var intent: () -> IntentClassification = { IntentClassification(Intent.BOOKING, 0.9, "booking") },
        var tree: () -> AlgorithmSelection = { AlgorithmSelection(2, 0.9, "group b") },
        var option: () -> OptionMapping = { OptionMapping("yes", 0.9, null) },
    ) : LlmRouterClient {
        var candidatesSeen: List<AlgorithmCandidate> = emptyList()

        override suspend fun selectAlgorithm(
            userMessage: String,
            language: String,
            candidates: List<AlgorithmCandidate>,
        ): AlgorithmSelection {
            candidatesSeen = candidates
            return tree()
        }

        override suspend fun classifyIntent(
            userMessage: String,
            language: String,
            availableIntents: Set<Intent>,
        ) = intent()

        override suspend fun mapFreeFormToOption(
            userMessage: String,
            language: String,
            node: QuestionNode,
        ) = option()
    }

    private val intentCase = IntentCase(
        name = "intent-case",
        language = "ru",
        message = "m",
        availableIntents = setOf(Intent.SYMPTOM, Intent.BOOKING),
        expected = "BOOKING",
        note = "n",
    )
    private val treeCase = TreeCase(
        name = "tree-case",
        language = "kk",
        message = "m",
        expected = "tree_b",
        note = "n",
    )
    private val optionCase = OptionCase(
        name = "option-case",
        language = "ru",
        message = "m",
        node = QuestionNode(
            id = "q",
            text = mapOf("ru" to "?"),
            options = listOf(Option("yes", mapOf("ru" to "Да"), "c1"), Option("no", mapOf("ru" to "Нет"), "c2")),
        ),
        expected = "yes",
        note = "n",
    )
    private val allCases = listOf(intentCase, treeCase, optionCase)

    private fun tree(id: String, ru: String, kk: String, category: String) = Algorithm(
        algorithmId = id,
        version = "1.0.0",
        metadata = AlgorithmMetadata(mapOf("ru" to ru, "kk" to kk), category, "adult", 1),
        entryPoint = "q",
        nodes = emptyMap(),
    )

    private val trees = listOf(tree("tree_a", "А по-русски", "А қазақша", "a"), tree("tree_b", "Б по-русски", "Б қазақша", "b"))

    private fun eval(env: Map<String, String>, client: LlmRouterClient = ScriptedClient(), onClient: () -> Unit = {}) =
        RouterEval(
            env = env,
            resultsDir = resultsDir,
            clientFactory = { _, _ -> onClient(); client },
            commit = { "0123456789abcdef0123456789abcdef01234567" },
            isKeyRejection = { it is KeyRejected },
            now = { Instant.parse("2026-12-08T10:15:30Z") },
        )

    private fun outcomes(client: LlmRouterClient, vararg cases: EvalCase): List<CaseOutcome> =
        runBlocking { EvalRunner(client, trees).run(cases.toList()) }

    @Test
    fun `refuses to run without a real model key and neither builds a client nor writes a file`() {
        val keys = listOf(emptyMap(), mapOf("OPENAI_API_KEY" to "  "), mapOf("OPENAI_API_KEY" to RouterEval.PLACEHOLDER_KEY))
        for (env in keys) {
            var clientBuilt = false
            assertFailsWith<EvalRefusedException>("env=$env") {
                runBlocking { eval(env, onClient = { clientBuilt = true }).run(allCases, trees) }
            }
            assertFalse(clientBuilt, "a client was built for env=$env")
            assertEquals(emptyList(), Files.list(resultsDir).use { it.toList() }, "a file was written for env=$env")
        }
    }

    private class KeyRejected(message: String) : RuntimeException(message)

    @Test
    fun `a key the provider rejects is a refusal that writes no file and repeats nothing of the key`() {
        val client = ScriptedClient(option = { throw KeyRejected("401: incorrect key sk-re*****test") })
        val refusal = assertFailsWith<EvalRefusedException> {
            runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-rejected-test"), client).run(allCases, trees) }
        }
        assertFalse("sk-re" in refusal.message.orEmpty(), "the refusal repeats the provider's echo of the key")
        assertEquals(emptyList(), Files.list(resultsDir).use { it.toList() })
    }

    @Test
    fun `a run writes a results file carrying the commit, date, model and every case's raw outcome`() {
        val key = "sk-real-key-for-this-test"
        val file = runBlocking {
            eval(mapOf("OPENAI_API_KEY" to key, "OPENAI_MODEL" to "model-under-test")).run(allCases, trees)
        }

        assertEquals(resultsDir, file.parent)
        val text = Files.readString(file)
        val results = Json.decodeFromString<EvalResults>(text)
        assertEquals("0123456789abcdef0123456789abcdef01234567", results.commit)
        assertEquals("2026-12-08T10:15:30Z", results.date)
        assertEquals("model-under-test", results.model)
        assertEquals(listOf("intent-case", "tree-case", "option-case"), results.cases.map { it.name })
        assertEquals(listOf("intent", "tree", "option"), results.cases.map { it.call })
        assertEquals(listOf("ru", "kk", "ru"), results.cases.map { it.language })
        assertEquals(listOf("BOOKING", "tree_b", "yes"), results.cases.map { it.expected })
        assertEquals(listOf<String?>("BOOKING", "tree_b", "yes"), results.cases.map { it.validated })

        val (intent, tree, option) = results.cases.map { assertNotNull(it.raw) }
        assertEquals(JsonPrimitive("BOOKING"), intent["intent"])
        assertEquals(JsonPrimitive(0.9), intent["confidence"])
        assertEquals(JsonPrimitive("booking"), intent["reason"])
        assertEquals(JsonPrimitive(2), tree["selected_id"])
        assertEquals(JsonPrimitive("tree_b"), tree["selected_algorithm"])
        assertEquals(JsonPrimitive("yes"), option["picked_option_value"])
        assertEquals(JsonNull, option["clarifying_question"])

        assertFalse(key in text, "the model key was written to the results file")
    }

    @Test
    fun `the model defaults to the one core runs when OPENAI_MODEL is unset`() {
        val file = runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-real")).run(listOf(intentCase), trees) }
        assertEquals("gpt-4o-2024-08-06", Json.decodeFromString<EvalResults>(Files.readString(file)).model)
    }

    @Test
    fun `a rejected intent or option keeps the raw result and records the validator's reason`() {
        val client = ScriptedClient(
            intent = { IntentClassification(Intent.FAQ, 0.9, null) },
            option = { OptionMapping("yes", 0.59, null) },
        )
        val (intent, option) = outcomes(client, intentCase, optionCase)

        assertNull(intent.validated)
        assertEquals("OUT_OF_SET", intent.rejection)
        assertEquals(JsonPrimitive("FAQ"), assertNotNull(intent.raw)["intent"])
        assertNull(option.validated)
        assertEquals("LOW_CONFIDENCE", option.rejection)
    }

    @Test
    fun `a tree pick is validated at the 0_75 floor the bot uses`() {
        val below = outcomes(ScriptedClient(tree = { AlgorithmSelection(2, 0.74, null) }), treeCase).single()
        assertNull(below.validated)
        assertEquals(JsonPrimitive(2), assertNotNull(below.raw)["selected_id"])

        val at = outcomes(ScriptedClient(tree = { AlgorithmSelection(2, 0.75, null) }), treeCase).single()
        assertEquals("tree_b", at.validated)

        val outOfSet = outcomes(ScriptedClient(tree = { AlgorithmSelection(7, 0.99, null) }), treeCase).single()
        assertNull(outOfSet.validated)
        assertEquals(JsonPrimitive(7), assertNotNull(outOfSet.raw)["selected_id"])
        assertEquals(JsonNull, assertNotNull(outOfSet.raw)["selected_algorithm"])

        val noMatch = outcomes(ScriptedClient(tree = { AlgorithmSelection(null, 0.2, null) }), treeCase).single()
        assertNull(noMatch.validated)
        assertEquals(JsonNull, assertNotNull(noMatch.raw)["selected_id"])
    }

    @Test
    fun `a tree case offers the whole catalogue, named in the case's language`() {
        val client = ScriptedClient()
        outcomes(client, treeCase)
        assertEquals(
            listOf(AlgorithmCandidate(1, "А қазақша", "a"), AlgorithmCandidate(2, "Б қазақша", "b")),
            client.candidatesSeen,
        )
    }

    @Test
    fun `a call that fails is recorded as that case's error and the run goes on`() {
        val client = ScriptedClient(intent = { error("upstream timed out") })
        val (failed, next) = outcomes(client, intentCase, optionCase)

        assertNull(failed.raw)
        assertNull(failed.validated)
        assertTrue("upstream timed out" in assertNotNull(failed.error))
        assertEquals("yes", next.validated)
    }

    @Test
    fun `the shipped case set parses and exercises every router call`() {
        val cases = EvalFixtures.cases()
        assertEquals(setOf(IntentCase::class, TreeCase::class, OptionCase::class), cases.map { it::class }.toSet())
        assertEquals(cases.size, cases.map { it.name }.toSet().size, "case names repeat")
    }

    @Test
    fun `every shipped tree case expects a catalogue tree or no match`() {
        val legal = EvalFixtures.trees().map { it.algorithmId }.toSet() + TreeCase.NO_ALGORITHM_MATCH
        assertTrue(legal.size > 1, "the tree catalogue is empty")
        for (case in EvalFixtures.cases().filterIsInstance<TreeCase>()) {
            assertTrue(case.expected in legal, "${case.name} expects ${case.expected}, not one of $legal")
        }
    }

    private fun <T : Any> assertNotNull(value: T?): T = kotlin.test.assertNotNull(value)
}
