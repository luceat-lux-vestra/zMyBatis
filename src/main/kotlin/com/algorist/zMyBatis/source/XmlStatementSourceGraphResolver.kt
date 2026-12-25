package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.DatabaseIdVariantSelection
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceDependencyEdge
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StaticXmlInclude
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.core.source.selectDatabaseIdVariant
import java.util.ArrayDeque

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
        val resolvedCanonicalName: String? = null,
    ) : XmlStatementSourceGraphFailure

    data class UnsupportedReference(
        val ownerFileId: SourceFileId,
        val refid: String,
        val referenceRange: SourceRange,
        val reason: Reason = Reason.UNPROVEN_REFID_OR_PROPERTIES,
    ) : XmlStatementSourceGraphFailure {
        enum class Reason {
            UNPROVEN_REFID_OR_PROPERTIES,
            CUSTOM_PROPERTY_PARSER,
            TRAVERSAL_BUDGET_EXCEEDED,
        }
    }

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
        val resolvedCanonicalName: String? = null,
    ) : XmlStatementSourceGraphFailure {
        private val candidateSnapshot = candidates.toList()

        val candidates: List<XmlResolvedFragmentId>
            get() = candidateSnapshot.toList()

        override fun equals(other: Any?): Boolean =
            other is AmbiguousFragment &&
                ownerFileId == other.ownerFileId &&
                refid == other.refid &&
                referenceRange == other.referenceRange &&
                candidateSnapshot == other.candidateSnapshot &&
                resolvedCanonicalName == other.resolvedCanonicalName

        override fun hashCode(): Int {
            var result = ownerFileId.hashCode()
            result = 31 * result + refid.hashCode()
            result = 31 * result + referenceRange.hashCode()
            result = 31 * result + candidateSnapshot.hashCode()
            result = 31 * result + (resolvedCanonicalName?.hashCode() ?: 0)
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
}

object XmlStatementSourceGraphResolver {
    fun resolve(
        rootStatementId: XmlStatementId,
        snapshots: List<SourceSnapshot>,
        discoveries: List<XmlMapperDocumentDiscovery>,
        effectiveDatabaseId: MyBatisDatabaseId? = null,
    ): XmlStatementSourceGraphResult {
        val snapshotGroups = snapshots.groupBy { it.fileId }
        duplicateKey(snapshotGroups)?.let {
            return failedInput(XmlSourceGraphInputMismatchReason.DUPLICATE_SNAPSHOT, it)
        }

        val discoveryGroups = discoveries.groupBy { it.sourceFileId }
        duplicateKey(discoveryGroups)?.let {
            return failedInput(XmlSourceGraphInputMismatchReason.DUPLICATE_DISCOVERY, it)
        }

        val snapshotsByFileId = snapshotGroups.mapValues { it.value.single() }
        val discoveriesByFileId = discoveryGroups.mapValues { it.value.single() }

        firstSorted(snapshotsByFileId.keys - discoveriesByFileId.keys)?.let {
            return failedInput(XmlSourceGraphInputMismatchReason.MISSING_DISCOVERY, it)
        }
        firstSorted(discoveriesByFileId.keys - snapshotsByFileId.keys)?.let {
            return failedInput(XmlSourceGraphInputMismatchReason.MISSING_SNAPSHOT, it)
        }
        snapshotsByFileId.keys.sortedBy { it.value }.firstOrNull {
            snapshotsByFileId.getValue(it).revision != discoveriesByFileId.getValue(it).sourceRevision
        }?.let {
            return failedInput(XmlSourceGraphInputMismatchReason.REVISION_MISMATCH, it)
        }

        val rootSnapshot = snapshotsByFileId[rootStatementId.sourceFileId]
            ?: return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.RootSourceMissing(rootStatementId),
            )
        val rootDiscovery = discoveriesByFileId[rootStatementId.sourceFileId]
            ?: return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.RootSourceMissing(rootStatementId),
            )

        firstDocumentFailure(rootDiscovery)?.let {
            return XmlStatementSourceGraphResult.Failed(it)
        }

        if (rootDiscovery.namespace != rootStatementId.namespace) {
            return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.RootStatementMissing(rootStatementId),
            )
        }
        val rootCandidates = rootDiscovery.statements.filter { it.id == rootStatementId.statementId }
        val rootDeclaration = when (
            val selection = selectDatabaseIdVariant(
                rootCandidates,
                effectiveDatabaseId,
                databaseIdOf = XmlMapperStatementDeclaration::databaseId,
            )
        ) {
            is DatabaseIdVariantSelection.Selected -> selection.variant
            DatabaseIdVariantSelection.Missing -> return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.RootStatementMissing(rootStatementId),
            )
            DatabaseIdVariantSelection.Ambiguous -> return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.RootStatementMissing(rootStatementId),
            )
            DatabaseIdVariantSelection.AuthorityUnavailable -> return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.DatabaseIdAuthorityUnavailable(
                    rootDiscovery.sourceFileId,
                    rootStatementId.statementId,
                ),
            )
            is DatabaseIdVariantSelection.MappingUnproven -> return XmlStatementSourceGraphResult.Failed(
                XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven(
                    rootDiscovery.sourceFileId,
                    rootStatementId.statementId,
                    selection.declaredDatabaseIds,
                ),
            )
        }

        val blockerByFileId = discoveriesByFileId.values.associate { discovery ->
            discovery.sourceFileId to firstDocumentFailure(discovery)
        }

        val candidatesByCanonicalName = discoveriesByFileId.values
            .sortedBy { it.sourceFileId.value }
            .flatMap { discovery ->
                discovery.fragments.map { fragment -> FragmentCandidate(discovery, fragment) }
            }
            .groupBy { it.canonicalName }
            .mapValues { (_, candidates) -> candidates.sortedWith(fragmentCandidateComparator) }

        val includesByDiscoveryAndOwner = discoveriesByFileId.values.associate { discovery ->
            discovery.sourceFileId to discovery.includes
                .groupBy { it.owner }
                .mapValues { (_, list) -> list.sortedWith(includeComparator) }
        }
        val includesByFragment = buildMap<XmlResolvedFragmentId, List<XmlMapperIncludeReference>> {
            candidatesByCanonicalName.values.forEach { candidates ->
                candidates.forEach { candidate ->
                    val owner = XmlMapperDeclarationRef.Fragment(
                        candidate.declaration.id,
                        candidate.declaration.databaseId,
                    )
                    put(
                        candidate.resolvedId,
                        includesByDiscoveryAndOwner[candidate.discovery.sourceFileId]
                            ?.get(owner)
                            .orEmpty(),
                    )
                }
            }
        }
        val reachesDynamicCanonical = linkedSetOf<String>()
        val reverseFixedEdgesByCanonical = mutableMapOf<String, MutableSet<String>>()
        val dynamicQueue = ArrayDeque<String>()
        val referencedPropertyKeys = buildSet {
            includesByFragment.forEach { (fragmentId, fragmentIncludes) ->
                val callerCanonical = "${fragmentId.namespace}.${fragmentId.fragmentId}"
                var hasDynamicRefid = false
                fragmentIncludes.forEach { include ->
                    if (StaticXmlInclude.hasProperty(include.refid)) {
                        hasDynamicRefid = true
                        StaticXmlInclude.referencedPropertyKey(include.refid)?.let(::add)
                    } else {
                        val targetCanonical = StaticXmlInclude.qualify(rootDiscovery.namespace, include.refid)
                        reverseFixedEdgesByCanonical
                            .getOrPut(targetCanonical) { linkedSetOf() }
                            .add(callerCanonical)
                    }
                    include.properties.forEach { (_, value) ->
                        StaticXmlInclude.referencedPropertyKey(value)?.let(::add)
                    }
                }
                if (hasDynamicRefid && reachesDynamicCanonical.add(callerCanonical)) {
                    dynamicQueue.addLast(callerCanonical)
                }
            }
        }
        while (dynamicQueue.isNotEmpty()) {
            val currentCanonical = dynamicQueue.removeFirst()
            reverseFixedEdgesByCanonical[currentCanonical].orEmpty().forEach { callerCanonical ->
                if (reachesDynamicCanonical.add(callerCanonical)) {
                    dynamicQueue.addLast(callerCanonical)
                }
            }
        }

        val reachableFileIds = linkedSetOf(rootSnapshot.fileId)
        val dependencyEdges = linkedSetOf<SourceDependencyEdge>()
        val visited = mutableSetOf<FragmentVisit>()
        val propertyContextIds = mutableMapOf<Map<String, String>, Int>(emptyMap<String, String>() to 0)
        var visitCount = 0
        var propertyWork = 0

        fun resolveTargetInScope(
            ownerDiscovery: XmlMapperDocumentDiscovery,
            include: XmlMapperIncludeReference,
            inherited: Map<String, String>,
            inheritedContextId: Int,
        ): TargetResolution {
            if (include.hasInvalidProperties) {
                return TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.UnsupportedReference(
                        ownerFileId = ownerDiscovery.sourceFileId,
                        refid = include.refid,
                        referenceRange = include.sourceRange,
                        reason = XmlStatementSourceGraphFailure.UnsupportedReference.Reason.UNPROVEN_REFID_OR_PROPERTIES,
                    ),
                )
            }
            val refid = StaticXmlInclude.resolveRefid(include.refid, inherited)
            if (refid == null) {
                val reason = if (StaticXmlInclude.usesCustomPropertyParser(include.refid, inherited)) {
                    XmlStatementSourceGraphFailure.UnsupportedReference.Reason.CUSTOM_PROPERTY_PARSER
                } else {
                    XmlStatementSourceGraphFailure.UnsupportedReference.Reason.UNPROVEN_REFID_OR_PROPERTIES
                }
                return TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.UnsupportedReference(
                        ownerFileId = ownerDiscovery.sourceFileId,
                        refid = include.refid,
                        referenceRange = include.sourceRange,
                        reason = reason,
                    ),
                )
            }

            val properties: Map<String, String>?
            val propertiesAlreadyRelevant: Boolean
            if (include.properties.isEmpty()) {
                properties = inherited
                propertiesAlreadyRelevant = true
            } else {
                propertyWork += inherited.size + include.properties.size
                if (propertyWork > MAX_PROPERTY_WORK) {
                    return TargetResolution.Failed(
                        XmlStatementSourceGraphFailure.UnsupportedReference(
                            ownerFileId = ownerDiscovery.sourceFileId,
                            refid = include.refid,
                            referenceRange = include.sourceRange,
                            reason = XmlStatementSourceGraphFailure.UnsupportedReference.Reason.TRAVERSAL_BUDGET_EXCEEDED,
                        ),
                    )
                }
                properties = StaticXmlInclude.childProperties(inherited, include.properties)
                propertiesAlreadyRelevant = false
            }
            if (properties == null) {
                return TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.UnsupportedReference(
                        ownerFileId = ownerDiscovery.sourceFileId,
                        refid = include.refid,
                        referenceRange = include.sourceRange,
                        reason = XmlStatementSourceGraphFailure.UnsupportedReference.Reason.UNPROVEN_REFID_OR_PROPERTIES,
                    ),
                )
            }

            val canonicalName = StaticXmlInclude.qualify(rootDiscovery.namespace, refid)
            val candidates = candidatesByCanonicalName[canonicalName].orEmpty()
            return when (
                val selection = selectDatabaseIdVariant(
                    candidates,
                    effectiveDatabaseId,
                ) { it.declaration.databaseId }
            ) {
                is DatabaseIdVariantSelection.Selected -> {
                    if (selection.variant.canonicalName !in reachesDynamicCanonical) {
                        TargetResolution.Resolved(selection.variant, emptyMap(), 0)
                    } else if (propertiesAlreadyRelevant) {
                        TargetResolution.Resolved(selection.variant, properties, inheritedContextId)
                    } else {
                        val relevantProperties = StaticXmlInclude.retainRelevant(properties, referencedPropertyKeys)
                        val contextId = propertyContextIds.getOrPut(relevantProperties) {
                            propertyContextIds.size
                        }
                        TargetResolution.Resolved(selection.variant, relevantProperties, contextId)
                    }
                }
                DatabaseIdVariantSelection.Missing -> TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.MissingFragment(
                        ownerFileId = ownerDiscovery.sourceFileId,
                        refid = include.refid,
                        referenceRange = include.sourceRange,
                        resolvedCanonicalName = canonicalName.takeIf { StaticXmlInclude.hasProperty(include.refid) },
                    ),
                )
                DatabaseIdVariantSelection.Ambiguous -> TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.AmbiguousFragment(
                        ownerFileId = ownerDiscovery.sourceFileId,
                        refid = include.refid,
                        referenceRange = include.sourceRange,
                        candidates = candidates.map { it.resolvedId },
                        resolvedCanonicalName = canonicalName.takeIf { StaticXmlInclude.hasProperty(include.refid) },
                    ),
                )
                DatabaseIdVariantSelection.AuthorityUnavailable -> TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.DatabaseIdAuthorityUnavailable(
                        ownerDiscovery.sourceFileId,
                        canonicalName,
                    ),
                )
                is DatabaseIdVariantSelection.MappingUnproven -> TargetResolution.Failed(
                    XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven(
                        ownerDiscovery.sourceFileId,
                        canonicalName,
                        selection.declaredDatabaseIds,
                    ),
                )
            }
        }

        fun traverseFrom(
            start: TargetResolution.Resolved,
            triggerOwnerFileId: SourceFileId,
            triggerInclude: XmlMapperIncludeReference,
        ): XmlStatementSourceGraphFailure? {
            if (FragmentVisit(start.candidate.resolvedId, start.propertyContextId) in visited) return null
            if (++visitCount > MAX_FRAGMENT_VISITS) {
                return XmlStatementSourceGraphFailure.UnsupportedReference(
                    ownerFileId = triggerOwnerFileId,
                    refid = triggerInclude.refid,
                    referenceRange = triggerInclude.sourceRange,
                    reason = XmlStatementSourceGraphFailure.UnsupportedReference.Reason.TRAVERSAL_BUDGET_EXCEEDED,
                )
            }
            blockerByFileId[start.candidate.discovery.sourceFileId]?.let { return it }

            val frames = mutableListOf(frameFor(start, includesByFragment))
            val active = linkedSetOf(start.candidate.resolvedId)

            while (frames.isNotEmpty()) {
                val frame = frames.last()
                if (frame.nextIncludeIndex >= frame.includes.size) {
                    visited += FragmentVisit(frame.candidate.resolvedId, frame.propertyContextId)
                    active.remove(frame.candidate.resolvedId)
                    frames.removeAt(frames.lastIndex)
                    continue
                }

                val include = frame.includes[frame.nextIncludeIndex++]
                when (
                    val targetResolution = resolveTargetInScope(
                        ownerDiscovery = frame.candidate.discovery,
                        include = include,
                        inherited = frame.properties,
                        inheritedContextId = frame.propertyContextId,
                    )
                ) {
                    is TargetResolution.Failed -> return targetResolution.failure
                    is TargetResolution.Resolved -> {
                        val target = targetResolution.candidate
                        reachableFileIds += target.discovery.sourceFileId
                        dependencyEdges += SourceDependencyEdge(
                            dependentFileId = frame.candidate.discovery.sourceFileId,
                            requiredFileId = target.discovery.sourceFileId,
                            referenceRange = include.sourceRange,
                        )

                        if (target.resolvedId in active) {
                            val activePath = active.toList()
                            return XmlStatementSourceGraphFailure.DependencyCycle(
                                activePath.drop(activePath.indexOf(target.resolvedId)) + target.resolvedId,
                            )
                        }
                        if (FragmentVisit(target.resolvedId, targetResolution.propertyContextId) !in visited) {
                            if (++visitCount > MAX_FRAGMENT_VISITS) {
                                return XmlStatementSourceGraphFailure.UnsupportedReference(
                                    ownerFileId = frame.candidate.discovery.sourceFileId,
                                    refid = include.refid,
                                    referenceRange = include.sourceRange,
                                    reason = XmlStatementSourceGraphFailure.UnsupportedReference.Reason.TRAVERSAL_BUDGET_EXCEEDED,
                                )
                            }
                            blockerByFileId[target.discovery.sourceFileId]?.let { return it }
                            active += target.resolvedId
                            frames += frameFor(targetResolution, includesByFragment)
                        }
                    }
                }
            }
            return null
        }

        val rootIncludes = rootDiscovery.includes
            .filter {
                it.owner == XmlMapperDeclarationRef.Statement(
                    rootDeclaration.id,
                    rootDeclaration.kind,
                    rootDeclaration.databaseId,
                )
            }
            .sortedWith(includeComparator)

        for (include in rootIncludes) {
            when (
                val targetResolution = resolveTargetInScope(
                    ownerDiscovery = rootDiscovery,
                    include = include,
                    inherited = emptyMap(),
                    inheritedContextId = 0,
                )
            ) {
                is TargetResolution.Failed -> {
                    return XmlStatementSourceGraphResult.Failed(targetResolution.failure)
                }
                is TargetResolution.Resolved -> {
                    val target = targetResolution.candidate
                    reachableFileIds += target.discovery.sourceFileId
                    dependencyEdges += SourceDependencyEdge(
                        dependentFileId = rootDiscovery.sourceFileId,
                        requiredFileId = target.discovery.sourceFileId,
                        referenceRange = include.sourceRange,
                    )
                    traverseFrom(targetResolution, rootDiscovery.sourceFileId, include)?.let {
                        return XmlStatementSourceGraphResult.Failed(it)
                    }
                }
            }
        }

        val graph = StatementSourceGraph(
            rootStatement = CapturedStatement(
                id = rootStatementId,
                kind = rootDeclaration.kind,
                sourceRange = rootDeclaration.sourceRange,
            ),
            sourceSnapshots = reachableFileIds.map { snapshotsByFileId.getValue(it) },
            dependencies = dependencyEdges.toList(),
        )
        return XmlStatementSourceGraphResult.Resolved(graph, effectiveDatabaseId)
    }

    private fun firstDocumentFailure(
        discovery: XmlMapperDocumentDiscovery,
    ): XmlStatementSourceGraphFailure? {
        if (StaticXmlInclude.hasProperty(discovery.namespace)) {
            return XmlStatementSourceGraphFailure.UnsupportedIdentifier(
                sourceFileId = discovery.sourceFileId,
                kind = XmlDynamicIdentifierKind.MAPPER_NAMESPACE,
                value = discovery.namespace,
                sourceRange = null,
            )
        }

        val dynamicDeclaration = buildList {
            discovery.statements.forEach {
                if (StaticXmlInclude.hasProperty(it.id)) {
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
                if (StaticXmlInclude.hasProperty(it.id)) {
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

    private const val MAX_FRAGMENT_VISITS = 8_192
    private const val MAX_PROPERTY_WORK = 65_536

    private fun frameFor(
        resolution: TargetResolution.Resolved,
        includesByFragment: Map<XmlResolvedFragmentId, List<XmlMapperIncludeReference>>,
    ): FragmentFrame =
        FragmentFrame(
            candidate = resolution.candidate,
            properties = resolution.properties,
            propertyContextId = resolution.propertyContextId,
            includes = includesByFragment[resolution.candidate.resolvedId].orEmpty(),
        )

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

    private data class FragmentFrame(
        val candidate: FragmentCandidate,
        val properties: Map<String, String>,
        val propertyContextId: Int,
        val includes: List<XmlMapperIncludeReference>,
        var nextIncludeIndex: Int = 0,
    )

    private sealed interface TargetResolution {
        data class Resolved(
            val candidate: FragmentCandidate,
            val properties: Map<String, String>,
            val propertyContextId: Int,
        ) : TargetResolution
        data class Failed(val failure: XmlStatementSourceGraphFailure) : TargetResolution
    }

    private data class FragmentVisit(
        val id: XmlResolvedFragmentId,
        val propertyContextId: Int,
    )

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
