plugins {
    base
    kotlin("jvm") apply false
    id("com.gradleup.shadow") apply false
    id("io.gitlab.arturbosch.detekt")
    id("com.autonomousapps.dependency-analysis")
}

group = "com.symptree"
version = "0.3.0"

// admin-panel (Node/Vite SPA, FR-XKH348) and mcp-gateway (Go, FR-QS8646) own
// their build.gradle.kts (base + Exec tasks) and must NOT get the
// Kotlin/detekt/dep-analysis plugins.
val nonJvmModules = setOf("admin-panel", "mcp-gateway")
configure(subprojects.filter { it.name !in nonJvmModules }) {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }

    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "io.gitlab.arturbosch.detekt")
    apply(plugin = "com.autonomousapps.dependency-analysis")

    configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
        buildUponDefaultConfig = true
        config.setFrom(rootProject.files("detekt.yml"))
    }

    tasks.withType<Test> {
        useJUnitPlatform()

        // Golden wire-contract fixtures (contracts/README.md): core's tests keep
        // them current, every client's tests decode them.
        jvmArgumentProviders.add(ContractsDir(rootProject.layout.projectDirectory.dir("contracts")))
    }
}

/**
 * Hands the contracts directory to a test JVM as `-Dsymptree.contracts.dir`.
 * Only the fixture files are a task input, keyed by their path relative to the
 * directory, so a changed fixture re-runs the tests that read it while the
 * checkout's absolute path and the directory's prose stay out of the cache key.
 * A missing directory is an empty input rather than a validation failure, so
 * core's fixture test can still run and write it.
 */
class ContractsDir(
    @get:Internal val dir: Directory,
) : CommandLineArgumentProvider {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val fixtures: FileTree = dir.asFileTree.matching { include("**/*.json") }

    override fun asArguments(): Iterable<String> =
        listOf("-Dsymptree.contracts.dir=${dir.asFile.absolutePath}")
}
