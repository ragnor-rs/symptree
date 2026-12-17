// mcp-gateway — the Go MCP server for a patient's AI assistant (FR-QS8646).
// Like admin-panel, this module does NOT use the Kotlin/JVM plugins; it drives
// the Go toolchain through Exec tasks. Every check hangs off a task named
// `test`, so the project gate `./gradlew detekt test` covers the gateway
// (AC-QS8646.10).

plugins {
    base // clean / assemble / check / build lifecycle tasks
}

// Resolve a tool even when Gradle's PATH lacks the Homebrew bin dir. On CI the
// tools are on the PATH (actions/setup-go, golangci-lint-action), so the bare
// name is the fallback.
fun findExecutable(name: String): String {
    val candidates = listOf(
        "/opt/homebrew/bin/$name",
        "/usr/local/bin/$name",
        "/usr/local/go/bin/$name",
        System.getenv("HOME") + "/go/bin/$name",
    )
    return candidates.firstOrNull { file(it).exists() } ?: name
}

val goCmd = findExecutable("go")
val golangciLintCmd = findExecutable("golangci-lint")

val goSources = fileTree(projectDir) {
    include("**/*.go", "go.mod", "go.sum", ".golangci.yml")
    exclude("build/**", "tmp/**")
}

val goVet by tasks.registering(Exec::class) {
    description = "Run go vet over every package"
    group = "verification"
    workingDir = projectDir
    commandLine = listOf(goCmd, "vet", "./...")
    inputs.files(goSources)
}

val golangciLint by tasks.registering(Exec::class) {
    description = "Run golangci-lint over every package"
    group = "verification"
    workingDir = projectDir
    commandLine = listOf(golangciLintCmd, "run", "./...")
    inputs.files(goSources)
}

// AC-QS8646.6: the gateway reaches clinic data only through core's HTTP
// surface. Fails if any package in the module's build graph — its own or a
// dependency's — is database/sql or a known database driver.
val forbiddenImportPrefixes = listOf(
    "database/sql",
    "github.com/lib/pq",
    "github.com/jackc/pgx",
    "github.com/jackc/pgconn",
    "github.com/go-pg/",
    "github.com/uptrace/bun",
    "github.com/go-sql-driver/mysql",
    "github.com/mattn/go-sqlite3",
    "modernc.org/sqlite",
    "gorm.io/",
    "github.com/jmoiron/sqlx",
    "go.mongodb.org/mongo-driver",
    "github.com/redis/go-redis",
)

val noDatabaseDriver by tasks.registering {
    description = "Fail if the Go module imports a database driver (AC-QS8646.6)"
    group = "verification"
    inputs.files(goSources)
    doLast {
        val deps = providers.exec {
            workingDir = projectDir
            commandLine(goCmd, "list", "-deps", "./...")
        }.standardOutput.asText.get().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val hits = deps.filter { pkg -> forbiddenImportPrefixes.any { pkg == it.trimEnd('/') || pkg.startsWith(it) } }
        if (hits.isNotEmpty()) {
            throw GradleException(
                "mcp-gateway must not import a database driver (AC-QS8646.6); found:\n" +
                    hits.joinToString("\n") { "  $it" },
            )
        }
    }
}

// Named `test` so it joins the project-wide `./gradlew test` aggregate (the gate).
val test by tasks.registering(Exec::class) {
    description = "Run go test over every package, after vet, lint and the no-database check"
    group = "verification"
    workingDir = projectDir
    dependsOn(goVet, golangciLint, noDatabaseDriver)
    commandLine = listOf(goCmd, "test", "./...")
    inputs.files(goSources)
    inputs.dir(rootProject.layout.projectDirectory.dir("contracts"))
    // No outputs → always runs with the rest of the gate.
}

tasks.named("check") { dependsOn(test) }
