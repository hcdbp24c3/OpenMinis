package com.openminis.app.agent

import android.content.Context
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [batch2-build] Build & Test dashboard logic: detect how a project is built
 * and checked, run one command, and condense the log.
 *
 * Detection is pure ([detect] over the project root's file names plus the
 * text of `package.json` / `Makefile` when present) so it is unit-tested
 * without a device. The runner executes in the sandbox project directory —
 * the same place `shell_execute` starts — and keeps the last result per
 * conversation in [results], which both the dashboard sheet and the
 * `build_test` tool read, so the user and the agent see the same outcome.
 *
 * Nothing is invented: a command is offered only when a marker file proves
 * the toolchain, and package scripts only when the script exists.
 */
object BuildTest {
    const val PANEL = "build"
    const val RUN_TIMEOUT_MS = 600_000L
    const val CONDENSED_MAX_CHARS = 4_000
    private const val MAX_COMMANDS = 8
    private const val MAX_READ_BYTES = 65_536L

    enum class Kind { BUILD, TEST, LINT }

    data class Detected(val kind: Kind, val label: String, val command: String, val source: String)

    data class Result(
        val command: String,
        val kind: Kind?,
        val exitCode: Int,
        val durationMs: Long,
        val condensedLog: String,
        val finishedAtMs: Long,
    ) {
        val passed: Boolean get() = exitCode == 0
    }

    /** What detection reads: root file names and two small files' text. */
    data class ProjectFiles(
        val names: Set<String>,
        val packageJson: String? = null,
        val makefile: String? = null,
    )

    // ------------------------------------------------------------------ pure

    fun detect(files: ProjectFiles): List<Detected> {
        val out = ArrayList<Detected>()
        fun add(kind: Kind, label: String, command: String, source: String) {
            if (out.none { it.command == command }) out.add(Detected(kind, label, command, source))
        }
        val names = files.names
        // Gradle (Android / JVM). The wrapper is the proof.
        if ("gradlew" in names) {
            val android = names.any { it.startsWith("settings.gradle") || it.startsWith("build.gradle") }
            add(Kind.BUILD, if (android) "Gradle assemble" else "Gradle build",
                if (android) "./gradlew assembleDebug" else "./gradlew build", "gradlew")
            add(Kind.TEST, "Gradle test", "./gradlew test", "gradlew")
            add(Kind.LINT, "Gradle lint", "./gradlew lint", "gradlew")
        } else if ("pom.xml" in names) {
            add(Kind.BUILD, "Maven package", "mvn -q package -DskipTests", "pom.xml")
            add(Kind.TEST, "Maven test", "mvn test", "pom.xml")
        }
        // Node: only scripts that exist, with the lockfile's package manager.
        if ("package.json" in names) {
            val pm = when {
                "pnpm-lock.yaml" in names -> "pnpm"
                "yarn.lock" in names -> "yarn"
                "bun.lockb" in names || "bun.lock" in names -> "bun"
                else -> "npm"
            }
            val scripts = packageScripts(files.packageJson)
            if ("build" in scripts) add(Kind.BUILD, "$pm build", "$pm run build", "package.json")
            if ("test" in scripts) {
                add(Kind.TEST, "$pm test", if (pm == "npm") "npm test" else "$pm test", "package.json")
            }
            if ("lint" in scripts) add(Kind.LINT, "$pm lint", "$pm run lint", "package.json")
            if ("typecheck" in scripts) add(Kind.LINT, "$pm typecheck", "$pm run typecheck", "package.json")
        }
        if ("Cargo.toml" in names) {
            add(Kind.BUILD, "Cargo build", "cargo build", "Cargo.toml")
            add(Kind.TEST, "Cargo test", "cargo test", "Cargo.toml")
            add(Kind.LINT, "Cargo clippy", "cargo clippy", "Cargo.toml")
        }
        if ("go.mod" in names) {
            add(Kind.BUILD, "Go build", "go build ./...", "go.mod")
            add(Kind.TEST, "Go test", "go test ./...", "go.mod")
            add(Kind.LINT, "Go vet", "go vet ./...", "go.mod")
        }
        if ("pyproject.toml" in names || "pytest.ini" in names || "setup.py" in names) {
            add(Kind.TEST, "pytest", "python3 -m pytest -q", "python")
            if ("pyproject.toml" in names) add(Kind.LINT, "Ruff", "ruff check .", "pyproject.toml")
        }
        if ("pubspec.yaml" in names) {
            add(Kind.BUILD, "Flutter build", "flutter build apk --debug", "pubspec.yaml")
            add(Kind.TEST, "Flutter test", "flutter test", "pubspec.yaml")
            add(Kind.LINT, "Flutter analyze", "flutter analyze", "pubspec.yaml")
        }
        // Makefile targets, only the conventional ones that exist.
        val targets = makeTargets(files.makefile)
        if ("build" in targets) add(Kind.BUILD, "make build", "make build", "Makefile")
        if ("test" in targets) add(Kind.TEST, "make test", "make test", "Makefile")
        if ("check" in targets && "test" !in targets) add(Kind.TEST, "make check", "make check", "Makefile")
        if ("lint" in targets) add(Kind.LINT, "make lint", "make lint", "Makefile")
        return out.take(MAX_COMMANDS)
    }

    /** Script names from package.json's "scripts" object (regex, no JSON dep). */
    internal fun packageScripts(packageJson: String?): Set<String> {
        if (packageJson.isNullOrBlank()) return emptySet()
        val scriptsAt = packageJson.indexOf("\"scripts\"")
        if (scriptsAt < 0) return emptySet()
        val open = packageJson.indexOf('{', scriptsAt)
        if (open < 0) return emptySet()
        var depth = 0
        var end = -1
        for (i in open until packageJson.length) {
            when (packageJson[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
        }
        if (end < 0) return emptySet()
        val body = packageJson.substring(open + 1, end)
        return Regex("""\"([A-Za-z0-9:_-]+)\"\s*:""").findAll(body).map { it.groupValues[1] }.toSet()
    }

    /** Target names at line starts in a Makefile. */
    internal fun makeTargets(makefile: String?): Set<String> {
        if (makefile.isNullOrBlank()) return emptySet()
        val out = HashSet<String>()
        for (line in makefile.lineSequence()) {
            if (line.startsWith("\t") || line.startsWith("#") || line.startsWith(" ")) continue
            val m = Regex("""^([A-Za-z0-9_.-]+)\s*:(?!=)""").find(line) ?: continue
            out.add(m.groupValues[1])
        }
        return out
    }

    private val ANSI = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
    private val ERROR_LINE = Regex(
        """(?i)\b(error|failed|failure|exception|fatal|panic|undefined reference|cannot find)\b|^FAIL\b|^--- FAIL""",
    )
    private val COUNT = Regex("""(?i)(\d+)\s+(passed|failed|failures?|errors?|tests?)\b""")

    /**
     * A short, agent-readable log: the verdict line, test counts when the
     * output states them, the first error lines, and the tail. Bounded.
     */
    fun condense(output: String, exitCode: Int, command: String): String {
        val clean = ANSI.replace(output, "").replace("\r\n", "\n").replace('\r', '\n')
        val lines = clean.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        val head = StringBuilder()
        head.append(if (exitCode == 0) "PASS" else "FAIL")
            .append(" (exit ").append(exitCode).append("): ").append(command)
        val counts = COUNT.findAll(clean).map { it.value.lowercase() }.distinct().take(4).toList()
        if (counts.isNotEmpty()) head.append("\nCounts: ").append(counts.joinToString(", "))
        val errors = lines.filter { ERROR_LINE.containsMatchIn(it) }.distinct().take(12)
        if (errors.isNotEmpty()) {
            head.append("\nKey lines:\n").append(errors.joinToString("\n") { it.take(300) })
        }
        val tail = lines.takeLast(20).filter { it !in errors }
        if (tail.isNotEmpty()) {
            head.append("\nTail:\n").append(tail.joinToString("\n") { it.take(300) })
        }
        val text = head.toString()
        return if (text.length <= CONDENSED_MAX_CHARS) text
        else text.take(CONDENSED_MAX_CHARS) + "\n… (condensed)"
    }

    /** One-line status for chips and tool results. */
    fun statusLine(result: Result): String =
        "${if (result.passed) "Passed" else "Failed"}: ${result.command} " +
            "(exit ${result.exitCode}, ${result.durationMs / 1000}s)"

    // ---------------------------------------------------------------- runner

    private val _results = MutableStateFlow<Map<String, Result>>(emptyMap())
    val results: StateFlow<Map<String, Result>> = _results.asStateFlow()

    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    fun lastResult(sessionId: String): Result? = _results.value[sessionId]
    fun isRunning(sessionId: String): Boolean = sessionId in _running.value

    private fun readSmall(file: File?): String? = try {
        if (file != null && file.isFile && file.length() in 1..MAX_READ_BYTES) file.readText() else null
    } catch (_: Exception) {
        null
    }

    /**
     * Detected commands for the conversation's project, read from the host
     * side of the sandbox mount (the way CustomCommands reads its files).
     * Empty when there is no project or nothing is recognised.
     */
    fun detectFor(context: Context, sessionId: String): Pair<String?, List<Detected>> {
        val dir = (if (sessionId.isEmpty()) null else SessionProject.get(context, sessionId))
            ?: return null to emptyList()
        val host = try {
            PRootKernel.resolveSessionHostPath(sessionId, dir, context)
        } catch (_: Exception) {
            null
        } ?: return dir to emptyList()
        val names = try {
            host.listFiles()?.map { it.name }?.toSet().orEmpty()
        } catch (_: Exception) {
            emptySet()
        }
        if (names.isEmpty()) return dir to emptyList()
        val files = ProjectFiles(
            names = names,
            packageJson = readSmall(File(host, "package.json")),
            makefile = readSmall(File(host, "Makefile")) ?: readSmall(File(host, "makefile")),
        )
        return dir to detect(files)
    }

    /**
     * Run [command] in [dir] for [sessionId] and record the result.
     * Callers gate approval first (the dashboard tap is the user's own
     * action; the tool goes through ShellApproval).
     */
    suspend fun run(
        sessionId: String,
        dir: String,
        command: String,
        kind: Kind?,
    ): Result {
        _running.value = _running.value + sessionId
        try {
            val started = System.currentTimeMillis()
            val outcome = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = SessionProject.wrapCommand(dir, command),
                timeout = RUN_TIMEOUT_MS,
            )
            val result = Result(
                command = command,
                kind = kind,
                exitCode = outcome.exitCode,
                durationMs = System.currentTimeMillis() - started,
                condensedLog = condense(outcome.output, outcome.exitCode, command),
                finishedAtMs = System.currentTimeMillis(),
            )
            _results.value = _results.value + (sessionId to result)
            return result
        } finally {
            _running.value = _running.value - sessionId
        }
    }

    /** Run a goal check command; returns exit code and a short output tail. */
    suspend fun runCheck(sessionId: String, dir: String, command: String): Pair<Int, String> {
        val outcome = ExecutionCoordinator.execute(
            sessionId = sessionId,
            command = SessionProject.wrapCommand(dir, command),
            timeout = GoalLoop.CHECK_TIMEOUT_MS,
        )
        val tail = ANSI.replace(outcome.output, "").lineSequence()
            .map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
            .takeLast(15).joinToString("\n") { it.take(300) }
        return outcome.exitCode to tail
    }
}
