package com.algorist.zMyBatis

import com.algorist.zMyBatis.execution.DatabaseToolsConsoleAcquisitionFailure
import com.algorist.zMyBatis.execution.DatabaseToolsSqlExecutionFailure
import com.algorist.zMyBatis.execution.LeapActionContextAdmissionFailure
import com.algorist.zMyBatis.execution.LeapExecutionDeliveryFailure
import com.algorist.zMyBatis.execution.LeapExecutionInvocationFailure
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

    @Test
    fun `action failure presentation exposes redacted reason codes for non native refusals`() {
        val taskFailed = LeapActionContextAdmissionFailure.InvocationFailed(
            LeapExecutionInvocationFailure.DeliveryFailed(
                LeapExecutionDeliveryFailure.CandidatePreparationTaskFailed(IllegalStateException::class.java),
            ),
        )
        assertEquals(
            "invocation-failed:delivery-failed:candidate-preparation-task-failed:java.lang.IllegalStateException",
            leapActionFailureDiagnosticCode(taskFailed),
        )
        val taskPresentation = leapActionFailurePresentation(taskFailed)
        assertEquals("zMyBatis: Execution Preparation Interrupted", taskPresentation.title)
        assertTrue(taskPresentation.message.contains("No SQL was executed"))
        assertTrue(taskPresentation.message.contains("Reason: invocation-failed:delivery-failed:candidate-preparation-task-failed:java.lang.IllegalStateException"))

        val reuseBusy = LeapActionContextAdmissionFailure.InvocationFailed(
            LeapExecutionInvocationFailure.DeliveryFailed(
                LeapExecutionDeliveryFailure.ConsoleAcquisitionFailed(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy),
            ),
        )
        val reusePresentation = leapActionFailurePresentation(reuseBusy)
        assertEquals("zMyBatis: Execution Refused", reusePresentation.title)
        assertTrue(reusePresentation.message.contains("already in progress"))
        assertTrue(reusePresentation.message.contains("Reason: invocation-failed:delivery-failed:console-acquisition-failed:ReuseBusy"))

        val schemaSwitchFailed = LeapActionContextAdmissionFailure.InvocationFailed(
            LeapExecutionInvocationFailure.DeliveryFailed(
                LeapExecutionDeliveryFailure.ConsoleAcquisitionFailed(DatabaseToolsConsoleAcquisitionFailure.SchemaSwitchFailed),
            ),
        )
        val schemaPresentation = leapActionFailurePresentation(schemaSwitchFailed)
        assertEquals("zMyBatis: Execution Refused", schemaPresentation.title)
        assertTrue(schemaPresentation.message.contains("switch the selected Database Tools console"))
        assertTrue(schemaPresentation.message.contains("Reason: invocation-failed:delivery-failed:console-acquisition-failed:SchemaSwitchFailed"))

        val targetMismatch = LeapActionContextAdmissionFailure.InvocationFailed(
            LeapExecutionInvocationFailure.DeliveryFailed(
                LeapExecutionDeliveryFailure.ConsoleAcquisitionFailed(DatabaseToolsConsoleAcquisitionFailure.ConsoleTargetMismatch),
            ),
        )
        val targetPresentation = leapActionFailurePresentation(targetMismatch)
        assertEquals("zMyBatis: Execution Refused", targetPresentation.title)
        assertTrue(targetPresentation.message.contains("No SQL was dispatched"))
        assertTrue(targetPresentation.message.contains("Reason: invocation-failed:delivery-failed:console-acquisition-failed:ConsoleTargetMismatch"))

        val deliveryInvalidated = LeapActionContextAdmissionFailure.InvocationFailed(
            LeapExecutionInvocationFailure.DeliveryFailed(LeapExecutionDeliveryFailure.InvocationInvalidated),
        )
        val invalidatedPresentation = leapActionFailurePresentation(deliveryInvalidated)
        assertEquals("zMyBatis: Execution Refused", invalidatedPresentation.title)
        assertTrue(invalidatedPresentation.message.contains("Reason: invocation-failed:delivery-failed:invocation-invalidated"))
    }
}
