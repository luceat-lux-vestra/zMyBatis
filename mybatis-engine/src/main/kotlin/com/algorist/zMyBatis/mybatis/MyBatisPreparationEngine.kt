package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationMetadata
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparationSource
import com.algorist.zMyBatis.core.preparation.PreparedExecution

object MyBatisPreparationEngine {
    private const val ENGINE_ID = "org.mybatis:mybatis"
    private const val ENGINE_VERSION = "3.6.0"
    private const val UNSUPPORTED_SOURCE = "preparation-source-kind-unsupported"
    private const val RAW_INPUT_MISSING = "raw-interpolation-input-missing"
    private const val EMPTY_SQL = "mybatis-prepared-sql-empty"
    private const val INVARIANT_FAILURE = "mybatis-preparation-invariant-failure"
    private const val DYNAMIC_NUMERIC_CHARACTER_REFERENCE =
        "java-annotation-dynamic-numeric-character-reference-unsupported"

    fun prepare(request: MyBatisPreparationRequest): PreparationResult {
        val source = request.source as? PreparationSource.JavaAnnotation
            ?: return failed(PreparationFailureKind.UNSUPPORTED_SEMANTIC, UNSUPPORTED_SOURCE)

        val script = source.capture.sqlSegments.joinToString(separator = " ").trim()
        if (containsDynamicScript(script) && script.contains("&#")) {
            return failed(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                DYNAMIC_NUMERIC_CHARACTER_REFERENCE,
            )
        }
        MyBatisParameterMappingCapabilityAdmission.failureForSourceText(script)?.let {
            return PreparationResult.Failed(it)
        }
        StaticRawSubstitutionAdmission.failureOrNull(script, request)?.let {
            return PreparationResult.Failed(it)
        }
        val enumContext = DynamicOgnlSafetyAdmission.EnumRelationalContext.fromRequest(request)
        if (containsDynamicScript(script)) {
            DynamicOgnlSafetyAdmission.failureForScript(
                script,
                databaseIdAvailable = request.effectiveDatabaseId != null,
                enumContext = enumContext,
            )?.let {
                return PreparationResult.Failed(it)
            }
        } else {
            val rawExpressions = DynamicOgnlSafetyAdmission.extractRawExpressions(script)
            DynamicOgnlSafetyAdmission.failureForExpressions(
                rawExpressions,
                databaseIdAvailable = request.effectiveDatabaseId != null,
                enumContext = enumContext,
            )?.let {
                return PreparationResult.Failed(it)
            }
        }

        val foreachLocals = DynamicForeachProvenanceScanner.forScript(script)

        val payload = when (
            val result = MyBatisInvocationParameterObjectFactory.create(request, tagDtoObjects = true)
        ) {
            is MyBatisInvocationParameterObjectFactory.Result.Success -> result.payload
            is MyBatisInvocationParameterObjectFactory.Result.Failed ->
                return PreparationResult.Failed(result.failure)
        }

        val boundSql = when (
            val isolated = IsolatedMyBatisSandbox.prepareScript(
                script = script,
                parameterType = payload.parameterType,
                parameterObject = payload.parameterObject,
                databaseId = request.effectiveDatabaseId?.value,
                foreachLocals = foreachLocals,
            )
        ) {
            is IsolatedMyBatisSandbox.Result.Ready -> isolated.boundSql
            is IsolatedMyBatisSandbox.Result.Failed ->
                return PreparationResult.Failed(isolated.failure)
        }

        if (boundSql.sql.isBlank()) {
            return failed(PreparationFailureKind.PREPARATION_INVARIANT, EMPTY_SQL)
        }

        val bindings = when (
            val captured = MyBatisInvocationBindingCapture.capture(
                snapshots = boundSql.mappings,
                request = request,
                payload = payload,
            )
        ) {
            is MyBatisInvocationBindingCapture.Result.Ready -> captured.bindings
            is MyBatisInvocationBindingCapture.Result.Failed ->
                return PreparationResult.Failed(captured.failure)
        }

        val rawInterpolations = when (
            val recorded = RuntimeRawInterpolationRecorder.record(
                observedRawExpressions = boundSql.observedRawExpressions,
                observedRawOrigins = boundSql.observedRawOrigins,
                request = request,
                payload = payload,
                missingRawInputCode = RAW_INPUT_MISSING,
                unapprovedRawCode = RAW_INPUT_MISSING,
            )
        ) {
            is RuntimeRawInterpolationRecorder.Result.Ready -> recorded.rawInterpolations
            is RuntimeRawInterpolationRecorder.Result.Failed ->
                return PreparationResult.Failed(recorded.failure)
        }

        return try {
            PreparationResult.Success(
                PreparedExecution(
                    statementId = request.statementId,
                    statementKind = request.statementKind,
                    sourceRevisions = request.sourceRevisions,
                    sqlWithPlaceholders = boundSql.sql,
                    orderedBindings = bindings,
                    rawInterpolations = rawInterpolations,
                    preparationMetadata = PreparationMetadata(
                        engineIdentity = ENGINE_ID,
                        engineVersion = ENGINE_VERSION,
                        languageDriverIdentity = boundSql.languageDriverIdentity,
                        databaseId = request.effectiveDatabaseId?.value,
                    ),
                    bindMarkerOffsets = boundSql.bindMarkerOffsets,
                ),
            )
        } catch (failure: IllegalArgumentException) {
            failed(
                PreparationFailureKind.PREPARATION_INVARIANT,
                INVARIANT_FAILURE,
                diagnosticType = failure.javaClass.name,
            )
        }
    }

    private fun containsDynamicScript(sql: String): Boolean = sql.startsWith("<script>")

    private fun failed(
        kind: PreparationFailureKind,
        code: String,
        diagnosticType: String? = null,
    ) = PreparationResult.Failed(PreparationFailure(kind, code, diagnosticType = diagnosticType))
}
