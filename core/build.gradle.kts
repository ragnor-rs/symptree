plugins {
    kotlin("jvm")
    kotlin("plugin.serialization") version "2.2.20"
    id("com.gradleup.shadow")
}

val ktorVersion = "3.0.3"

dependencies {
    // Logging
    implementation("org.slf4j:slf4j-api:2.0.9")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.18")

    // Ktor 3.x
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")

    // Coroutines + Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // YAML parser (kotlinx-serialization-based) — used by MessageCatalog (FR-W3WDWH)
    implementation("com.charleskorn.kaml:kaml:0.83.0")

    // Postgres (raw JDBC — no ORM, no HikariCP)
    implementation("org.postgresql:postgresql:42.7.4")

    // Sign-in email over SMTP (issue #35): the Jakarta Mail API, with Eclipse Angus as its implementation
    implementation("jakarta.mail:jakarta.mail-api:2.1.3")
    runtimeOnly("org.eclipse.angus:angus-mail:2.0.3")

    // API key hashing
    implementation("at.favre.lib:bcrypt:0.10.2")

    // OpenAI SDK — official Java client (M2 / FR-PWVTT4)
    implementation("com.openai:openai-java-core:3.5.1")
    implementation("com.openai:openai-java-client-okhttp:3.5.1")

    // Tests
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.jetbrains.kotlin:kotlin-reflect")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("org.testcontainers:junit-jupiter:1.21.4")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("ch.qos.logback:logback-classic:1.5.18")
}

// LLM router eval tier (FR-4V4M53, testing-spec.md § 6). It lives in source sets
// of its own: `test` compiles only main and test, `detekt` reads only main and
// test, and the fat jar packs only main, so the gate and the jar never see it.
val eval: SourceSet by sourceSets.creating {
    // The eval fixtures (the case set and the tree catalogue) are test resources
    // under src/test/resources/eval, where the gate's EvalTreeCatalogueTest holds
    // the trees to their rules; the eval reads the same files and nothing else there.
    resources.srcDir("src/test/resources")
    resources.include("eval/**")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
val evalTest: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + eval.output
    runtimeClasspath += sourceSets.main.get().output + eval.output
}

configurations {
    named(eval.implementationConfigurationName) { extendsFrom(implementation.get()) }
    named(eval.runtimeOnlyConfigurationName) { extendsFrom(runtimeOnly.get()) }
    named(evalTest.implementationConfigurationName) { extendsFrom(getByName(eval.implementationConfigurationName)) }
    named(evalTest.runtimeOnlyConfigurationName) { extendsFrom(getByName(eval.runtimeOnlyConfigurationName)) }
}

dependencies {
    evalTest.implementationConfigurationName("org.jetbrains.kotlin:kotlin-test-junit5")
    evalTest.implementationConfigurationName("org.junit.jupiter:junit-jupiter:5.11.4")
    evalTest.implementationConfigurationName("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// Runs every eval case against the real model, writes a results file, appends
// a record to the tracked history and shows the latest record in docs/router-eval.md.
// Spends money per call; refuses to run without a real OPENAI_API_KEY.
tasks.register<JavaExec>("routerEval") {
    group = "verification"
    description = "Scores the LLM router against the real model (outside the gate; needs OPENAI_API_KEY)."
    classpath = eval.runtimeClasspath
    mainClass.set("com.symptree.core.eval.RouterEvalMainKt")
    workingDir = rootProject.projectDir
    // Outside build/, so `clean` does not erase a run that was paid for.
    args(
        rootProject.layout.projectDirectory.dir("eval-results").asFile.absolutePath,
        layout.projectDirectory.file("router-eval-history.jsonl").asFile.absolutePath,
    )
    // The page the latest record goes into is EvalReport.PAGE, resolved against workingDir.
}

// The eval harness's own tests: no real model, and not part of `test` or `check`.
tasks.register<Test>("routerEvalTest") {
    group = "verification"
    description = "Tests the router eval harness itself against a stand-in client (outside the gate)."
    testClassesDirs = evalTest.output.classesDirs
    classpath = evalTest.runtimeClasspath
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) = Unit
        override fun beforeTest(testDescriptor: TestDescriptor) = Unit
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null) {
                println("executed ${result.testCount - result.skippedTestCount}")
            }
        }
    })
}

tasks {
    shadowJar {
        isZip64 = true
        duplicatesStrategy = DuplicatesStrategy.WARN
        mergeServiceFiles()

        archiveBaseName.set("core")
        archiveClassifier.set("")
        archiveVersion.set("")
        manifest {
            attributes["Main-Class"] = "com.symptree.core.CoreAppKt"
        }
    }
}
