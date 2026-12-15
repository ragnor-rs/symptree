package com.symptree.core.eval

import com.openai.errors.UnauthorizedException
import com.symptree.core.llm.OpenAiLlmRouterClient
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Entry point of `./gradlew :core:routerEval`. The arguments are the directory
 * the results file is written under and the history file a record is appended to;
 * the latest record is shown in [EvalReport.PAGE], read from the working directory.
 */
fun main(args: Array<String>) {
    val (resultsDir, historyFile) = args.map(Path::of)
    val page = Path.of(EvalReport.PAGE)
    val eval = RouterEval(
        env = System.getenv(),
        resultsDir = resultsDir,
        historyFile = historyFile,
        page = page,
        clientFactory = { apiKey, model, onUsage ->
            OpenAiLlmRouterClient(apiKey = apiKey, model = model, onUsage = onUsage)
        },
        commit = { headCommit(File(".")) },
        isKeyRejection = isOpenAiKeyRejection,
    )
    val run = try {
        runBlocking { eval.run(EvalFixtures.cases(), EvalFixtures.trees()) }
    } catch (e: EvalRefusedException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    println(EvalReport.table(run.record))
    println()
    println(EvalReport.failing(run.failing))
    println()
    println("Router eval results: ${run.file}")
    println("Record appended to: $historyFile")
    if (run.pageError != null) {
        System.err.println(run.pageError)
        exitProcess(1)
    }
    // The OpenAI SDK's OkHttp threads are non-daemon and would hold the JVM open.
    exitProcess(0)
}

/** OpenAI answers a key it does not accept with a 401, which its SDK throws as this. */
val isOpenAiKeyRejection: (Exception) -> Boolean = { it is UnauthorizedException }

/**
 * The commit checked out in [dir]'s repository, suffixed `-dirty` where the
 * working tree holds changes that commit does not.
 */
fun headCommit(dir: File): String {
    val sha = git(dir, "rev-parse", "HEAD")
    val dirty = git(dir, "status", "--porcelain").isNotEmpty()
    return if (dirty) "$sha-dirty" else sha
}

private fun git(dir: File, vararg args: String): String {
    val process = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    check(process.waitFor() == 0) { "Could not read the commit the eval runs at: $output" }
    return output
}
