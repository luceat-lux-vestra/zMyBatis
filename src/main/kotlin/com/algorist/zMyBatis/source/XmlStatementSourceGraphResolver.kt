package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.DatabaseIdVariantSelection
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceDependencyEdge
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlIncludeGraphResolver
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.core.source.selectDatabaseIdVariant

sealed interface XmlStatementSourceGraphResult {
    data class Resolved(
        val graph: StatementSourceGraph,
        val effectiveDatabaseId: MyBatisDatabaseId? = null,
    ) : XmlStatementSourceGraphResult
    data class Failed(val failure: XmlStatementSourceGraphFailure) : XmlStatementSourceGraphResult
}

enum class XmlSourceGraphInputMismatchReason {
    DUPLICATE_SNAPSHOT,
    DUPLICATE_DISCOVERY,
    MISSING_DISCOVERY,
    MISSING_SNAPSHOT,
    REVISION_MISMATCH,
}

enum class XmlDynamicIdentifierKind {
    MAPPER_NAMESPACE,
    STATEMENT_ID,
    FRAGMENT_ID,
}

enum class XmlDeclarationIdentifierKind {
    STATEMENT_ID,
    FRAGMENT_ID,
}

data class XmlResolvedFragmentId(
    val sourceFileId: SourceFileId,
    val namespace: String,
    val fragmentId: String,
    val databaseId: String? = null,
) {
    init {
        require(namespace.isNotBlank()) { "fragment namespace must not be blank" }
        require(fragmentId.isNotBlank()) { "fragment id must not be blank" }
    }
}

sealed interface XmlStatementSourceGraphFailure {
    data class InputMismatch(
        val reason: XmlSourceGraphInputMismatchReason,
        val sourceFileId: SourceFileId,
    ) : XmlStatementSourceGraphFailure

    data class RootSourceMissing(
        val statementId: XmlStatementId,
    ) : XmlStatementSourceGraphFailure

    data class RootStatementMissing(
        val statementId: XmlStatementId,
    ) : XmlStatementSourceGraphFailure

    data class MissingFragment(
        val ownerFileId: SourceFileId,
        val refid: String,
        val referenceRange: SourceRange,
    ) : XmlStatementSourceGraphFailure

    data class UnsupportedReference(
        val ownerFileId: SourceFileId,
        val refid: String,
        val referenceRange: SourceRange,
    ) : XmlStatementSourceGraphFailure

    data class UnsupportedIdentifier(
        val sourceFileId: SourceFileId,
        val kind: XmlDynamicIdentifierKind,
        val value: String,
        val sourceRange: SourceRange?,
    ) : XmlStatementSourceGraphFailure

    data class UnsupportedDeclarationIdentifier(
        val sourceFileId: SourceFileId,
        val kind: XmlDeclarationIdentifierKind,
        val value: String,
        val sourceRange: SourceRange,
    ) : XmlStatementSourceGraphFailure

    class AmbiguousFragment(
        val ownerFileId: SourceFileId,
        val refid: String,
        val referenceRange: SourceRange,
        candidates: List<XmlResolvedFragmentId>,
    ) : XmlStatementSourceGraphFailure {
        private val candidateSnapshot = candidates.toList()

        val candidates: List<XmlResolvedFragmentId>
            get() = candidateSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            other is AmbiguousFragment &&
                ownerFileId == other.ownerFileId &&
                refid == other.refid &&
                referenceRange == other.referenceRange &&
                candidateSnapshot == other.candidateSnapshot

        override fun hashCode(): Int {
            var result = ownerFileId.hashCode()
            result = 31 * result + refid.hashCode()
            result = 31 * result + referenceRange.hashCode()
            result = 31 * result + candidateSnapshot.hashCode()
            return result
        }
    }

    class DependencyCycle(
        path: List<XmlResolvedFragmentId>,
    ) : XmlStatementSourceGraphFailure {
        private val pathSnapshot = path.toList()

        val path: List<XmlResolvedFragmentId>
            get() = pathSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            other is DependencyCycle && pathSnapshot == other.pathSnapshot

        override fun hashCode(): Int = pathSnapshot.hashCode()
    }

    data class DatabaseIdAuthorityUnavailable(
        val sourceFileId: SourceFileId,
        val logicalId: String,
    ) : XmlStatementSourceGraphFailure

    class DatabaseIdMappingUnproven(
        val sourceFileId: SourceFileId,
        val logicalId: String,
        declaredDatabaseIds: List<String>,
    ) : XmlStatementSourceGraphFailure {
        private val declaredSnapshot = declaredDatabaseIds.toList()

        val declaredDatabaseIds: List<String>
            get() = declaredSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            other is DatabaseIdMappingUnproven &&
                sourceFileId == other.sourceFileId &&
                logicalId == other.logicalId &&
                declaredSnapshot == other.declaredSnapshot

        override fun hashCode(): Int {
            var result = sourceFileId.hashCode()
            result = 31 * result + logicalId.hashCode()
            result = 31 * result + declaredSnapshot.hashCode()
            return result
        }
    }

    data class UnsupportedSemantics(
        val sourceFileId: SourceFileId,
        val evidence: XmlUnsupportedSemanticsEvidence,
    ) : XmlStatementSourceGraphFailure

    data class BudgetExceeded(
        val reason: String,
    ) : XmlStatementSourceGraphFailure
}

/**
 * Resolves the reachable XML mapper source graph for one statement by delegating `<include>`
 * traversal, exact `databaseId` variant selection, cycle detection, and DAG visit budgets to
 * `:core`'s single [XmlIncludeGraphResolver] owner.
 */
object XmlStatementSourceGraphResolver {
    fun resolve(
        rootStatementId: XmlStatementId,
        snapshots: List<SourceSnapshot>,
        discoveries: List<XmlMapperDocumentDiscovery>,
        effectiveDatabaseId: MyBatisDatabaseId? = null,
    ): XmlStatementSourceGraphResult {
        val aligned = when (val outcome = validateAlignedInputs(snapshots, discoveries)) {
            is AlignedInputsOutcome.Ready -> outcome
            is AlignedInputsOutcome.Failed -> return XmlStatementSourceGraphResult.Failed(outcome.failure)
        }
        val rootSnapshot = aligned.snapshotsByFileId[rootStatementId.sourceFileId]
            ?: return XmlStatementSourceGraphResult.Failed(XmlStatementSourceGraphFailure.RootSourceMissing(rootStatementId))
        val rootDiscovery = aligned.discoveriesByFileId[rootStatementId.sourceFileId]
            ?: return XmlStatementSourceGraphResult.Failed(XmlStatementSourceGraphFailure.RootSourceMissing(rootStatementId))
        val rootDeclaration = when (val root = selectRootStatement(rootStatementId, rootDiscovery, effectiveDatabaseId)) {
            is RootSelectionOutcome.Ready -> root.declaration
            is RootSelectionOutcome.Failed -> return XmlStatementSourceGraphResult.Failed(root.failure)
        }
        val resolved = when (
            val result = resolveFragmentGraph(aligned.discoveriesByFileId, rootDiscovery, rootDeclaration, effectiveDatabaseId)
        ) {
            is XmlIncludeGraphResolver.ResolutionResult.Resolved -> result
            is XmlIncludeGraphResolver.ResolutionResult.Failed ->
                return XmlStatementSourceGraphResult.Failed(mapFailure(result.failure))
        }
        return buildResolvedSourceGraph(rootStatementId, rootSnapshot, rootDeclaration, aligned.snapshotsByFileId, resolved, effectiveDatabaseId)
    }

    private sealed interface AlignedInputsOutcome {
        data class Ready(
            val snapshotsByFileId: Map<SourceFileId, SourceSnapshot>,
            val discoveriesByFileId: Map<SourceFileId, XmlMapperDocumentDiscovery>,
        ) : AlignedInputsOutcome
        data class Failed(val failure: XmlStatementSourceGraphFailure) : AlignedInputsOutcome
    }

    private sealed interface RootSelectionOutcome {
        data class Ready(val declaration: XmlMapperStatementDeclaration) : RootSelectionOutcome
        data class Failed(val failure: XmlStatementSourceGraphFailure) : RootSelectionOutcome
    }

    private fun validateAlignedInputs(
        snapshots: List<SourceSnapshot>,
        discoveries: List<XmlMapperDocumentDiscovery>,
    ): AlignedInputsOutcome {
        val snapshotGroups = snapshots.groupBy { it.fileId }
        duplicateKey(snapshotGroups)?.let {
            return AlignedInputsOutcome.Failed(
                XmlStatementSourceGraphFailure.InputMismatch(XmlSourceGraphInputMismatchReason.DUPLICATE_SNAPSHOT, it),
            )
        }
        val discoveryGroups = discoveries.groupBy { it.sourceFileId }
        duplicateKey(discoveryGroups)?.let {
            return AlignedInputsOutcome.Failed(
                XmlStatementSourceGraphFailure.InputMismatch(XmlSourceGraphInputMismatchReason.DUPLICATE_DISCOVERY, it),
            )
        }
        val snapshotsByFileId = snapshotGroups.mapValues { it.value.single() }
        val discoveriesByFileId = discoveryGroups.mapValues { it.value.single() }
        firstSorted(snapshotsByFileId.keys - discoveriesByFileId.keys)?.let {
            return AlignedInputsOutcome.Failed(
                XmlStatementSourceGraphFailure.InputMismatch(XmlSourceGraphInputMismatchReason.MISSING_DISCOVERY, it),
            )
        }
        firstSorted(discoveriesByFileId.keys - snapshotsByFileId.keys)?.let {
            return AlignedInputsOutcome.Failed(
                XmlStatementSourceGraphFailure.InputMismatch(XmlSourceGraphInputMismatchReason.MISSING_SNAPSHOT, it),
            )
        }
        snapshotsByFileId.keys.sortedBy { it.value }.firstOrNull {
            snapshotsByFileId.getValue(it).revision != discoveriesByFileId.getValue(it).sourceRevision
        }?.let {
            return AlignedInputsOutcome.Failed(
                XmlStatementSourceGraphFailure.InputMismatch(XmlSourceGraphInputMismatchReason.REVISION_MISMATCH, it),
            )
        }
        return AlignedInputsOutcome.Ready(snapshotsByFileId, discoveriesByFileId)
    }

    private fun selectRootStatement(
        rootStatementId: XmlStatementId,
        rootDiscovery: XmlMapperDocumentDiscovery,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): RootSelectionOutcome {
        firstDocumentFailure(rootDiscovery)?.let { return RootSelectionOutcome.Failed(it) }
        if (rootDiscovery.namespace != rootStatementId.namespace) {
            return RootSelectionOutcome.Failed(XmlStatementSourceGraphFailure.RootStatementMissing(rootStatementId))
        }
        val rootCandidates = rootDiscovery.statements.filter { it.id == rootStatementId.statementId }
        return when (
            val selection = selectDatabaseIdVariant(
                rootCandidates,
                effectiveDatabaseId,
                databaseIdOf = XmlMapperStatementDeclaration::databaseId,
            )
        ) {
            is DatabaseIdVariantSelection.Selected -> RootSelectionOutcome.Ready(selection.variant)
            DatabaseIdVariantSelection.Missing,
            DatabaseIdVariantSelection.Ambiguous,
            -> RootSelectionOutcome.Failed(XmlStatementSourceGraphFailure.RootStatementMissing(rootStatementId))
            DatabaseIdVariantSelection.AuthorityUnavailable -> RootSelectionOutcome.Failed(
                XmlStatementSourceGraphFailure.DatabaseIdAuthorityUnavailable(
                    rootDiscovery.sourceFileId,
                    rootStatementId.statementId,
                ),
            )
            is DatabaseIdVariantSelection.MappingUnproven -> RootSelectionOutcome.Failed(
                XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven(
                    rootDiscovery.sourceFileId,
                    rootStatementId.statementId,
                    selection.declaredDatabaseIds,
                ),
            )
        }
    }

    private fun resolveFragmentGraph(
        discoveriesByFileId: Map<SourceFileId, XmlMapperDocumentDiscovery>,
        rootDiscovery: XmlMapperDocumentDiscovery,
        rootDeclaration: XmlMapperStatementDeclaration,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): XmlIncludeGraphResolver.ResolutionResult<FragmentCandidate, XmlMapperIncludeReference, XmlStatementSourceGraphFailure> {
        val blockerByFileId = discoveriesByFileId.values.associate { it.sourceFileId to firstDocumentFailure(it) }
        val candidatesByCanonicalName = discoveriesByFileId.values
            .sortedBy { it.sourceFileId.value }
            .flatMap { discovery -> discovery.fragments.map { fragment -> FragmentCandidate(discovery, fragment) } }
            .groupBy { it.canonicalName }
            .mapValues { (_, candidates) ->
                candidates.sortedWith(fragmentCandidateComparator).map { candidate ->
                    XmlIncludeGraphResolver.FragmentNode(
                        identity = XmlIncludeGraphResolver.FragmentIdentity(
                            sourceFileId = candidate.discovery.sourceFileId,
                            namespace = candidate.discovery.namespace,
                            fragmentId = candidate.declaration.id,
                            databaseId = candidate.declaration.databaseId,
                        ),
                        payload = candidate,
                    )
                }
            }
        val rootOwner = XmlMapperDeclarationRef.Statement(rootDeclaration.id, rootDeclaration.kind, rootDeclaration.databaseId)
        val rootIncludes = includesForOwner(rootDiscovery, rootOwner)
        return XmlIncludeGraphResolver.resolve(
            rootIncludes = rootIncludes,
            candidatesByCanonicalName = candidatesByCanonicalName,
            effectiveDatabaseId = effectiveDatabaseId,
            includesOf = { node ->
                val candidate = node.payload
                val owner = XmlMapperDeclarationRef.Fragment(candidate.declaration.id, candidate.declaration.databaseId)
                includesForOwner(candidate.discovery, owner, rootDiscovery.namespace)
            },
            beforeEnterNode = { node -> blockerByFileId[node.identity.sourceFileId] },
        )
    }

    private fun includesForOwner(
        discovery: XmlMapperDocumentDiscovery,
        owner: XmlMapperDeclarationRef,
        qualifyingNamespace: String = discovery.namespace,
    ): List<XmlIncludeGraphResolver.IncludeRef<XmlMapperIncludeReference>> =
        discovery.includes
            .filter { it.owner == owner }
            .sortedWith(includeComparator)
            .map { include ->
                XmlIncludeGraphResolver.IncludeRef(
                    refid = include.refid,
                    ownerFileId = discovery.sourceFileId,
                    ownerNamespace = qualifyingNamespace,
                    payload = include,
                    properties = include.properties,
                    hasInvalidProperties = include.hasInvalidProperties,
                )
            }

    private fun buildResolvedSourceGraph(
        rootStatementId: XmlStatementId,
        rootSnapshot: SourceSnapshot,
        rootDeclaration: XmlMapperStatementDeclaration,
        snapshotsByFileId: Map<SourceFileId, SourceSnapshot>,
        resolved: XmlIncludeGraphResolver.ResolutionResult.Resolved<FragmentCandidate, XmlMapperIncludeReference>,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): XmlStatementSourceGraphResult {
        val reachableFileIds = linkedSetOf(rootSnapshot.fileId)
        val dependencyEdges = resolved.edges.map { edge ->
            reachableFileIds += edge.target.identity.sourceFileId
            SourceDependencyEdge(
                dependentFileId = edge.include.ownerFileId,
                requiredFileId = edge.target.identity.sourceFileId,
                referenceRange = edge.include.payload.sourceRange,
            )
        }.distinct()
        val graph = StatementSourceGraph(
            rootStatement = CapturedStatement(
                id = rootStatementId,
                kind = rootDeclaration.kind,
                sourceRange = rootDeclaration.sourceRange,
            ),
            sourceSnapshots = reachableFileIds.map { snapshotsByFileId.getValue(it) },
            dependencies = dependencyEdges,
        )
        return XmlStatementSourceGraphResult.Resolved(graph, effectiveDatabaseId)
    }

    private fun mapFailure(
        failure: XmlIncludeGraphResolver.ResolutionFailure<
            FragmentCandidate,
            XmlMapperIncludeReference,
            XmlStatementSourceGraphFailure,
            >,
    ): XmlStatementSourceGraphFailure = when (failure) {
        is XmlIncludeGraphResolver.ResolutionFailure.UnsupportedReference ->
            XmlStatementSourceGraphFailure.UnsupportedReference(
                ownerFileId = failure.include.ownerFileId,
                refid = failure.include.payload.refid,
                referenceRange = failure.include.payload.sourceRange,
            )
        is XmlIncludeGraphResolver.ResolutionFailure.InvalidIncludeProperties ->
            XmlStatementSourceGraphFailure.UnsupportedReference(
                ownerFileId = failure.include.ownerFileId,
                refid = failure.include.payload.refid,
                referenceRange = failure.include.payload.sourceRange,
            )
        is XmlIncludeGraphResolver.ResolutionFailure.MissingFragment ->
            XmlStatementSourceGraphFailure.MissingFragment(
                ownerFileId = failure.include.ownerFileId,
                refid = failure.include.payload.refid,
                referenceRange = failure.include.payload.sourceRange,
            )
        is XmlIncludeGraphResolver.ResolutionFailure.AmbiguousFragment ->
            XmlStatementSourceGraphFailure.AmbiguousFragment(
                ownerFileId = failure.include.ownerFileId,
                refid = failure.include.payload.refid,
                referenceRange = failure.include.payload.sourceRange,
                candidates = failure.candidates.map { it.payload.resolvedId },
            )
        is XmlIncludeGraphResolver.ResolutionFailure.DatabaseIdAuthorityUnavailable ->
            XmlStatementSourceGraphFailure.DatabaseIdAuthorityUnavailable(
                sourceFileId = failure.include.ownerFileId,
                logicalId = failure.canonicalName,
            )
        is XmlIncludeGraphResolver.ResolutionFailure.DatabaseIdMappingUnproven ->
            XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven(
                sourceFileId = failure.include.ownerFileId,
                logicalId = failure.canonicalName,
                declaredDatabaseIds = failure.declaredDatabaseIds,
            )
        is XmlIncludeGraphResolver.ResolutionFailure.DependencyCycle ->
            XmlStatementSourceGraphFailure.DependencyCycle(
                path = failure.path.map { it.payload.resolvedId },
            )
        is XmlIncludeGraphResolver.ResolutionFailure.BudgetExceeded ->
            XmlStatementSourceGraphFailure.BudgetExceeded(failure.reason)
        is XmlIncludeGraphResolver.ResolutionFailure.NodeRejected ->
            failure.error
    }

    private fun firstDocumentFailure(
        discovery: XmlMapperDocumentDiscovery,
    ): XmlStatementSourceGraphFailure? {
        if (XmlIncludeGraphResolver.containsPropertyPlaceholder(discovery.namespace)) {
            return XmlStatementSourceGraphFailure.UnsupportedIdentifier(
                sourceFileId = discovery.sourceFileId,
                kind = XmlDynamicIdentifierKind.MAPPER_NAMESPACE,
                value = discovery.namespace,
                sourceRange = null,
            )
        }

        val dynamicDeclaration = buildList {
            discovery.statements.forEach {
                if (XmlIncludeGraphResolver.containsPropertyPlaceholder(it.id)) {
                    add(
                        DynamicIdentifier(
                            kind = XmlDynamicIdentifierKind.STATEMENT_ID,
                            value = it.id,
                            sourceRange = it.sourceRange,
                        ),
                    )
                }
            }
            discovery.fragments.forEach {
                if (XmlIncludeGraphResolver.containsPropertyPlaceholder(it.id)) {
                    add(
                        DynamicIdentifier(
                            kind = XmlDynamicIdentifierKind.FRAGMENT_ID,
                            value = it.id,
                            sourceRange = it.sourceRange,
                        ),
                    )
                }
            }
        }.minWithOrNull(
            compareBy(
                { it.sourceRange.startOffset },
                { it.sourceRange.endOffsetExclusive },
                { it.kind.name },
                { it.value },
            ),
        )
        if (dynamicDeclaration != null) {
            return XmlStatementSourceGraphFailure.UnsupportedIdentifier(
                sourceFileId = discovery.sourceFileId,
                kind = dynamicDeclaration.kind,
                value = dynamicDeclaration.value,
                sourceRange = dynamicDeclaration.sourceRange,
            )
        }

        val dottedDeclaration = buildList {
            discovery.statements.forEach {
                if ('.' in it.id) {
                    add(
                        DottedDeclaration(
                            kind = XmlDeclarationIdentifierKind.STATEMENT_ID,
                            value = it.id,
                            sourceRange = it.sourceRange,
                        ),
                    )
                }
            }
            discovery.fragments.forEach {
                if ('.' in it.id) {
                    add(
                        DottedDeclaration(
                            kind = XmlDeclarationIdentifierKind.FRAGMENT_ID,
                            value = it.id,
                            sourceRange = it.sourceRange,
                        ),
                    )
                }
            }
        }.minWithOrNull(
            compareBy(
                { it.sourceRange.startOffset },
                { it.sourceRange.endOffsetExclusive },
                { it.kind.name },
                { it.value },
            ),
        )
        if (dottedDeclaration != null) {
            return XmlStatementSourceGraphFailure.UnsupportedDeclarationIdentifier(
                sourceFileId = discovery.sourceFileId,
                kind = dottedDeclaration.kind,
                value = dottedDeclaration.value,
                sourceRange = dottedDeclaration.sourceRange,
            )
        }

        val unsupported = discovery.unsupportedSemantics.minWithOrNull(
            compareBy(
                { it.sourceRange.startOffset },
                { it.sourceRange.endOffsetExclusive },
                { it.kind.name },
                { it.elementName },
                { it.value },
            ),
        )
        return unsupported?.let {
            XmlStatementSourceGraphFailure.UnsupportedSemantics(discovery.sourceFileId, it)
        }
    }

    private fun <T> duplicateKey(groups: Map<SourceFileId, List<T>>): SourceFileId? =
        groups.entries
            .filter { it.value.size > 1 }
            .minByOrNull { it.key.value }
            ?.key

    private fun firstSorted(ids: Collection<SourceFileId>): SourceFileId? =
        ids.minByOrNull { it.value }

    private fun failedInput(
        reason: XmlSourceGraphInputMismatchReason,
        sourceFileId: SourceFileId,
    ): XmlStatementSourceGraphResult =
        XmlStatementSourceGraphResult.Failed(
            XmlStatementSourceGraphFailure.InputMismatch(reason, sourceFileId),
        )

    private data class DynamicIdentifier(
        val kind: XmlDynamicIdentifierKind,
        val value: String,
        val sourceRange: SourceRange,
    )

    private data class DottedDeclaration(
        val kind: XmlDeclarationIdentifierKind,
        val value: String,
        val sourceRange: SourceRange,
    )

    private data class FragmentCandidate(
        val discovery: XmlMapperDocumentDiscovery,
        val declaration: XmlMapperFragmentDeclaration,
    ) {
        val canonicalName: String = "${discovery.namespace}.${declaration.id}"
        val resolvedId: XmlResolvedFragmentId = XmlResolvedFragmentId(
            sourceFileId = discovery.sourceFileId,
            namespace = discovery.namespace,
            fragmentId = declaration.id,
            databaseId = declaration.databaseId,
        )
    }

    private val fragmentCandidateComparator =
        compareBy<FragmentCandidate>(
            { it.discovery.sourceFileId.value },
            { it.declaration.sourceRange.startOffset },
            { it.declaration.sourceRange.endOffsetExclusive },
            { it.declaration.id },
        )

    private val includeComparator =
        compareBy<XmlMapperIncludeReference>(
            { it.sourceRange.startOffset },
            { it.sourceRange.endOffsetExclusive },
            { it.refid },
        )
}
