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
    )

    data class ResolvedEdge<F, R>(
        val include: IncludeRef<R>,
        val target: FragmentNode<F>,
    )

    sealed interface ResolutionFailure<out F, out R, out E> {
        data class UnsupportedReference<R>(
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
    ): ResolutionResult<F, R, E> {
        val states = LinkedHashMap<FragmentIdentity, VisitState>()
        val visitedOrder = mutableListOf<FragmentNode<F>>()
        val resolvedEdges = mutableListOf<ResolvedEdge<F, R>>()
        var fragmentVisits = 0
        var edgeVisits = 0

        fun resolveTarget(include: IncludeRef<R>): TargetResult<F, R> {
            val rawRefid = include.refid
            if (rawRefid.isBlank() || containsPropertyPlaceholder(rawRefid)) {
                return TargetResult.Failed(ResolutionFailure.UnsupportedReference(include))
            }
            val canonicalName = if ('.' in rawRefid) {
                rawRefid
            } else {
                "${include.ownerNamespace}.$rawRefid"
            }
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
                    TargetResult.Failed(
                        ResolutionFailure.DatabaseIdAuthorityUnavailable(include, canonicalName),
                    )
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

        fun traverseFrom(start: FragmentNode<F>): ResolutionFailure<F, R, E>? {
            when (states[start.identity]) {
                VisitState.VISITED -> return null
                VisitState.VISITING -> error("fragment cannot be VISITING without an active traversal frame")
                null -> Unit
            }

            beforeEnterNode(start)?.let { return ResolutionFailure.NodeRejected(it) }
            if (++fragmentVisits > maxFragmentVisits) {
                return ResolutionFailure.BudgetExceeded("xml-include-fragment-visit-budget-exceeded")
            }

            val frames = mutableListOf<Frame<F, R>>()
            states[start.identity] = VisitState.VISITING
            visitedOrder += start
            frames += Frame(start, includesOf(start))

            while (frames.isNotEmpty()) {
                val frame = frames.last()
                if (frame.nextIndex >= frame.includes.size) {
                    states[frame.node.identity] = VisitState.VISITED
                    frames.removeAt(frames.lastIndex)
                    continue
                }

                if (++edgeVisits > maxEdgeVisits) {
                    return ResolutionFailure.BudgetExceeded("xml-include-edge-visit-budget-exceeded")
                }
                val include = frame.includes[frame.nextIndex++]
                when (val resolved = resolveTarget(include)) {
                    is TargetResult.Failed -> return resolved.failure
                    is TargetResult.Resolved -> {
                        val target = resolved.node
                        resolvedEdges += ResolvedEdge(include, target)
                        when (states[target.identity]) {
                            VisitState.VISITED -> Unit
                            VisitState.VISITING -> {
                                val activeNodes = frames.map { it.node }
                                val cycleStart = activeNodes.indexOfFirst { it.identity == target.identity }
                                check(cycleStart >= 0) {
                                    "VISITING fragment must have an active traversal frame"
                                }
                                return ResolutionFailure.DependencyCycle(
                                    activeNodes.subList(cycleStart, activeNodes.size) + target,
                                )
                            }
                            null -> {
                                beforeEnterNode(target)?.let { return ResolutionFailure.NodeRejected(it) }
                                if (++fragmentVisits > maxFragmentVisits) {
                                    return ResolutionFailure.BudgetExceeded(
                                        "xml-include-fragment-visit-budget-exceeded",
                                    )
                                }
                                states[target.identity] = VisitState.VISITING
                                visitedOrder += target
                                frames += Frame(target, includesOf(target))
                            }
                        }
                    }
                }
            }
            return null
        }

        for (include in rootIncludes) {
            if (++edgeVisits > maxEdgeVisits) {
                return ResolutionResult.Failed(
                    ResolutionFailure.BudgetExceeded("xml-include-edge-visit-budget-exceeded"),
                )
            }
            when (val resolved = resolveTarget(include)) {
                is TargetResult.Failed -> return ResolutionResult.Failed(resolved.failure)
                is TargetResult.Resolved -> {
                    val target = resolved.node
                    resolvedEdges += ResolvedEdge(include, target)
                    traverseFrom(target)?.let { return ResolutionResult.Failed(it) }
                }
            }
        }

        return ResolutionResult.Resolved(
            visitedFragments = visitedOrder.toList(),
            edges = resolvedEdges.toList(),
        )
    }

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

    private data class Frame<F, R>(
        val node: FragmentNode<F>,
        val includes: List<IncludeRef<R>>,
        var nextIndex: Int = 0,
    )

    private sealed interface TargetResult<out F, out R> {
        data class Resolved<F>(val node: FragmentNode<F>) : TargetResult<F, Nothing>
        data class Failed<F, R>(val failure: ResolutionFailure<F, R, Nothing>) : TargetResult<F, R>
    }

    private enum class VisitState {
        VISITING,
        VISITED,
    }
}
