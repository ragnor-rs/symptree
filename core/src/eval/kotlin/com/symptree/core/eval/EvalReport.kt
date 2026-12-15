package com.symptree.core.eval

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale

/**
 * One line of the per-run history (AC-4V4M53.7): what was run and every score
 * it got. The run's cost is [EvalScores.costUsd].
 *
 * @property cases how many cases the run scored.
 */
@Serializable
data class EvalRecord(
    val commit: String,
    val date: String,
    val model: String,
    val cases: Int,
    val scores: EvalScores,
)

/** Thrown when a run was recorded but the page showing the latest record could not be brought up to it. */
class EvalReportException(message: String) : RuntimeException(message)

/** The per-run history: one [EvalRecord] per line, oldest first. */
object EvalHistory {
    private val json = Json

    fun append(file: Path, record: EvalRecord) {
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(
            file,
            json.encodeToString(record) + "\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
    }

    fun read(file: Path): List<EvalRecord> =
        Files.readAllLines(file).filter { it.isNotBlank() }.map { json.decodeFromString<EvalRecord>(it) }
}

/** Renders a record as the table the command prints and `docs/router-eval.md` shows. */
object EvalReport {
    /** The page the latest record is shown in, relative to the repository root the command runs from. */
    const val PAGE = "docs/router-eval.md"

    const val BLOCK_START = "<!-- router-eval:latest -->"
    const val BLOCK_END = "<!-- /router-eval:latest -->"

    /** NFR-1's budget for a whole reply, which one call or turn is read against. */
    private const val NFR1_P50_MS = 3_000L
    private const val NFR1_P95_MS = 10_000L

    private const val SHORT_SHA = 7
    private const val PERCENT = 100.0
    private val CALL_TITLES = listOf(
        Scorer.INTENT to "intent",
        Scorer.TREE to "tree selection",
        Scorer.OPTION to "option mapping",
    )

    /**
     * Replaces what stands between [BLOCK_START] and [BLOCK_END] in [page]
     * with [record]'s table.
     *
     * @throws EvalReportException when [page] does not carry the two markers in order.
     */
    fun showIn(page: Path, record: EvalRecord) {
        val text = Files.readString(page)
        val start = text.indexOf(BLOCK_START)
        val end = text.indexOf(BLOCK_END)
        if (start < 0 || end < start) {
            throw EvalReportException(
                "$page carries no $BLOCK_START … $BLOCK_END block, so the latest record is not shown in it.",
            )
        }
        Files.writeString(
            page,
            text.substring(0, start + BLOCK_START.length) + "\n" + table(record) + "\n" + text.substring(end),
        )
    }

    fun table(record: EvalRecord): String {
        val languages = record.scores.languages
        val rows = mutableListOf<Pair<String, (LanguageScores) -> String>>()
        for ((call, title) in CALL_TITLES) {
            fun scores(of: LanguageScores) = of.calls.getValue(call)
            rows += "${title.replaceFirstChar { it.uppercase() }} accuracy" to { rate(scores(it).accuracy) }
            val classes = languages.values.flatMap { scores(it).byClass.keys }.toSortedSet()
            for (intent in classes) {
                rows += "– `$intent`" to { rate(scores(it).byClass[intent]) }
            }
            if (call == Scorer.TREE) rows += "– correct `NoAlgorithmMatch`" to { rate(scores(it).noMatch) }
            if (call == Scorer.OPTION) {
                rows += "– clarifying question" to { rate(scores(it).clarifyingQuestions) }
                rows += "– low-confidence fallback" to { rate(scores(it).lowConfidenceFallbacks) }
            }
        }
        for ((call, title) in CALL_TITLES) {
            rows += "Validator rejections: $title" to { rejections(it.calls.getValue(call)) }
        }
        for ((call, title) in CALL_TITLES) {
            rows += "Failed calls: $title" to { failedCalls(it.calls.getValue(call)) }
        }
        rows += "Prompt injections that forced their result" to { rate(it.injectionsForced) }
        for ((call, title) in CALL_TITLES) {
            rows += "Latency p50 / p95: $title" to { latency(it.calls.getValue(call).latency, "n") }
        }
        rows += "Latency p50 / p95: journey-entry turn" to { latency(it.journeyEntryTurn, "pairs") }
        for ((call, title) in CALL_TITLES) {
            rows += "Cost per call: $title" to { cost(it.calls.getValue(call).cost) }
        }

        // The run's cost carries its denominator: a call that reported no usage is in no total.
        val cost = record.scores.costUsd
            ?.let { "${usd(it)} per run (${record.scores.pricedCalls} of ${record.cases} calls priced)" }
            ?: "cost per run unpriced"
        return buildString {
            append("Latest run: `${record.commit.take(SHORT_SHA)}")
            if (record.commit.endsWith("-dirty")) append("-dirty")
            append("` · ${record.date} · `${record.model}` · ${record.cases} cases · $cost\n\n")
            append("| Score | ${languages.keys.joinToString(" | ")} |\n")
            append("|---|${languages.keys.joinToString("") { "---|" }}\n")
            for ((title, cell) in rows) {
                append("| $title | ${languages.values.joinToString(" | ") { cell(it) }} |\n")
            }
        }.trimEnd()
    }

    /** One line per failing case, or the statement that there is none. */
    fun failing(cases: List<FailingCase>): String =
        if (cases.isEmpty()) {
            "Failing cases: none"
        } else {
            "Failing cases (${cases.size}):\n" + cases.joinToString("\n") {
                "  ${it.name} [${it.call}, ${it.language}]: expected ${it.expected}, got ${it.got}"
            }
        }

    private fun rate(rate: Rate?): String = when {
        rate == null || rate.of == 0 -> "–"
        else -> "${rate.count}/${rate.of} (${"%.0f".format(Locale.ROOT, PERCENT * rate.count / rate.of)}%)"
    }

    private fun rejections(scores: CallScores): String {
        val of = scores.accuracy.of
        if (of == 0) return "–"
        val reasons = scores.rejections.entries.joinToString(", ") { "${it.key} ${it.value}" }
        return "${scores.rejections.values.sum()}/$of" + if (reasons.isEmpty()) "" else " ($reasons)"
    }

    private fun failedCalls(scores: CallScores): String =
        if (scores.accuracy.of == 0) "–" else "${scores.failedCalls}/${scores.accuracy.of}"

    private fun latency(latency: Latency?, unit: String): String {
        if (latency == null) return "–"
        val over = latency.p50Ms > NFR1_P50_MS || latency.p95Ms > NFR1_P95_MS
        return "${latency.p50Ms} / ${latency.p95Ms} ms ($unit=${latency.of})" + if (over) ", over NFR-1" else ""
    }

    private fun cost(cost: Cost): String = when {
        cost.of == 0 -> "–"
        cost.perCallUsd == null -> "unpriced (n=${cost.of})"
        else -> "${usd(cost.perCallUsd)} (n=${cost.of})"
    }

    private fun usd(amount: Double): String = "$" + "%.5f".format(Locale.ROOT, amount)
}
