package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlan
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanFingerprint
import com.algorist.zMyBatis.core.execution.SqlDialect

enum class PreparedPlanSqlMaterializationFailureKind {
    DIALECT_UNSUPPORTED,
    BINDING_METADATA_UNSUPPORTED,
    BINDING_VALUE_UNSUPPORTED,
    PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
}

data class PreparedPlanSqlMaterializationFailure(
    val kind: PreparedPlanSqlMaterializationFailureKind,
    val code: String,
) {
    init {
        require(code.isNotBlank()) { "prepared-plan SQL materialization failure code must not be blank" }
    }
}

data class PreparedPlanSqlArtifact(
    val executionSql: String,
    val executionTargetId: ExecutionTargetId,
    val databaseId: String?,
    val planFingerprint: PreparedExecutionPlanFingerprint,
    val sqlDialect: SqlDialect = SqlDialect.ANSI,
) {
    init {
        require(executionSql.isNotBlank()) { "prepared-plan SQL artifact must not be blank" }
    }
}

sealed interface PreparedPlanSqlMaterializationResult {
    data class Ready(
        val artifact: PreparedPlanSqlArtifact,
    ) : PreparedPlanSqlMaterializationResult

    data class Failed(
        val failure: PreparedPlanSqlMaterializationFailure,
    ) : PreparedPlanSqlMaterializationResult
}

/**
 * Bridge from the immutable stock-MyBatis execution plan to the native Database Tools SQL-text
 * execution path.
 *
 * Zero-binding plans remain DB-neutral exact text. Bound plans use exact slot-tracked
 * [PreparedExecutionPlan.bindMarkerOffsets] validated via [SqlLexicalContextValidator] (backed in
 * the IDE by JetBrains Database Tools' official `SqlLanguageDialect` lexers) and rendered via
 * [SqlDialectLiteralRenderer]. Unsupported dialects, unclosed/ambiguous lexical syntax,
 * non-executable bind positions, and unsupported types fail closed without fallback.
 */
object NativeExecutionPlanMaterializer {
    fun materialize(
        plan: PreparedExecutionPlan,
        lexicalValidator: SqlLexicalContextValidator = SqlLexicalContextValidator.FAIL_CLOSED,
    ): PreparedPlanSqlMaterializationResult {
        if (plan.orderedBindings.isEmpty()) {
            return ready(plan, plan.sqlWithPlaceholders)
        }

        val dialect = plan.sqlDialect
        if (dialect == SqlDialect.ANSI) {
            return failed(
                PreparedPlanSqlMaterializationFailureKind.DIALECT_UNSUPPORTED,
                DIALECT_UNSUPPORTED,
            )
        }

        val markers = plan.bindMarkerOffsets
            ?: return failed(
                PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
                PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            )
        if (markers.size != plan.orderedBindings.size) {
            return failed(
                PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
                PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            )
        }

        val validation = lexicalValidator.validateBindMarkerOffsets(plan.sqlWithPlaceholders, dialect, markers)
        if (!validation.isValid) {
            return failed(
                PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
                PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
            )
        }

        val literals = ArrayList<String>(plan.orderedBindings.size)
        for ((index, binding) in plan.orderedBindings.withIndex()) {
            val mysqlLimit = dialect == SqlDialect.MYSQL && validation.isMysqlLimit(markers[index])
            val mysqlOrderingItem = dialect == SqlDialect.MYSQL && validation.isMysqlOrderingItem(markers[index])
            when (val rendered = SqlDialectLiteralRenderer.render(dialect, binding, mysqlLimit, plan.bindingModes, mysqlOrderingItem)) {
                is SqlDialectLiteralRenderer.RenderResult.Ready -> literals += rendered.literal
                SqlDialectLiteralRenderer.RenderResult.MetadataUnsupported ->
                    return failed(
                        PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED,
                        BINDING_METADATA_UNSUPPORTED,
                    )
                SqlDialectLiteralRenderer.RenderResult.ValueUnsupported ->
                    return failed(
                        PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED,
                        BINDING_VALUE_UNSUPPORTED,
                    )
            }
        }

        return ready(plan, substitute(plan.sqlWithPlaceholders, markers, literals))
    }

    private fun substitute(sql: String, markers: List<Int>, literals: List<String>): String =
        buildString(sql.length + literals.sumOf { it.length }) {
            var cursor = 0
            markers.forEachIndexed { index, marker ->
                append(sql, cursor, marker)
                // A marker separates tokens even without whitespace, e.g. SELECT?UNION or LIMIT?.
                if ((marker == cursor && index > 0) || needsSeparator(sql.getOrNull(marker - 1))) {
                    append(' ')
                }
                append(literals[index])
                if (needsSeparator(sql.getOrNull(marker + 1))) append(' ')
                cursor = marker + 1
            }
            append(sql, cursor, sql.length)
        }

    private fun needsSeparator(neighbor: Char?): Boolean =
        neighbor != null && (neighbor.isJavaIdentifierPart() || neighbor == '.' || neighbor == '\'')

    internal fun ready(
        plan: PreparedExecutionPlan,
        executionSql: String,
    ): PreparedPlanSqlMaterializationResult.Ready =
        PreparedPlanSqlMaterializationResult.Ready(
            PreparedPlanSqlArtifact(
                executionSql = executionSql,
                executionTargetId = plan.executionTargetId,
                databaseId = plan.databaseId,
                planFingerprint = plan.fingerprint,
                sqlDialect = plan.sqlDialect,
            ),
        )

    internal fun failed(
        kind: PreparedPlanSqlMaterializationFailureKind,
        code: String,
    ): PreparedPlanSqlMaterializationResult.Failed =
        PreparedPlanSqlMaterializationResult.Failed(
            PreparedPlanSqlMaterializationFailure(kind, code),
        )

    private const val DIALECT_UNSUPPORTED = "prepared-plan-sql-dialect-unsupported"
    private const val BINDING_METADATA_UNSUPPORTED = "prepared-plan-sql-binding-metadata-unsupported"
    private const val BINDING_VALUE_UNSUPPORTED = "prepared-plan-sql-binding-value-unsupported"
    private const val PLACEHOLDER_TOPOLOGY_UNSUPPORTED = "prepared-plan-sql-placeholder-topology-unsupported"
}
