package com.algorist.zMyBatis.mybatis

import java.util.ArrayDeque

/**
 * Inspects parsed OGNL ASTs using the single reusable isolated parser ([StaticOgnlAstParser]).
 *
 * Expressions are never evaluated here; only AST node shapes, capability boundaries, and resource
 * limits are enforced before stock MyBatis runs inside the Layer 2 sandbox.
 */
internal object IsolatedOgnlAstAdmission {
    private const val NODE_CHAIN = "ASTChain"
    private const val NODE_CONST = "ASTConst"
    private const val NODE_MAP = "ASTMap"
    private const val NODE_KEY_VALUE = "ASTKeyValue"
    private const val NODE_PROPERTY = "ASTProperty"
    private const val REASON_AST_NODE_BUDGET = "OGNL[ast-node-budget]"
    private const val REASON_AST_DEPTH = "OGNL[ast-depth]"
    private const val REASON_PROPERTY_SHAPE = "ASTProperty[shape]"
    private const val REASON_PROPERTY_DYNAMIC = "ASTProperty[dynamic]"
    private const val REASON_PROPERTY_CLASS = "ASTProperty[class]"

    private val allowedNodeTypes = setOf(
        "ASTAdd",
        "ASTAnd",
        NODE_CHAIN,
        NODE_CONST,
        "ASTDivide",
        "ASTEq",
        "ASTGreater",
        "ASTGreaterEq",
        "ASTLess",
        "ASTLessEq",
        "ASTMultiply",
        "ASTNegate",
        "ASTNot",
        "ASTNotEq",
        "ASTOr",
        NODE_PROPERTY,
        "ASTRemainder",
        "ASTSubtract",
    )

    private val deniedCapabilityNodeTypes = setOf(
        "ASTStaticMethod",
        "ASTStaticField",
        "ASTMethod",
        "ASTCtor",
        "ASTEval",
        "ASTAssign",
        "ASTVarRef",
        "ASTThisVarRef",
        "ASTRootVarRef",
        "ASTProject",
        "ASTSelect",
        "ASTSelectFirst",
        "ASTSelectLast",
        "ASTSequence",
        "ASTInstanceof",
    )

    private val deniedPropertyNames = setOf(
        "class",
        "getClass",
        "classLoader",
        "protectionDomain",
        "declaringClass",
    )

    internal const val ENUM_KEYED_MAP_NODE = "EnumKeyedMap[ASTMap]"
    internal const val ENUM_STRING_COERCION_NODE_PREFIX = "EnumStringCoercion["

    private val relationalComparisonNodeTypes = setOf(
        "ASTLess",
        "ASTLessEq",
        "ASTGreater",
        "ASTGreaterEq",
    )

    private val stringCoercionNodeTypes = setOf(
        "ASTAdd",
        "ASTSubtract",
        "ASTMultiply",
        "ASTDivide",
        "ASTRemainder",
        "ASTNegate",
        "ASTBitOr",
        "ASTBitAnd",
        "ASTXor",
        "ASTBitNegate",
        "ASTShiftLeft",
        "ASTShiftRight",
        "ASTUnsignedShiftRight",
    )

    private val collectionMetadataProperties = setOf(
        "size",
        "isEmpty",
    )

    private val mapKeyViewProperties = setOf(
        "keys",
        "keySet",
    )

    fun inspect(
        expressions: List<String>,
        allowedRootProperties: Set<String>,
    ): Result = StaticOgnlAstParser.parseAndInspect(
        expressions = expressions,
        includeExpressionInFailure = false,
    ) { _, root ->
        inspectTree(root, allowedRootProperties)
    }

    /**
     * Capability-only static pre-admission (Defense Layer 1). Standard property/operator semantics
     * remain owned by stock MyBatis; executable, reflective, class-loading, dynamic-indexing, and
     * context-mutation constructs are refused before evaluation.
     */
    fun inspectCapabilities(expressions: List<String>): Result =
        StaticOgnlAstParser.parseAndInspect(
            expressions = expressions,
            includeExpressionInFailure = false,
        ) { _, root ->
            inspectCapabilityTree(root)
        }

    data class EnumTrackingState(
        val enumIdentifiers: Set<String> = emptySet(),
        val enumCollectionAliases: Set<String> = emptySet(),
        val paramMapAliases: Set<String> = emptySet(),
        val paramMapEnumProperties: Set<String> = emptySet(),
        val singleDirectEnum: Boolean = false,
        val nonEnumBindNames: Set<String> = emptySet(),
    ) {
        val hasEnums: Boolean
            get() = singleDirectEnum ||
                enumIdentifiers.isNotEmpty() ||
                enumCollectionAliases.isNotEmpty() ||
                paramMapEnumProperties.isNotEmpty()

        fun join(other: EnumTrackingState): EnumTrackingState = EnumTrackingState(
            enumIdentifiers = enumIdentifiers + other.enumIdentifiers,
            enumCollectionAliases = enumCollectionAliases + other.enumCollectionAliases,
            paramMapAliases = paramMapAliases + other.paramMapAliases,
            paramMapEnumProperties = paramMapEnumProperties + other.paramMapEnumProperties,
            singleDirectEnum = singleDirectEnum || other.singleDirectEnum,
            nonEnumBindNames = nonEnumBindNames intersect other.nonEnumBindNames,
        )

        fun withBinding(
            name: String,
            classification: EnumExpressionClassification,
        ): EnumTrackingState = EnumTrackingState(
            enumIdentifiers = if (classification.mayEvaluateToEnum) enumIdentifiers + name else enumIdentifiers - name,
            enumCollectionAliases = if (classification.mayBeEnumContainer) enumCollectionAliases + name else enumCollectionAliases - name,
            paramMapAliases = if (classification.mayEvaluateToParamMap) paramMapAliases + name else paramMapAliases - name,
            paramMapEnumProperties = paramMapEnumProperties,
            singleDirectEnum = singleDirectEnum,
            nonEnumBindNames = if (classification.mayEvaluateToEnum) nonEnumBindNames - name else nonEnumBindNames + name,
        )
    }

    data class EnumExpressionClassification(
        val mayEvaluateToEnum: Boolean = false,
        val mayEvaluateToParamMap: Boolean = false,
        val mayBeEnumContainer: Boolean = false,
    ) {
        fun mayYieldEnumElements(state: EnumTrackingState): Boolean =
            mayBeEnumContainer || (mayEvaluateToParamMap && state.paramMapEnumProperties.isNotEmpty())

        fun hasAnyEnumTaint(state: EnumTrackingState): Boolean =
            mayEvaluateToEnum || mayYieldEnumElements(state)

        fun join(other: EnumExpressionClassification): EnumExpressionClassification =
            EnumExpressionClassification(
                mayEvaluateToEnum = mayEvaluateToEnum || other.mayEvaluateToEnum,
                mayEvaluateToParamMap = mayEvaluateToParamMap || other.mayEvaluateToParamMap,
                mayBeEnumContainer = mayBeEnumContainer || other.mayBeEnumContainer,
            )

        companion object {
            val NONE = EnumExpressionClassification()
            val TOP = EnumExpressionClassification(
                mayEvaluateToEnum = true,
                mayEvaluateToParamMap = false,
                mayBeEnumContainer = true,
            )
        }
    }

    /**
     * Rejects OGNL relational comparisons (`<`, `<=`, `>`, `>=`, `lt`, `lte`, `gt`, `gte`) whose
     * operand may evaluate to an enum-bound parameter (directly, via `<bind>` aliases, via
     * `_parameter` or parameter-map aliases, via enum-bearing list/map entries, or via `<foreach>`
     * items over enum-bearing collections), because enums cross the sandbox as constant names
     * (which OGNL would order lexically rather than by declaration order). Name-based equality
     * (`==`, `!=`) remains supported.
     */
    fun inspectEnumRelationalComparisons(
        expressions: List<String>,
        state: EnumTrackingState,
        customToStringState: EnumTrackingState = EnumTrackingState(),
    ): Result {
        if (!state.hasEnums && !customToStringState.hasEnums) return Result.Admitted
        if (expressions.isEmpty()) return Result.Admitted
        return StaticOgnlAstParser.parseAndInspect(
            expressions = expressions,
            includeExpressionInFailure = false,
        ) { _, root ->
            inspectEnumRelationalTree(root, state, customToStringState)
        }
    }

    /**
     * Classifies [expression] using stock MyBatis's OGNL AST to determine whether it may evaluate
     * to an enum value, a parameter-map alias, or a collection/map container holding enum values.
     */
    fun classifyEnumExpression(
        expression: String,
        state: EnumTrackingState,
    ): EnumExpressionClassification {
        var classification = EnumExpressionClassification.NONE
        val parsed = StaticOgnlAstParser.parseAndInspect(
            expressions = listOf(expression),
            includeExpressionInFailure = false,
        ) { _, root ->
            classification = evaluateEnumValue(root, state, depth = 1)
            Result.Admitted
        }
        return if (parsed is Result.Admitted) classification else EnumExpressionClassification.NONE
    }

    /**
     * Proves that stock MyBatis' shaded OGNL parser sees [expression] as exactly one non-indexed
     * root property with the expected name. Text equality is not enough because identifiers such as
     * `null` or `true` are parsed as literals rather than caller-property access.
     */
    fun inspectExactRootProperty(
        expression: String,
        expectedProperty: String,
    ): Result = StaticOgnlAstParser.parseAndInspect(
        expressions = listOf(expression),
        includeExpressionInFailure = true,
    ) { _, root ->
        inspectExactRootPropertyNode(root, expectedProperty)
    }

    /**
     * Batch form used by foreach admission.
     */
    fun inspectExactRootProperties(expressions: Collection<String>): Result =
        StaticOgnlAstParser.parseAndInspect(
            expressions = expressions.distinct(),
            includeExpressionInFailure = true,
        ) { expression, root ->
            inspectExactRootPropertyNode(root, expression)
        }

    private fun inspectExactRootPropertyNode(
        root: Any,
        expectedProperty: String,
    ): Result {
        if (root.javaClass.simpleName != NODE_PROPERTY) {
            return Result.Unsupported("ASTProperty[exact-root-required]", expectedProperty)
        }
        if (StaticOgnlAstParser.isIndexedAccess(root)) {
            return Result.Unsupported("ASTProperty[indexed]", expectedProperty)
        }
        if (StaticOgnlAstParser.childCount(root) != 1) {
            return Result.Unsupported(REASON_PROPERTY_SHAPE, expectedProperty)
        }
        val constant = StaticOgnlAstParser.child(root, 0)
        if (constant.javaClass.simpleName != NODE_CONST) {
            return Result.Unsupported(REASON_PROPERTY_DYNAMIC, expectedProperty)
        }
        val property = StaticOgnlAstParser.constValue(constant) as? String
            ?: return Result.Unsupported(REASON_PROPERTY_DYNAMIC, expectedProperty)
        if (property in deniedPropertyNames) {
            return Result.Unsupported(REASON_PROPERTY_CLASS, expectedProperty)
        }
        return if (property == expectedProperty) {
            Result.Admitted
        } else {
            Result.UnprovenProperty(property)
        }
    }

    private fun inspectEnumRelationalTree(
        root: Any,
        state: EnumTrackingState,
        customToStringState: EnumTrackingState,
    ): Result {
        val pending = ArrayDeque<Pair<Any, Int>>()
        pending.addLast(root to 1)
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > StaticOgnlAstParser.MAX_AST_NODES) {
                return Result.Unsupported(REASON_AST_NODE_BUDGET)
            }
            val (node, depth) = pending.removeLast()
            if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) {
                return Result.Unsupported(REASON_AST_DEPTH)
            }
            val count = StaticOgnlAstParser.childCount(node)
            inspectEnumAstNode(node, count, state, customToStringState)?.let { return it }
            for (index in count - 1 downTo 0) {
                pending.addLast(StaticOgnlAstParser.child(node, index) to depth + 1)
            }
        }
        return Result.Admitted
    }

    private fun inspectEnumAstNode(
        node: Any,
        count: Int,
        state: EnumTrackingState,
        customToStringState: EnumTrackingState,
    ): Result? {
        val nodeType = node.javaClass.simpleName
        if (nodeType == NODE_MAP && hasEnumTaintedMapKey(node, count, state)) {
            return Result.Unsupported(ENUM_KEYED_MAP_NODE)
        }
        if (isDisallowedEnumRelationalNode(node, nodeType, count, state)) {
            return Result.Unsupported("EnumRelationalComparison[$nodeType]")
        }
        if (isDisallowedCustomEnumCoercion(node, nodeType, count, customToStringState)) {
            return Result.Unsupported("$ENUM_STRING_COERCION_NODE_PREFIX$nodeType]")
        }
        return null
    }

    private fun hasEnumTaintedMapKey(
        mapNode: Any,
        count: Int,
        state: EnumTrackingState,
    ): Boolean = (0 until count).any { index ->
        val entry = StaticOgnlAstParser.child(mapNode, index)
        entry.javaClass.simpleName == NODE_KEY_VALUE &&
            StaticOgnlAstParser.childCount(entry) >= 1 &&
            evaluateEnumValue(StaticOgnlAstParser.child(entry, 0), state, depth = 1).hasAnyEnumTaint(state)
    }

    private fun isDisallowedEnumRelationalNode(
        node: Any,
        nodeType: String,
        count: Int,
        state: EnumTrackingState,
    ): Boolean {
        if (nodeType !in relationalComparisonNodeTypes || count != 2) return false
        val left = StaticOgnlAstParser.child(node, 0)
        val right = StaticOgnlAstParser.child(node, 1)
        return evaluateEnumValue(left, state, depth = 1).mayEvaluateToEnum ||
            evaluateEnumValue(right, state, depth = 1).mayEvaluateToEnum
    }

    private fun isDisallowedCustomEnumCoercion(
        node: Any,
        nodeType: String,
        count: Int,
        customToStringState: EnumTrackingState,
    ): Boolean = customToStringState.hasEnums &&
        nodeType in stringCoercionNodeTypes &&
        count >= 1 &&
        (0 until count).any { idx ->
            evaluateEnumValue(StaticOgnlAstParser.child(node, idx), customToStringState, depth = 1)
                .hasAnyEnumTaint(customToStringState)
        }

    private fun evaluateEnumValue(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) return EnumExpressionClassification.TOP
        return when (node.javaClass.simpleName) {
            NODE_PROPERTY -> evaluateRootProperty(node, state)
            NODE_CHAIN -> evaluateAstChain(node, state, depth)
            "ASTList" -> evaluateAstList(node, state, depth)
            NODE_MAP -> evaluateAstMap(node, state, depth)
            "ASTTest" -> evaluateAstTest(node, state, depth)
            "ASTOr", "ASTAnd" -> evaluateLogicalChildren(node, state, depth)
            else -> EnumExpressionClassification.NONE
        }
    }

    private fun evaluateRootProperty(node: Any, state: EnumTrackingState): EnumExpressionClassification {
        // At root level, DynamicContext$ContextAccessor resolves both `name` and `['name']`
        // against the same ContextMap bindings (casting keys to String). Collection-specific
        // indexed vs. dot property semantics are handled separately in stepChain().
        val name = constantStringChild(node) ?: return EnumExpressionClassification.NONE
        val isDirectEnum = state.singleDirectEnum && name != "_databaseId" && name !in state.nonEnumBindNames
        return EnumExpressionClassification(
            mayEvaluateToEnum = name in state.enumIdentifiers || isDirectEnum,
            mayEvaluateToParamMap = name in state.paramMapAliases,
            mayBeEnumContainer = name in state.enumCollectionAliases,
        )
    }

    private fun evaluateAstChain(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        val count = StaticOgnlAstParser.childCount(node)
        if (count < 2) return EnumExpressionClassification.NONE
        var current = evaluateEnumValue(StaticOgnlAstParser.child(node, 0), state, depth + 1)
        for (index in 1 until count) {
            current = stepChain(current, StaticOgnlAstParser.child(node, index), state)
            if (current == EnumExpressionClassification.NONE) break
        }
        return current
    }

    private fun evaluateAstList(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        val count = StaticOgnlAstParser.childCount(node)
        val hasEnumElement = (0 until count).any { idx ->
            evaluateEnumValue(StaticOgnlAstParser.child(node, idx), state, depth + 1).hasAnyEnumTaint(state)
        }
        return if (hasEnumElement) {
            EnumExpressionClassification(mayBeEnumContainer = true)
        } else {
            EnumExpressionClassification.NONE
        }
    }

    private fun evaluateAstMap(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        val count = StaticOgnlAstParser.childCount(node)
        val hasEnumValue = (0 until count).any { idx ->
            val entry = StaticOgnlAstParser.child(node, idx)
            entry.javaClass.simpleName == NODE_KEY_VALUE &&
                StaticOgnlAstParser.childCount(entry) >= 2 &&
                evaluateEnumValue(StaticOgnlAstParser.child(entry, 1), state, depth + 1).hasAnyEnumTaint(state)
        }
        return if (hasEnumValue) {
            EnumExpressionClassification(mayBeEnumContainer = true)
        } else {
            EnumExpressionClassification.NONE
        }
    }

    private fun evaluateAstTest(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification = if (StaticOgnlAstParser.childCount(node) != 3) {
        EnumExpressionClassification.NONE
    } else {
        evaluateEnumValue(StaticOgnlAstParser.child(node, 1), state, depth + 1)
            .join(evaluateEnumValue(StaticOgnlAstParser.child(node, 2), state, depth + 1))
    }

    private fun evaluateLogicalChildren(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        // In OGNL, `||` and `&&` return the selected operand value directly (not a Boolean).
        val count = StaticOgnlAstParser.childCount(node)
        var merged = EnumExpressionClassification.NONE
        for (index in 0 until count) {
            merged = merged.join(evaluateEnumValue(StaticOgnlAstParser.child(node, index), state, depth + 1))
        }
        return merged
    }

    private fun stepChain(
        receiver: EnumExpressionClassification,
        step: Any,
        state: EnumTrackingState,
    ): EnumExpressionClassification {
        if (step.javaClass.simpleName != NODE_PROPERTY) {
            return EnumExpressionClassification.NONE
        }
        val indexed = StaticOgnlAstParser.isIndexedAccess(step)
        val propName = constantStringChild(step)
        var outcome = EnumExpressionClassification.NONE
        if (receiver.mayEvaluateToParamMap) {
            outcome = outcome.join(stepParamMapProperty(propName, indexed, state))
        }
        if (receiver.mayBeEnumContainer) {
            outcome = outcome.join(stepEnumContainerProperty(propName, indexed))
        }
        return outcome
    }

    private fun stepParamMapProperty(
        propName: String?,
        indexed: Boolean,
        state: EnumTrackingState,
    ): EnumExpressionClassification = when {
        propName != null && propName in state.paramMapEnumProperties ->
            EnumExpressionClassification(mayEvaluateToEnum = true)
        !indexed && propName == "values" && state.paramMapEnumProperties.isNotEmpty() ->
            EnumExpressionClassification(mayBeEnumContainer = true)
        else -> EnumExpressionClassification.NONE
    }

    private fun stepEnumContainerProperty(
        propName: String?,
        indexed: Boolean,
    ): EnumExpressionClassification =
        // Matches OGNL MapPropertyAccessor / ListPropertyAccessor:
        // non-indexed dot access to size/isEmpty returns numeric/boolean metadata (whereas
        // `length` is an ordinary map key on MapPropertyAccessor and must keep enum tracking);
        // non-indexed keys/keySet yields non-enum keys (maps with enum-tainted keys are
        // refused fail-closed at ASTMap construction); non-indexed values yields a collection
        // of map values; any other dot key or indexed access (including map['size']) retrieves
        // an element/value.
        when {
            !indexed && (propName in collectionMetadataProperties || propName in mapKeyViewProperties) ->
                EnumExpressionClassification.NONE
            !indexed && propName == "values" ->
                EnumExpressionClassification(mayBeEnumContainer = true)
            else -> EnumExpressionClassification(mayEvaluateToEnum = true, mayBeEnumContainer = true)
        }

    private fun constantStringChild(propertyNode: Any): String? {
        if (StaticOgnlAstParser.childCount(propertyNode) != 1) return null
        val child0 = StaticOgnlAstParser.child(propertyNode, 0)
        if (child0.javaClass.simpleName != NODE_CONST) return null
        return StaticOgnlAstParser.constValue(child0) as? String
    }

    private fun inspectCapabilityTree(root: Any): Result {
        val pending = ArrayDeque<Pair<Any, Int>>()
        pending.addLast(root to 1)
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > StaticOgnlAstParser.MAX_AST_NODES) {
                return Result.Unsupported(REASON_AST_NODE_BUDGET)
            }
            val (node, depth) = pending.removeLast()
            if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) {
                return Result.Unsupported(REASON_AST_DEPTH)
            }

            val nodeType = node.javaClass.simpleName
            if (nodeType in deniedCapabilityNodeTypes) {
                return Result.Unsupported(nodeType)
            }

            if (nodeType == NODE_MAP) {
                if (hasExplicitMapClassName(node)) {
                    return Result.Unsupported("ASTMap[class]")
                }
            }

            if (nodeType == NODE_PROPERTY) {
                inspectCapabilityProperty(node)?.let { return it }
            }

            val count = StaticOgnlAstParser.childCount(node)
            for (index in count - 1 downTo 0) {
                pending.addLast(StaticOgnlAstParser.child(node, index) to depth + 1)
            }
        }

        return Result.Admitted
    }

    private fun inspectCapabilityProperty(node: Any): Result? {
        val count = StaticOgnlAstParser.childCount(node)
        if (count != 1) {
            return Result.Unsupported(REASON_PROPERTY_SHAPE)
        }
        val child0 = StaticOgnlAstParser.child(node, 0)
        val indexed = StaticOgnlAstParser.isIndexedAccess(node)

        if (indexed) {
            if (child0.javaClass.simpleName != NODE_CONST) {
                return Result.Unsupported("ASTProperty[dynamic-index]")
            }
            val indexValue = StaticOgnlAstParser.constValue(child0)
            return when (indexValue) {
                is String ->
                    if (indexValue in deniedPropertyNames) {
                        Result.Unsupported(REASON_PROPERTY_CLASS)
                    } else {
                        null
                    }
                is Int, is Long, is Short, is Byte, is Char -> null
                else -> Result.Unsupported("ASTProperty[dynamic-index]")
            }
        }

        if (child0.javaClass.simpleName != "ASTConst") {
            return Result.Unsupported("ASTProperty[dynamic]")
        }
        val property = StaticOgnlAstParser.constValue(child0) as? String
            ?: return Result.Unsupported("ASTProperty[dynamic]")
        if (property in deniedPropertyNames) {
            return Result.Unsupported("ASTProperty[class]")
        }
        return null
    }

    /**
     * In MyBatis 3.6.0 shaded OGNL, `ASTMap` supports `#@ClassName@{...}` which invokes
     * `OgnlRuntime.classForName(ctx, className).newInstance()` before casting to `Map`.
     * Fail closed whenever `className` is non-null or inaccessible.
     */
    private fun hasExplicitMapClassName(node: Any): Boolean {
        val field = try {
            node.javaClass.getDeclaredField("className")
        } catch (_: NoSuchFieldException) {
            return true
        }
        if (!field.trySetAccessible()) {
            return true
        }
        return field.get(node) != null
    }

    private fun inspectTree(
        root: Any,
        allowedRootProperties: Set<String>,
    ): Result {
        val pending = ArrayDeque<PendingNode>()
        pending.addLast(PendingNode(root, root.javaClass.simpleName == "ASTProperty", depth = 1))
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > StaticOgnlAstParser.MAX_AST_NODES) {
                return Result.Unsupported("OGNL[ast-node-budget]")
            }

            val current = pending.removeLast()
            if (current.depth > StaticOgnlAstParser.MAX_AST_DEPTH) {
                return Result.Unsupported("OGNL[ast-depth]")
            }

            val node = current.node
            val nodeType = node.javaClass.simpleName
            if (nodeType !in allowedNodeTypes) return Result.Unsupported(nodeType)

            if (nodeType == "ASTProperty") {
                if (StaticOgnlAstParser.isIndexedAccess(node)) {
                    return Result.Unsupported("ASTProperty[indexed]")
                }
                if (StaticOgnlAstParser.childCount(node) != 1) {
                    return Result.Unsupported("ASTProperty[shape]")
                }
                val constant = StaticOgnlAstParser.child(node, 0)
                if (constant.javaClass.simpleName != "ASTConst") {
                    return Result.Unsupported("ASTProperty[dynamic]")
                }
                val property = StaticOgnlAstParser.constValue(constant) as? String
                    ?: return Result.Unsupported("ASTProperty[dynamic]")
                if (property in deniedPropertyNames) {
                    return Result.Unsupported("ASTProperty[class]")
                }
                if (current.rootProperty && property !in allowedRootProperties) {
                    return Result.UnprovenProperty(property)
                }
            }

            val count = StaticOgnlAstParser.childCount(node)
            for (index in count - 1 downTo 0) {
                val currentChild = StaticOgnlAstParser.child(node, index)
                val childIsProperty = currentChild.javaClass.simpleName == "ASTProperty"
                val childIsRoot = if (nodeType == "ASTChain") {
                    index == 0 && childIsProperty
                } else {
                    childIsProperty
                }
                pending.addLast(
                    PendingNode(
                        node = currentChild,
                        rootProperty = childIsRoot,
                        depth = current.depth + 1,
                    ),
                )
            }
        }

        return Result.Admitted
    }

    private data class PendingNode(
        val node: Any,
        val rootProperty: Boolean,
        val depth: Int,
    )

    sealed interface Result {
        data object Admitted : Result

        data class Unsupported(
            val nodeType: String,
            val expression: String? = null,
        ) : Result

        data class UnprovenProperty(
            val property: String,
        ) : Result

        data class Malformed(
            val diagnosticType: String,
            val expression: String? = null,
        ) : Result

        data class Invariant(
            val diagnosticType: String,
        ) : Result
    }
}
