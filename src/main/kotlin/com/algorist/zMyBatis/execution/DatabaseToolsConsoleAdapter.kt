package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.services.ConsoleCacheService
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.console.session.DatabaseSession
import com.intellij.database.console.session.DatabaseSessionManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.model.DasNamespace
import com.intellij.database.psi.DbDataSource
import com.intellij.database.settings.DatabaseSettings
import com.intellij.database.script.ScriptModel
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
import com.intellij.openapi.editor.CaretState
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal sealed interface DatabaseToolsConsoleAcquisitionFailure {
    data object ReuseBusy : DatabaseToolsConsoleAcquisitionFailure
    data object SchemaSwitchFailed : DatabaseToolsConsoleAcquisitionFailure
    data object ConsoleTargetMismatch : DatabaseToolsConsoleAcquisitionFailure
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
    data object NativeScriptUnsupported : DatabaseToolsSqlExecutionFailure
    data object PreflightRefused : DatabaseToolsSqlExecutionFailure
    data object PreparationFailed : DatabaseToolsSqlExecutionFailure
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
        onConsoleReady: (JdbcConsole, () -> Boolean, () -> Unit) -> Unit,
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
                finishBusyConsoleAcquisition(
                    releaseSourceLease = ::releaseSourceLease,
                    reportOrdinary = { failure ->
                        LOG.warn("zMyBatis: unclaimed console cleanup failed (type=${failure.javaClass.name})")
                    },
                    disposeUnclaimed = {
                        if (createdByZMyBatis && console.isValid) Disposer.dispose(console)
                    },
                ) {
                    if (!isProjectUnavailable()) onFailure(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy)
                }
                return
            }
            val released = AtomicBoolean(false)
            val releaseAll = {
                if (released.compareAndSet(false, true)) {
                    cache.endReuseLease(consoleLeaseKey)
                    releaseSourceLease()
                }
            }

            var registered = false
            fun reject(failure: DatabaseToolsConsoleAcquisitionFailure) {
                releaseAll()
                if (createdByZMyBatis && console.isValid) Disposer.dispose(console)
                if (!isProjectUnavailable()) onFailure(failure)
            }
            try {
                // Remembered and chooser candidates are hints, not target authority.
                // Verify the live datasource/session association before any schema mutation.
                val local = DbImplUtil.getMaybeLocalDataSource(dataSource)
                val approvedSession = if (console.isValid) console.session else null
                if (local == null || approvedSession == null ||
                    !belongsToApprovedDataSource(console, dataSource, local, approvedSession, targetId)) {
                    LOG.warn("zMyBatis: selected console does not belong to the approved datasource")
                    if (targetId != null) cache.forgetConsoleIfSame(resourceKey, targetId, console)
                    reject(DatabaseToolsConsoleAcquisitionFailure.ConsoleTargetMismatch)
                    return
                }
                val approvedTargetCheck = approvedTargetCheck(
                    console, dataSource, local, approvedSession, schema, targetId,
                )
                if (schema != null && !switchSchemaOnConsole(console, schema)) {
                    reject(DatabaseToolsConsoleAcquisitionFailure.SchemaSwitchFailed)
                    return
                }
                if (!approvedTargetCheck()) {
                    reject(DatabaseToolsConsoleAcquisitionFailure.ConsoleTargetMismatch)
                    return
                }

                if (createdByZMyBatis) {
                    val ownershipKey = "created-console:" + consoleLeaseKey(console)
                    if (!cache.putEphemeral(ownershipKey, console, targetId)) {
                        reject(DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed)
                        return
                    }
                    registered = true
                }

                if (remember && targetId != null) {
                    cache.rememberConsole(resourceKey, targetId, console)
                }
                onConsoleReady(console, approvedTargetCheck, releaseAll)
            } catch (failure: Throwable) {
                withNativeExecutionCleanup(releaseAll) {
                    withNativeExecutionCleanup({
                        if (createdByZMyBatis && !registered && console.isValid) Disposer.dispose(console)
                    }) {
                        throw failure
                    }
                }
            }
        }

        fun createAndDeliver(
            sessionDataSource: LocalDataSource,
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
        dataSource: LocalDataSource,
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

    private fun belongsToApprovedDataSource(
        console: JdbcConsole,
        dataSource: DbDataSource,
        local: LocalDataSource,
        approvedSession: DatabaseSession,
        targetId: ExecutionTargetId?,
    ): Boolean = !isProjectUnavailable() && console.isValid &&
        DbImplUtil.getMaybeLocalDataSource(dataSource) === local &&
        (targetId == null || local.uniqueId.trim() == targetId.dataSourceId.value) &&
        console.session === approvedSession &&
        DatabaseSessionManager.getSessions(project, local).any { session ->
            session === approvedSession && session.clients.any { client -> client === console }
        }

    /**
     * Retain the session proven before schema switching. Revalidate its live
     * datasource membership and the approved path at every delivery boundary.
     * This fences IDE-side target drift, not remote connection state.
     */
    private fun approvedTargetCheck(
        console: JdbcConsole,
        dataSource: DbDataSource,
        local: LocalDataSource,
        approvedSession: DatabaseSession,
        schema: DasNamespace?,
        targetId: ExecutionTargetId?,
    ): () -> Boolean {
        val approvedName = targetId?.schema?.value ?: schema?.name
        val approvedKind = schema?.let { DasUtil.getKind(it) }
        return {
            val matches = belongsToApprovedDataSource(console, dataSource, local, approvedSession, targetId) &&
                (schema == null || (approvedName != null && approvedKind != null &&
                    nativeTargetMatches(
                        approvedSession,
                        SearchPath.of(ObjectPath.create(approvedName, approvedKind)),
                        console.session,
                        console.searchPath,
                    )))
            if (!matches) LOG.warn("zMyBatis: native delivery revalidation refused (reason=console-target-drift)")
            matches
        }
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
        // One outer owner: every early exit, cancellation and exception releases
        // the lease only after any invocation-owned editor has been released.
        withNativeExecutionCleanup(onFinished) {
            fun fail(failure: DatabaseToolsSqlExecutionFailure) = onFailure(failure)

            if (isProjectUnavailable()) return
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

            fun deliver(editor: EditorEx, borrowedPosition: BorrowedConsolePositionGuard? = null) {
                when (val outcome = performExecution(console, sql, editor, protectedSourceIds, preExecutionCheck, borrowedPosition)) {
                    NativeDispatchOutcome.Dispatched -> onExecuted()
                    NativeDispatchOutcome.Abandoned -> Unit
                    is NativeDispatchOutcome.Refused -> onFailure(outcome.failure)
                }
            }

            if (existingEditor != null) {
                val positionGuard = BorrowedConsolePositionGuard(existingEditor)
                withNativeExecutionCleanup({ positionGuard.close() }) {
                    positionGuard.observe()
                    deliver(existingEditor, positionGuard)
                }
                return
            }

            // Keep ownership of the actual Editor returned by the factory,
            // even if the SDK returns an unsupported implementation.
            val transientEditor = try {
                editorFactory.createEditor(consoleDoc, project)
            } catch (ex: ProcessCanceledException) {
                throw ex
            } catch (ex: Exception) {
                LOG.warn("zMyBatis: could not create transient console editor (type=${ex.javaClass.name})")
                fail(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                return
            }
            withNativeExecutionCleanup({ editorFactory.releaseEditor(transientEditor) }) {
                val editor = transientEditor as? EditorEx
                if (editor == null) {
                    fail(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                } else {
                    deliver(editor)
                }
            }
        }
    }

    private sealed interface NativeDispatchOutcome {
        data object Dispatched : NativeDispatchOutcome
        data object Abandoned : NativeDispatchOutcome
        data class Refused(val failure: DatabaseToolsSqlExecutionFailure) : NativeDispatchOutcome
    }

    @Suppress("UsePropertyAccessSyntax", "TooGenericExceptionCaught", "DialogTitleCapitalization")
    private fun performExecution(
        console: JdbcConsole,
        sql: String,
        consoleEditor: EditorEx,
        protectedSourceIds: Set<SourceFileId>,
        preExecutionCheck: () -> Boolean,
        borrowedPosition: BorrowedConsolePositionGuard?,
    ): NativeDispatchOutcome {
        fun refuse(failure: DatabaseToolsSqlExecutionFailure) = NativeDispatchOutcome.Refused(failure)
        if (isProjectUnavailable()) return NativeDispatchOutcome.Abandoned
        if (!preExecutionCheck()) {
            LOG.warn("zMyBatis: native execution refused (stage=before-console-document-mutation)")
            return refuse(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
        }
        if (!console.isValid) {
            LOG.warn("zMyBatis: console unavailable before execution preparation")
            return refuse(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
        }
        if (consoleEditor.isDisposed) {
            LOG.warn("zMyBatis: console editor unavailable before execution preparation")
            return refuse(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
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
            return refuse(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
        }

        val changeGuard = ConsoleDocumentChangeGuard(consoleDoc)
        var originalText: String? = null
        var ownedRevision: Long? = null
        var ownedGeneration: Long? = null
        var dispatchStarted = false
        var restoreAttempted = false
        fun restoreAfterMutation(primary: Throwable? = null) {
            val original = originalText ?: return
            val revision = ownedRevision ?: return
            val generation = ownedGeneration ?: return
            if (dispatchStarted || restoreAttempted) return
            restoreAttempted = true
            preserveNativeRollbackFailure(primary, { failure ->
                LOG.warn("zMyBatis: failed to restore console document (type=${failure.javaClass.name})")
            }) {
                var restorePosition = false
                val rollbackChanges = if (original == sql) 0L else 1L
                if (!restoreOwnedConsoleDocument(project, consoleDoc, original, sql, revision, onRestored = {
                    // Position events emitted during synchronous rollback cannot
                    // distinguish platform remapping from reentrant external edits.
                    // Only pre-rollback ownership is qualified; do not claim
                    // arbitrary nested-callback position preservation.
                    if (restorePosition && surfaceStillIsolated() &&
                        consoleDoc.text == original && changeGuard.generation - generation == rollbackChanges) {
                        borrowedPosition?.restoreOriginal()
                    }
                }) {
                    val owned = !isProjectUnavailable() && console.isValid &&
                        console.document === consoleDoc && console.file === consolePsiFile &&
                        isStandaloneSqlConsoleSurface(consolePsiFile, consoleDoc, protectedSourceIds) &&
                        changeGuard.unchangedSince(generation)
                    // Test position ownership before document rollback remaps
                    // carets. An independent change, even an ABA, revokes it.
                    restorePosition = owned && !consoleEditor.isDisposed && borrowedPosition?.stillOwned() == true
                    owned
                }) {
                    LOG.warn("zMyBatis: console document restoration skipped (ownership changed)")
                }
            }
        }

        withNativeExecutionCleanup({ changeGuard.close() }) {
            try {
                // Prove the file, document and editor still belong to the isolated console under
                // the write boundary. An injected editor can otherwise mutate its mapper host.
                WriteCommandAction.runWriteCommandAction(project, "zMyBatis: Inject SQL", null, {
                    if (surfaceStillIsolated()) {
                        originalText = consoleDoc.text
                        borrowedPosition?.captureOriginal()
                        val generationBefore = changeGuard.generation
                        val expectedChanges = if (originalText == sql) 0L else 1L
                        if (originalText != sql) consoleDoc.setText(sql)
                        // Refuse nested or unexpected edits during injection itself.
                        if (changeGuard.generation - generationBefore != expectedChanges || consoleDoc.text != sql) {
                            return@runWriteCommandAction
                        }
                        ownedRevision = consoleDoc.modificationStamp
                        ownedGeneration = changeGuard.generation
                        consoleEditor.selectionModel.setSelection(0, sql.length)
                        consoleEditor.caretModel.moveToOffset(0)
                        PsiDocumentManager.getInstance(project).commitDocument(consoleDoc)
                        borrowedPosition?.markPrepared()
                    }
                })
                val generation = ownedGeneration
                if (ownedRevision == null || generation == null) {
                    LOG.warn("zMyBatis: unsafe native console surface at write boundary")
                    return refuse(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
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
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.ScriptModelUnavailable)
                }

                if (isProjectUnavailable()) {
                    restoreAfterMutation()
                    return NativeDispatchOutcome.Abandoned
                }
                if (!preExecutionCheck()) {
                    LOG.warn("zMyBatis: native execution refused (stage=after-script-model)")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
                }
                if (!console.isValid) {
                    LOG.warn("zMyBatis: console unavailable before native query invocation")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
                }
                if (consoleEditor.isDisposed) {
                    LOG.warn("zMyBatis: console editor unavailable before native query invocation")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                }

                if (!surfaceStillIsolated()) {
                    LOG.warn("zMyBatis: unsafe native console surface before native dispatch")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
                }

                // The SDK wrapper performs an unrelated global save. Dispatch
                // only the already-approved, complete native script instead.
                // No partial selection, SQL rewrite or save-triggering fallback.
                val approvedModel = info.model
                if (!isApprovedNativeScript(info, consoleEditor, approvedModel, sql) ||
                    consoleDoc.modificationStamp != ownedRevision || !changeGuard.unchangedSince(generation)) {
                    LOG.warn("zMyBatis: native script admission refused")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.NativeScriptUnsupported)
                }
                val approvedRevision = consoleDoc.modificationStamp
                val approvedStatementRanges = approvedModel.statements().toList().map { it.rangeOffset() to it.range() }
                if (!console.beforeExecuteQueries(approvedModel)) {
                    LOG.warn("zMyBatis: native preflight refused")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.PreflightRefused)
                }
                if (isProjectUnavailable()) {
                    restoreAfterMutation()
                    return NativeDispatchOutcome.Abandoned
                }
                if (!preExecutionCheck()) {
                    LOG.warn("zMyBatis: native execution refused (stage=after-preflight)")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.InvocationInvalidated)
                }
                if (!console.isValid) {
                    LOG.warn("zMyBatis: console unavailable after native preflight")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable)
                }
                if (consoleEditor.isDisposed) {
                    LOG.warn("zMyBatis: console editor unavailable after native preflight")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.EditorUnavailable)
                }
                if (!surfaceStillIsolated()) {
                    LOG.warn("zMyBatis: unsafe native console surface after native preflight")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe)
                }
                if (!isApprovedNativeScript(info, consoleEditor, approvedModel, sql) ||
                    consoleDoc.modificationStamp != approvedRevision ||
                    !changeGuard.unchangedSince(generation) ||
                    approvedModel.statements().toList().map { it.rangeOffset() to it.range() } != approvedStatementRanges) {
                    LOG.warn("zMyBatis: native script admission refused after native preflight")
                    restoreAfterMutation()
                    return refuse(DatabaseToolsSqlExecutionFailure.NativeScriptUnsupported)
                }
                // Post-preflight delivery revalidation includes the approved
                // native target, before the final model and ownership checks.
                LOG.info("zMyBatis: dispatching approved native script")
                // Once native invocation begins, the SDK may own an asynchronous
                // request even if it throws. Do not rewrite its input document.
                dispatchStarted = true
                console.executeQueries(consoleEditor, approvedModel, info.execOption)
                return NativeDispatchOutcome.Dispatched
            } catch (ex: ProcessCanceledException) {
                restoreAfterMutation(ex)
                throw ex
            } catch (ex: Exception) {
                restoreAfterMutation(ex)
                LOG.warn("zMyBatis: SQL execution failed (type=${ex.javaClass.name}, " +
                    "suppressed_types=${ex.suppressed.map { it.javaClass.name }})")
                return if (isProjectUnavailable()) NativeDispatchOutcome.Abandoned
                else refuse(
                    if (dispatchStarted) DatabaseToolsSqlExecutionFailure.ExecutionFailed
                    else DatabaseToolsSqlExecutionFailure.PreparationFailed,
                )
            } catch (fatal: Throwable) {
                restoreAfterMutation(fatal)
                LOG.error("zMyBatis: fatal SQL execution failure", fatal)
                throw fatal
            }
        }
    }
}

/**
 * Native session identity is referential, never an equals() comparison.
 * The expected path is built independently from the approved schema.
 */
internal fun <P : Any> nativeTargetMatches(
    approvedSession: Any,
    approvedPath: P,
    currentSession: Any?,
    currentPath: P?,
): Boolean = currentSession === approvedSession && currentPath == approvedPath

/** Admit only the complete approved native model; never choose a partial script. */
internal fun isApprovedNativeScript(
    info: JdbcConsoleProvider.Info,
    editor: EditorEx,
    approvedModel: ScriptModel<*>,
    sql: String,
): Boolean = info.editor === editor && info.model === approvedModel &&
    approvedModel.textRange == TextRange(0, sql.length) &&
    approvedModel.statements().iterator().hasNext() && editor.document.text == sql

/**
 * Separate caret/selection ownership from document ownership. The synchronous
 * write command owns preparation; any subsequent position event revokes the
 * prepared snapshot, including a change back to identical offsets. Restore
 * only inside the document's validated rollback boundary, before dispatch.
 */
internal class BorrowedConsolePositionGuard(private val editor: EditorEx) : AutoCloseable {
    private val lifetime = Disposer.newDisposable("zMyBatis borrowed console position")
    private val changes = AtomicLong()
    private var original: List<CaretState>? = null
    private var preparedGeneration: Long? = null
    private var preparedPositions: List<List<Int>>? = null

    fun observe() {
        editor.caretModel.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) { changes.incrementAndGet() }
            override fun caretAdded(event: CaretEvent) { changes.incrementAndGet() }
            override fun caretRemoved(event: CaretEvent) { changes.incrementAndGet() }
        }, lifetime)
        editor.selectionModel.addSelectionListener(object : SelectionListener {
            override fun selectionChanged(event: SelectionEvent) { changes.incrementAndGet() }
        }, lifetime)
    }

    fun captureOriginal() {
        val model = editor.caretModel
        val carets = model.allCarets
        // CaretState keeps the selection bounds but not its anchor direction.
        // Match by position rather than index: the SDK returns allCarets in
        // visual order, whereas caretsAndSelections uses creation order.
        original = model.caretsAndSelections.map { state ->
            val caret = carets.singleOrNull { it.logicalPosition == state.caretPosition }
            val start = state.selectionStart
            val end = state.selectionEnd
            // At a selection endpoint, the SDK derives the lead from the
            // caret offset. For an interior caret it instead uses direction.
            // Preserve that direction for the unambiguous forward visual
            // range; retain the SDK snapshot for more complex positions.
            if (caret != null && start != null && end != null &&
                caret.offset > caret.selectionStart && caret.offset < caret.selectionEnd &&
                caret.leadSelectionOffset == caret.selectionEnd &&
                editor.logicalPositionToOffset(start) == caret.selectionStart &&
                editor.logicalPositionToOffset(end) == caret.selectionEnd &&
                editor.logicalToVisualPosition(end).after(editor.logicalToVisualPosition(start))) {
                // The platform's setter preserves endpoint argument order
                // when reconstructing the directional selection.
                CaretState(state.caretPosition, state.visualColumnAdjustment, end, start)
            } else {
                state
            }
        }
    }

    private fun positions(): List<List<Int>> = editor.caretModel.allCarets.map { caret ->
        listOf(caret.offset, caret.selectionStart, caret.selectionEnd, caret.leadSelectionOffset,
            if (caret === editor.caretModel.primaryCaret) 1 else 0)
    }

    fun markPrepared() {
        preparedPositions = positions()
        preparedGeneration = changes.get()
    }

    fun stillOwned(): Boolean = !editor.isDisposed && original != null &&
        preparedGeneration == changes.get() && preparedPositions == positions()

    fun restoreOriginal() {
        // Use the platform's all-caret snapshot; do not change the system
        // selection/clipboard or release a Database Tools-owned editor.
        if (!editor.isDisposed) {
            original?.let { editor.caretModel.setCaretsAndSelections(it, false) }
        }
    }

    override fun close() = Disposer.dispose(lifetime)
}

/** A modification stamp can be restored by undo; event generation never rewinds. */
internal class ConsoleDocumentChangeGuard(private val document: Document) : AutoCloseable {
    private val changes = AtomicLong()
    private val listener = object : DocumentListener {
        override fun beforeDocumentChange(event: DocumentEvent) {
            changes.incrementAndGet()
        }
    }

    init {
        document.addDocumentListener(listener)
    }

    val generation: Long get() = changes.get()

    fun unchangedSince(generation: Long): Boolean = this.generation == generation

    override fun close() {
        document.removeDocumentListener(listener)
    }
}

/** Refusal paths retain their typed outcome; propagating errors retain their context. */
internal fun preserveNativeRollbackFailure(
    primary: Throwable?,
    reportOrdinary: (Exception) -> Unit,
    rollback: () -> Unit,
) {
    try {
        rollback()
    } catch (cleanup: Throwable) {
        val exceptionalCleanup = cleanup is ProcessCanceledException || cleanup !is Exception
        val primaryPropagates = primary is ProcessCanceledException || (primary != null && primary !is Exception)
        if (exceptionalCleanup && !primaryPropagates) {
            if (primary != null) cleanup.addSuppressed(primary)
            throw cleanup
        }
        if (primary != null) {
            if (primary !== cleanup) primary.addSuppressed(cleanup)
        } else {
            reportOrdinary(cleanup as Exception)
        }
    }
}

/** Keep the same source lease through rollback; do not dispose a borrowed console. */
internal fun finishBusyConsoleAcquisition(
    releaseSourceLease: () -> Unit,
    reportOrdinary: (Exception) -> Unit,
    disposeUnclaimed: () -> Unit,
    notifyBusy: () -> Unit,
) {
    withNativeExecutionCleanup(releaseSourceLease) {
        preserveNativeRollbackFailure(null, reportOrdinary, disposeUnclaimed)
    }
    notifyBusy()
}

/** Shared by actual dispatch and the light IDE fixture; compare under the write lock. */
internal fun restoreOwnedConsoleDocument(
    project: Project,
    document: Document,
    originalText: String,
    ownedText: String,
    ownedRevision: Long,
    onRestored: () -> Unit = {},
    surfaceStillOwned: () -> Boolean,
): Boolean {
    if (project.isDisposed) return false
    var restored = false
    WriteCommandAction.runWriteCommandAction(project) {
        if (!project.isDisposed && surfaceStillOwned() &&
            document.modificationStamp == ownedRevision && document.text == ownedText) {
            if (originalText != ownedText) document.replaceString(0, document.textLength, originalText)
            PsiDocumentManager.getInstance(project).commitDocument(document)
            restored = true
            onRestored()
        }
    }
    return restored
}

/** The nested editor owner is disposed before the outer lease owner, on every exit. */
internal inline fun <T> withNativeExecutionCleanup(cleanup: () -> Unit, body: () -> T): T {
    var primary: Throwable? = null
    try {
        return body()
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        try {
            cleanup()
        } catch (cleanupFailure: Throwable) {
            val first = primary ?: throw cleanupFailure
            // As with rollback, an ordinary failure must not turn cancellation
            // or a fatal cleanup error into an ordinary acquisition refusal.
            val exceptionalCleanup = cleanupFailure is ProcessCanceledException || cleanupFailure !is Exception
            val primaryPropagates = first is ProcessCanceledException || first !is Exception
            if (exceptionalCleanup && !primaryPropagates) {
                cleanupFailure.addSuppressed(first)
                throw cleanupFailure
            }
            if (first !== cleanupFailure) first.addSuppressed(cleanupFailure)
        }
    }
}
