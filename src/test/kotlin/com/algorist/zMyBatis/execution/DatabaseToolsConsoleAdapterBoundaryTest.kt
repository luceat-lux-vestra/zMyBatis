package com.algorist.zMyBatis.execution

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseToolsConsoleAdapterBoundaryTest {

    @Test
    fun `registered action keeps low level Database Tools mechanics behind delivery adapter`() {
        val action = source("src/main/kotlin/com/algorist/zMyBatis/MyBatisExecuteAction.kt")
        val delivery = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/LeapExecutionDeliveryCoordinator.kt"
        )

        assertTrue(delivery.contains("consoleAdapter.acquireAndDeliverConsole("))
        assertTrue(delivery.contains("NativeExecutionPlanMaterializer.materialize(plan, lexicalValidator)"))
        assertTrue(delivery.contains("nativeBackend.execute("))
        assertFalse(action.contains("JdbcConsole.newConsole"))
        assertFalse(action.contains(".switchSchema("))
        assertFalse(action.contains("JdbcConsoleProvider.findScriptModelNoInject"))
        assertFalse(action.contains("JdbcConsoleProvider.doRunQueryInConsole"))
        assertFalse(action.contains("WriteCommandAction.runWriteCommandAction"))
        assertFalse(action.contains("FileEditorManager.getInstance"))
        assertFalse(action.contains("project.getService(FileEditorManager::class.java)"))
    }

    @Test
    fun `adapter reuses chooses or creates a console without opening a console tab`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )

        assertTrue(adapter.contains("DatabaseSessionManager.getSessions(project, sessionDataSource)"))
        assertTrue(adapter.contains("session.clients"))
        assertTrue(adapter.contains(".filterIsInstance<JdbcConsole>()"))
        assertTrue(adapter.contains("cache.rememberedConsole(resourceKey, it)"))
        assertTrue(adapter.contains("cache.rememberConsole(resourceKey, targetId, console)"))
        assertTrue(adapter.contains("console.file.virtualFile?.name == mapperName"))
        assertTrue(adapter.contains("JBPopupFactory.getInstance().createActionGroupPopup("))
        assertTrue(adapter.contains("\"Choose Database Console\""))
        assertTrue(adapter.contains("\"Create New Console\""))
        assertTrue(adapter.contains("DatabaseSessionManager.getSession(project, dataSource)"))
        assertTrue(adapter.contains("JdbcConsole.newConsole(project)"))
        assertTrue(adapter.contains(".useSession(requestedSession)"))
        assertFalse(adapter.contains("session.attach(console)"))
        assertTrue(adapter.contains("nextConsoleName("))
        assertTrue(adapter.contains("return \"\$mapperName - zMyBatis\""))
        assertTrue(adapter.contains("cache.putEphemeral(ownershipKey, console, targetId)"))
        assertTrue(adapter.contains(".switchSchema("))
        assertTrue(adapter.contains("JdbcConsoleProvider.findScriptModelNoInject"))
        assertFalse(adapter.contains("JdbcConsoleProvider.doRunQueryInConsole("))
        assertTrue(adapter.contains("console.beforeExecuteQueries(approvedModel)"))
        assertTrue(adapter.contains("console.executeQueries(consoleEditor, approvedModel, info.execOption)"))
        assertFalse(adapter.contains("observeSchemaProbe"))
        assertFalse(adapter.contains("ZMYBATIS_592_SCHEMA_DISPATCH"))
        assertFalse(adapter.contains("saveAllDocuments("))
        assertTrue(adapter.contains("editorFactory.createEditor(consoleDoc, project)"))
        assertTrue(adapter.contains("editorFactory.releaseEditor(transientEditor)"))

        assertFalse(adapter.contains("CustomerMapper.xml"))
        assertFalse(adapter.contains("OpenFileDescriptor"))
        assertFalse(adapter.contains(".navigate("))
        assertFalse(adapter.contains("requestFocusInWindow"))
        assertFalse(adapter.contains("FileEditorManagerEx"))
        assertFalse(adapter.contains("FileEditorOpenOptions"))
        assertFalse(adapter.contains("FileEditorOpenRequest"))
        assertFalse(adapter.contains("requestOpenFile("))

        assertFalse(adapter.contains("ExecutionTargetDescriptorStore"))
        assertFalse(adapter.contains("StoredExecutionTargetBridge"))
        assertFalse(adapter.contains("PropertiesComponent"))
        assertFalse(adapter.contains("ZMyBatisSettings"))
        assertFalse(adapter.contains("CopyPasteManager"))
        assertFalse(adapter.contains("Messages.show"))
    }

    @Test
    fun `adapter chooser scheduling never becomes editor-tab navigation`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val approval = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/LeapExecutionApprovalAdapter.kt"
        )

        assertTrue(adapter.contains("ApplicationManager.getApplication().invokeLater"))
        assertTrue(adapter.contains("ModalityState.any()"))
        assertFalse(adapter.contains("OpenFileDescriptor"))
        assertFalse(adapter.contains(".navigate("))
        assertFalse(approval.contains("ModalityState.any()"))
        assertTrue(approval.contains("ModalityState.defaultModalityState()"))
    }

    @Test
    fun `REUSE lease is held through terminal execution instead of acquisition only`() {
        val adapter = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt"
        )
        val delivery = source(
            "src/main/kotlin/com/algorist/zMyBatis/execution/LeapExecutionDeliveryCoordinator.kt"
        )

        assertTrue(adapter.contains("cache.beginReuseLease(resourceKey)"))
        assertTrue(adapter.contains("cache.endReuseLease(resourceKey)"))
        assertTrue(adapter.contains("onConsoleReady: (JdbcConsole, () -> Boolean, () -> Unit) -> Unit"))
        assertTrue(delivery.contains("onConsoleReady = { console, approvedTargetCheck, releaseConsole ->"))
        assertTrue(delivery.contains("onFinished = releaseConsole"))
        assertFalse(adapter.contains("beginSelection("))
        assertFalse(adapter.contains("endSelection("))
    }

    @Test
    fun `source isolation governs discovery cached reuse delivery and write boundary`() {
        val adapter = source("src/main/kotlin/com/algorist/zMyBatis/execution/DatabaseToolsConsoleAdapter.kt")
        val delivery = source("src/main/kotlin/com/algorist/zMyBatis/execution/LeapExecutionDeliveryCoordinator.kt")
        val backend = source("src/main/kotlin/com/algorist/zMyBatis/execution/NativeConsoleSqlTextBackend.kt")

        val acquire = delivery.substringAfter("consoleAdapter.acquireAndDeliverConsole(")
            .substringBefore("onConsoleReady =")
        val dispatch = delivery.substringAfter("nativeBackend.execute(")
            .substringBefore("onFinished =")
        assertTrue(acquire.contains("protectedSourceIds = authority.sourceRevisions.keys"))
        assertTrue(dispatch.contains("protectedSourceIds = authority.sourceRevisions.keys"))
        assertTrue(backend.substringAfter("consoleAdapter.executeSql(").contains("protectedSourceIds = protectedSourceIds"))
        assertTrue(adapter.contains(".filter { console -> isEligibleConsole(console, protectedSourceIds) }"))
        assertTrue(adapter.contains("?.takeIf { isEligibleConsole(it, protectedSourceIds) }"))
        val acquisition = adapter.substringAfter("fun deliver(").substringBefore("fun createAndDeliver(")
        assertTrue(acquisition.indexOf("!isEligibleConsole(console, protectedSourceIds)") in
            0 until acquisition.indexOf("switchSchemaOnConsole(console, schema)"))
        // Secondary structural guard: the live datasource refusal precedes
        // all schema-switch operations, including explicit-schema invocations.
        val targetGuard = acquisition.indexOf("!belongsToApprovedDataSource(console, dataSource, local, approvedSession, targetId)")
        val schemaSwitch = acquisition.indexOf("switchSchemaOnConsole(console, schema)")
        assertTrue(targetGuard in 0 until schemaSwitch)
        val rejection = acquisition.substring(targetGuard, schemaSwitch)
        assertTrue(rejection.contains("reject(DatabaseToolsConsoleAcquisitionFailure.ConsoleTargetMismatch)"))
        assertTrue(rejection.contains("return"))
        val write = adapter.substringAfter("WriteCommandAction.runWriteCommandAction(project, \"zMyBatis: Inject SQL\"")
        val guardedMutation = write.substringAfter("if (surfaceStillIsolated()) {")
            .substringBefore("\n                    }\n", missingDelimiterValue = "")
        assertTrue("isolation guard body boundary must exist", guardedMutation.isNotEmpty())
        assertTrue(guardedMutation.contains("consoleDoc.setText(sql)"))
        assertTrue(guardedMutation.contains("consoleEditor.selectionModel.setSelection(0, sql.length)"))
        assertTrue(guardedMutation.contains("consoleEditor.caretModel.moveToOffset(0)"))
        assertTrue(guardedMutation.indexOf("originalText = consoleDoc.text") in
            0 until guardedMutation.indexOf("consoleDoc.setText(sql)"))
        assertTrue(guardedMutation.indexOf("ownedRevision = consoleDoc.modificationStamp") >
            guardedMutation.indexOf("consoleDoc.setText(sql)"))
        assertFalse(write.replace(guardedMutation, "").contains("consoleDoc.setText(sql)"))
        assertFalse(write.replace(guardedMutation, "").contains("consoleEditor.selectionModel.setSelection("))
        assertFalse(write.replace(guardedMutation, "").contains("consoleEditor.caretModel.moveToOffset("))
        assertTrue(adapter.contains("consoleEditor.document === consoleDoc"))
        assertTrue(adapter.contains("consoles.isEmpty() -> createAndDeliver(sessionDataSource, allConsoles)"))
        assertTrue(adapter.contains("onCreate = { createAndDeliver(sessionDataSource, allConsoles) }"))
        val postPreflight = adapter
            .substringAfter("if (!console.beforeExecuteQueries(approvedModel)) {", missingDelimiterValue = "")
            .substringBefore("console.executeQueries(consoleEditor, approvedModel, info.execOption)", missingDelimiterValue = "")
        assertTrue("post-preflight refusal block must exist", postPreflight.isNotEmpty())
        listOf(
            "stage=after-preflight",
            "console unavailable after native preflight",
            "console editor unavailable after native preflight",
            "unsafe native console surface after native preflight",
            "native script admission refused after native preflight",
        ).forEach { message ->
            assertTrue("post-preflight refusal log must contain: $message", postPreflight.contains(message))
        }
        val leaseGuardMarker = "if (!cache.beginReuseLease(consoleLeaseKey)) {"
        val leaseGuardStart = acquisition.indexOf(leaseGuardMarker)
        val leaseGuardEnd = if (leaseGuardStart >= 0) acquisition.indexOf("return", leaseGuardStart) else -1
        assertTrue("console lease guard must exist", leaseGuardStart >= 0 && leaseGuardEnd > leaseGuardStart)
        val consoleLeaseGuard = acquisition.substring(leaseGuardStart, leaseGuardEnd)
        assertTrue(
            "newly created console must be disposed if console lease acquisition fails",
            consoleLeaseGuard.contains("if (createdByZMyBatis && console.isValid) Disposer.dispose(console)"),
        )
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
