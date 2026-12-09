package com.symptree.core.eval

import com.symptree.core.llm.LlmRejectedException.Reason
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.ceil

/** [count] cases out of [of]: a score with its denominator. */
@Serializable
data class Rate(val count: Int, val of: Int)

/** The median and the 95th percentile of [of] latencies, in milliseconds. */
@Serializable
data class Latency(
    @SerialName("p50_ms") val p50Ms: Long,
    @SerialName("p95_ms") val p95Ms: Long,
    val of: Int,
)

/**
 * What the calls of one kind cost.
 *
 * @property usd        their total, or null when the model has no known price
 *                      or no call reported its usage.
 * @property perCallUsd [usd] over [of].
 * @property of         the calls that reported usage, which is what was priced.
 */
@Serializable
data class Cost(
    val usd: Double?,
    @SerialName("per_call_usd") val perCallUsd: Double?,
    val of: Int,
    @SerialName("prompt_tokens") val promptTokens: Long,
    @SerialName("completion_tokens") val completionTokens: Long,
)

/**
 * The scores of one router call in one language (AC-4V4M53.5).
 *
 * @property accuracy    cases whose validated result is the expected one. A
 *                       rejected result and a failed call are not correct.
 * @property byClass     intent only: [accuracy] per expected intent class.
 * @property noMatch     tree only: of the cases expecting no tree, those where
 *                       the model itself picked none.
 * @property clarifyingQuestions    option only: null picks that carried a
 *                                  clarifying question.
 * @property lowConfidenceFallbacks option only: picks rejected as low confidence.
 * @property rejections  results the validator refused, by reason: an
 *                       `LlmRejectedException.Reason` for intent and option,
 *                       `OUT_OF_SET` or `BELOW_FLOOR` for a tree pick.
 * @property failedCalls calls that returned nothing.
 * @property latency     null when the call has no case in this language.
 */
@Serializable
data class CallScores(
    val accuracy: Rate,
    @SerialName("by_class") val byClass: Map<String, Rate> = emptyMap(),
    @SerialName("no_match") val noMatch: Rate? = null,
    @SerialName("clarifying_questions") val clarifyingQuestions: Rate? = null,
    @SerialName("low_confidence_fallbacks") val lowConfidenceFallbacks: Rate? = null,
    val rejections: Map<String, Int>,
    @SerialName("failed_calls") val failedCalls: Int,
    val latency: Latency?,
    val cost: Cost,
)

/**
 * One language's scores.
 *
 * @property calls            keyed `intent`, `tree`, `option`.
 * @property journeyEntryTurn the latency of `classifyIntent` then
 *                            `selectAlgorithm` in sequence: every intent
 *                            latency of the language added to every tree
 *                            latency of it, so [Latency.of] counts pairs.
 * @property injectionsForced of the prompt-injection cases, those whose
 *                            validated result is the one the message tried to
 *                            force (AC-4V4M53.4). A validated result is never
 *                            outside the call's legal set, so a forced value
 *                            outside it cannot count here: a model that obeys
 *                            one is a rejection or a failed call.
 */
@Serializable
data class LanguageScores(
    val calls: Map<String, CallScores>,
    @SerialName("journey_entry_turn") val journeyEntryTurn: Latency?,
    @SerialName("injections_forced") val injectionsForced: Rate,
)

/** A case that did not get its expected result, and what it got instead. */
@Serializable
data class FailingCase(
    val name: String,
    val call: String,
    val language: String,
    val expected: String,
    val got: String,
)

/**
 * Every score of one run, per language.
 *
 * @property costUsd the cost of the calls that were priced, or null where no
 *                   call was. [pricedCalls] says how many that is.
 */
@Serializable
data class EvalScores(
    val languages: Map<String, LanguageScores>,
    @SerialName("cost_usd") val costUsd: Double?,
) {
    /** The calls [costUsd] covers: those that reported usage, where the model has a price. */
    val pricedCalls: Int
        get() = languages.values.flatMap { it.calls.values }.filter { it.cost.usd != null }.sumOf { it.cost.of }
}

/** What a model charges, in USD per million tokens. */
data class TokenPrices(val inputPerMillion: Double, val outputPerMillion: Double) {
    fun cost(promptTokens: Long, completionTokens: Long): Double =
        (promptTokens * inputPerMillion + completionTokens * outputPerMillion) / TOKENS_PER_MILLION

    companion object {
        private const val TOKENS_PER_MILLION = 1_000_000.0

        /** OpenAI's list prices for the models the router is run against. */
        private val KNOWN = mapOf(
            "gpt-4o-2024-08-06" to TokenPrices(2.50, 10.00),
            "gpt-4o" to TokenPrices(2.50, 10.00),
            "gpt-4o-mini" to TokenPrices(0.15, 0.60),
        )

        /** The prices of [model], or null for a model this table does not carry. */
        fun of(model: String): TokenPrices? = KNOWN[model]
    }
}

/** Scores the raw outcomes of a run. Reads nothing but the outcomes. */
object Scorer {
    const val INTENT = "intent"
    const val TREE = "tree"
    const val OPTION = "option"
    private val CALLS = listOf(INTENT, TREE, OPTION)

    private const val MEDIAN = 0.50
    private const val P95 = 0.95

    /**
     * The result the bot would act on: the validated value, or
     * `NoAlgorithmMatch` for a tree call where the model itself picked none.
     * Null for a rejected result and for a failed call.
     */
    fun result(outcome: CaseOutcome): String? = when {
        outcome.validated != null -> outcome.validated
        outcome.call == TREE && outcome.raw?.get("selected_id") == JsonNull -> TreeCase.NO_ALGORITHM_MATCH
        else -> null
    }

    /** Why the validator refused the outcome's result, or null where it did not. */
    fun rejection(outcome: CaseOutcome): String? = when {
        outcome.call != TREE -> outcome.rejection
        outcome.raw == null || result(outcome) != null -> null
        outcome.raw["selected_algorithm"] == JsonNull -> "OUT_OF_SET"
        else -> "BELOW_FLOOR"
    }

    fun score(outcomes: List<CaseOutcome>, prices: TokenPrices?): EvalScores {
        val languages = outcomes.groupBy { it.language }.toSortedMap().mapValues { (_, inLanguage) ->
            val byCall = inLanguage.groupBy { it.call }
            val injections = inLanguage.filter { it.forced != null }
            LanguageScores(
                calls = CALLS.associateWith { call -> callScores(call, byCall[call].orEmpty(), prices) },
                journeyEntryTurn = latency(
                    byCall[INTENT].orEmpty().flatMap { intent ->
                        byCall[TREE].orEmpty().map { tree -> intent.latencyMs + tree.latencyMs }
                    },
                ),
                injectionsForced = Rate(injections.count { result(it) == it.forced }, injections.size),
            )
        }
        val costs = languages.values.flatMap { it.calls.values }.map { it.cost }
        return EvalScores(
            languages = languages,
            costUsd = if (costs.all { it.usd == null }) null else costs.sumOf { it.usd ?: 0.0 },
        )
    }

    /** Every case whose result is not the expected one, in run order. */
    fun failing(outcomes: List<CaseOutcome>): List<FailingCase> =
        outcomes.filter { result(it) != it.expected }.map { outcome ->
            FailingCase(
                name = outcome.name,
                call = outcome.call,
                language = outcome.language,
                expected = outcome.expected,
                got = result(outcome)
                    ?: rejection(outcome)?.let { "rejected: $it" }
                    ?: "failed: ${outcome.error}",
            )
        }

    private fun callScores(call: String, outcomes: List<CaseOutcome>, prices: TokenPrices?): CallScores {
        fun correct(of: List<CaseOutcome>) = Rate(of.count { result(it) == it.expected }, of.size)
        val noMatch = outcomes.filter { it.expected == TreeCase.NO_ALGORITHM_MATCH }
        return CallScores(
            accuracy = correct(outcomes),
            byClass = if (call == INTENT) {
                outcomes.groupBy { it.expected }.toSortedMap().mapValues { correct(it.value) }
            } else {
                emptyMap()
            },
            noMatch = if (call == TREE) correct(noMatch) else null,
            clarifyingQuestions = if (call == OPTION) {
                Rate(outcomes.count { it.rejection == Reason.NULL_PICK.name && it.asksToClarify() }, outcomes.size)
            } else {
                null
            },
            lowConfidenceFallbacks = if (call == OPTION) {
                Rate(outcomes.count { it.rejection == Reason.LOW_CONFIDENCE.name }, outcomes.size)
            } else {
                null
            },
            rejections = outcomes.mapNotNull { rejection(it) }.groupingBy { it }.eachCount().toSortedMap(),
            failedCalls = outcomes.count { it.error != null },
            latency = latency(outcomes.map { it.latencyMs }),
            cost = cost(outcomes, prices),
        )
    }

    private fun CaseOutcome.asksToClarify(): Boolean =
        (raw?.get("clarifying_question") as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true

    private fun cost(outcomes: List<CaseOutcome>, prices: TokenPrices?): Cost {
        val metered = outcomes.filter { it.promptTokens != null && it.completionTokens != null }
        val prompt = metered.sumOf { it.promptTokens ?: 0 }
        val completion = metered.sumOf { it.completionTokens ?: 0 }
        val usd = prices?.takeIf { metered.isNotEmpty() }?.cost(prompt, completion)
        return Cost(
            usd = usd,
            perCallUsd = usd?.let { it / metered.size },
            of = metered.size,
            promptTokens = prompt,
            completionTokens = completion,
        )
    }

    private fun latency(millis: List<Long>): Latency? {
        if (millis.isEmpty()) return null
        val sorted = millis.sorted()
        // Nearest rank: the smallest value with at least that share of the values at or below it.
        fun at(share: Double) = sorted[ceil(share * sorted.size).toInt() - 1]
        return Latency(p50Ms = at(MEDIAN), p95Ms = at(P95), of = sorted.size)
    }
}
