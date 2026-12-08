package com.symptree.core.eval

import com.openai.errors.UnauthorizedException
import com.symptree.core.llm.OpenAiLlmRouterClient
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Entry point of `./gradlew :core:routerEval`. The one argument is the
 * directory the results file is written under.
 */
fun main(args: Array<String>) {
    val eval = RouterEval(
        env = System.getenv(),
        resultsDir = Path.of(args.single()),
        clientFactory = { apiKey, model -> OpenAiLlmRouterClient(apiKey = apiKey, model = model) },
        commit = { headCommit(File(".")) },
        isKeyRejection = isOpenAiKeyRejection,
    )
    val file = try {
        runBlocking { eval.run(EvalFixtures.cases(), EvalFixtures.trees()) }
    } catch (e: EvalRefusedException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    println("Router eval results: $file")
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
