package com.symptree.core.eval

import com.symptree.core.config.CoreConfig
import com.symptree.core.llm.LlmRouterClient
import com.symptree.core.llm.TokenUsage
import com.symptree.core.symptomizer.Algorithm
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Thrown when the eval will not run; nothing was called and nothing was written. */
class EvalRefusedException(message: String) : RuntimeException(message)

/**
 * What one eval run writes to its results file. The model key is never part
 * of it: a failed call's message is recorded with the key, and anything shaped
 * like one, taken out.
 *
 * @property commit the commit the run was taken at, suffixed `-dirty` where
 *                  the working tree held uncommitted changes.
 */
@Serializable
data class EvalResults(
    val commit: String,
    val date: String,
    val model: String,
    val cases: List<CaseOutcome>,
)

/**
 * What one run left behind.
 *
 * @property file    the results file written.
 * @property record  the line appended to the history.
 * @property failing every case that did not get its expected result.
 * @property readmeError why the README does not show [record], or null where it does.
 */
class EvalRun(val file: Path, val record: EvalRecord, val failing: List<FailingCase>, val readmeError: String?)

/**
 * One eval run: every case against the model the environment configures, a
 * results file under [resultsDir], a record appended to [historyFile] and the
 * latest record shown in [readme].
 *
 * @param env           the process environment; `OPENAI_API_KEY` and
 *                      `OPENAI_MODEL` are read as `CoreConfig` reads them.
 * @param clientFactory builds the router client from the key and the model;
 *                      the client hands every completion's usage to the third
 *                      argument.
 * @param commit        the commit the run is taken at.
 * @param isKeyRejection whether a failed call is the provider rejecting the key.
 * @param prices        what a model charges, or null where that is not known.
 */
class RouterEval(
    private val env: Map<String, String>,
    private val resultsDir: Path,
    private val historyFile: Path,
    private val readme: Path,
    private val clientFactory: (apiKey: String, model: String, onUsage: (TokenUsage) -> Unit) -> LlmRouterClient,
    private val commit: () -> String,
    private val isKeyRejection: (Exception) -> Boolean,
    private val now: () -> Instant = Instant::now,
    private val prices: (model: String) -> TokenPrices? = TokenPrices::of,
) {

    /**
     * @throws EvalRefusedException when the environment holds no real model
     *         key, the provider rejects the one it holds, or no case got an
     *         answer from the model.
     */
    suspend fun run(cases: List<EvalCase>, trees: List<Algorithm>): EvalRun {
        val apiKey = env["OPENAI_API_KEY"].orEmpty()
        if (apiKey.isBlank() || apiKey == PLACEHOLDER_KEY) {
            throw EvalRefusedException(
                "OPENAI_API_KEY is " + (if (apiKey.isBlank()) "not set" else "the .env.example placeholder") +
                    ". Refusing to run: the eval scores a real model and has no fake to fall back on.",
            )
        }
        val model = env["OPENAI_MODEL"]?.takeIf { it.isNotBlank() } ?: CoreConfig.DEFAULT_OPENAI_MODEL
        val sha = commit()
        val date = now().truncatedTo(ChronoUnit.SECONDS)

        val redact = { text: String -> text.replace(apiKey, REDACTED).replace(KEY_SHAPED, REDACTED) }
        // A case is one call, so the usage reported since the last case is that case's.
        var usage: TokenUsage? = null
        val client = clientFactory(apiKey, model) { reported ->
            usage = TokenUsage(
                promptTokens = (usage?.promptTokens ?: 0) + reported.promptTokens,
                completionTokens = (usage?.completionTokens ?: 0) + reported.completionTokens,
            )
        }
        val takeUsage = { usage.also { usage = null } }
        val outcomes = EvalRunner(client, trees, isKeyRejection, redact, takeUsage).run(cases)
        if (outcomes.isNotEmpty() && outcomes.all { it.error != null }) {
            throw EvalRefusedException(
                "No case got an answer from $model, so there is nothing to record and no results file " +
                    "was written. The first failure: ${outcomes.first().error}",
            )
        }

        val results = EvalResults(commit = sha, date = date.toString(), model = model, cases = outcomes)
        Files.createDirectories(resultsDir)
        val file = resultsDir.resolve("router-eval-${FILE_STAMP.format(date)}-${sha.take(SHORT_SHA)}.json")
        Files.writeString(file, JSON.encodeToString(results) + "\n")

        val record = EvalRecord(
            commit = sha,
            date = date.toString(),
            model = model,
            cases = outcomes.size,
            scores = Scorer.score(outcomes, prices(model)),
        )
        EvalHistory.append(historyFile, record)
        // A README with no block does not cost the run its report: the scores are still returned.
        val readmeError = try {
            EvalReport.showInReadme(readme, record)
            null
        } catch (e: EvalReportException) {
            e.message
        }
        return EvalRun(file, record, Scorer.failing(outcomes), readmeError)
    }

    companion object {
        /** The key `.env.example` ships so core boots; no model answers to it. */
        const val PLACEHOLDER_KEY = "sk-placeholder-button-only-mode"

        private const val REDACTED = "[redacted]"

        /** A provider's own echo of a key, masked or not: `sk-` and what follows it. */
        private val KEY_SHAPED = Regex("""sk-[^\s"',;)]*""")

        private const val SHORT_SHA = 7
        private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val JSON = Json { prettyPrint = true }
    }
}
