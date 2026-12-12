package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.source.SourceFileId
import com.intellij.database.console.JdbcConsole

internal sealed interface NativeConsoleSqlTextFailure {
    data class DatabaseTools(
        val failure: DatabaseToolsSqlExecutionFailure,
    ) : NativeConsoleSqlTextFailure
}

/**
 * Native Database Tools SQL-text backend.
 *
 * Materialization and approval happen before this boundary. This backend receives exactly one
 * immutable executable SQL string and never derives, rewrites or binds values itself.
 * onExecuted acknowledges return from native dispatch only; it is not a query-success or
 * visible-result notification. Database Tools owns asynchronous execution and result/error UI.
 */
internal class NativeConsoleSqlTextBackend(
    private val consoleAdapter: DatabaseToolsConsoleAdapter,
) {
    fun execute(
        console: JdbcConsole,
        executionSql: String,
        protectedSourceIds: Set<SourceFileId>,
        preExecutionCheck: () -> Boolean,
        onExecuted: () -> Unit,
        onFailure: (NativeConsoleSqlTextFailure) -> Unit,
        onFinished: () -> Unit,
    ) {
        consoleAdapter.executeSql(
            console = console,
            sql = executionSql,
            protectedSourceIds = protectedSourceIds,
            preExecutionCheck = preExecutionCheck,
            onExecuted = onExecuted,
            onFailure = { failure ->
                onFailure(NativeConsoleSqlTextFailure.DatabaseTools(failure))
            },
            onFinished = onFinished,
        )
    }
}
