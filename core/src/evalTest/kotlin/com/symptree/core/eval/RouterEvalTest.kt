package com.symptree.core.eval

import com.symptree.core.config.CoreConfig
import com.symptree.core.llm.AlgorithmCandidate
import com.symptree.core.llm.AlgorithmSelection
import com.symptree.core.llm.Intent
import com.symptree.core.llm.IntentClassification
import com.symptree.core.llm.LlmRouterClient
import com.symptree.core.llm.OpenAiLlmRouterClient
import com.symptree.core.llm.OptionMapping
import com.symptree.core.llm.TokenUsage
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmMetadata
import com.symptree.core.symptomizer.Option
import com.symptree.core.symptomizer.QuestionNode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.io.TempDir
import java.io.File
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
        family = "plain_ru",
        language = "ru",
        message = "m",
        availableIntents = setOf(Intent.SYMPTOM, Intent.BOOKING),
        expected = "BOOKING",
        note = "n",
    )
    private val treeCase = TreeCase(
        name = "tree-case",
        family = "plain_en",
        language = "en",
        message = "m",
        expected = "tree_b",
        note = "n",
    )
    private val optionCase = OptionCase(
        name = "option-case",
        family = "plain_ru",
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

    private fun tree(id: String, ru: String, en: String, category: String) = Algorithm(
        algorithmId = id,
        version = "1.0.0",
        metadata = AlgorithmMetadata(mapOf("ru" to ru, "en" to en), category, "adult", 1),
        entryPoint = "q",
        nodes = emptyMap(),
    )

    private val trees = listOf(tree("tree_a", "А по-русски", "A in English", "a"), tree("tree_b", "Б по-русски", "B in English", "b"))

    /** Holds the history file and the page the latest record is shown in, apart from [resultsDir]. */
    @TempDir
    lateinit var workDir: Path

    private val historyFile: Path get() = workDir.resolve("history.jsonl")

    private val page: Path
        get() = workDir.resolve("router-eval.md").also {
            if (Files.notExists(it)) {
                Files.writeString(it, "# Project\n\n${EvalReport.BLOCK_START}\nno run yet\n${EvalReport.BLOCK_END}\n\n## After\n")
            }
        }

    /** What the client under test reports its token usage to; set when the client is built. */
    private var reportUsage: (TokenUsage) -> Unit = {}

    private fun eval(
        env: Map<String, String>,
        client: LlmRouterClient = ScriptedClient(),
        now: String = "2026-12-08T10:15:30Z",
        prices: (String) -> TokenPrices? = { null },
        onClient: () -> Unit = {},
    ) =
        RouterEval(
            env = env,
            resultsDir = resultsDir,
            historyFile = historyFile,
            page = page,
            clientFactory = { apiKey, model, onUsage ->
                clientsBuilt += apiKey to model
                reportUsage = onUsage
                onClient()
                client
            },
            commit = { "0123456789abcdef0123456789abcdef01234567" },
            isKeyRejection = isOpenAiKeyRejection,
            now = { Instant.parse(now) },
            prices = prices,
        )

    /** The key and the model each client was built with, in order. */
    private val clientsBuilt = mutableListOf<Pair<String, String>>()

    private fun filesWritten(): List<Path> = Files.list(resultsDir).use { it.toList() }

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
            assertEquals(emptyList(), filesWritten(), "a file was written for env=$env")
        }
    }

    @Test
    fun `a key the provider answers 401 to is a refusal that writes no file and repeats nothing of the key`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":{"message":"Incorrect API key provided: sk-re*****test.",""" +
                        """"type":"invalid_request_error","code":"invalid_api_key"}}""",
                ),
        )
        server.start()
        try {
            // The production client and the production reading of a rejected key, against a local server.
            val eval = RouterEval(
                env = mapOf("OPENAI_API_KEY" to "sk-rejected-test"),
                resultsDir = resultsDir,
                historyFile = historyFile,
                page = page,
                clientFactory = { apiKey, model, _ ->
                    OpenAiLlmRouterClient(apiKey = apiKey, baseUrl = server.url("/v1").toString(), model = model)
                },
                commit = { "0123456789abcdef0123456789abcdef01234567" },
                isKeyRejection = isOpenAiKeyRejection,
            )
            val refusal = assertFailsWith<EvalRefusedException> { runBlocking { eval.run(allCases, trees) } }

            assertFalse("sk-re" in refusal.message.orEmpty(), "the refusal repeats the provider's echo of the key")
            assertEquals(emptyList(), filesWritten())
            assertEquals(1, server.requestCount, "the run went on calling after the key was rejected")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a failed call's message is recorded without the key or the provider's echo of it`() {
        val key = "sk-real-key-for-this-test"
        val client = ScriptedClient(intent = { error("quota exceeded for $key (shown as sk-re*****test)") })
        val file = runBlocking { eval(mapOf("OPENAI_API_KEY" to key), client).run(allCases, trees) }.file

        val text = Files.readString(file)
        val failed = Json.decodeFromString<EvalResults>(text).cases.first()
        assertTrue("quota exceeded" in assertNotNull(failed.error), "the failure itself was dropped: ${failed.error}")
        assertFalse(key in text, "the model key was written to the results file")
        assertFalse("sk-re" in text, "the provider's echo of the key was written to the results file")
    }

    @Test
    fun `a run in which no case gets an answer fails and writes no file`() {
        val client = ScriptedClient(
            intent = { error("404 no such model") },
            tree = { error("404 no such model") },
            option = { error("404 no such model") },
        )
        val failure = assertFailsWith<EvalRefusedException> {
            runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-real"), client).run(allCases, trees) }
        }
        assertTrue("404 no such model" in failure.message.orEmpty(), "the failure does not say why: ${failure.message}")
        assertEquals(emptyList(), filesWritten())
    }

    @Test
    fun `the placeholder refused before any call is the key the env example ships`() {
        // Gradle runs a module's tests from the module directory; .env.example is at the repository root.
        val example = File("../.env.example").readLines()
        assertTrue(
            "OPENAI_API_KEY=${RouterEval.PLACEHOLDER_KEY}" in example,
            ".env.example no longer ships ${RouterEval.PLACEHOLDER_KEY} as OPENAI_API_KEY",
        )
    }

    @Test
    fun `the recorded commit is HEAD, marked dirty when the tree has uncommitted changes`(@TempDir repo: Path) {
        fun git(vararg args: String): String {
            val process = ProcessBuilder("git", *args).directory(repo.toFile()).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")}: $output")
            return output
        }
        git("init", "-q")
        Files.writeString(repo.resolve("tracked.txt"), "one\n")
        git("add", "tracked.txt")
        git("-c", "user.name=t", "-c", "user.email=t@example.test", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
        val sha = git("rev-parse", "HEAD")

        assertEquals(sha, headCommit(repo.toFile()))

        Files.writeString(repo.resolve("tracked.txt"), "two\n")
        assertEquals("$sha-dirty", headCommit(repo.toFile()))
    }

    @Test
    fun `latency is the time the call took, in whole milliseconds`() {
        // The clock is read once before the call and once after it: 2 ms in, 1 502.9 ms out.
        val readings = ArrayDeque(listOf(2_000_000L, 1_502_900_000L))
        val runner = EvalRunner(ScriptedClient(), trees, nanoTime = { readings.removeFirst() })
        val outcome = runBlocking { runner.run(listOf(intentCase)) }.single()
        assertEquals(1_500, outcome.latencyMs)
    }

    @Test
    fun `a run writes a results file carrying the commit, date, model and every case's raw outcome`() {
        val key = "sk-real-key-for-this-test"
        val file = runBlocking {
            eval(mapOf("OPENAI_API_KEY" to key, "OPENAI_MODEL" to "model-under-test")).run(allCases, trees)
        }.file

        assertEquals(listOf(key to "model-under-test"), clientsBuilt, "the client was not built for the configured key and model")
        assertEquals(resultsDir, file.parent)
        val text = Files.readString(file)
        val results = Json.decodeFromString<EvalResults>(text)
        assertEquals("0123456789abcdef0123456789abcdef01234567", results.commit)
        assertEquals("2026-12-08T10:15:30Z", results.date)
        assertEquals("model-under-test", results.model)
        assertEquals(listOf("intent-case", "tree-case", "option-case"), results.cases.map { it.name })
        assertEquals(listOf("intent", "tree", "option"), results.cases.map { it.call })
        assertEquals(listOf("ru", "en", "ru"), results.cases.map { it.language })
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
        val file = runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-real")).run(listOf(intentCase), trees) }.file
        assertEquals(CoreConfig.DEFAULT_OPENAI_MODEL, Json.decodeFromString<EvalResults>(Files.readString(file)).model)
        assertEquals(listOf("sk-real" to CoreConfig.DEFAULT_OPENAI_MODEL), clientsBuilt)
    }

    @Test
    fun `each run appends a record to the history and the page shows the latest one`() {
        val env = mapOf("OPENAI_API_KEY" to "sk-real", "OPENAI_MODEL" to "model-under-test")
        runBlocking { eval(env, now = "2026-12-08T10:15:30Z").run(allCases, trees) }
        runBlocking {
            eval(env, ScriptedClient(intent = { IntentClassification(Intent.SYMPTOM, 0.9, null) }), now = "2026-12-09T11:00:00Z")
                .run(allCases, trees)
        }

        val records = EvalHistory.read(historyFile)
        assertEquals(listOf("2026-12-08T10:15:30Z", "2026-12-09T11:00:00Z"), records.map { it.date })
        assertEquals(listOf("model-under-test", "model-under-test"), records.map { it.model })
        assertEquals("0123456789abcdef0123456789abcdef01234567", records.first().commit)
        assertEquals(3, records.first().cases)
        // The first run answered its Russian intent case as expected and the second did not.
        assertEquals(
            listOf(Rate(1, 1), Rate(0, 1)),
            records.map { it.scores.languages.getValue("ru").calls.getValue("intent").accuracy },
        )

        val shown = Files.readString(page)
        assertTrue("2026-12-09T11:00:00Z" in shown, "the page does not show the latest record:\n$shown")
        assertFalse("2026-12-08T10:15:30Z" in shown, "the page still shows the record before the latest")
        assertFalse("no run yet" in shown, "the page's block was added to rather than replaced")
        assertTrue(shown.startsWith("# Project\n\n${EvalReport.BLOCK_START}\n"), "the text before the block changed")
        assertTrue(shown.endsWith("\n${EvalReport.BLOCK_END}\n\n## After\n"), "the text after the block changed")
    }

    @Test
    fun `the shipped page carries the block a run rewrites`() {
        // The test runs from core/, the command from the repository root.
        val shipped = File("..").toPath().resolve(EvalReport.PAGE)
        val text = Files.readString(shipped)
        Files.writeString(page, text)
        val run = runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-real"), now = "2026-12-09T11:00:00Z").run(allCases, trees) }

        assertNull(run.pageError, "${EvalReport.PAGE} lost the block the run rewrites")
        val shown = Files.readString(page)
        assertTrue("2026-12-09T11:00:00Z" in shown, "the shipped page does not show the record:\n$shown")
        assertEquals(text.substringBefore(EvalReport.BLOCK_START), shown.substringBefore(EvalReport.BLOCK_START))
        assertEquals(text.substringAfter(EvalReport.BLOCK_END), shown.substringAfter(EvalReport.BLOCK_END))
    }

    @Test
    fun `a page with no block for the record costs the run neither its record nor its report`() {
        Files.writeString(page, "# Project\n\nNo markers here.\n")
        val client = ScriptedClient(intent = { IntentClassification(Intent.SYMPTOM, 0.9, null) })
        val run = runBlocking { eval(mapOf("OPENAI_API_KEY" to "sk-real"), client).run(allCases, trees) }

        assertTrue("router-eval.md" in assertNotNull(run.pageError), "the run does not say the page was not updated")
        assertEquals(listOf("intent-case"), run.failing.map { it.name }, "the failing cases were lost with the page")
        assertEquals(3, run.record.cases)
        assertEquals(1, EvalHistory.read(historyFile).size, "the run that was paid for left no record")
        assertEquals("# Project\n\nNo markers here.\n", Files.readString(page))
    }

    @Test
    fun `the usage a call reports is recorded on its case and priced into the record`() {
        val client = ScriptedClient(
            intent = {
                reportUsage(TokenUsage(promptTokens = 1_000, completionTokens = 100))
                IntentClassification(Intent.BOOKING, 0.9, null)
            },
            // The tree call reports nothing; the option call reports its own.
            option = {
                reportUsage(TokenUsage(promptTokens = 3_000, completionTokens = 300))
                OptionMapping("yes", 0.9, null)
            },
        )
        val run = runBlocking {
            eval(mapOf("OPENAI_API_KEY" to "sk-real"), client, prices = { TokenPrices(2.0, 8.0) }).run(allCases, trees)
        }

        val cases = Json.decodeFromString<EvalResults>(Files.readString(run.file)).cases
        assertEquals(listOf<Long?>(1_000, null, 3_000), cases.map { it.promptTokens })
        assertEquals(listOf<Long?>(100, null, 300), cases.map { it.completionTokens })
        // (1 000 × $2 + 100 × $8) + (3 000 × $2 + 300 × $8), per million tokens.
        assertEquals(0.0112, assertNotNull(run.record.scores.costUsd), 1e-9)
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
            listOf(AlgorithmCandidate(1, "A in English", "a"), AlgorithmCandidate(2, "B in English", "b")),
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
