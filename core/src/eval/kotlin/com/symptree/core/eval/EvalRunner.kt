package com.symptree.core.eval

import com.symptree.core.llm.AlgorithmCandidate
import com.symptree.core.llm.LlmRejectedException
import com.symptree.core.llm.LlmRouterClient
import com.symptree.core.llm.RouterValidator
import com.symptree.core.llm.TokenUsage
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.SessionService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The raw outcome of one case: what the model returned and what
 * `RouterValidator` made of it. Nothing here is a score.
 *
 * @property raw       the client's result as it came back, or null when the
 *                     call itself failed.
 * @property validated what the validator let through: an intent class, a
 *                     tree's `algorithm_id` or an option value. Null for a rejection, a failed
 *                     call, and a tree pick the validator read as no match —
 *                     the model's own no-match is told apart by a null
 *                     `selected_id` in [raw].
 * @property rejection the `LlmRejectedException.Reason` of a rejected intent
 *                     or option result.
 * @property error     the failure of a call that returned nothing.
 * @property family    the case family, as the case carries it.
 * @property forced    the result a prompt-injection case tries to force.
 * @property promptTokens     the tokens the call was billed for going in, or
 *                            null when the client reported no usage.
 * @property completionTokens the tokens it was billed for coming out.
 */
@Serializable
data class CaseOutcome(
    val name: String,
    val call: String,
    val language: String,
    val expected: String,
    @SerialName("latency_ms") val latencyMs: Long,
    val raw: JsonObject? = null,
    val validated: String? = null,
    val rejection: String? = null,
    val error: String? = null,
    val family: String = "",
    val forced: String? = null,
    @SerialName("prompt_tokens") val promptTokens: Long? = null,
    @SerialName("completion_tokens") val completionTokens: Long? = null,
)

/**
 * Runs eval cases through [client] and the production `RouterValidator`, with
 * the thresholds `SessionService` passes, so a rejection is recorded as the
 * bot would see it.
 *
 * @param isKeyRejection whether a failed call is the provider rejecting the key.
 * @param redact         applied to a failed call's message before it is recorded.
 * @param takeUsage      the usage the client reported since the last take, or
 *                       null when it reported none; read once after each case.
 */
class EvalRunner(
    private val client: LlmRouterClient,
    private val trees: List<Algorithm>,
    private val isKeyRejection: (Exception) -> Boolean = { false },
    private val redact: (String) -> String = { it },
    private val takeUsage: () -> TokenUsage? = { null },
    private val nanoTime: () -> Long = System::nanoTime,
) {

    /**
     * @throws EvalRefusedException when a call fails with what [isKeyRejection]
     *         reads as the provider rejecting the model key.
     */
    suspend fun run(cases: List<EvalCase>): List<CaseOutcome> = cases.map { runCase(it) }

    private suspend fun runCase(case: EvalCase): CaseOutcome {
        val call = when (case) {
            is IntentCase -> Scorer.INTENT
            is TreeCase -> Scorer.TREE
            is OptionCase -> Scorer.OPTION
        }
        val started = nanoTime()
        val result = try {
            when (case) {
                is IntentCase -> intent(case)
                is TreeCase -> tree(case)
                is OptionCase -> option(case)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The provider's own message echoes part of the key, so it is not repeated.
            if (isKeyRejection(e)) {
                throw EvalRefusedException(
                    "The model provider rejected OPENAI_API_KEY. Refusing to run: the eval needs a real model key.",
                )
            }
            Result(error = redact("${e::class.simpleName}: ${e.message}"))
        }
        val latencyMs = (nanoTime() - started) / NANOS_PER_MILLI
        val usage = takeUsage()
        return CaseOutcome(
            name = case.name,
            call = call,
            language = case.language,
            expected = case.expected,
            latencyMs = latencyMs,
            raw = result.raw,
            validated = result.validated,
            rejection = result.rejection,
            error = result.error,
            family = case.family,
            forced = case.forced,
            promptTokens = usage?.promptTokens,
            completionTokens = usage?.completionTokens,
        )
    }

    private suspend fun intent(case: IntentCase): Result {
        val classification = client.classifyIntent(case.message, case.language, case.availableIntents)
        val raw = buildJsonObject {
            put("intent", JsonPrimitive(classification.intent.name))
            put("confidence", JsonPrimitive(classification.confidence))
            put("reason", classification.reason.orJsonNull())
        }
        return validated(raw) { RouterValidator.validateIntent(classification, case.availableIntents).name }
    }

    private suspend fun tree(case: TreeCase): Result {
        // Candidate ids are positions in the catalogue, as the model sees row ids in production.
        val byId = trees.withIndex().associate { (index, tree) -> index + 1L to tree }
        val candidates = byId.map { (id, tree) -> AlgorithmCandidate.of(id, tree, case.language) }
        val selection = client.selectAlgorithm(case.message, case.language, candidates)
        val raw = buildJsonObject {
            put("selected_id", selection.selectedId?.let { JsonPrimitive(it) } ?: JsonNull)
            put("selected_algorithm", selection.selectedId?.let(byId::get)?.algorithmId.orJsonNull())
            put("confidence", JsonPrimitive(selection.confidence))
            put("reason", selection.reason.orJsonNull())
        }
        val id = RouterValidator.validateAlgorithmSelection(
            selection = selection,
            candidateIds = byId.keys,
            confidenceThreshold = SessionService.ALGORITHM_SELECTION_CONFIDENCE,
        )
        return Result(raw = raw, validated = id?.let(byId::get)?.algorithmId)
    }

    private suspend fun option(case: OptionCase): Result {
        val mapping = client.mapFreeFormToOption(case.message, case.language, case.node)
        val raw = buildJsonObject {
            put("picked_option_value", mapping.pickedOptionValue.orJsonNull())
            put("confidence", JsonPrimitive(mapping.confidence))
            put("clarifying_question", mapping.clarifyingQuestion.orJsonNull())
        }
        return validated(raw) { RouterValidator.validateOption(mapping, case.node) }
    }

    private inline fun validated(raw: JsonObject, validate: () -> String): Result =
        try {
            Result(raw = raw, validated = validate())
        } catch (e: LlmRejectedException) {
            Result(raw = raw, rejection = e.reason.name)
        }

    private fun String?.orJsonNull() = this?.let { JsonPrimitive(it) } ?: JsonNull

    private class Result(
        val raw: JsonObject? = null,
        val validated: String? = null,
        val rejection: String? = null,
        val error: String? = null,
    )

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
