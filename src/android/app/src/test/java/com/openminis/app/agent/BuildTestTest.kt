package com.openminis.app.agent

import com.openminis.app.agent.BuildTest.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch2-build] Command detection and log condensing. */
class BuildTestTest {

    private fun commands(files: BuildTest.ProjectFiles): List<String> =
        BuildTest.detect(files).map { it.command }

    @Test
    fun `gradle wrapper project`() {
        val detected = BuildTest.detect(
            BuildTest.ProjectFiles(setOf("gradlew", "settings.gradle.kts", "build.gradle.kts")),
        )
        assertEquals(
            listOf("./gradlew assembleDebug", "./gradlew test", "./gradlew lint"),
            detected.map { it.command },
        )
        assertEquals(listOf(Kind.BUILD, Kind.TEST, Kind.LINT), detected.map { it.kind })
    }

    @Test
    fun `node scripts only when they exist, manager from lockfile`() {
        val files = BuildTest.ProjectFiles(
            names = setOf("package.json", "pnpm-lock.yaml"),
            packageJson = """{"name":"x","scripts":{"build":"tsc","test":"vitest","dev":"vite"}}""",
        )
        assertEquals(listOf("pnpm run build", "pnpm test"), commands(files))
    }

    @Test
    fun `cargo go python flutter make`() {
        assertTrue(commands(BuildTest.ProjectFiles(setOf("Cargo.toml"))).contains("cargo test"))
        assertTrue(commands(BuildTest.ProjectFiles(setOf("go.mod"))).contains("go test ./..."))
        assertTrue(commands(BuildTest.ProjectFiles(setOf("pyproject.toml"))).contains("python3 -m pytest -q"))
        assertTrue(commands(BuildTest.ProjectFiles(setOf("pubspec.yaml"))).contains("flutter test"))
        val make = BuildTest.ProjectFiles(
            names = setOf("Makefile"),
            makefile = "build:\n\tcc main.c\n\ntest:\n\t./run-tests\n\n.PHONY: build test\n",
        )
        assertEquals(listOf("make build", "make test"), commands(make))
    }

    @Test
    fun `nothing recognised, nothing invented`() {
        assertTrue(BuildTest.detect(BuildTest.ProjectFiles(setOf("README.md"))).isEmpty())
        // package.json without scripts offers nothing.
        assertTrue(
            BuildTest.detect(
                BuildTest.ProjectFiles(setOf("package.json"), packageJson = """{"name":"x"}"""),
            ).isEmpty(),
        )
    }

    @Test
    fun `package scripts parsing stays inside the scripts object`() {
        val scripts = BuildTest.packageScripts(
            """{"scripts":{"build":"x"},"dependencies":{"test":"1.0"}}""",
        )
        assertEquals(setOf("build"), scripts)
    }

    @Test
    fun `condense keeps verdict counts errors and tail, bounded`() {
        val output = buildString {
            append("\u001B[31mFooTest FAILED\u001B[0m\n")
            append("error: cannot find symbol Bar\n")
            append("12 passed, 2 failed\n")
            repeat(200) { append("noise line $it with some text to fill the log\n") }
            append("BUILD FAILED in 9s\n")
        }
        val condensed = BuildTest.condense(output, exitCode = 1, command = "./gradlew test")
        assertTrue(condensed.startsWith("FAIL (exit 1): ./gradlew test"))
        assertTrue(condensed.contains("12 passed"))
        assertTrue(condensed.contains("cannot find symbol"))
        assertTrue(condensed.contains("BUILD FAILED"))
        assertFalse(condensed.contains("\u001B"))
        assertTrue(condensed.length <= BuildTest.CONDENSED_MAX_CHARS + 20)
    }

    @Test
    fun `condense pass`() {
        val condensed = BuildTest.condense("ok\n3 passed\n", 0, "pytest")
        assertTrue(condensed.startsWith("PASS (exit 0): pytest"))
    }
}
