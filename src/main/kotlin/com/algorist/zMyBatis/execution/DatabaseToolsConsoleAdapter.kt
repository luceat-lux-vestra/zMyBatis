package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.services.ConsoleCacheService
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.console.session.DatabaseSessionManager
import com.intellij.database.model.DasNamespace
import com.intellij.database.psi.DbDataSource
import com.intellij.database.settings.DatabaseSettings
import com.intellij.database.util.DasUtil
import com.intellij.database.util.DbImplUtil
import com.intellij.database.util.ObjectPath
import com.intellij.database.util.SearchPath
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.LightVirtualFile
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface DatabaseToolsConsoleAcquisitionFailure {
    data object ReuseBusy : DatabaseToolsConsoleAcquisitionFailure
    data object SchemaSwitchFailed : DatabaseToolsConsoleAcquisitionFailure
    data object ConsoleCreationFailed : DatabaseToolsConsoleAcquisitionFailure
    data object ConsoleSelectionUnavailable : DatabaseToolsConsoleAcquisitionFailure
    data object ConsoleSurfaceUnavailable : DatabaseToolsConsoleAcquisitionFailure
}

internal sealed interface DatabaseToolsSqlExecutionFailure {
    data object InvocationInvalidated : DatabaseToolsSqlExecutionFailure
    data object ConsoleUnavailable : DatabaseToolsSqlExecutionFailure
    data object ConsoleSurfaceUnsafe : DatabaseToolsSqlExecutionFailure
    data object EditorUnavailable : DatabaseToolsSqlExecutionFailure
    data object BlankSql : DatabaseToolsSqlExecutionFailure
    data object ScriptModelUnavailable : DatabaseToolsSqlExecutionFailure
    data object ExecutionFailed : DatabaseToolsSqlExecutionFailure
}

/**
 * Project-scoped boundary for low-level JetBrains Database Tools console mechanics.
 *
 * This adapter prefers existing Database Tools console/session clients, remembers runtime
 * source+target selections, and creates one console only when no suitable client exists or the user
 * explicitly chooses creation. Existing consoles remain Database Tools-owned; only zMyBatis-created
 * consoles are lifecycle-owned here.
 * Target persistence, target selection, mapper/input semantics, preview/confirmation, and clipboard
 * policy remain outside.
 */
@Service(Service.Level.PROJECT)
internal class DatabaseToolsConsoleAdapter(private val project: Project) {

    companion object {
        private val LOG = Logger.getInstance(DatabaseToolsConsoleAdapter::class.java)

        fun getInstance(project: Project): DatabaseToolsConsoleAdapter = project.service()
    }

    // #592 SCHEMA EXPERIMENT ONLY. Witness exact reference identity at the
    // dispatch boundary for the three synthetic fixture queries. Never ship.
    private var schemaProbeConsole: WeakReference<JdbcConsole>? = null
    private var schemaProbeSession: WeakReference<Any>? = null

    private fun observeSchemaProbe(sql: String, console: JdbcConsole) {
        val phase = when {
            sql.startsWith("SELECT 'zmb592_a1' AS probe_phase,") -> "a1"
            sql.startsWith("SELECT 'zmb592_b' AS probe_phase,") -> "b"
            sql.startsWith("SELECT 'zmb592_a2' AS probe_phase,") -> "a2"
            else -> return
        }
        val session = console.session
        if (phase == "a1") {
            schemaProbeConsole = WeakReference(console)
            schemaProbeSession = session?.let { WeakReference<Any>(it) }
        }
        val sameConsole = schemaProbeConsole?.get() === console
        val sameSession = session != null && schemaProbeSession?.get() === session
        LOG.info("ZMYBATIS_592_SCHEMA_DISPATCH phase=$phase same_console=$sameConsole same_session=$sameSession")
        if (phase == "a2") {
            schemaProbeConsole = null
            schemaProbeSession = null
        }
    }

    private fun isProjectUnavailable(): Boolean =
        project.isDisposed || ConsoleCacheService.getInstance(project).isShuttingDown()

    private fun isEligibleConsole(console: JdbcConsole, protectedSourceIds: Set<SourceFileId>): Boolean =
        console.isValid && isStandaloneSqlConsoleSurface(console.file, console.document, protectedSourceIds)

    @Suppress("TooGenericExceptionCaught")
    fun acquireAndDeliverConsole(
        dataSource: DbDataSource,
        schema: DasNamespace?,
        targetId: ExecutionTargetId? = null,
        resourceKey: String,
        protectedSourceIds: Set<SourceFileId>,
        dataContext: DataContext? = null,
        onCancelled: () -> Unit = {},
        onConsoleReady: (JdbcConsole, () -> Unit) -> Unit,
        onFailure: (DatabaseToolsConsoleAcquisitionFailure) -> Unit,
    ) {
        if (isProjectUnavailable()) return

        val cache = ConsoleCacheService.getInstance(project)
        if (!cache.beginReuseLease(resourceKey)) {
            if (!isProjectUnavailable()) {
                onFailure(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy)
            }
            return
        }

        val sourceLeaseReleased = AtomicBoolean(false)
        fun releaseSourceLease() {
            if (sourceLeaseReleased.compareAndSet(false, true)) {
                cache.endReuseLease(resourceKey)
            }
        }

        fun fail(failure: DatabaseToolsConsoleAcquisitionFailure) {
            releaseSourceLease()
            if (!isProjectUnavailable()) {
                onFailure(failure)
            }
        }

        fun cancel() {
            releaseSourceLease()
            if (!isProjectUnavailable()) {
                onCancelled()
            }
        }

        fun deliver(
            console: JdbcConsole,
            remember: Boolean = true,
            createdByZMyBatis: Boolean = false,
        ) {
            if (isProjectUnavailable()) {
                releaseSourceLease()
                if (createdByZMyBatis && console.isValid) Disposer.dispose(console)
                return
            }
            // A Database Tools client may be attached to a mapper or an injected SQL fragment.
            // It must never be borrowed as a writable standalone query console.
            if (!isEligibleConsole(console, protectedSourceIds)) {
                if (createdByZMyBatis && console.isValid) Disposer.dispose(console)
                LOG.warn("zMyBatis: native console surface unavailable during acquisition")
                fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleSurfaceUnavailable)
                return
            }

            val consoleLeaseKey = consoleLeaseKey(console)
            if (!cache.beginReuseLease(consoleLeaseKey)) {
                fail(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy)
                return
            }
            val released = AtomicBoolean(false)
            val releaseAll = {
                if (released.compareAndSet(false, true)) {
                    cache.endReuseLease(consoleLeaseKey)
                    releaseSourceLease()
                }
            }

            if (schema != null && !switchSchemaOnConsole(console, schema)) {
                releaseAll()
                if (createdByZMyBatis && console.isValid) {
                    Disposer.dispose(console)
                }
                if (!isProjectUnavailable()) {
                    onFailure(DatabaseToolsConsoleAcquisitionFailure.SchemaSwitchFailed)
                }
                return
            }

            if (createdByZMyBatis) {
                val ownershipKey = "created-console:" + consoleLeaseKey(console)
                if (!cache.putEphemeral(ownershipKey, console, targetId)) {
                    releaseAll()
                    if (console.isValid) {
                        Disposer.dispose(console)
                    }
                    if (!isProjectUnavailable()) {
                        onFailure(DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed)
                    }
                    return
                }
            }

            if (remember && targetId != null) {
                cache.rememberConsole(resourceKey, targetId, console)
            }
            try {
                onConsoleReady(console, releaseAll)
            } catch (failure: Throwable) {
                releaseAll()
                throw failure
            }
        }

        fun createAndDeliver(
            sessionDataSource: com.intellij.database.dataSource.LocalDataSource,
            existing: List<JdbcConsole>,
        ) {
            val console = createConsole(
                dataSource = sessionDataSource,
                resourceKey = resourceKey,
                existing = existing,
            )
            if (console == null) {
                fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed)
                return
            }

            deliver(
                console = console,
                createdByZMyBatis = true,
            )
            LOG.info("zMyBatis: Database Tools console created for mapper execution")
        }

        try {
            val sessionDataSource = DbImplUtil.getMaybeLocalDataSource(dataSource)
            if (sessionDataSource == null) {
                fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed)
                return
            }

            val allConsoles = DatabaseSessionManager.getSessions(project, sessionDataSource)
                .asSequence()
                .flatMap { session -> session.clients.asSequence() }
                .filterIsInstance<JdbcConsole>()
                .filter { console -> console.isValid }
                .distinct()
                .toList()
            val consoles = allConsoles.filter { console -> isEligibleConsole(console, protectedSourceIds) }

            targetId
                ?.let { cache.rememberedConsole(resourceKey, it) }
                ?.takeIf { isEligibleConsole(it, protectedSourceIds) }
                ?.let { remembered ->
                    deliver(remembered)
                    LOG.info("zMyBatis: remembered Database Tools console reused")
                    return
                }

            val mapperName = mapperDisplayName(resourceKey)
            val mapperMatches = consoles.filter { console ->
                console.file.virtualFile?.name == mapperName
            }

            when {
                mapperMatches.size == 1 -> {
                    deliver(mapperMatches.single())
                    LOG.info("zMyBatis: unique mapper-name console reused")
                }
                consoles.size == 1 -> {
                    deliver(consoles.single())
                    LOG.info("zMyBatis: sole Database Tools console reused")
                }
                consoles.isEmpty() -> createAndDeliver(sessionDataSource, allConsoles)
                else -> {
                    if (dataContext == null) {
                        fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleSelectionUnavailable)
                        return
                    }
                    requestConsoleChoice(
                        consoles = consoles,
                        dataContext = dataContext,
                        onSelected = { selected -> deliver(selected) },
                        onCreate = { createAndDeliver(sessionDataSource, allConsoles) },
                        onCancelled = ::cancel,
                        onFailure = {
                            fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleSelectionUnavailable)
                        },
                    )
                }
            }
        } catch (ex: ProcessCanceledException) {
            releaseSourceLease()
            throw ex
        } catch (ex: Exception) {
            LOG.warn("zMyBatis: console acquisition failed (type=${ex.javaClass.name})")
            fail(DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed)
        } catch (fatal: Throwable) {
            releaseSourceLease()
            LOG.error("zMyBatis: fatal console acquisition failure", fatal)
            throw fatal
        }
    }

    private fun requestConsoleChoice(
        consoles: List<JdbcConsole>,
        dataContext: DataContext,
        onSelected: (JdbcConsole) -> Unit,
        onCreate: () -> Unit,
        onCancelled: () -> Unit,
        onFailure: () -> Unit,
    ) {
        ApplicationManager.getApplication().invokeLater({
            if (isProjectUnavailable()) {
                onCancelled()
                return@invokeLater
            }

            val completed = AtomicBoolean(false)
            fun finish(action: () -> Unit) {
                if (completed.compareAndSet(false, true)) {
                    action()
                }
            }

            try {
                val group = DefaultActionGroup()
                consoles.forEachIndexed { index, console ->
                    group.add(
                        object : AnAction(consoleChoiceLabel(console, index)) {
                            override fun getActionUpdateThread(): ActionUpdateThread =
                                ActionUpdateThread.BGT

                            override fun actionPerformed(event: AnActionEvent) {
                                if (!console.isValid) {
                                    finish(onFailure)
                                } else {
                                    finish { onSelected(console) }
                                }
                            }
                        },
                    )
                }
                group.addSeparator()
                group.add(
                    object : AnAction("Create New Console") {
                        override fun getActionUpdateThread(): ActionUpdateThread =
                            ActionUpdateThread.BGT

                        override fun actionPerformed(event: AnActionEvent) {
                            finish(onCreate)
                        }
                    },
                )

                val popup = JBPopupFactory.getInstance().createActionGroupPopup(
                    "Choose Database Console",
                    group,
                    dataContext,
                    JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                    true,
                )
                popup.addListener(
                    object : JBPopupListener {
                        override fun onClosed(event: LightweightWindowEvent) {
                            if (!event.isOk) {
                                finish(onCancelled)
                            }
                        }
                    },
                )
                popup.showInBestPositionFor(dataContext)
            } catch (ex: ProcessCanceledException) {
                throw ex
            } catch (_: Exception) {
                finish(onFailure)
            }
        }, ModalityState.any())
    }

    private fun createConsole(
        dataSource: com.intellij.database.dataSource.LocalDataSource,
        resourceKey: String,
        existing: List<JdbcConsole>,
    ): JdbcConsole? =
        try {
            val sqlFileType = FileTypeManager.getInstance().getFileTypeByExtension("sql")
            val consoleName = nextConsoleName(
                baseName = mapperDisplayName(resourceKey),
                existing = existing,
            )
            val requestedSession = DatabaseSessionManager.getSession(project, dataSource)
            JdbcConsole.newConsole(project)
                .fromDataSource(dataSource)
                .useSession(requestedSession)
                .forFile(LightVirtualFile(consoleName, sqlFileType, ""))
                .build()
        } catch (ex: ProcessCanceledException) {
            throw ex
        } catch (ex: Exception) {
            LOG.warn("zMyBatis: console creation failed (type=${ex.javaClass.name})")
            null
        }

    private fun mapperDisplayName(resourceKey: String): String {
        val mapperName = resourceKey
            .removePrefix("vfs:")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "Mapper.sql" }
        return "$mapperName - zMyBatis"
    }

    private fun nextConsoleName(
        baseName: String,
        existing: List<JdbcConsole>,
    ): String {
        val existingNames = existing.mapNotNull { it.file.virtualFile?.name }.toSet()
        if (baseName !in existingNames) return baseName

        var ordinal = 2
        while ("$baseName ($ordinal)" in existingNames) {
            ordinal += 1
        }
        return "$baseName ($ordinal)"
    }

    private fun consoleChoiceLabel(
        console: JdbcConsole,
        index: Int,
    ): String {
        val file = console.file.virtualFile
        val name = file?.name?.takeIf { it.isNotBlank() } ?: "Database Console"
        return "$name  [${index + 1}]"
    }

    private fun consoleLeaseKey(console: JdbcConsole): String =
        console.file.virtualFile?.url?.let { "database-console:$it" }
            ?: "database-console-identity:${System.identityHashCode(console)}"

    private fun switchSchemaOnConsole(console: JdbcConsole, schema: DasNamespace): Boolean =
        try {
            val kind = DasUtil.getKind(schema)
            val path = ObjectPath.create(schema.name, kind)
            console.switchSchema(SearchPath.of(path), false)
            LOG.info("zMyBatis: schema switched on console (kind=$kind)")
            true
        } catch (ex: ProcessCanceledException) {
            throw ex
        } catch (ex: Exception) {
            LOG.warn("zMyBatis: schema switch failed (type=${ex.javaClass.name})")
            false
        } catch (fatal: Throwable) {
            LOG.error("zMyBatis: fatal schema-switch failure", fatal)
            throw fatal
        }

    fun executeSql(
        console: JdbcConsole,
        sql: String,
        protectedSourceIds: Set<SourceFileId>,
        preExecutionCheck: () -> Boolean,
        onExecuted: () -> Unit,
        onFailure: (DatabaseToolsSqlExecutionFailure) -> Unit,
        onFinished: () -> Unit = {},
    ) {
        val finished = AtomicBoolean(false)
        val finish = {
            if (finished.compareAndSet(false, true)) {
                onFinished()
            }
        }
        fun fail(failure: DatabaseToolsSqlExecutionFailure) {
            try {
                onFailure(failure)
            } finally {
                finish()
            }
        }

        if (isProjectUnavailable()) {
            finish()
            return
        }
        if (!preExecutionCheck()) {
            LOG.warn("zMyBatis: native execution refused (stage=before-console-editor)")
            fail(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
            return
        }
        if (!console.isValid) {
            LOG.warn("zMyBatis: console unavailable before SQL execution")
            fail(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
            return
        }
        if (sql.isBlank()) {
            LOG.warn("zMyBatis: native execution refused (reason=blank-sql)")
            fail(DatabaseToolsSqlExecutionFailure.BlankSql)
            return
        }

        val consoleDoc = console.document
        if (!isStandaloneSqlConsoleSurface(console.file, consoleDoc, protectedSourceIds)) {
            LOG.warn("zMyBatis: unsafe native console surface before editor acquisition")
            fail(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
            return
        }
        val editorFactory = EditorFactory.getInstance()
        val existingEditor = editorFactory.getEditors(consoleDoc, project)
            .firstOrNull { it is EditorEx && !it.isDisposed } as? EditorEx

        if (existingEditor != null) {
            performExecution(
                console,
                sql,
                existingEditor,
                protectedSourceIds,
                preExecutionCheck,
                onExecuted,
                onFailure,
                finish,
            )
            return
        }

        // Native Database Tools execution needs an Editor, but it does not need an editor tab.
        // Use a temporary off-screen editor over the existing console document and release it
        // immediately after the native request has been dispatched. The mapper remains active.
        val transientEditor = try {
            editorFactory.createEditor(consoleDoc, project) as? EditorEx
        } catch (canceled: ProcessCanceledException) {
            finish()
            throw canceled
        } catch (ex: Exception) {
            LOG.warn("zMyBatis: could not create transient console editor (type=${ex.javaClass.name})")
            null
        }
        if (transientEditor == null) {
            fail(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
            return
        }
        try {
            performExecution(
                console,
                sql,
                transientEditor,
                protectedSourceIds,
                preExecutionCheck,
                onExecuted,
                onFailure,
                finish,
            )
        } finally {
            editorFactory.releaseEditor(transientEditor)
        }
    }

    @Suppress("UsePropertyAccessSyntax", "TooGenericExceptionCaught", "DialogTitleCapitalization")
    private fun performExecution(
        console: JdbcConsole,
        sql: String,
        consoleEditor: EditorEx,
        protectedSourceIds: Set<SourceFileId>,
        preExecutionCheck: () -> Boolean,
        onExecuted: () -> Unit,
        onFailure: (DatabaseToolsSqlExecutionFailure) -> Unit,
        onFinished: () -> Unit,
    ) {
        if (isProjectUnavailable()) {
            onFinished()
            return
        }
        if (!preExecutionCheck()) {
            LOG.warn("zMyBatis: native execution refused (stage=before-console-document-mutation)")
            try {
                onFailure(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
            } finally {
                onFinished()
            }
            return
        }
        if (!console.isValid) {
            LOG.warn("zMyBatis: console unavailable before execution preparation")
            try {
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
            } finally {
                onFinished()
            }
            return
        }
        if (consoleEditor.isDisposed) {
            LOG.warn("zMyBatis: console editor unavailable before execution preparation")
            try {
                onFailure(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
            } finally {
                onFinished()
            }
            return
        }

        val consoleDoc = console.document
        val consolePsiFile = console.file
        fun surfaceStillIsolated(): Boolean =
            console.isValid &&
                !consoleEditor.isDisposed &&
                console.document === consoleDoc &&
                console.file === consolePsiFile &&
                consoleEditor.document === consoleDoc &&
                isStandaloneSqlConsoleSurface(consolePsiFile, consoleDoc, protectedSourceIds)

        if (!surfaceStillIsolated()) {
            LOG.warn("zMyBatis: unsafe native console surface before execution preparation")
            try {
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
            } finally {
                onFinished()
            }
            return
        }

        val originalText = consoleDoc.text
        var mutationStarted = false
        fun restoreAfterMutation() {
            if (mutationStarted) restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
        }

        try {
            // Prove the file, document and editor still belong to the isolated console under
            // the write boundary. An injected editor can otherwise mutate its mapper host.
            WriteCommandAction.runWriteCommandAction(project, "zMyBatis: Inject SQL", null, {
                if (surfaceStillIsolated()) {
                    mutationStarted = true
                    consoleDoc.setText(sql)
                    consoleEditor.selectionModel.setSelection(0, sql.length)
                    consoleEditor.caretModel.moveToOffset(0)
                    PsiDocumentManager.getInstance(project).commitDocument(consoleDoc)
                }
            })
            if (!mutationStarted) {
                LOG.warn("zMyBatis: unsafe native console surface at write boundary")
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
                return
            }

            val fullRange = TextRange(0, consoleDoc.textLength)
            val info = JdbcConsoleProvider.findScriptModelNoInject(
                project,
                consolePsiFile,
                consoleEditor,
                fullRange,
                DatabaseSettings.getDefaultExecOption(),
            )
            if (info == null) {
                LOG.warn("zMyBatis: findScriptModelNoInject returned null (SQL length=${sql.length})")
                restoreConsoleDocument(consoleDoc, originalText)
                onFailure(DatabaseToolsSqlExecutionFailure.ScriptModelUnavailable)
                return
            }

            if (isProjectUnavailable()) {
                restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
                return
            }
            if (!preExecutionCheck()) {
                LOG.warn("zMyBatis: native execution refused (stage=after-script-model)")
                restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
                onFailure(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
                return
            }
            if (!console.isValid) {
                LOG.warn("zMyBatis: console unavailable before native query invocation")
                restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
                return
            }
            if (consoleEditor.isDisposed) {
                LOG.warn("zMyBatis: console editor unavailable before native query invocation")
                restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
                onFailure(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                return
            }

            if (!surfaceStillIsolated()) {
                LOG.warn("zMyBatis: unsafe native console surface before native dispatch")
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
                return
            }

            // #592 EXPERIMENT ONLY: the exact SDK wrapper calls SaveAll before
            // native preflight and dispatch. Characterize the already-selected
            // full console model without that wrapper, not a production migration.
            // Reject a different editor/model or a non-single-statement input.
            if (info.editor !== consoleEditor || info.model.textRange != fullRange ||
                info.model.statements().toList().size != 1 || consoleDoc.text != sql) {
                LOG.warn("zMyBatis: #592 experimental full single-statement model rejected")
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ScriptModelUnavailable)
                return
            }
            val approvedModel = info.model
            val approvedRevision = consoleDoc.modificationStamp
            if (!console.beforeExecuteQueries(approvedModel)) {
                LOG.warn("zMyBatis: #592 experimental native preflight rejected")
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ExecutionFailed)
                return
            }
            if (isProjectUnavailable()) {
                restoreConsoleDocumentAfterFailure(consoleDoc, originalText)
                return
            }
            if (!preExecutionCheck()) {
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
                return
            }
            if (!console.isValid) {
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
                return
            }
            if (consoleEditor.isDisposed) {
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                return
            }
            if (!surfaceStillIsolated()) {
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
                return
            }
            if (info.editor !== consoleEditor || info.model !== approvedModel ||
                approvedModel.textRange != fullRange || approvedModel.statements().toList().size != 1 ||
                consoleDoc.modificationStamp != approvedRevision || consoleDoc.text != sql) {
                restoreAfterMutation()
                onFailure(DatabaseToolsSqlExecutionFailure.ScriptModelUnavailable)
                return
            }
            // Acquisition already applies the selected schema. This bounded
            // candidate does not prove wrapper search-path/selection parity.
            LOG.info("zMyBatis: #592 experimental direct native dispatch")
            observeSchemaProbe(sql, console)
            console.executeQueries(consoleEditor, approvedModel, info.execOption)
            // This callback acknowledges native dispatch, not asynchronous DB completion
            // or result-grid presentation. Database Tools owns those terminal outcomes.
            onExecuted()
        } catch (ex: ProcessCanceledException) {
            restoreAfterMutation()
            throw ex
        } catch (ex: Exception) {
            LOG.warn("zMyBatis: SQL execution failed (type=${ex.javaClass.name})")
            restoreAfterMutation()
            if (!isProjectUnavailable()) {
                onFailure(DatabaseToolsSqlExecutionFailure.ExecutionFailed)
            }
        } catch (fatal: Throwable) {
            LOG.error("zMyBatis: fatal SQL execution failure", fatal)
            restoreAfterMutation()
            throw fatal
        } finally {
            onFinished()
        }
    }

    @Suppress("UsePropertyAccessSyntax")
    private fun restoreConsoleDocument(
        consoleDoc: com.intellij.openapi.editor.Document,
        originalText: String,
    ) {
        WriteCommandAction.runWriteCommandAction(project) {
            consoleDoc.setText(originalText)
            PsiDocumentManager.getInstance(project).commitDocument(consoleDoc)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun restoreConsoleDocumentAfterFailure(
        consoleDoc: com.intellij.openapi.editor.Document,
        originalText: String,
    ) {
        try {
            restoreConsoleDocument(consoleDoc, originalText)
        } catch (restoreEx: ProcessCanceledException) {
            throw restoreEx
        } catch (restoreEx: Exception) {
            LOG.warn(
                "zMyBatis: failed to restore console document " +
                    "(type=${restoreEx.javaClass.name})"
            )
        }
    }
}
