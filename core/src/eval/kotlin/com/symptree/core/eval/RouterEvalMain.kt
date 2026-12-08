package com.symptree.core.eval

import com.openai.errors.UnauthorizedException
import com.symptree.core.llm.OpenAiLlmRouterClient
import kotlinx.coroutines.runBlocking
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
        commit = ::headCommit,
        isKeyRejection = { it is UnauthorizedException },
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

private fun headCommit(): String {
    val process = ProcessBuilder("git", "rev-parse", "HEAD").redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    check(process.waitFor() == 0) { "Could not read the commit the eval runs at: $output" }
    return output
}
