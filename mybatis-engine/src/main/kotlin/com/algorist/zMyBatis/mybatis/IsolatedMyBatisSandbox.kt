package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InternalBindingKind
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import java.io.InputStream
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.URL
import java.net.URLClassLoader
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import org.apache.ibatis.session.Configuration

/**
 * Unified isolation boundary invoking `:mybatis-sandbox-agent` inside a child
 * `URLClassLoader(arrayOf(mybatisJar, agentJar), platformClassLoader)`.
 *
 * Shared by both XML mapper preparation and Java annotation preparation so both paths receive
 * identical Defense Layer 2 guarantees: `Resources` classloader pinning, thread TCCL pinning,
 * `OgnlRuntime` method/property lockdown, and in-sandbox `MapperMethod.ParamMap` construction.
 */
internal object IsolatedMyBatisSandbox {
    private const val SANDBOX_AGENT_ANCHOR = "com.algorist.zMyBatis.sandbox.SandboxAgentAnchor"
    private const val SANDBOX_AGENT = "com.algorist.zMyBatis.sandbox.MyBatisSandboxAgent"
    private const val SANDBOX_GUARD = "com.algorist.zMyBatis.sandbox.OgnlSandboxGuard"

    private const val SCRIPT_PARSE_FAILURE = "mybatis-sql-source-parse-failure"
    private const val XML_PARSE_FAILURE = "mybatis-xml-mapper-parse-failure"
    private const val OGNL_FAILURE = "mybatis-ognl-evaluation-failure"
    private const val OGNL_CAPABILITY_UNSUPPORTED = "mybatis-ognl-runtime-capability-unsupported"
    private const val BINDING_FAILURE = "mybatis-binding-resolution-failure"
    private const val INVARIANT_FAILURE = "mybatis-preparation-invariant-failure"
    private const val SANDBOX_SECURITY_VIOLATION = "mybatis-sandbox-security-violation"
    private const val ROOT_STATEMENT_MISSING = "xml-preparation-root-statement-missing"
    private const val ROOT_RESOURCE_MISMATCH = "xml-preparation-root-resource-mismatch"
    private const val STATEMENT_KIND_MISMATCH = "xml-preparation-statement-kind-mismatch"
    private const val EMPTY_SQL = "mybatis-prepared-sql-empty"
    private const val DTO_RAW_INTERPOLATION_UNSUPPORTED = "mybatis-dto-raw-interpolation-unsupported"
    private const val DTO_FOREACH_ITERATION_UNSUPPORTED = "mybatis-dto-foreach-iteration-unsupported"
    private const val DTO_EQUALITY_UNSUPPORTED = "mybatis-dto-equality-unsupported"
    private const val ENUM_TO_STRING_UNSUPPORTED = "mybatis-enum-raw-to-string-unsupported"

    private const val KIND_NONE = "NONE"
    private const val KIND_SINGLE = "SINGLE"
    private const val KIND_MULTI = "MULTI"

    private val platformLoader = ClassLoader.getPlatformClassLoader()
    private val staticRuntimeLock = Any()

    @Volatile
    private var cachedStaticRuntime: SandboxRuntime? = null

    sealed interface Result {
        data class Ready(val boundSql: MyBatisBoundSqlSnapshot) : Result

        data class Failed(val failure: PreparationFailure) : Result
    }

    private data class SandboxRuntime(
        val loader: URLClassLoader,
        val agentClass: Class<*>,
        val prepareScriptMethod: Method,
        val prepareXmlMethod: Method,
    )

    private class SandboxInitFailure(
        val diagnosticCode: String,
        cause: Throwable? = null,
    ) : RuntimeException(diagnosticCode, cause)

    fun prepareScript(
        script: String,
        parameterType: MyBatisParameterType,
        parameterObject: Any?,
        databaseId: String? = null,
        foreachLocals: Map<String, InternalBindingKind> = emptyMap(),
    ): Result {
        validateInbound(parameterType, parameterObject, foreachLocals)?.let {
            return Result.Failed(it)
        }
        val (payloadKind, singleTypeName) = encodeParameterKind(parameterType)
        val encodedForeach = encodeForeachLocals(foreachLocals)

        return try {
            val runtime = createRuntime(fresh = true)
            runtime.loader.use {
                withContextClassLoader(runtime.loader) {
                    @Suppress("UNCHECKED_CAST")
                    val raw = runtime.prepareScriptMethod.invoke(
                        null,
                        script,
                        payloadKind,
                        parameterObject,
                        singleTypeName,
                        databaseId,
                        encodedForeach,
                    ) as? Map<String, Any?>
                        ?: return@withContextClassLoader Result.Failed(
                            invariantFailure("mybatis-sandbox-agent-null-response"),
                        )
                    decodeAgentResponse(raw)
                }
            }
        } catch (failure: Throwable) {
            rethrowFatal(failure)
            Result.Failed(classifyFailure(failure, isXml = false))
        }
    }

    fun prepareXml(
        documentResources: List<String>,
        documentContents: List<String>,
        rootResourceIdentity: String,
        canonicalStatementId: String,
        expectedCommandType: String,
        parameterType: MyBatisParameterType,
        parameterObject: Any?,
        databaseId: String? = null,
        foreachLocals: Map<String, InternalBindingKind> = emptyMap(),
        fresh: Boolean = true,
    ): Result {
        validateInbound(parameterType, parameterObject, foreachLocals)?.let {
            return Result.Failed(it)
        }
        val (payloadKind, singleTypeName) = encodeParameterKind(parameterType)
        val encodedForeach = encodeForeachLocals(foreachLocals)

        return try {
            if (fresh) {
                val runtime = createRuntime(fresh = true)
                runtime.loader.use {
                    invokeXml(
                        runtime,
                        documentResources,
                        documentContents,
                        rootResourceIdentity,
                        canonicalStatementId,
                        expectedCommandType,
                        payloadKind,
                        parameterObject,
                        singleTypeName,
                        databaseId,
                        encodedForeach,
                    )
                }
            } else {
                val runtime = acquireStaticRuntime()
                invokeXml(
                    runtime,
                    documentResources,
                    documentContents,
                    rootResourceIdentity,
                    canonicalStatementId,
                    expectedCommandType,
                    payloadKind,
                    parameterObject,
                    singleTypeName,
                    databaseId,
                    encodedForeach,
                )
            }
        } catch (failure: Throwable) {
            rethrowFatal(failure)
            Result.Failed(classifyFailure(failure, isXml = true))
        }
    }

    internal fun safeParameterType(parameterType: MyBatisParameterType): Boolean = when (parameterType) {
        MyBatisParameterType.None,
        MyBatisParameterType.Multi,
        -> true
        is MyBatisParameterType.Single -> jdkOwned(parameterType.type)
    }

    internal fun safeInboundValue(value: Any?): Boolean =
        safeInboundValue(value, Collections.newSetFromMap(IdentityHashMap()))

    private fun safeInboundValue(value: Any?, visited: MutableSet<Any>): Boolean {
        if (value == null) return true
        val type = value.javaClass
        if (!jdkOwned(type)) return false
        return when (value) {
            is Map.Entry<*, *> -> withVisited(value, visited) {
                safeInboundValue(value.key, visited) && safeInboundValue(value.value, visited)
            }

            is Map<*, *> -> withVisited(value, visited) {
                value.entries.all { (key, item) ->
                    safeInboundValue(key, visited) && safeInboundValue(item, visited)
                }
            }

            is Collection<*> -> withVisited(value, visited) {
                value.all { safeInboundValue(it, visited) }
            }

            else -> {
                if (type.isArray) {
                    withVisited(value, visited) {
                        (0 until ReflectArray.getLength(value)).all { index ->
                            safeInboundValue(ReflectArray.get(value, index), visited)
                        }
                    }
                } else {
                    true
                }
            }
        }
    }

    private inline fun withVisited(
        value: Any,
        visited: MutableSet<Any>,
        block: () -> Boolean,
    ): Boolean {
        if (!visited.add(value)) return false
        val accepted: Boolean
        try {
            accepted = block()
        } finally {
            visited.remove(value)
        }
        return accepted
    }

    internal fun jdkOwned(type: Class<*>): Boolean = when {
        type.isPrimitive -> true
        type.isArray -> jdkOwned(type.componentType)
        else -> type.classLoader == null || type.classLoader === platformLoader
    }

    private fun validateInbound(
        parameterType: MyBatisParameterType,
        parameterObject: Any?,
        foreachLocals: Map<String, InternalBindingKind>,
    ): PreparationFailure? {
        if (!safeParameterType(parameterType)) {
            return invariantFailure("mybatis-isolated-parameter-type-not-jdk-owned")
        }
        if (!safeInboundValue(parameterObject)) {
            return invariantFailure("mybatis-isolated-parameter-value-not-jdk-owned")
        }
        if (parameterType == MyBatisParameterType.Multi && parameterObject !is Map<*, *>) {
            return invariantFailure("mybatis-isolated-multi-parameter-not-map")
        }
        if (foreachLocals.values.any {
                it != InternalBindingKind.FOREACH_ITEM && it != InternalBindingKind.FOREACH_INDEX
            }
        ) {
            return invariantFailure("mybatis-isolated-foreach-local-kind-invalid")
        }
        return null
    }

    private fun encodeParameterKind(parameterType: MyBatisParameterType): Pair<String, String?> =
        when (parameterType) {
            MyBatisParameterType.None -> KIND_NONE to null
            is MyBatisParameterType.Single -> KIND_SINGLE to parameterType.type.name
            MyBatisParameterType.Multi -> KIND_MULTI to null
        }

    private fun encodeForeachLocals(
        foreachLocals: Map<String, InternalBindingKind>,
    ): Map<String, String> =
        foreachLocals.entries.associateTo(LinkedHashMap(foreachLocals.size)) { (name, kind) ->
            name to kind.name
        }

    private fun invokeXml(
        runtime: SandboxRuntime,
        documentResources: List<String>,
        documentContents: List<String>,
        rootResourceIdentity: String,
        canonicalStatementId: String,
        expectedCommandType: String,
        payloadKind: String,
        parameterObject: Any?,
        singleTypeName: String?,
        databaseId: String?,
        encodedForeach: Map<String, String>,
    ): Result = withContextClassLoader(runtime.loader) {
        @Suppress("UNCHECKED_CAST")
        val raw = runtime.prepareXmlMethod.invoke(
            null,
            ArrayList(documentResources),
            ArrayList(documentContents),
            rootResourceIdentity,
            canonicalStatementId,
            expectedCommandType,
            payloadKind,
            parameterObject,
            singleTypeName,
            databaseId,
            encodedForeach,
        ) as? Map<String, Any?>
            ?: return@withContextClassLoader Result.Failed(
                invariantFailure("mybatis-sandbox-agent-null-response"),
            )
        decodeAgentResponse(raw)
    }

    private const val OBSERVED_RAW_ORIGINS_INVALID = "mybatis-observed-raw-origins-invalid"

    private val FAILED_STAGE_MAPPING: Map<String, Pair<PreparationFailureKind, String>> = mapOf(
        "ROOT_STATEMENT_MISSING" to (PreparationFailureKind.MYBATIS_PARSE to ROOT_STATEMENT_MISSING),
        "ROOT_RESOURCE_MISMATCH" to (PreparationFailureKind.PREPARATION_INVARIANT to ROOT_RESOURCE_MISMATCH),
        "STATEMENT_KIND_MISMATCH" to (PreparationFailureKind.PREPARATION_INVARIANT to STATEMENT_KIND_MISMATCH),
        "EMPTY_SQL" to (PreparationFailureKind.PREPARATION_INVARIANT to EMPTY_SQL),
        "RAW_ORIGIN_BUDGET_EXCEEDED" to
            (PreparationFailureKind.UNSUPPORTED_SEMANTIC to "mybatis-raw-origin-budget-exceeded"),
        "TRIM_OVERRIDE_UNSUPPORTED" to (PreparationFailureKind.UNSUPPORTED_SEMANTIC to "mybatis-trim-override-unsupported"),
        "DTO_PROPERTY_UNPROVEN" to (PreparationFailureKind.UNSUPPORTED_SEMANTIC to "mybatis-dto-property-type-unproven"),
        "DTO_RAW_INTERPOLATION_UNSUPPORTED" to
            (PreparationFailureKind.UNSUPPORTED_SEMANTIC to DTO_RAW_INTERPOLATION_UNSUPPORTED),
        "DTO_FOREACH_ITERATION_UNSUPPORTED" to
            (PreparationFailureKind.UNSUPPORTED_SEMANTIC to DTO_FOREACH_ITERATION_UNSUPPORTED),
        "DTO_ENUMERATION_UNSUPPORTED" to (PreparationFailureKind.UNSUPPORTED_SEMANTIC to "mybatis-dto-enumeration-unsupported"),
        "DTO_EQUALITY_UNSUPPORTED" to (PreparationFailureKind.UNSUPPORTED_SEMANTIC to DTO_EQUALITY_UNSUPPORTED),
        "ENUM_TO_STRING_UNSUPPORTED" to (PreparationFailureKind.UNSUPPORTED_SEMANTIC to ENUM_TO_STRING_UNSUPPORTED),
    )

    private fun decodeAgentResponse(raw: Map<String, Any?>): Result = when (raw["status"] as? String) {
        "READY" -> decodeReadyAgentResponse(raw)
        "FAILED" -> decodeFailedAgentResponse(raw)
        else -> Result.Failed(invariantFailure("mybatis-sandbox-agent-unknown-status"))
    }

    private fun decodeReadyAgentResponse(raw: Map<String, Any?>): Result {
        val sql = raw["sql"] as? String
            ?: return Result.Failed(invariantFailure("mybatis-bound-sql-text-unavailable"))
        val languageDriverIdentity = raw["languageDriverIdentity"] as? String
            ?: return Result.Failed(invariantFailure("mybatis-language-driver-unavailable"))
        @Suppress("UNCHECKED_CAST")
        val rawMappings = raw["mappings"] as? List<Map<String, Any?>>
            ?: return Result.Failed(invariantFailure("mybatis-parameter-mappings-unavailable"))
        val rawOffsets = raw["bindMarkerOffsets"] as? IntArray
            ?: return Result.Failed(invariantFailure("mybatis-bind-marker-offsets-unavailable"))
        if (rawOffsets.size != rawMappings.size) {
            return Result.Failed(invariantFailure("mybatis-bind-marker-offsets-count-mismatch"))
        }
        val rawObserved = raw["observedRawExpressions"] as? List<*>
            ?: return Result.Failed(invariantFailure("mybatis-observed-raw-expressions-unavailable"))
        val observedRawExpressions = decodeStringList(rawObserved)
            ?: return Result.Failed(invariantFailure("mybatis-observed-raw-expressions-invalid"))
        val rawOrigins = raw["observedRawOrigins"] as? List<*>
            ?: return Result.Failed(invariantFailure("mybatis-observed-raw-origins-unavailable"))
        if (rawOrigins.size != observedRawExpressions.size) {
            return Result.Failed(invariantFailure("mybatis-observed-raw-origins-count-mismatch"))
        }
        val observedRawOrigins = decodeObservedRawOriginPairs(rawOrigins)
            ?: return Result.Failed(invariantFailure(OBSERVED_RAW_ORIGINS_INVALID))
        return Result.Ready(
            MyBatisBoundSqlSnapshot(
                sql = sql,
                mappings = rawMappings.map(::decodeMappingSnapshot),
                languageDriverIdentity = languageDriverIdentity,
                bindMarkerOffsets = rawOffsets.toList(),
                observedRawExpressions = observedRawExpressions,
                observedRawOrigins = observedRawOrigins,
            ),
        )
    }

    private fun decodeStringList(rawList: List<*>): List<String>? {
        val result = ArrayList<String>(rawList.size)
        for (item in rawList) {
            if (item !is String) return null
            result += item
        }
        return result
    }

    private fun decodeObservedRawOriginPairs(rawOrigins: List<*>): List<List<Pair<String, String>>>? {
        val observedRawOrigins = ArrayList<List<Pair<String, String>>>(rawOrigins.size)
        for (entry in rawOrigins) {
            val flat = entry as? List<*> ?: return null
            val pairs = decodeOriginFlatPairs(flat) ?: return null
            observedRawOrigins += pairs
        }
        return observedRawOrigins
    }

    private fun decodeOriginFlatPairs(flat: List<*>): List<Pair<String, String>>? {
        if (flat.size % 2 != 0) return null
        val pairs = ArrayList<Pair<String, String>>(flat.size / 2)
        var idx = 0
        while (idx < flat.size) {
            val name = flat[idx] as? String ?: return null
            val expr = flat[idx + 1] as? String ?: return null
            pairs += name to expr
            idx += 2
        }
        return pairs
    }

    private fun decodeFailedAgentResponse(raw: Map<String, Any?>): Result {
        val stage = raw["failureStage"] as? String
        val diagnostic = raw["diagnosticType"] as? String
        val mapped = stage?.let(FAILED_STAGE_MAPPING::get)
        val failure = if (mapped != null) {
            PreparationFailure(mapped.first, mapped.second, diagnosticType = diagnostic)
        } else {
            invariantFailure(diagnostic ?: "mybatis-sandbox-agent-failed")
        }
        return Result.Failed(failure)
    }

    private fun decodeMappingSnapshot(entry: Map<String, Any?>): MyBatisParameterMappingSnapshot {
        val foreachRoot = entry["foreachLocalRoot"] as? String
        val foreachKindName = entry["foreachLocalKind"] as? String
        val foreachLocal = if (foreachRoot != null && foreachKindName != null) {
            MyBatisForeachLocalSnapshot(
                sourceLocalName = foreachRoot,
                kind = InternalBindingKind.valueOf(foreachKindName),
            )
        } else {
            null
        }
        val valueReady = entry["valueReady"] as? Boolean ?: false
        val runtimeValue = if (valueReady) {
            MyBatisRuntimeValueSnapshot.Ready(entry["value"])
        } else {
            MyBatisRuntimeValueSnapshot.Failed(
                bindingFailure = entry["valueBindingFailure"] as? Boolean ?: false,
                diagnosticType = entry["valueDiagnosticType"] as? String ?: "unknown",
            )
        }
        return MyBatisParameterMappingSnapshot(
            property = entry["property"] as? String,
            additionalParameter = entry["additionalParameter"] as? Boolean ?: false,
            foreachLocal = foreachLocal,
            runtimeValue = runtimeValue,
            mappingJavaTypeIdentity = entry["mappingJavaTypeIdentity"] as? String,
            jdbcTypeIdentity = entry["jdbcTypeIdentity"] as? String,
            effectiveJdbcTypeIdentity = entry["effectiveJdbcTypeIdentity"] as? String,
            typeHandlerIdentity = entry["typeHandlerIdentity"] as? String,
            parameterMode = entry["parameterMode"] as? String,
            numericScale = entry["numericScale"] as? Int,
            constantNullBinding = entry["constantNullBinding"] == true,
            capturedValue = entry["capturedValue"] as? Boolean ?: false,
        )
    }

    private fun acquireStaticRuntime(): SandboxRuntime {
        cachedStaticRuntime?.let { return it }
        synchronized(staticRuntimeLock) {
            cachedStaticRuntime?.let { return it }
            val created = createRuntime(fresh = false)
            cachedStaticRuntime = created
            return created
        }
    }

    private fun createRuntime(fresh: Boolean): SandboxRuntime {
        val myBatisLocation = MyBatisRuntimeArtifact.resolve(Configuration::class.java)
            ?: throw SandboxInitFailure("mybatis-code-source-unavailable")
        if (myBatisLocation.protocol != "file") {
            throw SandboxInitFailure("mybatis-code-source-non-local")
        }

        val agentLocation = resolveAgentArtifact()
            ?: throw SandboxInitFailure("mybatis-sandbox-agent-code-source-unavailable")
        if (agentLocation.protocol != "file") {
            throw SandboxInitFailure("mybatis-sandbox-agent-code-source-non-local")
        }

        val urls = arrayOf(myBatisLocation, agentLocation)
        val loader = if (fresh) {
            object : URLClassLoader(urls, platformLoader) {
                // Avoid closing a globally cached JAR/DTD stream shared across concurrent invocations.
                override fun getResourceAsStream(name: String): InputStream? =
                    getResource(name)?.openConnection()?.apply { useCaches = false }?.getInputStream()
            }
        } else {
            URLClassLoader(urls, platformLoader)
        }

        try {
            val guardClass = Class.forName(SANDBOX_GUARD, true, loader)
            if (guardClass.classLoader !== loader) {
                throw SandboxInitFailure("mybatis-sandbox-guard-not-isolated")
            }
            guardClass.getMethod("install", ClassLoader::class.java).invoke(null, loader)

            val agentClass = Class.forName(SANDBOX_AGENT, true, loader)
            if (agentClass.classLoader !== loader) {
                throw SandboxInitFailure("mybatis-sandbox-agent-not-isolated")
            }

            val prepareScriptMethod = agentClass.getMethod(
                "prepareScript",
                String::class.java,
                String::class.java,
                Any::class.java,
                String::class.java,
                String::class.java,
                Map::class.java,
            )
            val prepareXmlMethod = agentClass.getMethod(
                "prepareXml",
                List::class.java,
                List::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Any::class.java,
                String::class.java,
                String::class.java,
                Map::class.java,
            )

            return SandboxRuntime(
                loader = loader,
                agentClass = agentClass,
                prepareScriptMethod = prepareScriptMethod,
                prepareXmlMethod = prepareXmlMethod,
            )
        } catch (failure: Throwable) {
            try {
                loader.close()
            } catch (_: Exception) {
                // Preserve the original initialization failure.
            }
            throw failure
        }
    }

    private fun resolveAgentArtifact(): URL? {
        val anchorClass = try {
            Class.forName(SANDBOX_AGENT_ANCHOR, false, IsolatedMyBatisSandbox::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        }
        return MyBatisRuntimeArtifact.resolve(anchorClass)
    }

    private inline fun <T> withContextClassLoader(loader: ClassLoader, block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        return try {
            block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    internal fun classifyFailure(failure: Throwable, isXml: Boolean): PreparationFailure {
        if (failure is SandboxInitFailure) {
            return invariantFailure(failure.diagnosticCode)
        }
        val chain = throwableChain(failure)
        val diagnostic = diagnosticType(chain, failure)
        val hasStackOverflow = chain.any { it is StackOverflowError }
        val hasOgnl = chain.any { it.javaClass.name.contains(".ognl.") }
        val hasOgnlEvalFrame = chain.any { ex ->
            ex.stackTrace.any { frame -> frame.className.startsWith("org.apache.ibatis.ognl.") }
        }
        val securityExceptions = chain.filterIsInstance<SecurityException>()
        val isOgnlSandboxDenial = securityExceptions.any { ex ->
            hasOgnl ||
                ex.stackTrace.any { frame ->
                    frame.className.startsWith(SANDBOX_GUARD) ||
                        frame.className.startsWith("org.apache.ibatis.ognl.")
                }
        }

        return when {
            hasStackOverflow -> PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                OGNL_CAPABILITY_UNSUPPORTED,
                bindingProperty = "OGNL[evaluation-depth]",
                diagnosticType = diagnostic,
            )

            isOgnlSandboxDenial -> PreparationFailure(
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                OGNL_CAPABILITY_UNSUPPORTED,
                diagnosticType = diagnostic,
            )

            securityExceptions.isNotEmpty() -> PreparationFailure(
                PreparationFailureKind.PREPARATION_INVARIANT,
                SANDBOX_SECURITY_VIOLATION,
                diagnosticType = diagnostic,
            )

            hasOgnl -> PreparationFailure(
                PreparationFailureKind.OGNL,
                OGNL_FAILURE,
                diagnosticType = diagnostic,
            )

            chain.any(::isBindingFailure) -> PreparationFailure(
                PreparationFailureKind.BINDING_RESOLUTION,
                BINDING_FAILURE,
                diagnosticType = diagnostic,
            )

            hasOgnlEvalFrame -> PreparationFailure(
                PreparationFailureKind.OGNL,
                OGNL_FAILURE,
                diagnosticType = diagnostic,
            )

            chain.any { it.javaClass.name == "org.apache.ibatis.builder.BuilderException" } ->
                PreparationFailure(
                    PreparationFailureKind.MYBATIS_PARSE,
                    if (isXml) XML_PARSE_FAILURE else SCRIPT_PARSE_FAILURE,
                    diagnosticType = diagnostic,
                )

            isXml -> PreparationFailure(
                PreparationFailureKind.MYBATIS_PARSE,
                XML_PARSE_FAILURE,
                diagnosticType = diagnostic,
            )

            else -> invariantFailure(diagnostic)
        }
    }

    private fun isBindingFailure(failure: Throwable): Boolean =
        failure.javaClass.name in setOf(
            "org.apache.ibatis.binding.BindingException",
            "org.apache.ibatis.reflection.ReflectionException",
        )

    private fun throwableChain(failure: Throwable): List<Throwable> {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = failure
        while (current != null && visited.add(current)) {
            chain += current
            current = if (current is InvocationTargetException) current.targetException else current.cause
        }
        return chain
    }

    private fun diagnosticType(chain: List<Throwable>, fallback: Throwable): String =
        chain.lastOrNull()?.javaClass?.name ?: fallback.javaClass.name

    private fun invariantFailure(diagnostic: String) = PreparationFailure(
        PreparationFailureKind.PREPARATION_INVARIANT,
        INVARIANT_FAILURE,
        diagnosticType = diagnostic,
    )

    internal fun rethrowFatal(failure: Throwable) {
        val fatal = throwableChain(failure).firstOrNull {
            (it !is Exception && it !is StackOverflowError) || it is CancellationException
        }
        if (fatal != null) throw fatal
    }
}
