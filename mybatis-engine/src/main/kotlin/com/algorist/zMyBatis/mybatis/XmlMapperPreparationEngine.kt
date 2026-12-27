package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationMetadata
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparedExecution
import com.algorist.zMyBatis.core.preparation.PreparedRawInterpolation
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.XmlStatementId

/**
 * Bounded XML mapper preparation island.
 *
 * Projects the smallest statement-scoped mapper graph, enforces Defense Layer 1 preflight
 * (ParameterMapping options, mixed-content DOM OGNL AST admission, token topology, and raw source
 * provenance), and delegates execution to [IsolatedMyBatisSandbox] (Defense Layer 2).
 */
object XmlMapperPreparationEngine {
    private const val ENGINE_ID = "org.mybatis:mybatis"
    private const val ENGINE_VERSION = "3.6.0"

    private const val WRONG_SOURCE = "xml-preparation-source-kind-unsupported"
    private const val RAW_INPUT_UNSUPPORTED = "xml-preparation-raw-input-unsupported"
    private const val EMPTY_SQL = "mybatis-prepared-sql-empty"
    private const val PARSE_FAILURE = "mybatis-xml-mapper-parse-failure"
    private const val BOOLEAN_BOUND_TOKEN_TOPOLOGY_UNSUPPORTED =
        "xml-boolean-if-bound-token-topology-unsupported"
    private const val FOREACH_BOUND_TOKEN_TOPOLOGY_UNSUPPORTED =
        "xml-foreach-bound-token-topology-unsupported"
    private const val INVARIANT_FAILURE = "mybatis-preparation-invariant-failure"

    private val runtimeDynamicSyntax = Regex(
        """(?is)<\s*(?:if|choose|when|otherwise|foreach|where|set|trim|bind)\b|\$\{""",
    )

    fun prepare(request: MyBatisPreparationRequest): PreparationResult {
        val source = request.source as? XmlMapperPreparationSource
            ?: return failed(PreparationFailureKind.UNSUPPORTED_SEMANTIC, WRONG_SOURCE)
        val statementId = source.sourceGraph.rootStatement.id as? XmlStatementId
            ?: return failed(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE)

        val projection = when (
            val result = XmlMapperPreparationProjection.project(
                source = source,
                statementId = statementId,
                effectiveDatabaseId = request.effectiveDatabaseId,
            )
        ) {
            is XmlMapperPreparationProjection.Result.Ready -> result
            is XmlMapperPreparationProjection.Result.Failed -> return PreparationResult.Failed(result.failure)
        }

        MyBatisParameterMappingCapabilityAdmission.failureForSourceTexts(
            projection.documents.map { it.content },
        )?.let { return PreparationResult.Failed(it) }

        DynamicOgnlSafetyAdmission.failureForMapperDocuments(
            projection.documents.map { it.content },
            databaseIdAvailable = request.effectiveDatabaseId != null,
        )?.let { return PreparationResult.Failed(it) }

        val dynamicDocuments = projection.documents.filter { document ->
            runtimeDynamicSyntax.containsMatchIn(document.content)
        }
        if (dynamicDocuments.isNotEmpty()) {
            val topologyFailureCode = if (
                dynamicDocuments.any { document ->
                    Regex("""(?is)<\s*foreach\b""").containsMatchIn(document.content)
                }
            ) {
                FOREACH_BOUND_TOKEN_TOPOLOGY_UNSUPPORTED
            } else {
                BOOLEAN_BOUND_TOKEN_TOPOLOGY_UNSUPPORTED
            }
            for ((_, _, content) in dynamicDocuments) {
                DynamicBoundTokenTopologyAdmission.failureOrNull(
                    content,
                    rootPath = "/mapper",
                    unsupportedCode = topologyFailureCode,
                    parseFailureCode = PARSE_FAILURE,
                )?.let { return PreparationResult.Failed(it) }
            }
        }

        val usage = MyBatisInvocationContractFactory.XmlInvocationUsageScanner.scan(projection)
        if (usage.expansionBudgetExceeded) {
            return PreparationResult.Failed(
                PreparationFailure(
                    PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                    "xml-preparation-projection-include-unsupported",
                ),
            )
        }
        rawSourceFailureP2(usage.rawUses, request)?.let {
            return PreparationResult.Failed(it)
        }

        val foreachLocals = DynamicForeachProvenanceScanner.forMapperDocuments(
            projection.documents.map { it.content },
        )

        val payload = when (val result = MyBatisInvocationParameterObjectFactory.create(request)) {
            is MyBatisInvocationParameterObjectFactory.Result.Success -> result.payload
            is MyBatisInvocationParameterObjectFactory.Result.Failed ->
                return PreparationResult.Failed(result.failure)
        }

        val projectedRoot = projection.documents.singleOrNull { it.rootStatementDocument }
            ?: return failed(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE)

        val boundSql = when (
            val isolated = IsolatedMyBatisSandbox.prepareXml(
                documentResources = projection.documents.map(::projectedResourceIdentity),
                documentContents = projection.documents.map { it.content },
                rootResourceIdentity = projectedResourceIdentity(projectedRoot),
                canonicalStatementId = "${statementId.namespace}.${statementId.statementId}",
                expectedCommandType = request.statementKind.name,
                parameterType = payload.parameterType,
                parameterObject = payload.parameterObject,
                databaseId = request.effectiveDatabaseId?.value,
                foreachLocals = foreachLocals,
                fresh = dynamicDocuments.isNotEmpty(),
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

        val rawInterpolations = mutableListOf<PreparedRawInterpolation>()
        for ((id, _, _, _, provenance) in request.parameterContract.requirements.filter { it.usesRawInterpolation }) {
            val provided = request.inputEnvironment.value(id)
                ?: return failed(PreparationFailureKind.PREPARATION_INVARIANT, RAW_INPUT_UNSUPPORTED)
            rawInterpolations += PreparedRawInterpolation(
                requirementId = id,
                provenance = provenance,
                origin = provided.origin,
            )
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
                ),
            )
        } catch (failure: IllegalArgumentException) {
            failed(
                PreparationFailureKind.PREPARATION_INVARIANT,
                INVARIANT_FAILURE,
                failure.javaClass.name,
            )
        }
    }

    private fun rawSourceFailureP2(
        rawUses: List<MyBatisInvocationContractFactory.RawUse>,
        request: MyBatisPreparationRequest,
    ): PreparationFailure? {
        val expected = rawUses
            .groupingBy { it.source.sourceFileId to it.expression.trim() }
            .eachCount()
        val requirements = request.parameterContract.requirements
        val countsByRequirementId = requirements.associate { requirement ->
            requirement.id to requirement.provenance.evidence
                .asSequence()
                .filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.RAW_INTERPOLATION }
                .map { it.source.sourceFileId to it.expression.trim() }
                .groupingBy { it }
                .eachCount()
        }
        val provenKeys = countsByRequirementId.values.flatMapTo(linkedSetOf()) { it.keys }
        if (provenKeys != expected.keys) return rawInputUnsupported()
        if (expected.isEmpty()) return null
        if (requirements.isEmpty()) return rawInputUnsupported()

        // Mirror the contract factory's alias derivation so each caller root a
        // raw expression references (e.g. both roots of prefix + suffix)
        // must carry the raw evidence itself; a total-count match attributed
        // to only the first root is not proof for the others. An unrecognized
        // free root must fan out to every requirement.
        val aliases = buildMap {
            requirements.forEachIndexed { ordinal, requirement ->
                val evidence = requirement.provenance.evidence
                evidence.filterIsInstance<InputEvidence.ExplicitParamAlias>()
                    .forEach { put(it.alias, requirement.id) }
                evidence.filterIsInstance<InputEvidence.MapperMethodParameter>()
                    .forEach { parameter -> parameter.sourceName?.let { putIfAbsent(it, requirement.id) } }
                putIfAbsent("param${ordinal + 1}", requirement.id)
            }
        }
        val hasMapperParameters = requirements.any { requirement ->
            requirement.provenance.evidence.any { it is InputEvidence.MapperMethodParameter }
        }
        // Aggregate per requirement: the same expression can occur under
        // different binding scopes with different required roots, so each
        // occurrence contributes its own multiplicity to its required roots.
        val expectedByRequirement =
            mutableMapOf<Pair<InputRequirementId, Pair<SourceFileId, String>>, Int>()
        for (use in rawUses) {
            val key = use.source.sourceFileId to use.expression.trim()
            val requiredIds = when {
                requirements.size == 1 || !hasMapperParameters ->
                    requirements.map { it.id }.toSet()
                else -> MyBatisInvocationContractFactory
                    .rawExpressionRoots(key.second, aliases, use.internalNames)
                    ?: requirements.map { it.id }.toSet()
            }
            requiredIds.forEach { id ->
                val aggregateKey = id to key
                expectedByRequirement[aggregateKey] =
                    (expectedByRequirement[aggregateKey] ?: 0) + 1
            }
        }
        for ((aggregateKey, expectedCount) in expectedByRequirement) {
            val (id, key) = aggregateKey
val provenCount = countsByRequirementId[id]?.get(key) ?: 0
            if (provenCount < expectedCount) return rawInputUnsupported()
        }
        return null
    }

    private fun rawInputUnsupported(): PreparationFailure = PreparationFailure(
        PreparationFailureKind.UNSUPPORTED_SEMANTIC,
        RAW_INPUT_UNSUPPORTED,
    )

    private fun projectedResourceIdentity(
        document: XmlMapperPreparationProjection.ProjectedDocument,
    ): String {
        val base = "zmybatis:${document.sourceFileId.value}@${document.sourceRevision.value}"
        return if (document.rootStatementDocument) base else "$base#projection-fragments"
    }

    private fun failed(
        kind: PreparationFailureKind,
        code: String,
        diagnosticType: String? = null,
    ): PreparationResult.Failed = PreparationResult.Failed(
        PreparationFailure(kind, code, diagnosticType = diagnosticType),
    )
}
