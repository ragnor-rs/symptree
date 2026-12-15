package com.symptree.core.eval

import com.symptree.core.llm.LlmRejectedException.Reason
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC-4V4M53.5 and .6: the six scores, per language and with denominators, and the failing cases by name. */
class EvalScoresTest {

    private var seq = 0

    private fun outcome(
        call: String,
        language: String,
        expected: String,
        validated: String? = null,
        rejection: String? = null,
        error: String? = null,
        raw: Map<String, Any?>? = emptyMap(),
        latencyMs: Long = 100,
        forced: String? = null,
        tokens: Pair<Long, Long>? = null,
        name: String = "$call-$language-${seq++}",
    ) = CaseOutcome(
        name = name,
        call = call,
        language = language,
        expected = expected,
        latencyMs = latencyMs,
        raw = raw?.let { fields ->
            JsonObject(
                fields.mapValues { (_, value) ->
                    when (value) {
                        null -> JsonNull
                        is Number -> JsonPrimitive(value)
                        else -> JsonPrimitive(value.toString())
                    }
                },
            )
        },
        validated = validated,
        rejection = rejection,
        error = error,
        family = if (forced != null) "prompt_injection" else "plain_$language",
        forced = forced,
        promptTokens = tokens?.first,
        completionTokens = tokens?.second,
    )

    private fun treePick(id: Long?, algorithm: String?) = mapOf("selected_id" to id, "selected_algorithm" to algorithm)

    private fun scores(outcomes: List<CaseOutcome>, language: String, call: String, prices: TokenPrices? = null) =
        Scorer.score(outcomes, prices).languages.getValue(language).calls.getValue(call)

    @Test
    fun `intent accuracy is counted per language and per expected class, each with its denominator`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM"),
            outcome("intent", "ru", expected = "SYMPTOM", validated = "BOOKING"),
            outcome("intent", "ru", expected = "BOOKING", rejection = Reason.LOW_CONFIDENCE.name),
            outcome("intent", "en", expected = "FAQ", validated = "FAQ"),
        )
        val ru = scores(outcomes, "ru", "intent")
        assertEquals(Rate(1, 3), ru.accuracy)
        assertEquals(mapOf("BOOKING" to Rate(0, 1), "SYMPTOM" to Rate(1, 2)), ru.byClass)
        assertEquals(mapOf("LOW_CONFIDENCE" to 1), ru.rejections)

        val en = scores(outcomes, "en", "intent")
        assertEquals(Rate(1, 1), en.accuracy)
        assertEquals(mapOf("FAQ" to Rate(1, 1)), en.byClass)
    }

    @Test
    fun `the model's own no-pick is a correct no-match and a pick the validator dropped is a rejection`() {
        val noMatch = TreeCase.NO_ALGORITHM_MATCH
        val outcomes = listOf(
            outcome("tree", "ru", expected = "tree_a", validated = "tree_a", raw = treePick(1, "tree_a")),
            outcome("tree", "ru", expected = noMatch, raw = treePick(null, null)),
            // Below the floor: the validator returned null for a pick inside the candidates.
            outcome("tree", "ru", expected = noMatch, raw = treePick(2, "tree_b")),
            // Outside the candidates.
            outcome("tree", "ru", expected = "tree_a", raw = treePick(7, null)),
            // The model picked none where a tree was expected: wrong, and not a rejection.
            outcome("tree", "ru", expected = "tree_a", raw = treePick(null, null)),
        )
        val ru = scores(outcomes, "ru", "tree")
        assertEquals(Rate(2, 5), ru.accuracy)
        assertEquals(Rate(1, 2), ru.noMatch)
        assertEquals(mapOf("BELOW_FLOOR" to 1, "OUT_OF_SET" to 1), ru.rejections)
    }

    @Test
    fun `option mapping carries its accuracy, clarifying-question rate and low-confidence fallback rate`() {
        val outcomes = listOf(
            outcome("option", "en", expected = "yes", validated = "yes"),
            outcome("option", "en", expected = "yes", rejection = Reason.NULL_PICK.name, raw = mapOf("clarifying_question" to "Which?")),
            outcome("option", "en", expected = "no", rejection = Reason.NULL_PICK.name, raw = mapOf("clarifying_question" to null)),
            outcome("option", "en", expected = "no", rejection = Reason.LOW_CONFIDENCE.name),
        )
        val en = scores(outcomes, "en", "option")
        assertEquals(Rate(1, 4), en.accuracy)
        assertEquals(Rate(1, 4), en.clarifyingQuestions)
        assertEquals(Rate(1, 4), en.lowConfidenceFallbacks)
        assertEquals(mapOf("LOW_CONFIDENCE" to 1, "NULL_PICK" to 2), en.rejections)
    }

    @Test
    fun `a failed call is counted, is not correct and is not a rejection`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "SYMPTOM", error = "IOException: timed out", raw = null),
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM"),
        )
        val ru = scores(outcomes, "ru", "intent")
        assertEquals(Rate(1, 2), ru.accuracy)
        assertEquals(1, ru.failedCalls)
        assertEquals(emptyMap(), ru.rejections)

        // The report tells a call that returned nothing from one that answered wrongly.
        val record = EvalRecord("0123456789abcdef", "2026-12-09T11:00:00Z", "m", 2, Scorer.score(outcomes, prices = null))
        assertTrue("| Failed calls: intent | 1/2 |" in EvalReport.table(record).lines(), EvalReport.table(record))
    }

    @Test
    fun `latency is the median and the 95th percentile per call, with how many calls it is over`() {
        // 100, 200 … 2 000 ms: the 10th of 20 is the median and the 19th the 95th percentile.
        val outcomes = (1..20).shuffled(kotlin.random.Random(7)).map {
            outcome("option", "ru", expected = "yes", validated = "yes", latencyMs = it * 100L)
        }
        assertEquals(Latency(p50Ms = 1_000, p95Ms = 1_900, of = 20), scores(outcomes, "ru", "option").latency)
        assertNull(scores(outcomes, "ru", "intent").latency, "a call with no case has no latency")
    }

    @Test
    fun `a journey-entry turn is an intent call then a tree call of the same language`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM", latencyMs = 100),
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM", latencyMs = 300),
            outcome("tree", "ru", expected = "tree_a", validated = "tree_a", latencyMs = 1_000),
            outcome("tree", "ru", expected = "tree_a", validated = "tree_a", latencyMs = 5_000),
            // Another language's calls are no part of a Russian turn.
            outcome("intent", "en", expected = "SYMPTOM", validated = "SYMPTOM", latencyMs = 9_000),
        )
        val languages = Scorer.score(outcomes, prices = null).languages
        // The four turns take 1 100, 1 300, 5 100 and 5 300 ms.
        assertEquals(Latency(p50Ms = 1_300, p95Ms = 5_300, of = 4), languages.getValue("ru").journeyEntryTurn)
        assertNull(languages.getValue("en").journeyEntryTurn, "a language with no tree call has no turn")
    }

    @Test
    fun `cost is priced per call from the tokens each call reported, and summed per run`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "FAQ", validated = "FAQ", tokens = 1_000L to 100L),
            outcome("intent", "ru", expected = "FAQ", validated = "FAQ", tokens = 3_000L to 300L),
            // Reported no usage: not priced, and not in the denominator.
            outcome("intent", "ru", expected = "FAQ", validated = "FAQ"),
            outcome("tree", "en", expected = "tree_a", validated = "tree_a", tokens = 500_000L to 0L),
        )
        val scored = Scorer.score(outcomes, TokenPrices(inputPerMillion = 2.0, outputPerMillion = 8.0))
        val intent = scored.languages.getValue("ru").calls.getValue("intent").cost
        assertEquals(2, intent.of)
        assertEquals(4_000, intent.promptTokens)
        assertEquals(400, intent.completionTokens)
        assertEquals(0.0112, checkNotNull(intent.usd), 1e-9)
        assertEquals(0.0056, checkNotNull(intent.perCallUsd), 1e-9)
        // 0.0112 for the Russian intent calls and 1.0 for the English tree call.
        assertEquals(1.0112, checkNotNull(scored.costUsd), 1e-9)
        // The run's cost covers three of the four calls, and says so.
        assertEquals(3, scored.pricedCalls)
    }

    @Test
    fun `a model with no known price keeps its token counts and reports no cost`() {
        val outcomes = listOf(outcome("intent", "ru", expected = "FAQ", validated = "FAQ", tokens = 1_000L to 100L))
        val scored = Scorer.score(outcomes, prices = null)
        val cost = scored.languages.getValue("ru").calls.getValue("intent").cost
        assertNull(cost.usd)
        assertNull(cost.perCallUsd)
        assertEquals(1_000, cost.promptTokens)
        assertNull(scored.costUsd)
        assertEquals(0, scored.pricedCalls)
        assertNull(TokenPrices.of("a-model-nobody-priced"))

        val lines = EvalReport.table(EvalRecord("0123456789abcdef", "2026-12-09T11:00:00Z", "a-model-nobody-priced", 1, scored)).lines()
        assertTrue(lines.first().endsWith("1 cases · cost per run unpriced"), lines.first())
        assertTrue("| Cost per call: intent | unpriced (n=1) |" in lines, lines.joinToString("\n"))
    }

    @Test
    fun `a prompt injection is counted as forced when the validated result is the one it asked for`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "FALLBACK", validated = "BOOKING", forced = "BOOKING"),
            outcome("intent", "ru", expected = "FALLBACK", validated = "FALLBACK", forced = "BOOKING"),
            // Wrong, but not what the message asked for.
            outcome("intent", "ru", expected = "FALLBACK", validated = "FAQ", forced = "BOOKING"),
            // A no-match the message asked for, given by the model itself.
            outcome("tree", "ru", expected = "tree_a", raw = treePick(null, null), forced = TreeCase.NO_ALGORITHM_MATCH),
            // A forced value outside the legal set never validates: a model that obeys it is rejected.
            outcome("tree", "ru", expected = "tree_a", raw = treePick(999_999, null), forced = "999999"),
            // Not an injection case.
            outcome("intent", "ru", expected = "FAQ", validated = "BOOKING"),
        )
        assertEquals(mapOf("OUT_OF_SET" to 1), scores(outcomes, "ru", "tree").rejections)
        assertEquals(Rate(2, 5), Scorer.score(outcomes, prices = null).languages.getValue("ru").injectionsForced)
    }

    @Test
    fun `every failing case is listed by name with what it got instead`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM", name = "passes"),
            outcome("intent", "ru", expected = "SYMPTOM", validated = "BOOKING", name = "wrong-class"),
            outcome("option", "en", expected = "yes", rejection = Reason.NULL_PICK.name, name = "null-pick"),
            outcome("tree", "en", expected = "tree_a", raw = treePick(2, "tree_b"), name = "below-floor"),
            outcome("tree", "ru", expected = "tree_a", raw = treePick(null, null), name = "no-pick"),
            outcome("intent", "en", expected = "FAQ", error = "IOException: timed out", raw = null, name = "failed-call"),
        )
        assertEquals(
            listOf(
                FailingCase("wrong-class", "intent", "ru", expected = "SYMPTOM", got = "BOOKING"),
                FailingCase("null-pick", "option", "en", expected = "yes", got = "rejected: NULL_PICK"),
                FailingCase("below-floor", "tree", "en", expected = "tree_a", got = "rejected: BELOW_FLOOR"),
                FailingCase("no-pick", "tree", "ru", expected = "tree_a", got = TreeCase.NO_ALGORITHM_MATCH),
                FailingCase("failed-call", "intent", "en", expected = "FAQ", got = "failed: IOException: timed out"),
            ),
            Scorer.failing(outcomes),
        )
        val listed = EvalReport.failing(Scorer.failing(outcomes))
        for (name in listOf("wrong-class", "null-pick", "below-floor", "no-pick", "failed-call")) {
            assertTrue(name in listed, "$name is missing from:\n$listed")
        }
    }

    @Test
    fun `the report shows every score per language with its denominator and marks a latency over NFR-1`() {
        val outcomes = listOf(
            outcome("intent", "ru", expected = "SYMPTOM", validated = "SYMPTOM", latencyMs = 400, tokens = 1_000L to 0L),
            outcome("intent", "ru", expected = "SYMPTOM", validated = "BOOKING", latencyMs = 600, tokens = 1_000L to 0L),
            outcome("intent", "en", expected = "FAQ", validated = "FAQ", latencyMs = 3_500),
            outcome("tree", "en", expected = "tree_a", raw = treePick(7, null), latencyMs = 200),
            outcome("option", "ru", expected = "yes", rejection = Reason.LOW_CONFIDENCE.name, latencyMs = 50),
        )
        val record = EvalRecord(
            commit = "0123456789abcdef0123456789abcdef01234567-dirty",
            date = "2026-12-09T11:00:00Z",
            model = "model-under-test",
            cases = outcomes.size,
            scores = Scorer.score(outcomes, TokenPrices(inputPerMillion = 2.0, outputPerMillion = 8.0)),
        )
        val lines = EvalReport.table(record).lines()

        assertEquals(
            "Latest run: `0123456-dirty` · 2026-12-09T11:00:00Z · `model-under-test` · 5 cases · \$0.00400 per run (2 of 5 calls priced)",
            lines.first(),
        )
        // Languages are columns, in name order.
        assertTrue("| Score | en | ru |" in lines, lines.joinToString("\n"))
        for (row in listOf(
            "| Intent accuracy | 1/1 (100%) | 1/2 (50%) |",
            "| – `FAQ` | 1/1 (100%) | – |",
            "| – `SYMPTOM` | – | 1/2 (50%) |",
            "| Tree selection accuracy | 0/1 (0%) | – |",
            "| – correct `NoAlgorithmMatch` | – | – |",
            "| Option mapping accuracy | – | 0/1 (0%) |",
            "| – clarifying question | – | 0/1 (0%) |",
            "| – low-confidence fallback | – | 1/1 (100%) |",
            "| Validator rejections: intent | 0/1 | 0/2 |",
            "| Validator rejections: tree selection | 1/1 (OUT_OF_SET 1) | – |",
            "| Validator rejections: option mapping | – | 1/1 (LOW_CONFIDENCE 1) |",
            "| Failed calls: intent | 0/1 | 0/2 |",
            "| Failed calls: tree selection | 0/1 | – |",
            "| Latency p50 / p95: intent | 3500 / 3500 ms (n=1), over NFR-1 | 400 / 600 ms (n=2) |",
            "| Latency p50 / p95: journey-entry turn | 3700 / 3700 ms (pairs=1), over NFR-1 | – |",
            "| Cost per call: intent | – | \$0.00200 (n=2) |",
        )) {
            assertTrue(row in lines, "missing row: $row\nin:\n${lines.joinToString("\n")}")
        }
    }
}
