package com.algorist.zMyBatis.mybatis

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.util.ArrayDeque
import org.apache.ibatis.session.Configuration

/**
 * Single process-reusable isolated OGNL parser (`URLClassLoader(..., platformClassLoader)`).
 *
 * Used strictly for parse-only AST inspection, root-identifier extraction, and constant-literal
 * recognition. Never evaluates OGNL expressions. Eliminates per-query `URLClassLoader` Metaspace
 * churn while isolating parser static state (`expressionMaxLength`) from the host classloader.
 */
internal object StaticOgnlAstParser {
    private const val OGNL = "org.apache.ibatis.ognl.Ognl"
    private const val EXPRESSION_SYNTAX = "org.apache.ibatis.ognl.ExpressionSyntaxException"
    private const val TOKEN_MGR_ERROR = "org.apache.ibatis.ognl.TokenMgrError"
    internal const val MAX_EXPRESSION_LENGTH = 65_536
    internal const val MAX_AST_NODES = 131_072
    internal const val MAX_AST_DEPTH = 256

    private val platformLoader = ClassLoader.getPlatformClassLoader()
    private val runtimeLock = Any()

    @Volatile
    private var cachedRuntime: ParserRuntime? = null

    private data class ParserRuntime(
        val loader: URLClassLoader,
        val parseExpression: Method,
    )

    sealed interface ConstantLiteralResult {
        data class Constant(val value: Any?) : ConstantLiteralResult

        data object NotConstant : ConstantLiteralResult

        data class Malformed(val diagnosticType: String) : ConstantLiteralResult

        data class Invariant(val diagnosticType: String) : ConstantLiteralResult
    }

    fun parseAndInspect(
        expressions: List<String>,
        includeExpressionInFailure: Boolean,
        inspector: (String, Any) -> IsolatedOgnlAstAdmission.Result,
    ): IsolatedOgnlAstAdmission.Result {
        if (expressions.isEmpty()) return IsolatedOgnlAstAdmission.Result.Admitted
        val oversized = expressions.firstOrNull { it.length > MAX_EXPRESSION_LENGTH }
        if (oversized != null) {
            return IsolatedOgnlAstAdmission.Result.Unsupported(
                nodeType = "OGNL[expression-length]",
                expression = oversized.takeIf { includeExpressionInFailure },
            )
        }

        val runtime = when (val resolved = acquireRuntime()) {
            is RuntimeResult.Ready -> resolved.runtime
            is RuntimeResult.Invariant -> return IsolatedOgnlAstAdmission.Result.Invariant(resolved.diagnosticType)
        }

        return try {
            for (expression in expressions) {
                val root = when (val parsed = parseOne(runtime, expression, includeExpressionInFailure)) {
                    is SingleParseResult.Ready -> parsed.root
                    is SingleParseResult.Failure -> return parsed.result
                }
                val inspected = inspector(expression, root)
                if (inspected !is IsolatedOgnlAstAdmission.Result.Admitted) return inspected
            }
            IsolatedOgnlAstAdmission.Result.Admitted
        } catch (failure: Throwable) {
            if (throwableChain(failure).any { it is StackOverflowError }) {
                return IsolatedOgnlAstAdmission.Result.Unsupported("OGNL[parser-depth]")
            }
            rethrowFatal(failure)
            IsolatedOgnlAstAdmission.Result.Invariant(deepestDiagnosticType(failure))
        }
    }

    /**
     * Returns every top-level root property identifier referenced across operators, ternaries,
     * chains, and indexed keys. Returns `null` if the expression is malformed, exceeds resource
     * budgets, or the isolated parser is unavailable.
     */
    fun extractRootIdentifiers(expression: String): Set<String>? {
        if (expression.isBlank()) return emptySet()
        if (expression.length > MAX_EXPRESSION_LENGTH) return null

        val runtime = (acquireRuntime() as? RuntimeResult.Ready)?.runtime ?: return null
        val root = (parseOne(runtime, expression, includeExpressionInFailure = false) as? SingleParseResult.Ready)
            ?.root ?: return null

        val identifiers = linkedSetOf<String>()
        val pending = ArrayDeque<RootScanNode>()
        pending.addLast(RootScanNode(root, inRootContext = true, depth = 1))
        var visited = 0

        return try {
            while (pending.isNotEmpty()) {
                if (++visited > MAX_AST_NODES) return null
                val current = pending.removeLast()
                if (current.depth > MAX_AST_DEPTH) return null

                val node = current.node
                val nodeType = node.javaClass.simpleName
                val count = childCount(node)

                when (nodeType) {
                    "ASTProperty" -> {
                        val indexed = isIndexedAccess(node)
                        if (indexed) {
                            // Indexed keys (e.g., map[key], a.b[c + d]) are evaluated in root context.
                            for (index in count - 1 downTo 0) {
                                pending.addLast(
                                    RootScanNode(child(node, index), inRootContext = true, depth = current.depth + 1),
                                )
                            }
                        } else if (current.inRootContext && count == 1) {
                            val constant = child(node, 0)
                            if (constant.javaClass.simpleName == "ASTConst") {
                                val name = constValue(constant) as? String
                                if (!name.isNullOrEmpty()) {
                                    identifiers += name
                                }
                            }
                        }
                    }

                    "ASTChain" -> {
                        for (index in count - 1 downTo 0) {
                            val childInRoot = if (index == 0) current.inRootContext else false
                            pending.addLast(
                                RootScanNode(child(node, index), inRootContext = childInRoot, depth = current.depth + 1),
                            )
                        }
                    }

                    "ASTMethod", "ASTStaticMethod", "ASTCtor" -> {
                        for (index in count - 1 downTo 0) {
                            pending.addLast(
                                RootScanNode(child(node, index), inRootContext = true, depth = current.depth + 1),
                            )
                        }
                    }

                    else -> {
                        for (index in count - 1 downTo 0) {
                            pending.addLast(
                                RootScanNode(
                                    child(node, index),
                                    inRootContext = current.inRootContext,
                                    depth = current.depth + 1,
                                ),
                            )
                        }
                    }
                }
            }
            identifiers
        } catch (failure: Throwable) {
            if (throwableChain(failure).any { it is StackOverflowError }) return null
            rethrowFatal(failure)
            null
        }
    }

    /**
     * Recognizes pure constant literals (`ASTConst` and `ASTNegate(ASTConst(Number))`) inside the
     * isolated parser loader. Catches only syntax errors (`ExpressionSyntaxException` /
     * `TokenMgrError`) and never swallows fatal JVM errors.
     */
    fun parseConstantLiteral(expression: String): ConstantLiteralResult {
        if (expression.length > MAX_EXPRESSION_LENGTH) {
            return ConstantLiteralResult.NotConstant
        }
        val runtime = when (val resolved = acquireRuntime()) {
            is RuntimeResult.Ready -> resolved.runtime
            is RuntimeResult.Invariant -> return ConstantLiteralResult.Invariant(resolved.diagnosticType)
        }
        val root = when (val parsed = parseOne(runtime, expression, includeExpressionInFailure = false)) {
            is SingleParseResult.Ready -> parsed.root
            is SingleParseResult.Failure -> return when (val result = parsed.result) {
                is IsolatedOgnlAstAdmission.Result.Malformed ->
                    ConstantLiteralResult.Malformed(result.diagnosticType)
                is IsolatedOgnlAstAdmission.Result.Invariant ->
                    ConstantLiteralResult.Invariant(result.diagnosticType)
                else -> ConstantLiteralResult.NotConstant
            }
        }

        return try {
            when (root.javaClass.simpleName) {
                "ASTConst" -> ConstantLiteralResult.Constant(constValue(root))
                "ASTNegate" -> {
                    if (childCount(root) != 1) {
                        ConstantLiteralResult.NotConstant
                    } else {
                        val inner = child(root, 0)
                        if (inner.javaClass.simpleName != "ASTConst") {
                            ConstantLiteralResult.NotConstant
                        } else {
                            val value = constValue(inner)
                            val negated = negateNumber(value) ?: return ConstantLiteralResult.NotConstant
                            ConstantLiteralResult.Constant(negated)
                        }
                    }
                }
                else -> ConstantLiteralResult.NotConstant
            }
        } catch (failure: Throwable) {
            rethrowFatal(failure)
            ConstantLiteralResult.Invariant(deepestDiagnosticType(failure))
        }
    }

    internal fun childCount(node: Any): Int =
        node.javaClass.getMethod("jjtGetNumChildren").invoke(node) as Int

    internal fun child(node: Any, index: Int): Any =
        node.javaClass
            .getMethod("jjtGetChild", Int::class.javaPrimitiveType)
            .invoke(node, index)
            ?: error("OGNL AST child is unavailable")

    internal fun isIndexedAccess(node: Any): Boolean =
        node.javaClass.getMethod("isIndexedAccess").invoke(node) as Boolean

    internal fun constValue(node: Any): Any? =
        node.javaClass.getMethod("getValue").invoke(node)

    private fun acquireRuntime(): RuntimeResult {
        cachedRuntime?.let { return RuntimeResult.Ready(it) }
        synchronized(runtimeLock) {
            cachedRuntime?.let { return RuntimeResult.Ready(it) }
            val myBatisLocation = MyBatisRuntimeArtifact.resolve(Configuration::class.java)
                ?: return RuntimeResult.Invariant("mybatis-code-source-unavailable")
            if (myBatisLocation.protocol != "file") {
                return RuntimeResult.Invariant("mybatis-code-source-non-local")
            }
            val loader = URLClassLoader(arrayOf(myBatisLocation), platformLoader)
            return try {
                val ognlClass = Class.forName(OGNL, true, loader)
                if (ognlClass.classLoader !== loader) {
                    loader.close()
                    return RuntimeResult.Invariant("mybatis-ognl-parser-not-isolated")
                }
                ognlClass
                    .getMethod("applyExpressionMaxLength", Int::class.javaObjectType)
                    .invoke(null, MAX_EXPRESSION_LENGTH)
                ognlClass.getMethod("freezeExpressionMaxLength").invoke(null)

                val parseExpression = ognlClass.getMethod("parseExpression", String::class.java)
                val created = ParserRuntime(loader = loader, parseExpression = parseExpression)
                cachedRuntime = created
                RuntimeResult.Ready(created)
            } catch (failure: Throwable) {
                try {
                    loader.close()
                } catch (_: Exception) {
                    // Preserve the original initialization failure.
                }
                rethrowFatal(failure)
                RuntimeResult.Invariant(deepestDiagnosticType(failure))
            }
        }
    }

    private fun parseOne(
        runtime: ParserRuntime,
        expression: String,
        includeExpressionInFailure: Boolean,
    ): SingleParseResult {
        val root = try {
            runtime.parseExpression.invoke(null, expression)
        } catch (failure: InvocationTargetException) {
            val target = failure.targetException ?: failure
            if (target is StackOverflowError) {
                return SingleParseResult.Failure(
                    IsolatedOgnlAstAdmission.Result.Unsupported(
                        nodeType = "OGNL[parser-depth]",
                        expression = expression.takeIf { includeExpressionInFailure },
                    ),
                )
            }
            val targetName = target.javaClass.name
            if (targetName == EXPRESSION_SYNTAX || targetName == TOKEN_MGR_ERROR) {
                return SingleParseResult.Failure(
                    IsolatedOgnlAstAdmission.Result.Malformed(
                        diagnosticType = targetName,
                        expression = expression.takeIf { includeExpressionInFailure },
                    ),
                )
            }
            rethrowFatal(target)
            return SingleParseResult.Failure(IsolatedOgnlAstAdmission.Result.Invariant(targetName))
        }
        if (root == null || root.javaClass.classLoader !== runtime.loader) {
            return SingleParseResult.Failure(
                IsolatedOgnlAstAdmission.Result.Invariant("mybatis-ognl-ast-not-isolated"),
            )
        }
        return SingleParseResult.Ready(root)
    }

    private fun negateNumber(value: Any?): Number? = when (value) {
        is Int -> if (value == Int.MIN_VALUE) -(value.toLong()) else -value
        is Long -> if (value == Long.MIN_VALUE) BigInteger.valueOf(value).negate() else -value
        is Short -> -value.toInt()
        is Byte -> -value.toInt()
        is BigInteger -> value.negate()
        is BigDecimal -> value.negate()
        is Double -> -value
        is Float -> -value
        else -> null
    }

    private fun throwableChain(failure: Throwable): List<Throwable> {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = failure
        while (current != null && visited.add(current)) {
            chain += current
            current = if (current is InvocationTargetException) current.targetException else current.cause
        }
        return chain
    }

    private fun deepestDiagnosticType(failure: Throwable): String =
        throwableChain(failure).lastOrNull()?.javaClass?.name ?: failure.javaClass.name

    private fun rethrowFatal(failure: Throwable) {
        val fatal = throwableChain(failure).firstOrNull {
            (it is VirtualMachineError && it !is StackOverflowError) ||
                it.javaClass.name == "java.lang.ThreadDeath"
        }
        if (fatal != null) throw fatal
    }

    private data class RootScanNode(
        val node: Any,
        val inRootContext: Boolean,
        val depth: Int,
    )

    private sealed interface RuntimeResult {
        data class Ready(val runtime: ParserRuntime) : RuntimeResult
        data class Invariant(val diagnosticType: String) : RuntimeResult
    }

    private sealed interface SingleParseResult {
        data class Ready(val root: Any) : SingleParseResult
        data class Failure(val result: IsolatedOgnlAstAdmission.Result) : SingleParseResult
    }
}
