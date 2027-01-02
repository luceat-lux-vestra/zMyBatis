package com.algorist.zMyBatis.core.source

/**
 * Single pure `:core` owner of XML `<include>` graph resolution, exact `databaseId` variant
 * selection, cycle detection, and memoized DAG traversal budgets.
 *
 * Shared by both IDE source-graph resolution (`XmlStatementSourceGraphResolver`) and preparation
 * projection (`XmlMapperPreparationProjection`) so both layers enforce identical resolution and
 * budget invariants.
 */
object XmlIncludeGraphResolver {
    const val MAX_FRAGMENT_VISITS: Int = 16_384
    const val MAX_EDGE_VISITS: Int = 65_536
    const val MAX_PROPERTY_WORK: Int = 65_536
    const val MAX_EXPANDED_VALUE_LENGTH: Int = 65_536

    data class FragmentIdentity(
        val sourceFileId: SourceFileId,
        val namespace: String,
        val fragmentId: String,
        val databaseId: String?,
    ) {
        init {
            require(namespace.isNotBlank()) { "fragment namespace must not be blank" }
            require(fragmentId.isNotBlank()) { "fragment id must not be blank" }
        }
    }

    data class FragmentNode<F>(
        val identity: FragmentIdentity,
        val payload: F,
    ) {
        val canonicalName: String
            get() = "${identity.namespace}.${identity.fragmentId}"
    }

    data class IncludeRef<R>(
        val refid: String,
        val ownerFileId: SourceFileId,
        val ownerNamespace: String,
        val payload: R,
        val properties: Map<String, String> = emptyMap(),
        val hasInvalidProperties: Boolean = false,
    )

    data class ResolvedEdge<F, R>(
        val include: IncludeRef<R>,
        val target: FragmentNode<F>,
        val inheritedProperties: Map<String, String> = emptyMap(),
    )

    sealed interface ResolutionFailure<out F, out R, out E> {
        data class UnsupportedReference<R>(
            val include: IncludeRef<R>,
        ) : ResolutionFailure<Nothing, R, Nothing>

        data class InvalidIncludeProperties<R>(
            val include: IncludeRef<R>,
        ) : ResolutionFailure<Nothing, R, Nothing>

        data class MissingFragment<R>(
            val include: IncludeRef<R>,
        ) : ResolutionFailure<Nothing, R, Nothing>

        data class AmbiguousFragment<F, R>(
            val include: IncludeRef<R>,
            val candidates: List<FragmentNode<F>>,
        ) : ResolutionFailure<F, R, Nothing>

        data class DatabaseIdAuthorityUnavailable<R>(
            val include: IncludeRef<R>,
            val canonicalName: String,
        ) : ResolutionFailure<Nothing, R, Nothing>

        data class DatabaseIdMappingUnproven<R>(
            val include: IncludeRef<R>,
            val canonicalName: String,
            val declaredDatabaseIds: List<String>,
        ) : ResolutionFailure<Nothing, R, Nothing>

        data class DependencyCycle<F>(
            val path: List<FragmentNode<F>>,
        ) : ResolutionFailure<F, Nothing, Nothing>

        data class BudgetExceeded(
            val reason: String,
        ) : ResolutionFailure<Nothing, Nothing, Nothing>

        data class NodeRejected<out E>(
            val error: E,
        ) : ResolutionFailure<Nothing, Nothing, E>
    }

    sealed interface ResolutionResult<out F, out R, out E> {
        data class Resolved<F, R>(
            val visitedFragments: List<FragmentNode<F>>,
            val edges: List<ResolvedEdge<F, R>>,
        ) : ResolutionResult<F, R, Nothing>

        data class Failed<F, R, E>(
            val failure: ResolutionFailure<F, R, E>,
        ) : ResolutionResult<F, R, E>
    }

    fun <F, R, E> resolve(
        rootIncludes: List<IncludeRef<R>>,
        candidatesByCanonicalName: Map<String, List<FragmentNode<F>>>,
        effectiveDatabaseId: MyBatisDatabaseId?,
        provenDatabaseIds: Set<String> = ConventionalMyBatisDatabaseIds.all,
        includesOf: (FragmentNode<F>) -> List<IncludeRef<R>>,
        beforeEnterNode: (FragmentNode<F>) -> E? = { null },
        maxFragmentVisits: Int = MAX_FRAGMENT_VISITS,
        maxEdgeVisits: Int = MAX_EDGE_VISITS,
    ): ResolutionResult<F, R, E> = IncludeGraphTraversal(
        candidatesByCanonicalName = candidatesByCanonicalName,
        effectiveDatabaseId = effectiveDatabaseId,
        provenDatabaseIds = provenDatabaseIds,
        includesOf = includesOf,
        beforeEnterNode = beforeEnterNode,
        maxFragmentVisits = maxFragmentVisits,
        maxEdgeVisits = maxEdgeVisits,
    ).run(rootIncludes)

    private class IncludeGraphTraversal<F, R, E>(
        private val candidatesByCanonicalName: Map<String, List<FragmentNode<F>>>,
        private val effectiveDatabaseId: MyBatisDatabaseId?,
        private val provenDatabaseIds: Set<String>,
        private val includesOf: (FragmentNode<F>) -> List<IncludeRef<R>>,
        private val beforeEnterNode: (FragmentNode<F>) -> E?,
        private val maxFragmentVisits: Int,
        private val maxEdgeVisits: Int,
    ) {
        private val states = LinkedHashMap<VisitKey, VisitState>()
        private val seenFragmentIds = LinkedHashSet<FragmentIdentity>()
        private val visitedOrder = mutableListOf<FragmentNode<F>>()
        private val resolvedEdges = mutableListOf<ResolvedEdge<F, R>>()
        private var fragmentVisits = 0
        private var edgeVisits = 0
        private var propertyWork = 0

        fun run(rootIncludes: List<IncludeRef<R>>): ResolutionResult<F, R, E> {
            val rootProperties = emptyMap<String, String>()
            for (include in rootIncludes) {
                if (++edgeVisits > maxEdgeVisits) {
                    return ResolutionResult.Failed(
                        ResolutionFailure.BudgetExceeded("xml-include-edge-visit-budget-exceeded"),
                    )
                }
                when (val resolved = resolveEdge(include, rootProperties)) {
                    is EdgeResult.Failed -> return ResolutionResult.Failed(resolved.failure)
                    is EdgeResult.Resolved -> {
                        resolvedEdges += ResolvedEdge(include, resolved.target, rootProperties)
                        traverseFrom(resolved.target, resolved.childProperties)?.let {
                            return ResolutionResult.Failed(it)
                        }
                    }
                }
            }
            return ResolutionResult.Resolved(
                visitedFragments = visitedOrder.toList(),
                edges = resolvedEdges.toList(),
            )
        }

        private fun resolveEdge(
            include: IncludeRef<R>,
            inheritedProperties: Map<String, String>,
        ): EdgeResult<F, R, E> {
            if (include.hasInvalidProperties) {
                return EdgeResult.Failed(ResolutionFailure.InvalidIncludeProperties(include))
            }
            val expandedRefid = if (inheritedProperties.isEmpty()) {
                include.refid
            } else {
                XmlIncludePropertySubstitutor.substitute(
                    include.refid,
                    inheritedProperties,
                    MAX_EXPANDED_VALUE_LENGTH,
                ) ?: return EdgeResult.Failed(ResolutionFailure.BudgetExceeded(PROPERTY_BUDGET_EXCEEDED))
            }
            if (expandedRefid.isBlank() || containsPropertyPlaceholder(expandedRefid)) {
                return EdgeResult.Failed(ResolutionFailure.UnsupportedReference(include))
            }
            val canonicalName = if ('.' in expandedRefid) {
                expandedRefid
            } else {
                "${include.ownerNamespace}.$expandedRefid"
            }
            val target = when (val selection = selectFragment(include, canonicalName)) {
                is TargetResult.Failed -> return EdgeResult.Failed(selection.failure)
                is TargetResult.Resolved -> selection.node
            }
            val childProperties = mergeProperties(include, inheritedProperties)
                ?: return EdgeResult.Failed(ResolutionFailure.BudgetExceeded(PROPERTY_BUDGET_EXCEEDED))
            return EdgeResult.Resolved(target, childProperties)
        }

        private fun mergeProperties(
            include: IncludeRef<R>,
            inheritedProperties: Map<String, String>,
        ): Map<String, String>? {
            if (include.properties.isEmpty()) return inheritedProperties
            if (!chargePropertyWork(inheritedProperties.size + include.properties.size)) return null
            val merged = XmlIncludePropertySubstitutor.merge(
                include.properties,
                inheritedProperties,
                MAX_EXPANDED_VALUE_LENGTH,
            ) ?: return null
            val addedChars = include.properties.keys.sumOf { key -> merged[key]?.length ?: 0 }
            return if (chargePropertyWork(addedChars)) merged else null
        }

        private fun chargePropertyWork(cost: Int): Boolean {
            val next = propertyWork.toLong() + cost.toLong()
            if (next > MAX_PROPERTY_WORK) return false
            propertyWork = next.toInt()
            return true
        }

        private fun selectFragment(
            include: IncludeRef<R>,
            canonicalName: String,
        ): TargetResult<F, R> {
            val candidates = candidatesByCanonicalName[canonicalName].orEmpty()
            return when (
                val selection = selectDatabaseIdVariant(
                    variants = candidates,
                    effectiveDatabaseId = effectiveDatabaseId,
                    provenDatabaseIds = provenDatabaseIds,
                    databaseIdOf = { it.identity.databaseId },
                )
            ) {
                is DatabaseIdVariantSelection.Selected -> TargetResult.Resolved(selection.variant)
                DatabaseIdVariantSelection.Missing ->
                    TargetResult.Failed(ResolutionFailure.MissingFragment(include))
                DatabaseIdVariantSelection.Ambiguous ->
                    TargetResult.Failed(ResolutionFailure.AmbiguousFragment(include, candidates))
                DatabaseIdVariantSelection.AuthorityUnavailable ->
                    TargetResult.Failed(ResolutionFailure.DatabaseIdAuthorityUnavailable(include, canonicalName))
                is DatabaseIdVariantSelection.MappingUnproven ->
                    TargetResult.Failed(
                        ResolutionFailure.DatabaseIdMappingUnproven(
                            include,
                            canonicalName,
                            selection.declaredDatabaseIds,
                        ),
                    )
            }
        }

        private fun traverseFrom(
            start: FragmentNode<F>,
            properties: Map<String, String>,
        ): ResolutionFailure<F, R, E>? {
            val startKey = VisitKey(start.identity, properties)
            when (states[startKey]) {
                VisitState.VISITED -> return null
                VisitState.VISITING -> error("fragment cannot be VISITING without an active traversal frame")
                null -> Unit
            }

            val frames = mutableListOf<Frame<F, R>>()
            enterUnvisitedNode(start, startKey, frames)?.let { return it }

            while (frames.isNotEmpty()) {
                val frame = frames.last()
                if (frame.nextIndex >= frame.includes.size) {
                    states[frame.key] = VisitState.VISITED
                    frames.removeAt(frames.lastIndex)
                } else {
                    processNextInclude(frame, frames)?.let { return it }
                }
            }
            return null
        }

        private fun processNextInclude(
            frame: Frame<F, R>,
            frames: MutableList<Frame<F, R>>,
        ): ResolutionFailure<F, R, E>? {
            if (++edgeVisits > maxEdgeVisits) {
                return ResolutionFailure.BudgetExceeded("xml-include-edge-visit-budget-exceeded")
            }
            val include = frame.includes[frame.nextIndex++]
            return when (val resolved = resolveEdge(include, frame.key.properties)) {
                is EdgeResult.Failed -> resolved.failure
                is EdgeResult.Resolved -> {
                    resolvedEdges += ResolvedEdge(include, resolved.target, frame.key.properties)
                    processTargetNode(resolved.target, resolved.childProperties, frames)
                }
            }
        }

        private fun processTargetNode(
            target: FragmentNode<F>,
            properties: Map<String, String>,
            frames: MutableList<Frame<F, R>>,
        ): ResolutionFailure<F, R, E>? {
            val targetKey = VisitKey(target.identity, properties)
            return when (states[targetKey]) {
                VisitState.VISITED -> null
                VisitState.VISITING -> buildCycleFailure(target, targetKey, frames)
                null -> enterUnvisitedNode(target, targetKey, frames)
            }
        }

        private fun buildCycleFailure(
            target: FragmentNode<F>,
            targetKey: VisitKey,
            frames: List<Frame<F, R>>,
        ): ResolutionFailure<F, R, E> {
            val cycleStart = frames.indexOfFirst { it.key == targetKey }
            check(cycleStart >= 0) { "VISITING fragment must have an active traversal frame" }
            return ResolutionFailure.DependencyCycle(
                frames.subList(cycleStart, frames.size).map { it.node } + target,
            )
        }

        private fun enterUnvisitedNode(
            node: FragmentNode<F>,
            key: VisitKey,
            frames: MutableList<Frame<F, R>>,
        ): ResolutionFailure<F, R, E>? {
            beforeEnterNode(node)?.let { return ResolutionFailure.NodeRejected(it) }
            if (++fragmentVisits > maxFragmentVisits) {
                return ResolutionFailure.BudgetExceeded("xml-include-fragment-visit-budget-exceeded")
            }
            states[key] = VisitState.VISITING
            if (seenFragmentIds.add(node.identity)) {
                visitedOrder += node
            }
            frames += Frame(node, key, includesOf(node))
            return null
        }
    }

    private const val PROPERTY_BUDGET_EXCEEDED = "xml-include-expansion-budget-exceeded"

    fun containsPropertyPlaceholder(value: String): Boolean {
        var index = value.indexOf('$')
        while (index >= 0) {
            if (index + 1 < value.length && value[index + 1] == '{') {
                return true
            }
            index = value.indexOf('$', index + 1)
        }
        return false
    }

    private data class VisitKey(
        val identity: FragmentIdentity,
        val properties: Map<String, String>,
    )

    private data class Frame<F, R>(
        val node: FragmentNode<F>,
        val key: VisitKey,
        val includes: List<IncludeRef<R>>,
        var nextIndex: Int = 0,
    )

    private sealed interface EdgeResult<out F, out R, out E> {
        data class Resolved<F>(
            val target: FragmentNode<F>,
            val childProperties: Map<String, String>,
        ) : EdgeResult<F, Nothing, Nothing>

        data class Failed<F, R, E>(
            val failure: ResolutionFailure<F, R, E>,
        ) : EdgeResult<F, R, E>
    }

    private sealed interface TargetResult<out F, out R> {
        data class Resolved<F>(val node: FragmentNode<F>) : TargetResult<F, Nothing>
        data class Failed<F, R>(val failure: ResolutionFailure<F, R, Nothing>) : TargetResult<F, R>
    }

    private enum class VisitState {
        VISITING,
        VISITED,
    }
}
