package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InternalBindingKind
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import org.apache.ibatis.reflection.property.PropertyTokenizer
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Type
import java.net.URLClassLoader
import java.util.concurrent.CancellationException

/**
 * Compatibility facade delegating script preparation to [IsolatedMyBatisSandbox] while keeping
 * `snapshotMappings` available for legacy unit tests until PR 3 removes them.
 */
internal object IsolatedDynamicMyBatisPreparation {
    private const val CONFIGURATION = "org.apache.ibatis.session.Configuration"
    private const val BOUND_SQL = "org.apache.ibatis.mapping.BoundSql"
    private const val PARAMETER_MAPPING = "org.apache.ibatis.mapping.ParameterMapping"
    private const val JDBC_TYPE = "org.apache.ibatis.type.JdbcType"
    private const val OBJECT_TYPE_HANDLER = "org.apache.ibatis.type.ObjectTypeHandler"

    private val platformLoader = ClassLoader.getPlatformClassLoader()

    fun prepareInvocation(
        script: String,
        payload: MyBatisInvocationParameterObjectFactory.Ready,
        databaseId: String? = null,
        foreachLocals: Map<String, InternalBindingKind> = emptyMap(),
    ): Result = when (
        val delegated = IsolatedMyBatisSandbox.prepareScript(
            script = script,
            parameterType = payload.parameterType,
            parameterObject = payload.parameterObject,
            databaseId = databaseId,
            foreachLocals = foreachLocals,
        )
    ) {
        is IsolatedMyBatisSandbox.Result.Ready -> Result.Ready(delegated.boundSql)
        is IsolatedMyBatisSandbox.Result.Failed -> Result.Failed(delegated.failure)
    }

    fun prepare(
        script: String,
        parameterType: MyBatisParameterType,
        parameterValues: Map<String, Any?>,
        admittedForeachLocals: Map<String, InternalBindingKind> = emptyMap(),
        databaseId: String? = null,
    ): Result {
        val sandboxType = if (parameterValues.isEmpty()) {
            parameterType
        } else {
            MyBatisParameterType.Multi
        }
        val sandboxObject: Any? = if (parameterValues.isEmpty()) null else LinkedHashMap(parameterValues)
        return when (
            val delegated = IsolatedMyBatisSandbox.prepareScript(
                script = script,
                parameterType = sandboxType,
                parameterObject = sandboxObject,
                databaseId = databaseId,
                foreachLocals = admittedForeachLocals,
            )
        ) {
            is IsolatedMyBatisSandbox.Result.Ready -> Result.Ready(delegated.boundSql)
            is IsolatedMyBatisSandbox.Result.Failed -> Result.Failed(delegated.failure)
        }
    }

    /** Copies mapping values and generated identities while the owning isolated runtime is live. */
    fun snapshotMappings(
        loader: URLClassLoader,
        configuration: Any,
        boundSql: Any,
        parameterObject: Any?,
        mappings: List<*>,
        admittedForeachLocals: Map<String, InternalBindingKind>,
    ): List<MyBatisParameterMappingSnapshot> {
        val configurationClass = Class.forName(CONFIGURATION, true, loader)
        val boundSqlClass = Class.forName(BOUND_SQL, true, loader)
        val parameterMappingClass = Class.forName(PARAMETER_MAPPING, true, loader)
        return mappings.map { mapping ->
            checkNotNull(mapping) { "mybatis-null-parameter-mapping" }
            snapshotMapping(
                loader = loader,
                configurationClass = configurationClass,
                configuration = configuration,
                boundSqlClass = boundSqlClass,
                boundSql = boundSql,
                parameterMappingClass = parameterMappingClass,
                mapping = mapping,
                parameterObject = parameterObject,
                admittedForeachLocals = admittedForeachLocals,
            )
        }
    }

    private fun snapshotMapping(
        loader: URLClassLoader,
        configurationClass: Class<*>,
        configuration: Any,
        boundSqlClass: Class<*>,
        boundSql: Any,
        parameterMappingClass: Class<*>,
        mapping: Any,
        parameterObject: Any?,
        admittedForeachLocals: Map<String, InternalBindingKind>,
    ): MyBatisParameterMappingSnapshot {
        val property = parameterMappingClass.getMethod("getProperty").invoke(mapping) as? String

        val additional = property?.let {
            boundSqlClass
                .getMethod("hasAdditionalParameter", String::class.java)
                .invoke(boundSql, it) as Boolean
        } ?: false
        val capturedValue = parameterMappingClass.getMethod("hasValue").invoke(mapping) as Boolean
        val foreachLocal = if (capturedValue && property != null) {
            foreachLocalSnapshot(property, admittedForeachLocals)
        } else {
            null
        }

        val runtimeValue = if (property == null) {
            MyBatisRuntimeValueSnapshot.Ready(null)
        } else {
            snapshotRuntimeValue(
                loader = loader,
                configurationClass = configurationClass,
                configuration = configuration,
                boundSqlClass = boundSqlClass,
                boundSql = boundSql,
                parameterMappingClass = parameterMappingClass,
                mapping = mapping,
                property = property,
                capturedValue = capturedValue,
                additional = additional,
                parameterObject = parameterObject,
            )
        }

        val metadata = when (runtimeValue) {
            is MyBatisRuntimeValueSnapshot.Ready ->
                effectiveMappingMetadata(loader, configuration, mapping, runtimeValue.value)
            is MyBatisRuntimeValueSnapshot.Failed ->
                rawMappingMetadata(mapping)
        }

        return MyBatisParameterMappingSnapshot(
            property = property,
            additionalParameter = additional,
            foreachLocal = foreachLocal,
            runtimeValue = runtimeValue,
            mappingJavaTypeIdentity = metadata.javaTypeIdentity,
            jdbcTypeIdentity = metadata.jdbcTypeIdentity,
            effectiveJdbcTypeIdentity = metadata.effectiveJdbcTypeIdentity,
            typeHandlerIdentity = metadata.typeHandlerIdentity,
            parameterMode = metadata.parameterMode,
            numericScale = metadata.numericScale,
            capturedValue = capturedValue,
        )
    }

    internal fun effectiveMappingMetadata(
        loader: ClassLoader,
        configuration: Any,
        mapping: Any,
        runtimeValue: Any?,
    ): MyBatisEffectiveMappingMetadata {
        val mappingClass = mapping.javaClass
        val mappingJavaType = mappingClass.getMethod("getJavaType").invoke(mapping) as? Class<*>
        val mappingJdbcType = mappingClass.getMethod("getJdbcType").invoke(mapping)
        val effectiveJdbcType = if (runtimeValue == null && mappingJdbcType == null) {
            configuration.javaClass.getMethod("getJdbcTypeForNull").invoke(configuration)
        } else {
            mappingJdbcType
        }
        val mappingHandler = mappingClass.getMethod("getTypeHandler").invoke(mapping)
        val effectiveHandler = when {
            mappingHandler != null -> mappingHandler
            runtimeValue == null -> Class.forName(OBJECT_TYPE_HANDLER, true, loader)
                .getField("INSTANCE")
                .get(null)
            else -> {
                val registry = configuration.javaClass
                    .getMethod("getTypeHandlerRegistry")
                    .invoke(configuration)
                val jdbcTypeClass = Class.forName(JDBC_TYPE, true, loader)
                registry.javaClass
                    .getMethod("getTypeHandler", Type::class.java, jdbcTypeClass)
                    .invoke(registry, runtimeValue.javaClass, effectiveJdbcType)
                    ?: effectiveJdbcType?.let {
                        registry.javaClass
                            .getMethod("getTypeHandler", jdbcTypeClass)
                            .invoke(registry, it)
                    }
            }
        }
        val effectiveJavaType = when {
            mappingHandler != null -> mappingJavaType?.name
            runtimeValue != null -> runtimeValue.javaClass.name
            mappingJavaType != null -> mappingJavaType.name
            else -> Any::class.java.name
        }
        return MyBatisEffectiveMappingMetadata(
            javaTypeIdentity = effectiveJavaType,
            jdbcTypeIdentity = enumName(mappingJdbcType),
            effectiveJdbcTypeIdentity = enumName(effectiveJdbcType),
            typeHandlerIdentity = effectiveHandler?.javaClass?.name,
            parameterMode = enumName(mappingClass.getMethod("getMode").invoke(mapping)),
            numericScale = mappingClass.getMethod("getNumericScale").invoke(mapping) as? Int,
        )
    }

    private fun rawMappingMetadata(mapping: Any): MyBatisEffectiveMappingMetadata {
        val mappingClass = mapping.javaClass
        val mappingJdbcType = mappingClass.getMethod("getJdbcType").invoke(mapping)
        return MyBatisEffectiveMappingMetadata(
            javaTypeIdentity = (mappingClass.getMethod("getJavaType").invoke(mapping) as? Class<*>)?.name,
            jdbcTypeIdentity = enumName(mappingJdbcType),
            effectiveJdbcTypeIdentity = enumName(mappingJdbcType),
            typeHandlerIdentity = mappingClass.getMethod("getTypeHandler").invoke(mapping)?.javaClass?.name,
            parameterMode = enumName(mappingClass.getMethod("getMode").invoke(mapping)),
            numericScale = mappingClass.getMethod("getNumericScale").invoke(mapping) as? Int,
        )
    }

    private fun foreachLocalSnapshot(
        property: String,
        admittedForeachLocals: Map<String, InternalBindingKind>,
    ): MyBatisForeachLocalSnapshot? {
        if (admittedForeachLocals.isEmpty()) return null
        val root = PropertyTokenizer(property).name
        val kind = admittedForeachLocals[root] ?: return null
        return MyBatisForeachLocalSnapshot(root, kind)
    }

    private fun snapshotRuntimeValue(
        loader: URLClassLoader,
        configurationClass: Class<*>,
        configuration: Any,
        boundSqlClass: Class<*>,
        boundSql: Any,
        parameterMappingClass: Class<*>,
        mapping: Any,
        property: String,
        capturedValue: Boolean,
        additional: Boolean,
        parameterObject: Any?,
    ): MyBatisRuntimeValueSnapshot = try {
        val value = when {
            capturedValue -> parameterMappingClass.getMethod("getValue").invoke(mapping)
            additional -> boundSqlClass
                .getMethod("getAdditionalParameter", String::class.java)
                .invoke(boundSql, property)
            parameterObject == null -> null
            else -> {
                val typeHandlerRegistry = configurationClass
                    .getMethod("getTypeHandlerRegistry")
                    .invoke(configuration)
                val hasTypeHandler = typeHandlerRegistry.javaClass
                    .getMethod("hasTypeHandler", Type::class.java)
                    .invoke(typeHandlerRegistry, parameterObject.javaClass) as Boolean
                if (hasTypeHandler) {
                    parameterObject
                } else {
                    val metaObject = configurationClass
                        .getMethod("newMetaObject", Any::class.java)
                        .invoke(configuration, parameterObject)
                    metaObject.javaClass
                        .getMethod("getValue", String::class.java)
                        .invoke(metaObject, property)
                }
            }
        }

        when (val copied = copyAcrossLoader(value, loader)) {
            is CrossLoaderValue.Ready -> MyBatisRuntimeValueSnapshot.Ready(copied.value)
            is CrossLoaderValue.Unsupported -> MyBatisRuntimeValueSnapshot.Failed(
                bindingFailure = false,
                diagnosticType = copied.typeName,
            )
        }
    } catch (failure: Throwable) {
        rethrowFatal(failure)
        val chain = throwableChain(failure)
        MyBatisRuntimeValueSnapshot.Failed(
            bindingFailure = chain.any(::isBindingFailure),
            diagnosticType = diagnosticType(chain, failure),
        )
    }

    private fun jdkOwned(type: Class<*>): Boolean =
        type.classLoader == null || type.classLoader === platformLoader

    private fun copyAcrossLoader(value: Any?, loader: ClassLoader): CrossLoaderValue {
        if (value == null) return CrossLoaderValue.Ready(null)

        if (value is Map<*, *>) {
            val copy = linkedMapOf<Any?, Any?>()
            for ((key, item) in value) {
                val copiedKey = copyAcrossLoader(key, loader)
                if (copiedKey is CrossLoaderValue.Unsupported) return copiedKey
                val copiedValue = copyAcrossLoader(item, loader)
                if (copiedValue is CrossLoaderValue.Unsupported) return copiedValue
                copy[(copiedKey as CrossLoaderValue.Ready).value] =
                    (copiedValue as CrossLoaderValue.Ready).value
            }
            return CrossLoaderValue.Ready(copy)
        }

        if (value is List<*>) {
            val copy = ArrayList<Any?>(value.size)
            for (item in value) {
                val copied = copyAcrossLoader(item, loader)
                if (copied is CrossLoaderValue.Unsupported) return copied
                copy += (copied as CrossLoaderValue.Ready).value
            }
            return CrossLoaderValue.Ready(copy)
        }

        if (value.javaClass.isArray) {
            val componentType = value.javaClass.componentType
            if (!componentType.isPrimitive && !jdkOwned(componentType)) {
                return CrossLoaderValue.Unsupported(value.javaClass.name)
            }
            val size = ReflectArray.getLength(value)
            val copy = ReflectArray.newInstance(componentType, size)
            for (index in 0 until size) {
                val copied = copyAcrossLoader(ReflectArray.get(value, index), loader)
                if (copied is CrossLoaderValue.Unsupported) return copied
                try {
                    ReflectArray.set(copy, index, (copied as CrossLoaderValue.Ready).value)
                } catch (_: IllegalArgumentException) {
                    return CrossLoaderValue.Unsupported(value.javaClass.name)
                }
            }
            return CrossLoaderValue.Ready(copy)
        }

        val valueLoader = value.javaClass.classLoader
        return when {
            valueLoader === loader -> CrossLoaderValue.Unsupported(value.javaClass.name)
            valueLoader == null || valueLoader === platformLoader -> CrossLoaderValue.Ready(value)
            else -> CrossLoaderValue.Unsupported(value.javaClass.name)
        }
    }

    private fun enumName(value: Any?): String? = (value as? Enum<*>)?.name

    private fun isBindingFailure(failure: Throwable): Boolean =
        failure.javaClass.name in setOf(
            "org.apache.ibatis.binding.BindingException",
            "org.apache.ibatis.reflection.ReflectionException",
        )

    private fun throwableChain(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause }.toList()

    private fun diagnosticType(chain: List<Throwable>, fallback: Throwable): String =
        chain.lastOrNull()?.javaClass?.name ?: fallback.javaClass.name

    private fun rethrowFatal(failure: Throwable) {
        val fatal = throwableChain(failure).firstOrNull {
            it !is Exception || it is CancellationException
        }
        if (fatal != null) throw fatal
    }

    sealed interface Result {
        data class Ready(
            val boundSql: MyBatisBoundSqlSnapshot,
        ) : Result

        data class Failed(
            val failure: PreparationFailure,
        ) : Result
    }

    private sealed interface CrossLoaderValue {
        data class Ready(
            val value: Any?,
        ) : CrossLoaderValue

        data class Unsupported(
            val typeName: String,
        ) : CrossLoaderValue
    }
}
