package com.algorist.zMyBatis.execution

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseToolsExecutionResourceValidityContractTest {

    @Test
    fun `execute rejects disposed console before resource dereference`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val executeSql = adapter
            .substringAfter("fun executeSql(")
            .substringBefore("@Suppress(\"UsePropertyAccessSyntax\", \"TooGenericExceptionCaught\"")

        val disposedCheck = executeSql.indexOf("!console.isValid")
        val documentAccess = executeSql.indexOf("val consoleDoc = console.document")
        val editorLookup = executeSql.indexOf("editorFactory.getEditors(consoleDoc, project)")

        assertTrue("executeSql must check console disposal", disposedCheck >= 0)
        assertTrue("console disposal must be checked before document access", documentAccess > disposedCheck)
        assertTrue("editor lookup must happen only after validated document access", editorLookup > documentAccess)
        assertTrue(
            "disposed console must become a typed execution failure",
            executeSql.contains("fail(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)"),
        )
    }

    @Test
    fun `missing persistent editor uses one transient off-screen editor and releases it`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val executeSql = adapter
            .substringAfter("fun executeSql(")
            .substringBefore("@Suppress(\"UsePropertyAccessSyntax\", \"TooGenericExceptionCaught\"")

        assertTrue(
            "existing editor lookup must exclude disposed editors",
            executeSql.contains("firstOrNull { it is EditorEx && !it.isDisposed }"),
        )
        val create = executeSql.indexOf("editorFactory.createEditor(consoleDoc, project)")
        val execute = executeSql.indexOf("deliver(editor)", create)
        val release = executeSql.indexOf("editorFactory.releaseEditor(transientEditor)", create)

        assertTrue("transient editor must be created only when no live editor exists", create >= 0)
        assertTrue("transient editor must drive the same execution boundary", execute > create)
        assertTrue("transient editor cleanup must enclose dispatch", release in (create + 1) until execute)
        assertTrue(executeSql.contains("withNativeExecutionCleanup(onFinished)"))
        assertTrue(executeSql.contains("withNativeExecutionCleanup({ editorFactory.releaseEditor(transientEditor) })"))
        assertTrue(executeSql.contains("val editor = transientEditor as? EditorEx"))
        assertTrue("shipping execution must not navigate to a console tab", !executeSql.contains("OpenFileDescriptor"))
        assertTrue("shipping execution must not request console focus", !executeSql.contains("requestFocusInWindow"))
    }

    @Test
    fun `perform execution revalidates console and editor before native query`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val perform = adapter
            .substringAfter("private fun performExecution(")
            .substringBefore("internal class ConsoleDocumentChangeGuard")

        val firstDisposedCheck = perform.indexOf("!console.isValid")
        val documentAccess = perform.indexOf("val consoleDoc = console.document")
        val firstEditorCheck = perform.indexOf("consoleEditor.isDisposed")
        val nativePreflight = perform.indexOf("console.beforeExecuteQueries(approvedModel)")
        val nativeQuery = perform.indexOf("console.executeQueries(consoleEditor, approvedModel, info.execOption)")
        val lastProjectCheck = perform.lastIndexOf("if (isProjectUnavailable())", nativeQuery)
        val lastDisposedCheck = perform.lastIndexOf("!console.isValid")
        val lastEditorCheck = perform.lastIndexOf("consoleEditor.isDisposed")

        assertTrue("performExecution must check console before document access", firstDisposedCheck >= 0)
        assertTrue(documentAccess > firstDisposedCheck)
        assertTrue("performExecution must check editor before document access", firstEditorCheck >= 0)
        assertTrue(documentAccess > firstEditorCheck)

        assertTrue("native preflight must precede direct dispatch", nativePreflight >= 0 && nativeQuery > nativePreflight)
        assertTrue("project lifecycle must be revalidated after native preflight", lastProjectCheck > nativePreflight)
        val afterPreflight = perform.substring(nativePreflight, nativeQuery)
        assertTrue(afterPreflight.contains("!preExecutionCheck()"))
        val delivery = source("src/main/kotlin/com/algorist/zMyBatis/execution/LeapExecutionDeliveryCoordinator.kt")
        val targetCheck = adapter.substringAfter("fun approvedTargetCheck(").substringBefore("fun executeSql(")
        val acquisition = adapter.substringAfter("fun deliver(").substringBefore("fun createAndDeliver(")
        val membership = adapter.substringAfter("private fun belongsToApprovedDataSource(")
            .substringBefore("private fun approvedTargetCheck(")
        assertTrue(acquisition.indexOf("!belongsToApprovedDataSource(") in
            0 until acquisition.indexOf("switchSchemaOnConsole(console, schema)"))
        assertTrue(acquisition.contains("onConsoleReady(console, approvedTargetCheck, releaseAll)"))
        assertTrue(membership.contains("session === approvedSession && session.clients.any { client -> client === console }"))
        assertTrue(membership.contains("DbImplUtil.getMaybeLocalDataSource(dataSource) === local"))
        assertTrue(targetCheck.contains("belongsToApprovedDataSource(console, dataSource, local, approvedSession, targetId)"))
        assertTrue(targetCheck.contains("SearchPath.of(ObjectPath.create(approvedName, approvedKind))"))
        assertTrue(targetCheck.contains("console.session,"))
        assertTrue(targetCheck.contains("console.searchPath,"))
        assertTrue(delivery.contains("onConsoleReady = { console, approvedTargetCheck, releaseConsole ->"))
        assertTrue(delivery.contains(") && approvedTargetCheck()"))
        assertTrue(afterPreflight.contains("!surfaceStillIsolated()"))
        assertTrue(afterPreflight.contains("consoleDoc.modificationStamp != approvedRevision"))
        assertTrue(afterPreflight.contains("!changeGuard.unchangedSince(generation)"))
        assertTrue(perform.indexOf("val approvedStatementRanges =") in 0 until nativePreflight)
        assertTrue(afterPreflight.contains("!= approvedStatementRanges"))
        assertTrue(afterPreflight.contains("!isApprovedNativeScript(info, consoleEditor, approvedModel, sql)"))
        assertTrue(perform.contains("withNativeExecutionCleanup({ changeGuard.close() })"))
        assertTrue(afterPreflight.contains("restoreAfterMutation()"))
        assertTrue(afterPreflight.contains("DatabaseToolsSqlExecutionFailure.PreflightRefused"))
        val restore = adapter.substringAfter("internal fun restoreOwnedConsoleDocument(")
        assertTrue(restore.indexOf("WriteCommandAction.runWriteCommandAction(project)") in
            0 until restore.indexOf("document.modificationStamp == ownedRevision"))
        assertTrue(restore.indexOf("document.modificationStamp == ownedRevision") in
            0 until restore.indexOf("document.replaceString(0, document.textLength, originalText)"))
        assertTrue("project lifecycle must be rechecked after console document mutation", lastProjectCheck >= 0)
        val finalProjectBranch = perform.substring(lastProjectCheck, lastDisposedCheck)
        assertTrue(
            "lifecycle closure after document mutation must attempt ownership-guarded restoration",
            finalProjectBranch.contains("restoreAfterMutation()"),
        )
        assertTrue("console must be rechecked after native preflight", lastDisposedCheck > nativePreflight)
        assertTrue(nativeQuery > lastDisposedCheck)
        assertTrue("editor must be rechecked after native preflight", lastEditorCheck > nativePreflight)
        assertTrue(nativeQuery > lastEditorCheck)
    }

    @Test
    fun `registered action preserves typed sql execution failure diagnostics`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val action = source(
            "src/main/kotlin/com/algorist/zMyBatis/MyBatisExecuteAction.kt"
        )

        assertTrue(
            "adapter must declare typed console-unavailable execution failure",
            adapter.contains("data object ConsoleUnavailable : DatabaseToolsSqlExecutionFailure"),
        )
        assertTrue(
            "registered action must preserve typed delivery failure classification",
            action.contains("is LeapExecutionDeliveryFailure.NativeExecutionFailed"),
        )
        assertTrue(action.contains("\"native-execution-failed:\""))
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
