package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputProvenance
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.SourceEvidence
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparedRawInterpolation

/**
 * Reconciles contract-approved raw inputs with every `${...}` expression observed at runtime by
 * `:mybatis-sandbox-agent`'s `SlotTrackingLanguageDriver`.
 *
 * Guarantees Invariant 3: every runtime-evaluated `${...}` expression (including parameterless
 * expressions such as `${'1'}` and expressions nested inside `#{${field}}`) emits a raw record in
 * `PreparedExecution.rawInterpolations` so `LeapExecutionApprovalPolicy` always requires explicit
 * `RAW_INTERPOLATION` confirmation, while failing closed if any referenced caller parameter lacks
 * explicit raw approval or if an observed expression cannot be recorded.
 */
internal object RuntimeRawInterpolationRecorder {
    private const val UNVERIFIABLE_RAW_EXPRESSION = "mybatis-runtime-raw-expression-unverifiable"
    private const val UNRECORDABLE_RAW_EXPRESSION = "mybatis-runtime-raw-expression-unrecordable"
    private const val RUNTIME_RAW_ID_PREFIX = "runtime-raw:"
    private const val DATABASE_ID_CONTEXT = "_databaseId"
    private const val PARAMETER_CONTEXT = "_parameter"
    private const val VALUE_CONTEXT = "value"

    sealed interface Result {
        data class Ready(val rawInterpolations: List<PreparedRawInterpolation>) : Result
        data class Failed(val failure: PreparationFailure) : Result
    }

    fun record(
        observedRawExpressions: List<String>,
        request: MyBatisPreparationRequest,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        missingRawInputCode: String,
        unapprovedRawCode: String,
    ): Result {
        val rawById = LinkedHashMap<InputRequirementId, PreparedRawInterpolation>()
        for (requirement in request.parameterContract.requirements.filter { it.usesRawInterpolation }) {
            val provided = request.inputEnvironment.value(requirement.id)
                ?: return Result.Failed(
                    PreparationFailure(PreparationFailureKind.PREPARATION_INVARIANT, missingRawInputCode),
                )
            rawById[requirement.id] = PreparedRawInterpolation(
                requirementId = requirement.id,
                provenance = requirement.provenance,
                origin = provided.origin,
            )
        }

        if (observedRawExpressions.isEmpty()) {
            return Result.Ready(rawById.values.toList())
        }

        val rootStatement = request.source.sourceGraph.rootStatement
        val rootRevision = request.sourceRevisions[rootStatement.id.sourceFileId]
            ?: return Result.Failed(
                PreparationFailure(PreparationFailureKind.PREPARATION_INVARIANT, UNRECORDABLE_RAW_EXPRESSION),
            )
        val rootSource = SourceEvidence(
            sourceFileId = rootStatement.id.sourceFileId,
            sourceRevision = rootRevision,
            sourceRange = rootStatement.sourceRange,
        )

        val approvedExpressions = rawById.values
            .asSequence()
            .flatMap { it.provenance.evidence.asSequence() }
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.RAW_INTERPOLATION }
            .map { it.expression.trim() }
            .toMutableSet()

        val allRequirementIds = request.parameterContract.requirements.map { it.id }.toSet()

        for ((index, rawExpression) in observedRawExpressions.withIndex()) {
            val trimmed = rawExpression.trim()
            if (trimmed.isEmpty()) {
                return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.PREPARATION_INVARIANT,
                        UNRECORDABLE_RAW_EXPRESSION,
                    ),
                )
            }

            val roots = StaticOgnlAstParser.extractRootIdentifiers(trimmed)
                ?: return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.PREPARATION_INVARIANT,
                        UNVERIFIABLE_RAW_EXPRESSION,
                    ),
                )
            val callerRoots = roots - DATABASE_ID_CONTEXT

            if (!callerApprovalMatches(callerRoots, payload, allRequirementIds, rawById.keys)) {
                return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                        unapprovedRawCode,
                    ),
                )
            }

            if (trimmed !in approvedExpressions) {
                val runtimeId = uniqueRuntimeRawId(rawById.keys, index)
                rawById[runtimeId] = PreparedRawInterpolation(
                    requirementId = runtimeId,
                    provenance = InputProvenance(
                        listOf(
                            InputEvidence.Placeholder(
                                kind = InputKind.RAW_INTERPOLATION,
                                expression = trimmed,
                                source = rootSource,
                            ),
                        ),
                    ),
                    origin = ExecutionInputOrigin.RUNTIME_OBSERVED,
                )
                approvedExpressions += trimmed
            }
        }

        if (rawById.isEmpty()) {
            return Result.Failed(
                PreparationFailure(
                    PreparationFailureKind.PREPARATION_INVARIANT,
                    UNRECORDABLE_RAW_EXPRESSION,
                ),
            )
        }
        return Result.Ready(rawById.values.toList())
    }

    private fun callerApprovalMatches(
        callerRoots: Set<String>,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        allRequirementIds: Set<InputRequirementId>,
        approvedRawIds: Set<InputRequirementId>,
    ): Boolean {
        if (callerRoots.isEmpty()) return true

        if (payload.aliasToRequirementId.isNotEmpty()) {
            for (root in callerRoots) {
                when {
                    root == PARAMETER_CONTEXT || root == VALUE_CONTEXT -> {
                        if (!approvedRawIds.containsAll(allRequirementIds)) return false
                    }
                    root in payload.aliasToRequirementId -> {
                        val requirementId = payload.aliasToRequirementId.getValue(root)
                        if (requirementId !in approvedRawIds) return false
                    }
                }
            }
            return true
        }

        val directId = payload.directRequirementId
        if (directId != null) {
            if (PARAMETER_CONTEXT in callerRoots || VALUE_CONTEXT in callerRoots) {
                return directId in approvedRawIds
            }
            return true
        }

        return true
    }

    private fun uniqueRuntimeRawId(
        existing: Set<InputRequirementId>,
        baseIndex: Int,
    ): InputRequirementId {
        var suffix = baseIndex
        while (true) {
            val candidate = InputRequirementId("$RUNTIME_RAW_ID_PREFIX$suffix")
            if (candidate !in existing) return candidate
            suffix++
        }
    }
}
