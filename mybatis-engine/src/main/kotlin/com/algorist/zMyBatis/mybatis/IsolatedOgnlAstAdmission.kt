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
