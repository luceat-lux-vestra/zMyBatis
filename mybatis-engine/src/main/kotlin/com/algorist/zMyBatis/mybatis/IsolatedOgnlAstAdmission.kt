package com.algorist.zMyBatis.mybatis

import java.util.ArrayDeque

/**
 * Inspects parsed OGNL ASTs using the single reusable isolated parser ([StaticOgnlAstParser]).
 *
 * Expressions are never evaluated here; only AST node shapes, capability boundaries, and resource
 * limits are enforced before stock MyBatis runs inside the Layer 2 sandbox.
 */
internal object IsolatedOgnlAstAdmission {
    private val allowedNodeTypes = setOf(
        "ASTAdd",
        "ASTAnd",
        "ASTChain",
        "ASTConst",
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
        "ASTProperty",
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

    private val relationalComparisonNodeTypes = setOf(
        "ASTLess",
        "ASTLessEq",
        "ASTGreater",
        "ASTGreaterEq",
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
            mayEvaluateToEnum: Boolean,
            mayEvaluateToParamMap: Boolean,
            mayYieldEnumElements: Boolean = false,
        ): EnumTrackingState = EnumTrackingState(
            enumIdentifiers = if (mayEvaluateToEnum) enumIdentifiers + name else enumIdentifiers - name,
            enumCollectionAliases = if (mayYieldEnumElements) enumCollectionAliases + name else enumCollectionAliases - name,
            paramMapAliases = if (mayEvaluateToParamMap) paramMapAliases + name else paramMapAliases - name,
            paramMapEnumProperties = paramMapEnumProperties,
            singleDirectEnum = singleDirectEnum,
            nonEnumBindNames = if (mayEvaluateToEnum) nonEnumBindNames - name else nonEnumBindNames + name,
        )
    }

    data class EnumExpressionClassification(
        val mayEvaluateToEnum: Boolean,
        val mayEvaluateToParamMap: Boolean,
        val mayYieldEnumElements: Boolean,
    )

    /**
     * Rejects OGNL relational comparisons (`<`, `<=`, `>`, `>=`, `lt`, `lte`, `gt`, `gte`) whose
     * operand may evaluate to an enum-bound parameter (directly, via `<bind>` aliases, via
     * `_parameter` or parameter-map aliases, or via `<foreach>` items over enum-bearing collections),
     * because enums cross the sandbox as constant names (which OGNL would order lexically rather
     * than by declaration order). Name-based equality (`==`, `!=`) remains supported.
     */
    fun inspectEnumRelationalComparisons(
        expressions: List<String>,
        state: EnumTrackingState,
    ): Result {
        if (!state.hasEnums || expressions.isEmpty()) return Result.Admitted
        return StaticOgnlAstParser.parseAndInspect(
            expressions = expressions,
            includeExpressionInFailure = false,
        ) { _, root ->
            inspectEnumRelationalTree(root, state)
        }
    }

    /**
     * Classifies [expression] using stock MyBatis's OGNL AST to determine whether it may evaluate
     * to an enum value, a parameter-map alias, or a collection yielding enum elements.
     */
    fun classifyEnumExpression(
        expression: String,
        state: EnumTrackingState,
    ): EnumExpressionClassification {
        var classification = EnumExpressionClassification(
            mayEvaluateToEnum = false,
            mayEvaluateToParamMap = false,
            mayYieldEnumElements = false,
        )
        val parsed = StaticOgnlAstParser.parseAndInspect(
            expressions = listOf(expression),
            includeExpressionInFailure = false,
        ) { _, root ->
            classification = EnumExpressionClassification(
                mayEvaluateToEnum = mayEvaluateToEnumNode(root, state, depth = 1),
                mayEvaluateToParamMap = mayEvaluateToParamMapNode(root, state, depth = 1),
                mayYieldEnumElements = mayCollectionYieldEnumNode(root, state, depth = 1),
            )
            Result.Admitted
        }
        return if (parsed is Result.Admitted) {
            classification
        } else {
            EnumExpressionClassification(
                mayEvaluateToEnum = false,
                mayEvaluateToParamMap = false,
                mayYieldEnumElements = false,
            )
        }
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
        if (root.javaClass.simpleName != "ASTProperty") {
            return Result.Unsupported("ASTProperty[exact-root-required]", expectedProperty)
        }
        if (StaticOgnlAstParser.isIndexedAccess(root)) {
            return Result.Unsupported("ASTProperty[indexed]", expectedProperty)
        }
        if (StaticOgnlAstParser.childCount(root) != 1) {
            return Result.Unsupported("ASTProperty[shape]", expectedProperty)
        }
        val constant = StaticOgnlAstParser.child(root, 0)
        if (constant.javaClass.simpleName != "ASTConst") {
            return Result.Unsupported("ASTProperty[dynamic]", expectedProperty)
        }
        val property = StaticOgnlAstParser.constValue(constant) as? String
            ?: return Result.Unsupported("ASTProperty[dynamic]", expectedProperty)
        if (property in deniedPropertyNames) {
            return Result.Unsupported("ASTProperty[class]", expectedProperty)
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
    ): Result {
        val pending = ArrayDeque<Pair<Any, Int>>()
        pending.addLast(root to 1)
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > StaticOgnlAstParser.MAX_AST_NODES) {
                return Result.Unsupported("OGNL[ast-node-budget]")
            }
            val (node, depth) = pending.removeLast()
            if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) {
                return Result.Unsupported("OGNL[ast-depth]")
            }

            val nodeType = node.javaClass.simpleName
            val count = StaticOgnlAstParser.childCount(node)
            if (nodeType in relationalComparisonNodeTypes && count == 2) {
                val left = StaticOgnlAstParser.child(node, 0)
                val right = StaticOgnlAstParser.child(node, 1)
                if (
                    mayEvaluateToEnumNode(left, state, depth = 1) ||
                    mayEvaluateToEnumNode(right, state, depth = 1)
                ) {
                    return Result.Unsupported("EnumRelationalComparison[$nodeType]")
                }
            }

            for (index in count - 1 downTo 0) {
                pending.addLast(StaticOgnlAstParser.child(node, index) to depth + 1)
            }
        }
        return Result.Admitted
    }

    private fun mayEvaluateToEnumNode(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): Boolean {
        if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) return true
        return when (node.javaClass.simpleName) {
            "ASTProperty" -> {
                if (StaticOgnlAstParser.isIndexedAccess(node) || StaticOgnlAstParser.childCount(node) != 1) {
                    false
                } else {
                    val name = constantStringChild(node) ?: return false
                    name in state.enumIdentifiers ||
                        (state.singleDirectEnum && name != "_databaseId" && name !in state.nonEnumBindNames)
                }
            }
            "ASTChain" -> {
                if (StaticOgnlAstParser.childCount(node) != 2) {
                    false
                } else {
                    val first = StaticOgnlAstParser.child(node, 0)
                    val second = StaticOgnlAstParser.child(node, 1)
                    if (mayEvaluateToParamMapNode(first, state, depth + 1)) {
                        second.javaClass.simpleName == "ASTProperty" &&
                            constantStringChild(second)?.let { it in state.paramMapEnumProperties } == true
                    } else {
                        mayCollectionYieldEnumNode(first, state, depth + 1) &&
                            second.javaClass.simpleName == "ASTProperty" &&
                            StaticOgnlAstParser.isIndexedAccess(second)
                    }
                }
            }
            "ASTTest" -> {
                if (StaticOgnlAstParser.childCount(node) != 3) {
                    false
                } else {
                    mayEvaluateToEnumNode(StaticOgnlAstParser.child(node, 1), state, depth + 1) ||
                        mayEvaluateToEnumNode(StaticOgnlAstParser.child(node, 2), state, depth + 1)
                }
            }
            else -> false
        }
    }

    private fun mayEvaluateToParamMapNode(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): Boolean {
        if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) return true
        if (state.paramMapAliases.isEmpty()) return false
        return when (node.javaClass.simpleName) {
            "ASTProperty" -> {
                if (StaticOgnlAstParser.isIndexedAccess(node) || StaticOgnlAstParser.childCount(node) != 1) {
                    false
                } else {
                    constantStringChild(node)?.let { it in state.paramMapAliases } == true
                }
            }
            "ASTTest" -> {
                if (StaticOgnlAstParser.childCount(node) != 3) {
                    false
                } else {
                    mayEvaluateToParamMapNode(StaticOgnlAstParser.child(node, 1), state, depth + 1) ||
                        mayEvaluateToParamMapNode(StaticOgnlAstParser.child(node, 2), state, depth + 1)
                }
            }
            else -> false
        }
    }

    private fun mayCollectionYieldEnumNode(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): Boolean {
        if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) return true
        if (state.paramMapEnumProperties.isNotEmpty() && mayEvaluateToParamMapNode(node, state, depth)) {
            return true
        }
        return when (node.javaClass.simpleName) {
            "ASTProperty" -> {
                if (StaticOgnlAstParser.isIndexedAccess(node) || StaticOgnlAstParser.childCount(node) != 1) {
                    false
                } else {
                    constantStringChild(node)?.let { it in state.enumCollectionAliases } == true
                }
            }
            "ASTList" -> {
                val count = StaticOgnlAstParser.childCount(node)
                (0 until count).any { idx ->
                    mayEvaluateToEnumNode(StaticOgnlAstParser.child(node, idx), state, depth + 1)
                }
            }
            "ASTMap" -> {
                val count = StaticOgnlAstParser.childCount(node)
                (0 until count).any { idx ->
                    val entry = StaticOgnlAstParser.child(node, idx)
                    entry.javaClass.simpleName == "ASTKeyValue" &&
                        StaticOgnlAstParser.childCount(entry) == 2 &&
                        mayEvaluateToEnumNode(StaticOgnlAstParser.child(entry, 1), state, depth + 1)
                }
            }
            "ASTTest" -> {
                if (StaticOgnlAstParser.childCount(node) != 3) {
                    false
                } else {
                    mayCollectionYieldEnumNode(StaticOgnlAstParser.child(node, 1), state, depth + 1) ||
                        mayCollectionYieldEnumNode(StaticOgnlAstParser.child(node, 2), state, depth + 1)
                }
            }
            else -> false
        }
    }

    private fun constantStringChild(propertyNode: Any): String? {
        if (StaticOgnlAstParser.childCount(propertyNode) != 1) return null
        val child0 = StaticOgnlAstParser.child(propertyNode, 0)
        if (child0.javaClass.simpleName != "ASTConst") return null
        return StaticOgnlAstParser.constValue(child0) as? String
    }

    private fun inspectCapabilityTree(root: Any): Result {
        val pending = ArrayDeque<Pair<Any, Int>>()
        pending.addLast(root to 1)
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > StaticOgnlAstParser.MAX_AST_NODES) {
                return Result.Unsupported("OGNL[ast-node-budget]")
            }
            val (node, depth) = pending.removeLast()
            if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) {
                return Result.Unsupported("OGNL[ast-depth]")
            }

            val nodeType = node.javaClass.simpleName
            if (nodeType in deniedCapabilityNodeTypes) {
                return Result.Unsupported(nodeType)
            }

            if (nodeType == "ASTMap") {
                if (hasExplicitMapClassName(node)) {
                    return Result.Unsupported("ASTMap[class]")
                }
            }

            if (nodeType == "ASTProperty") {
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
            return Result.Unsupported("ASTProperty[shape]")
        }
        val child0 = StaticOgnlAstParser.child(node, 0)
        val indexed = StaticOgnlAstParser.isIndexedAccess(node)

        if (indexed) {
            if (child0.javaClass.simpleName != "ASTConst") {
                return Result.Unsupported("ASTProperty[dynamic-index]")
            }
            val indexValue = StaticOgnlAstParser.constValue(child0)
            return when (indexValue) {
                is String ->
                    if (indexValue in deniedPropertyNames) {
                        Result.Unsupported("ASTProperty[class]")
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
