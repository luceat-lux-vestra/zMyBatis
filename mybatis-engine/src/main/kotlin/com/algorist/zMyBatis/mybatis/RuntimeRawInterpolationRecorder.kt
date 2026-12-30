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
import com.algorist.zMyBatis.mybatis.IsolatedOgnlAstAdmission.EnumExpressionClassification
import com.algorist.zMyBatis.mybatis.IsolatedOgnlAstAdmission.EnumTrackingState

/**
 * Reconciles contract-approved raw inputs with every `${...}` expression observed at runtime by
 * `:mybatis-sandbox-agent`'s `SlotTrackingLanguageDriver`.
 *
 * Guarantees Invariant 3: every runtime-evaluated `${...}` expression (including parameterless
 * expressions such as `${'1'}` and expressions nested inside `#{${field}}`) emits a raw record in
 * `PreparedExecution.rawInterpolations` so `LeapExecutionApprovalPolicy` always requires explicit
 * `RAW_INTERPOLATION` confirmation, while:
 * - Resolving active `<bind>` / `<foreach>` locals to their underlying caller roots so proven
 *   constant locals shadowing a caller alias do not falsely reject preparation, whereas
 *   caller-derived locals still require explicit raw approval on the originating caller inputs.
 * - Honoring explicit `@Param("value")` aliases before synthetic scalar `value` context rules.
 * - Requiring explicit raw approval on direct single-parameter caller objects for any caller root.
 * - Rejecting raw interpolation of enums that override `toString()`, because the sandbox passes
 *   enum constant names without loading application enum classes.
 */
internal object RuntimeRawInterpolationRecorder {
    private const val UNVERIFIABLE_RAW_EXPRESSION = "mybatis-runtime-raw-expression-unverifiable"
    private const val UNRECORDABLE_RAW_EXPRESSION = "mybatis-runtime-raw-expression-unrecordable"
    internal const val ENUM_RAW_TO_STRING_UNSUPPORTED = "mybatis-enum-raw-to-string-unsupported"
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
        observedRawOrigins: List<List<Pair<String, String>>> = emptyList(),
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

        val allRequirementIds = request.parameterContract.requirements.mapTo(HashSet()) { it.id }
        val initialCustomEnumState = DynamicOgnlSafetyAdmission.EnumRelationalContext
            .fromRequest(request)
            .initialCustomToStringTrackingState()
        val enumOrigins = initialCustomEnumState.takeIf { it.hasEnums }?.let { EnumOrigins(it) }

        val callerOrigins = CallerOrigins()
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

            val activeLocals = observedRawOrigins.getOrElse(index) { emptyList() }
            val resolvedRoots = callerOrigins.resolve(trimmed, activeLocals)
                ?: return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.PREPARATION_INVARIANT,
                        UNVERIFIABLE_RAW_EXPRESSION,
                    ),
                )
            val callerRoots = resolvedRoots - DATABASE_ID_CONTEXT

            val referencedIds = referencedRequirementIds(callerRoots, payload, allRequirementIds)
            if (referencedIds.any { id -> id !in rawById }) {
                return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                        unapprovedRawCode,
                    ),
                )
            }
            if (enumOrigins?.hasEnumTaint(trimmed, activeLocals) == true) {
                return Result.Failed(
                    PreparationFailure(
                        PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                        ENUM_RAW_TO_STRING_UNSUPPORTED,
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

    /**
     * Resolves an observed raw expression's OGNL root identifiers backward through the active
     * `<bind>` / `<foreach>` local scope stack. A proven constant local (`<bind name="x" value="'1'"/>`)
     * consumes `x` without adding caller roots; a caller-derived local (`<bind name="x" value="a + b"/>`)
     * replaces `x` with its caller roots `a`, `b`.
     */
    internal class CallerOrigins(
        private val parse: (String) -> Set<String>? = StaticOgnlAstParser::extractRootIdentifiers,
    ) {
        // Only syntax is shared within this record call. Effective roots depend on the local stack.
        private val parsed = mutableMapOf<String, Set<String>>()

        private fun identifiers(expression: String): Set<String>? =
            parsed[expression] ?: parse(expression)?.also { parsed[expression] = it }

        fun resolve(expression: String, activeLocals: List<Pair<String, String>>): Set<String>? {
            val roots = identifiers(expression)?.toMutableSet() ?: return null
            for (i in activeLocals.lastIndex downTo 0) {
                if (roots.isEmpty()) break
                val (name, origin) = activeLocals[i]
                if (roots.remove(name)) roots.addAll(identifiers(origin) ?: return null)
            }
            return roots
        }
    }

    private fun referencedRequirementIds(
        callerRoots: Set<String>,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        allRequirementIds: Set<InputRequirementId>,
    ): Set<InputRequirementId> {
        if (callerRoots.isEmpty()) return emptySet()

        if (payload.aliasToRequirementId.isNotEmpty()) {
            val referenced = linkedSetOf<InputRequirementId>()
            for (root in callerRoots) {
                when {
                    root == PARAMETER_CONTEXT -> referenced.addAll(allRequirementIds)
                    root in payload.aliasToRequirementId ->
                        referenced.add(payload.aliasToRequirementId.getValue(root))
                    root == VALUE_CONTEXT -> referenced.addAll(allRequirementIds)
                }
            }
            return referenced
        }

        val directId = payload.directRequirementId
        if (directId != null) {
            // Any unresolved root on a single direct parameter refers either to `_parameter`/
            // `value` or to a property of the caller's single parameter object.
            return setOf(directId)
        }

        return emptySet()
    }

    /**
     * One cursor per request. Retain only the active path and undo one name per popped
     * assignment. Never share results by expression text or retain entire sets per prefix.
     */
    internal class EnumOrigins(
        initial: EnumTrackingState,
        private val classify: (String, EnumTrackingState) -> EnumExpressionClassification =
            IsolatedOgnlAstAdmission::classifyEnumExpression,
    ) {
        private val enums = initial.enumIdentifiers.toMutableSet()
        private val collections = initial.enumCollectionAliases.toMutableSet()
        private val maps = initial.paramMapAliases.toMutableSet()
        private val nonEnums = initial.nonEnumBindNames.toMutableSet()
        private val state = initial.copy(
            enumIdentifiers = enums,
            enumCollectionAliases = collections,
            paramMapAliases = maps,
            nonEnumBindNames = nonEnums,
        )
        private val path = ArrayList<Assignment>()

        fun hasEnumTaint(expression: String, origins: List<Pair<String, String>>): Boolean {
            var shared = 0
            while (shared < path.size && shared < origins.size && path[shared].origin == origins[shared]) {
                shared++
            }
            while (path.size > shared) {
                val previous = path.removeAt(path.lastIndex)
                applyBinding(previous.origin.first, previous.classification, previous.nonEnum)
            }
            for (index in shared until origins.size) {
                val origin = origins[index]
                val (name, source) = origin
                val next = classify(source, state)
                val previous = EnumExpressionClassification(
                    mayEvaluateToEnum = name in enums,
                    mayBeEnumContainer = name in collections,
                    mayEvaluateToParamMap = name in maps,
                )
                path.add(Assignment(origin, previous, name in nonEnums))
                applyBinding(name, next, !next.mayEvaluateToEnum)
            }
            return classify(expression, state).hasAnyEnumTaint(state)
        }

        private fun applyBinding(name: String, value: EnumExpressionClassification, nonEnum: Boolean) {
            enums.setMembership(name, value.mayEvaluateToEnum)
            collections.setMembership(name, value.mayBeEnumContainer)
            maps.setMembership(name, value.mayEvaluateToParamMap)
            nonEnums.setMembership(name, nonEnum)
        }

        private fun MutableSet<String>.setMembership(name: String, present: Boolean) {
            if (present) add(name) else remove(name)
        }

        private data class Assignment(
            val origin: Pair<String, String>,
            val classification: EnumExpressionClassification,
            val nonEnum: Boolean,
        )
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
