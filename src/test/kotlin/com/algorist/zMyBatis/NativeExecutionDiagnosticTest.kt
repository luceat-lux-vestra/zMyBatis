package com.algorist.zMyBatis

import com.algorist.zMyBatis.execution.DatabaseToolsSqlExecutionFailure
import com.algorist.zMyBatis.execution.NativeConsoleSqlTextFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeExecutionDiagnosticTest {
    @Test
    fun `native execution reports leaf failures instead of wrapper class`() {
        val cases = mapOf(
            DatabaseToolsSqlExecutionFailure.InvocationInvalidated to "invocation-invalidated",
            DatabaseToolsSqlExecutionFailure.ConsoleUnavailable to "console-unavailable",
            DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe to "console-surface-unsafe",
            DatabaseToolsSqlExecutionFailure.EditorUnavailable to "console-editor-unavailable",
            DatabaseToolsSqlExecutionFailure.BlankSql to "blank-sql",
            DatabaseToolsSqlExecutionFailure.ScriptModelUnavailable to "script-model-unavailable",
            DatabaseToolsSqlExecutionFailure.NativeScriptUnsupported to "native-script-unsupported",
            DatabaseToolsSqlExecutionFailure.PreflightRefused to "native-preflight-refused",
            DatabaseToolsSqlExecutionFailure.PreparationFailed to "native-preparation-error",
            DatabaseToolsSqlExecutionFailure.ExecutionFailed to "native-execution-error",
        )

        cases.forEach { (failure, expected) ->
            val diagnostic = nativeExecutionDiagnostic(NativeConsoleSqlTextFailure.DatabaseTools(failure))
            assertEquals(expected, diagnostic.code)
            assertTrue(diagnostic.message.isNotBlank())
            if (failure == DatabaseToolsSqlExecutionFailure.ExecutionFailed) {
                assertFalse(diagnostic.message.contains("No SQL was dispatched"))
            } else {
                assertTrue(diagnostic.message.contains("No SQL was dispatched"))
            }
        }
    }
}
