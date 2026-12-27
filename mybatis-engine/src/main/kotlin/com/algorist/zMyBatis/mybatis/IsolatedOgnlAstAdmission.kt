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

    private val collectionMetadataProperties = setOf(
        "size",
        "isEmpty",
        "length",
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
        val enumKeyMapAliases: Set<String> = emptySet(),
        val enumKeyMapContainerAliases: Set<String> = emptySet(),
        val paramMapAliases: Set<String> = emptySet(),
        val paramMapEnumProperties: Set<String> = emptySet(),
        val singleDirectEnum: Boolean = false,
        val nonEnumBindNames: Set<String> = emptySet(),
    ) {
        val hasEnums: Boolean
            get() = singleDirectEnum ||
                enumIdentifiers.isNotEmpty() ||
                enumCollectionAliases.isNotEmpty() ||
                enumKeyMapAliases.isNotEmpty() ||
                enumKeyMapContainerAliases.isNotEmpty() ||
                paramMapEnumProperties.isNotEmpty()

        fun join(other: EnumTrackingState): EnumTrackingState = EnumTrackingState(
            enumIdentifiers = enumIdentifiers + other.enumIdentifiers,
            enumCollectionAliases = enumCollectionAliases + other.enumCollectionAliases,
            enumKeyMapAliases = enumKeyMapAliases + other.enumKeyMapAliases,
            enumKeyMapContainerAliases = enumKeyMapContainerAliases + other.enumKeyMapContainerAliases,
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
            enumKeyMapAliases = if (classification.mayHaveEnumKeys) enumKeyMapAliases + name else enumKeyMapAliases - name,
            enumKeyMapContainerAliases = if (classification.mayValueBeEnumKeyMap) enumKeyMapContainerAliases + name else enumKeyMapContainerAliases - name,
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
        val mayHaveEnumKeys: Boolean = false,
        val mayValueBeEnumKeyMap: Boolean = false,
    ) {
        fun mayYieldEnumElements(state: EnumTrackingState): Boolean =
            mayBeEnumContainer || (mayEvaluateToParamMap && state.paramMapEnumProperties.isNotEmpty())

        fun hasAnyEnumTaint(state: EnumTrackingState): Boolean =
            mayEvaluateToEnum ||
                mayYieldEnumElements(state) ||
                mayHaveEnumKeys ||
                mayValueBeEnumKeyMap

        fun join(other: EnumExpressionClassification): EnumExpressionClassification =
            EnumExpressionClassification(
                mayEvaluateToEnum = mayEvaluateToEnum || other.mayEvaluateToEnum,
                mayEvaluateToParamMap = mayEvaluateToParamMap || other.mayEvaluateToParamMap,
                mayBeEnumContainer = mayBeEnumContainer || other.mayBeEnumContainer,
                mayHaveEnumKeys = mayHaveEnumKeys || other.mayHaveEnumKeys,
                mayValueBeEnumKeyMap = mayValueBeEnumKeyMap || other.mayValueBeEnumKeyMap,
            )

        companion object {
            val NONE = EnumExpressionClassification()
            val TOP = EnumExpressionClassification(
                mayEvaluateToEnum = true,
                mayEvaluateToParamMap = false,
                mayBeEnumContainer = true,
                mayHaveEnumKeys = true,
                mayValueBeEnumKeyMap = true,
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
                    evaluateEnumValue(left, state, depth = 1).mayEvaluateToEnum ||
                    evaluateEnumValue(right, state, depth = 1).mayEvaluateToEnum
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

    private fun evaluateEnumValue(
        node: Any,
        state: EnumTrackingState,
        depth: Int,
    ): EnumExpressionClassification {
        if (depth > StaticOgnlAstParser.MAX_AST_DEPTH) return EnumExpressionClassification.TOP
        return when (node.javaClass.simpleName) {
            "ASTProperty" -> {
                if (StaticOgnlAstParser.isIndexedAccess(node) || StaticOgnlAstParser.childCount(node) != 1) {
                    EnumExpressionClassification.NONE
                } else {
                    val name = constantStringChild(node) ?: return EnumExpressionClassification.NONE
                    EnumExpressionClassification(
                        mayEvaluateToEnum = name in state.enumIdentifiers ||
                            (state.singleDirectEnum && name != "_databaseId" && name !in state.nonEnumBindNames),
                        mayEvaluateToParamMap = name in state.paramMapAliases,
                        mayBeEnumContainer = name in state.enumCollectionAliases,
                        mayHaveEnumKeys = name in state.enumKeyMapAliases,
                        mayValueBeEnumKeyMap = name in state.enumKeyMapContainerAliases,
                    )
                }
            }
            "ASTChain" -> {
                val count = StaticOgnlAstParser.childCount(node)
                if (count < 2) return EnumExpressionClassification.NONE
                var current = evaluateEnumValue(StaticOgnlAstParser.child(node, 0), state, depth + 1)
                for (index in 1 until count) {
                    current = stepChain(current, StaticOgnlAstParser.child(node, index), state)
                    if (current == EnumExpressionClassification.NONE) break
                }
                current
            }
            "ASTList" -> {
                val count = StaticOgnlAstParser.childCount(node)
                var hasEnumValue = false
                var hasEnumKeyMap = false
                for (idx in 0 until count) {
                    val item = evaluateEnumValue(StaticOgnlAstParser.child(node, idx), state, depth + 1)
                    if (item.mayEvaluateToEnum || item.mayYieldEnumElements(state)) {
                        hasEnumValue = true
                    }
                    if (item.mayHaveEnumKeys || item.mayValueBeEnumKeyMap) {
                        hasEnumKeyMap = true
                    }
                }
                if (hasEnumValue || hasEnumKeyMap) {
                    EnumExpressionClassification(
                        mayBeEnumContainer = hasEnumValue,
                        mayValueBeEnumKeyMap = hasEnumKeyMap,
                    )
                } else {
                    EnumExpressionClassification.NONE
                }
            }
            "ASTMap" -> {
                val count = StaticOgnlAstParser.childCount(node)
                var hasEnumKey = false
                var hasEnumValue = false
                var hasNestedEnumKeyMap = false
                for (idx in 0 until count) {
                    val entry = StaticOgnlAstParser.child(node, idx)
                    if (entry.javaClass.simpleName != "ASTKeyValue") continue
                    val entryCount = StaticOgnlAstParser.childCount(entry)
                    if (entryCount >= 1) {
                        val keyClass = evaluateEnumValue(StaticOgnlAstParser.child(entry, 0), state, depth + 1)
                        if (keyClass.hasAnyEnumTaint(state)) {
                            hasEnumKey = true
                        }
                    }
                    if (entryCount >= 2) {
                        val valueClass = evaluateEnumValue(StaticOgnlAstParser.child(entry, 1), state, depth + 1)
                        if (valueClass.mayEvaluateToEnum || valueClass.mayYieldEnumElements(state)) {
                            hasEnumValue = true
                        }
                        if (valueClass.mayHaveEnumKeys || valueClass.mayValueBeEnumKeyMap) {
                            hasNestedEnumKeyMap = true
                        }
                    }
                }
                if (hasEnumKey || hasEnumValue || hasNestedEnumKeyMap) {
                    EnumExpressionClassification(
                        mayBeEnumContainer = hasEnumValue,
                        mayHaveEnumKeys = hasEnumKey,
                        mayValueBeEnumKeyMap = hasNestedEnumKeyMap,
                    )
                } else {
                    EnumExpressionClassification.NONE
                }
            }
            "ASTTest" -> {
                if (StaticOgnlAstParser.childCount(node) != 3) {
                    EnumExpressionClassification.NONE
                } else {
                    evaluateEnumValue(StaticOgnlAstParser.child(node, 1), state, depth + 1)
                        .join(evaluateEnumValue(StaticOgnlAstParser.child(node, 2), state, depth + 1))
                }
            }
            "ASTOr", "ASTAnd" -> {
                // In OGNL, `||` and `&&` return the selected operand value directly (not a Boolean).
                val count = StaticOgnlAstParser.childCount(node)
                var merged = EnumExpressionClassification.NONE
                for (index in 0 until count) {
                    merged = merged.join(evaluateEnumValue(StaticOgnlAstParser.child(node, index), state, depth + 1))
                }
                merged
            }
            else -> EnumExpressionClassification.NONE
        }
    }

    private fun stepChain(
        receiver: EnumExpressionClassification,
        step: Any,
        state: EnumTrackingState,
    ): EnumExpressionClassification {
        if (step.javaClass.simpleName != "ASTProperty") {
            return EnumExpressionClassification.NONE
        }
        val indexed = StaticOgnlAstParser.isIndexedAccess(step)
        val propName = constantStringChild(step)
        var outcome = EnumExpressionClassification.NONE

        if (receiver.mayEvaluateToParamMap) {
            outcome = outcome.join(
                when {
                    propName != null && propName in state.paramMapEnumProperties ->
                        EnumExpressionClassification(mayEvaluateToEnum = true)
                    !indexed && propName == "values" && state.paramMapEnumProperties.isNotEmpty() ->
                        EnumExpressionClassification(mayBeEnumContainer = true)
                    else -> EnumExpressionClassification.NONE
                },
            )
        }

        if (receiver.mayBeEnumContainer || receiver.mayHaveEnumKeys || receiver.mayValueBeEnumKeyMap) {
            // Matches OGNL MapPropertyAccessor / ListPropertyAccessor / ArrayPropertyAccessor:
            // non-indexed dot access to size/isEmpty/length returns numeric/boolean metadata;
            // non-indexed keys/keySet yields a collection of map keys; non-indexed values yields
            // a collection of map values; any other dot key or indexed access (including map['size'])
            // retrieves an element/value.
            outcome = outcome.join(
                when {
                    !indexed && propName in collectionMetadataProperties ->
                        EnumExpressionClassification.NONE
                    !indexed && propName in mapKeyViewProperties ->
                        if (receiver.mayHaveEnumKeys) {
                            EnumExpressionClassification(
                                mayBeEnumContainer = true,
                                mayValueBeEnumKeyMap = true,
                            )
                        } else {
                            EnumExpressionClassification.NONE
                        }
                    !indexed && propName == "values" ->
                        if (receiver.mayBeEnumContainer || receiver.mayValueBeEnumKeyMap) {
                            EnumExpressionClassification(
                                mayBeEnumContainer = receiver.mayBeEnumContainer,
                                mayValueBeEnumKeyMap = receiver.mayValueBeEnumKeyMap,
                            )
                        } else {
                            EnumExpressionClassification.NONE
                        }
                    else ->
                        if (receiver.mayBeEnumContainer || receiver.mayValueBeEnumKeyMap) {
                            EnumExpressionClassification(
                                mayEvaluateToEnum = receiver.mayBeEnumContainer,
                                mayBeEnumContainer = receiver.mayBeEnumContainer,
                                mayHaveEnumKeys = receiver.mayValueBeEnumKeyMap,
                                mayValueBeEnumKeyMap = receiver.mayValueBeEnumKeyMap,
                            )
                        } else {
                            EnumExpressionClassification.NONE
                        }
                },
            )
        }

        return outcome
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
