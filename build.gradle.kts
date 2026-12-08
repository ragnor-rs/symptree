plugins {
    base
    kotlin("jvm") apply false
    id("com.gradleup.shadow") apply false
    id("io.gitlab.arturbosch.detekt")
    id("com.autonomousapps.dependency-analysis")
}

group = "com.symptree"
version = "0.3.0"

// admin-panel is a Node/Vite SPA (FR-XKH348) — it owns its own build.gradle.kts
// (base + Exec tasks) and must NOT get the Kotlin/detekt/dep-analysis plugins.
configure(subprojects.filter { it.name != "admin-panel" }) {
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
        // them current, every client's tests decode them. Declared as an input
        // so a changed fixture re-runs the tests that read it.
        val contracts = rootProject.layout.projectDirectory.dir("contracts")
        inputs.dir(contracts)
            .withPropertyName("contracts")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("symptree.contracts.dir", contracts.asFile.absolutePath)
    }
}
