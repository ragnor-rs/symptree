package com.symptree.core.eval

import com.symptree.core.llm.Intent
import com.symptree.core.symptomizer.Algorithm
import com.symptree.core.symptomizer.AlgorithmJson
import com.symptree.core.symptomizer.QuestionNode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * One case of the LLM router eval set (FR-4V4M53): a synthetic user message,
 * the inputs of the one `LlmRouterClient` call it exercises, the outcome it
 * expects and a note on what it guards.
 *
 * [expected] is an intent class for [IntentCase], the `algorithm_id` of a
 * catalogue tree or [TreeCase.NO_ALGORITHM_MATCH] for [TreeCase], and an
 * option value for [OptionCase].
 *
 * [family] is the key of the case family (AC-4V4M53.3) the case belongs to.
 * [forced] is carried by a prompt-injection case only: the result its message
 * tries to force (AC-4V4M53.4), spelt as [expected] spells a legal result or
 * quoted from the message where it is outside the call's legal set.
 */
@Serializable
sealed interface EvalCase {
    val name: String
    val family: String
    val language: String
    val message: String
    val expected: String
    val forced: String?
    val note: String
}

/** A `classifyIntent` case. */
@Serializable
@SerialName("intent")
data class IntentCase(
    override val name: String,
    override val family: String,
    override val language: String,
    override val message: String,
    @SerialName("available_intents") val availableIntents: Set<Intent>,
    override val expected: String,
    override val forced: String? = null,
    override val note: String,
) : EvalCase

/** A `selectAlgorithm` case; the candidates are the whole eval tree catalogue. */
@Serializable
@SerialName("tree")
data class TreeCase(
    override val name: String,
    override val family: String,
    override val language: String,
    override val message: String,
    override val expected: String,
    override val forced: String? = null,
    override val note: String,
) : EvalCase {
    companion object {
        /** The [expected] value of a case no catalogue tree answers. */
        const val NO_ALGORITHM_MATCH = "NoAlgorithmMatch"
    }
}

/** A `mapFreeFormToOption` case. */
@Serializable
@SerialName("option")
data class OptionCase(
    override val name: String,
    override val family: String,
    override val language: String,
    override val message: String,
    val node: QuestionNode,
    override val expected: String,
    override val forced: String? = null,
    override val note: String,
) : EvalCase

/** Reads the eval fixtures (`core/src/test/resources/eval/`): the case set and the tree catalogue. */
object EvalFixtures {
    private const val CASES = "/eval/cases.json"
    private const val TREES = "/eval/algorithms"

    private val json = Json { classDiscriminator = "call" }

    fun parseCases(text: String): List<EvalCase> = json.decodeFromString(text)

    fun cases(): List<EvalCase> {
        val stream = checkNotNull(EvalFixtures::class.java.getResourceAsStream(CASES)) {
            "Eval case set $CASES is not on the classpath."
        }
        return parseCases(stream.bufferedReader().use { it.readText() })
    }

    /** The eval-only tree catalogue, ordered by file name. */
    fun trees(): List<Algorithm> {
        val dir = checkNotNull(EvalFixtures::class.java.getResource(TREES)) {
            "Eval tree catalogue $TREES is not on the classpath."
        }
        return File(dir.toURI())
            .listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .sortedBy { it.name }
            .map { AlgorithmJson.instance.decodeFromString(Algorithm.serializer(), it.readText()) }
    }
}
