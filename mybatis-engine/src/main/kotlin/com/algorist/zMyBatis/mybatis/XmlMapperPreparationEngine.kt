package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationMetadata
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparedExecution
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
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

        val (validationFailure, hasDynamicDocuments) = validateProjectedDocuments(projection, request, source)
        validationFailure?.let { return PreparationResult.Failed(it) }

        val payload = when (
            val result = MyBatisInvocationParameterObjectFactory.create(
                request,
                tagDtoObjects = projection.normalizedDtoParameterType != null || source.mapperMethod != null,
            )
        ) {
            is MyBatisInvocationParameterObjectFactory.Result.Success -> result.payload
            is MyBatisInvocationParameterObjectFactory.Result.Failed -> return PreparationResult.Failed(result.failure)
        }

        val boundSql = when (
            val isolated = prepareInSandbox(projection, statementId, request, payload, hasDynamicDocuments)
        ) {
            is IsolatedMyBatisSandbox.Result.Ready -> isolated.boundSql
            is IsolatedMyBatisSandbox.Result.Failed -> return PreparationResult.Failed(isolated.failure)
        }
        xmlDtoMismatchFailure(projection, payload, boundSql, hasDynamicDocuments)
            ?.let { return PreparationResult.Failed(it) }
        return finalizePreparedExecution(request, payload, boundSql)
    }

    private fun prepareInSandbox(
        projection: XmlMapperPreparationProjection.Result.Ready,
        statementId: XmlStatementId,
        request: MyBatisPreparationRequest,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        hasDynamicDocuments: Boolean,
    ): IsolatedMyBatisSandbox.Result {
        // SlotTrackingXmlScriptBuilder records exact post-<include>-expansion foreach provenance
        // per bind slot inside the sandbox; passing an empty raw-XML map prevents unexpanded
        // ${property} declarations from suppressing runtime-observed foreach locals.
        val projectedRoot = projection.documents.singleOrNull { it.rootStatementDocument }
            ?: return IsolatedMyBatisSandbox.Result.Failed(
                PreparationFailure(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE),
            )
        return IsolatedMyBatisSandbox.prepareXml(
            documentResources = projection.documents.map(::projectedResourceIdentity),
            documentContents = projection.documents.map { it.content },
            rootResourceIdentity = projectedResourceIdentity(projectedRoot),
            canonicalStatementId = "${statementId.namespace}.${statementId.statementId}",
            expectedCommandType = request.statementKind.name,
            parameterType = payload.parameterType,
            parameterObject = payload.parameterObject,
            databaseId = request.effectiveDatabaseId?.value,
            foreachLocals = emptyMap(),
            fresh = hasDynamicDocuments,
        )
    }

    // Rewriting parameterType to map erases the XML getter types. Only an exact
    // mapper DTO identity can justify binding through that projection.
    private fun xmlDtoMismatchFailure(
        projection: XmlMapperPreparationProjection.Result.Ready,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        boundSql: MyBatisBoundSqlSnapshot,
        hasDynamicDocuments: Boolean,
    ): PreparationFailure? {
        val xmlDto = projection.normalizedDtoParameterType ?: return null
        val directDto = payload.directRequirementId?.let(payload.dtoBinaryNames::get)
        val hasMappedDtos = payload.dtoBinaryNames.isNotEmpty()
        val requiresExactDto = boundSql.mappings.isNotEmpty() || (hasDynamicDocuments && hasMappedDtos)
        if (requiresExactDto && directDto != xmlDto) {
            return PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                "xml-preparation-dto-property-type-unproven",
            )
        }
        return null
    }

    private fun validateProjectedDocuments(
        projection: XmlMapperPreparationProjection.Result.Ready,
        request: MyBatisPreparationRequest,
        source: XmlMapperPreparationSource,
    ): Pair<PreparationFailure?, Boolean> {
        val contents = projection.documents.map { it.content }
        MyBatisParameterMappingCapabilityAdmission.failureForSourceTexts(contents)
            ?.let { return it to false }
        DynamicOgnlSafetyAdmission.failureForMapperDocuments(
            contents,
            databaseIdAvailable = request.effectiveDatabaseId != null,
            enumContext = DynamicOgnlSafetyAdmission.EnumRelationalContext.fromRequest(request),
        )?.let { return it to false }

        val dynamicDocuments = projection.documents.filter { runtimeDynamicSyntax.containsMatchIn(it.content) }
        if (dynamicDocuments.isNotEmpty()) {
            validateDynamicBoundTokenTopology(dynamicDocuments)?.let { return it to true }
        }
        val usage = MyBatisInvocationContractFactory.XmlInvocationUsageScanner.scan(projection, source)
        rawSourceFailureP2(source, usage.rawUses, request)?.let { return it to dynamicDocuments.isNotEmpty() }
        return null to dynamicDocuments.isNotEmpty()
    }

    private fun validateDynamicBoundTokenTopology(
        dynamicDocuments: List<XmlMapperPreparationProjection.ProjectedDocument>,
    ): PreparationFailure? {
        val hasForeach = dynamicDocuments.any { Regex("""(?is)<\s*foreach\b""").containsMatchIn(it.content) }
        val topologyFailureCode = if (hasForeach) {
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
            )?.let { return it }
        }
        return null
    }

    private fun finalizePreparedExecution(
        request: MyBatisPreparationRequest,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        boundSql: MyBatisBoundSqlSnapshot,
    ): PreparationResult {
        if (boundSql.sql.isBlank()) {
            return failed(PreparationFailureKind.PREPARATION_INVARIANT, EMPTY_SQL)
        }
        val bindings = when (
            val captured = MyBatisInvocationBindingCapture.capture(boundSql.mappings, request, payload)
        ) {
            is MyBatisInvocationBindingCapture.Result.Ready -> captured.bindings
            is MyBatisInvocationBindingCapture.Result.Failed -> return PreparationResult.Failed(captured.failure)
        }
        val rawInterpolations = when (
            val recorded = RuntimeRawInterpolationRecorder.record(
                observedRawExpressions = boundSql.observedRawExpressions,
                observedRawOrigins = boundSql.observedRawOrigins,
                request = request,
                payload = payload,
                missingRawInputCode = RAW_INPUT_UNSUPPORTED,
                unapprovedRawCode = RAW_INPUT_UNSUPPORTED,
            )
        ) {
            is RuntimeRawInterpolationRecorder.Result.Ready -> recorded.rawInterpolations
            is RuntimeRawInterpolationRecorder.Result.Failed -> return PreparationResult.Failed(recorded.failure)
        }
        return buildPreparationSuccess(request, boundSql, bindings, rawInterpolations)
    }

    private fun buildPreparationSuccess(
        request: MyBatisPreparationRequest,
        boundSql: MyBatisBoundSqlSnapshot,
        bindings: List<com.algorist.zMyBatis.core.preparation.PreparedBinding>,
        rawInterpolations: List<com.algorist.zMyBatis.core.preparation.PreparedRawInterpolation>,
    ): PreparationResult = try {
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
        failed(PreparationFailureKind.PREPARATION_INVARIANT, INVARIANT_FAILURE, failure.javaClass.name)
    }

    private fun rawSourceFailureP2(
        source: XmlMapperPreparationSource,
        rawUses: List<MyBatisInvocationContractFactory.RawUse>,
        request: MyBatisPreparationRequest,
    ): PreparationFailure? {
        val expected = MyBatisInvocationContractFactory.xmlRawEvidence(source, rawUses)
        val proven = request.parameterContract.requirements.filter { it.usesRawInterpolation }
        if (proven.map { it.id }.toSet() != expected.keys) return rawInputUnsupported()
        // A zero-argument mapper has no approval control for a constant expression.
        // The runtime recorder still validates and records every observed interpolation.
        if (expected.isEmpty() && rawUses.any {
                it.resolvedRoot != null || StaticOgnlAstParser.extractRootIdentifiers(it.expression)?.isEmpty() != true
            }
        ) return rawInputUnsupported()
        for (requirement in proven) {
            val actual = requirement.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.RAW_INTERPOLATION }
                .groupingBy { it.expression.trim() to it.source }
                .eachCount()
            val expectedCounts = expected.getValue(requirement.id)
                .groupingBy { it.expression.trim() to it.source }
                .eachCount()
            if (actual != expectedCounts) return rawInputUnsupported()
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
