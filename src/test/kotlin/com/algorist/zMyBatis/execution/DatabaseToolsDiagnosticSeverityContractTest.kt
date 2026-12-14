package com.algorist.zMyBatis.execution

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseToolsDiagnosticSeverityContractTest {

    @Test
    fun `handled Database Tools exceptions are non fatal while fatal throwables are rethrown`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )

        assertTrue(adapter.contains("catch (ex: ProcessCanceledException)"))
        assertTrue(adapter.contains("catch (ex: Exception)"))
        assertTrue(adapter.contains("catch (fatal: Throwable)"))

        assertTrue(adapter.contains("zMyBatis: console acquisition failed"))
        assertTrue(adapter.contains("zMyBatis: schema switch failed"))
        assertTrue(adapter.contains("zMyBatis: SQL execution failed"))

        listOf(
            "data object SchemaSwitchFailed",
            "data object ConsoleCreationFailed",
            "data object ConsoleSelectionUnavailable",
            "data object EditorUnavailable",
            "data object ExecutionFailed",
        ).forEach { payloadFreeFailure ->
            assertTrue("handled failure must remain typed without raw payload: $payloadFreeFailure", adapter.contains(payloadFreeFailure))
        }
        assertFalse(adapter.contains("detail = ex.message"))
        assertFalse(adapter.contains("ex.message ?: ex.javaClass.simpleName"))

        assertFalse(adapter.contains("LOG.error(\"zMyBatis: failed to create console"))
        assertFalse(adapter.contains("LOG.error(\"zMyBatis: execution failed\""))
        assertFalse(adapter.contains("console editor-open failure"))

        val fatalErrorCalls = Regex("""LOG\.error\("zMyBatis: fatal [^"]+", fatal\)""")
            .findAll(adapter)
            .count()
        // Console acquisition, schema switch and SQL dispatch keep fatal Throwable semantics.
        assertEquals(3, fatalErrorCalls)

        val fatalRethrows = Regex("""catch \(fatal: Throwable\) \{[\s\S]*?throw fatal""")
            .findAll(adapter)
            .count()
        assertEquals(3, fatalRethrows)
    }

    @Test
    fun `cleanup does not swallow cancellation or JVM errors`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val cleanup = adapter.substringAfter("internal fun preserveNativeRollbackFailure(")
            .substringBefore("internal fun restoreOwnedConsoleDocument(")

        assertTrue(cleanup.contains("cleanup is ProcessCanceledException || cleanup !is Exception"))
        assertTrue(cleanup.contains("if (exceptionalCleanup && !primaryPropagates)"))
        assertTrue(cleanup.contains("throw cleanup"))
        assertTrue(cleanup.contains("primary.addSuppressed(cleanup)"))
    }

    private fun source(relativePath: String): String =
        Files.readString(repositoryRoot().resolve(relativePath))

    private fun repositoryRoot(): Path {
        var current = Path.of("").toAbsolutePath().normalize()
        while (true) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
                return current
            }
            current = current.parent ?: error("Repository root not found")
        }
    }
}
