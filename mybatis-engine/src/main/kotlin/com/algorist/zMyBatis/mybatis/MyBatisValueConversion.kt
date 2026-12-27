package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InputAlias
import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import java.lang.reflect.Array as ReflectArray
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Date as SqlDate
import java.sql.Time as SqlTime
import java.sql.Timestamp as SqlTimestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.AbstractMap
import java.util.ArrayDeque
import java.util.Date as UtilDate
import java.util.UUID

internal object MyBatisValueConversion {
    private const val ROW_BOUNDS_TYPE = "org.apache.ibatis.session.RowBounds"
    private const val RESULT_HANDLER_TYPE = "org.apache.ibatis.session.ResultHandler"
    private const val UNSUPPORTED_VALUE = "mybatis-binding-value-unsupported"
    private const val VALUE_OUT_OF_RANGE = "java-parameter-value-out-of-range"
    private const val VALUE_TYPE_MISMATCH = "java-parameter-value-type-mismatch"
    private const val VALUE_TOO_COMPLEX = "mybatis-binding-value-too-complex"
    private const val MAX_INPUT_DEPTH = 128
    private const val MAX_INPUT_NODES = 65_536
    private const val MAX_DECLARED_TYPE_LENGTH = 4_096
    private const val MAX_DECLARED_TYPE_DEPTH = 32

    fun resolveParameterType(parameterTypes: List<JavaTypeIdentity>): MyBatisParameterType? {
        val resolved = mutableListOf<Class<*>>()
        for (typeIdentity in parameterTypes) {
            if (isMyBatisSpecialParameter(typeIdentity)) continue
            resolved += resolveSafeJavaType(typeIdentity) ?: return null
        }
        return when (resolved.size) {
            0 -> MyBatisParameterType.None
            1 -> MyBatisParameterType.Single(resolved.single())
            else -> MyBatisParameterType.Multi
        }
    }

    internal const val SANDBOX_DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_dto_v1__"
    internal const val SANDBOX_NESTED_DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_nested_dto_v1__"
    internal const val SANDBOX_ENUM_ENVELOPE_MARKER = "__zmybatis_sandbox_enum_v1__"

    fun invocationRuntimeValue(
        value: InputValue,
        expectedType: com.algorist.zMyBatis.core.input.ExpectedInputType,
        tagDtoObjects: Boolean = false,
    ): RuntimeValueResult {
        if (!inputComplexityIsBounded(listOf(value))) {
            return RuntimeValueResult.Failed(
                PreparationFailure(
                    PreparationFailureKind.UNSUPPORTED_BINDING_VALUE,
                    VALUE_TOO_COMPLEX,
                ),
            )
        }

        if (expectedType.scalarType == InputScalarType.ENUM) {
            return when (value) {
                InputValue.NullValue -> RuntimeValueResult.Ready(null)
                is InputValue.Text -> {
                    val allowed = expectedType.enumConstants
                    if (allowed != null && value.value !in allowed) {
                        typeMismatch()
                    } else if (tagDtoObjects) {
                        // Pass a JDK-owned enum envelope across the sandbox boundary so
                        // SandboxEnumValue preserves enum type identity, declaration ordinal, and
                        // custom toString() state without loading application Enum classes.
                        val enumTypeName = expectedType.javaTypeIdentity?.value ?: "enum"
                        val ordinal = allowed?.indexOf(value.value) ?: -1
                        val fields = arrayListOf<Any?>(
                            enumTypeName,
                            value.value,
                            expectedType.enumOverridesToString,
                            ordinal,
                            expectedType.enumDefinesNamePropertyGetter,
                            expectedType.enumDefinesOrdinalPropertyGetter,
                        )
                        RuntimeValueResult.Ready(
                            AbstractMap.SimpleImmutableEntry(SANDBOX_ENUM_ENVELOPE_MARKER, fields),
                        )
                    } else {
                        RuntimeValueResult.Ready(value.value)
                    }
                }
                else -> typeMismatch()
            }
        }

        val tagDtoForThisParam = tagDtoObjects && expectedType.shape == InputShape.OBJECT
        return if (
            expectedType.shape in setOf(InputShape.LIST, InputShape.MAP, InputShape.ARRAY) &&
            expectedType.javaTypeIdentity != null
        ) {
            toTypedStructuredRuntimeValue(value, expectedType.javaTypeIdentity, tagDtoForThisParam)
        } else {
            toRuntimeValue(value, expectedType.javaTypeIdentity, tagDtoForThisParam)
        }
    }

    fun toCoreValue(
        value: Any?,
        requirement: InputRequirement?,
        property: String,
        alias: InputAlias?,
    ): InputValue? {
        if (value == null) return InputValue.NullValue
        return when (value) {
            is String -> InputValue.Text(value)
            is Char -> InputValue.Text(value.toString())
            is Boolean -> InputValue.BooleanValue(value)
            is BigInteger -> InputValue.IntegerValue(value)
            is Byte -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
            is Short -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
            is Int -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
            is Long -> InputValue.IntegerValue(BigInteger.valueOf(value))
            is BigDecimal -> InputValue.DecimalValue(value)
            is Float -> if (value.isFinite()) {
                InputValue.DecimalValue(BigDecimal(value.toString()))
            } else {
                null
            }
            is Double -> if (value.isFinite()) {
                InputValue.DecimalValue(BigDecimal(value.toString()))
            } else {
                null
            }
            is LocalDate -> InputValue.DateValue(value)
            is LocalTime -> InputValue.TimeValue(value)
            is LocalDateTime -> InputValue.DateTimeValue(value)
            is Instant -> InputValue.InstantValue(value)
            is OffsetDateTime -> InputValue.OffsetDateTimeValue(value)
            is SqlDate -> InputValue.DateValue(value.toLocalDate())
            is SqlTime -> InputValue.TimeValue(value.toLocalTime())
            is SqlTimestamp -> InputValue.DateTimeValue(value.toLocalDateTime())
            is UtilDate -> InputValue.InstantValue(value.toInstant())
            is UUID -> InputValue.UuidValue(value)
            is Map<*, *> -> {
                val entries = linkedMapOf<String, InputValue>()
                for ((key, item) in value) {
                    if (key !is String) return null
                    entries[key] = toCoreValue(item, null, property, null) ?: return null
                }
                if (
                    requirement?.expectedType?.shape == InputShape.OBJECT &&
                    alias != null &&
                    property == alias.name
                ) {
                    InputValue.ObjectValue(entries)
                } else {
                    InputValue.MapValue(entries)
                }
            }
            is List<*> -> {
                val elements = mutableListOf<InputValue>()
                for (item in value) {
                    elements += toCoreValue(item, null, property, null) ?: return null
                }
                InputValue.ListValue(elements)
            }
            else -> {
                if (!value.javaClass.isArray) return null
                val elements = mutableListOf<InputValue>()
                for (index in 0 until ReflectArray.getLength(value)) {
                    elements += toCoreValue(ReflectArray.get(value, index), null, property, null) ?: return null
                }
                InputValue.ArrayValue(elements)
            }
        }
    }

    private fun inputComplexityIsBounded(values: Collection<InputValue>): Boolean {
        val pending = ArrayDeque<Pair<InputValue, Int>>()
        values.forEach { pending.addLast(it to 0) }
        var visitedNodes = 0

        while (pending.isNotEmpty()) {
            if (++visitedNodes > MAX_INPUT_NODES) return false
            val (value, depth) = pending.removeLast()
            if (depth > MAX_INPUT_DEPTH) return false

            when (value) {
                is InputValue.ObjectValue -> value.entries.values.forEach { pending.addLast(it to depth + 1) }
                is InputValue.MapValue -> value.entries.values.forEach { pending.addLast(it to depth + 1) }
                is InputValue.ListValue -> value.elements.forEach { pending.addLast(it to depth + 1) }
                is InputValue.ArrayValue -> value.elements.forEach { pending.addLast(it to depth + 1) }
                InputValue.NullValue,
                is InputValue.Text,
                is InputValue.RawText,
                is InputValue.BooleanValue,
                is InputValue.IntegerValue,
                is InputValue.DecimalValue,
                is InputValue.DateValue,
                is InputValue.TimeValue,
                is InputValue.DateTimeValue,
                is InputValue.InstantValue,
                is InputValue.OffsetDateTimeValue,
                is InputValue.UuidValue,
                -> Unit
            }
        }
        return true
    }

    private fun isMyBatisSpecialParameter(typeIdentity: JavaTypeIdentity): Boolean =
        typeIdentity.value.substringBefore('<').trim() in setOf(ROW_BOUNDS_TYPE, RESULT_HANDLER_TYPE)

    internal fun resolveSafeJavaType(typeIdentity: JavaTypeIdentity): Class<*>? {
        val canonical = typeIdentity.value.trim()
        if (canonical.endsWith("[]")) {
            val component = resolveSafeJavaType(JavaTypeIdentity(canonical.removeSuffix("[]"))) ?: return null
            return ReflectArray.newInstance(component, 0).javaClass
        }
        return when (canonical.substringBefore('<').trim()) {
            "boolean" -> Boolean::class.javaPrimitiveType
            "byte" -> Byte::class.javaPrimitiveType
            "short" -> Short::class.javaPrimitiveType
            "int" -> Int::class.javaPrimitiveType
            "long" -> Long::class.javaPrimitiveType
            "float" -> Float::class.javaPrimitiveType
            "double" -> Double::class.javaPrimitiveType
            "char" -> Char::class.javaPrimitiveType
            "java.lang.Boolean" -> Boolean::class.javaObjectType
            "java.lang.Byte" -> Byte::class.javaObjectType
            "java.lang.Short" -> Short::class.javaObjectType
            "java.lang.Integer" -> Int::class.javaObjectType
            "java.lang.Long" -> Long::class.javaObjectType
            "java.lang.Float" -> Float::class.javaObjectType
            "java.lang.Double" -> Double::class.javaObjectType
            "java.lang.Character" -> Char::class.javaObjectType
            "java.lang.String" -> String::class.java
            "java.math.BigInteger" -> BigInteger::class.java
            "java.math.BigDecimal" -> BigDecimal::class.java
            "java.util.UUID" -> UUID::class.java
            "java.time.LocalDate" -> LocalDate::class.java
            "java.time.LocalTime" -> LocalTime::class.java
            "java.time.LocalDateTime" -> LocalDateTime::class.java
            "java.time.Instant" -> Instant::class.java
            "java.time.OffsetDateTime" -> OffsetDateTime::class.java
            "java.sql.Date" -> SqlDate::class.java
            "java.sql.Time" -> SqlTime::class.java
            "java.sql.Timestamp" -> SqlTimestamp::class.java
            "java.util.Date" -> UtilDate::class.java
            "java.util.List" -> List::class.java
            "java.util.Collection" -> Collection::class.java
            "java.util.Map" -> Map::class.java
            else -> null
        }
    }

    internal fun toRuntimeValue(
        value: InputValue,
        declaredType: JavaTypeIdentity?,
        tagDtoObjects: Boolean = false,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        val typeName = declaredType?.value?.trim().orEmpty()
        val rawTypeName = typeName.substringBefore('<').trim()

        return when (value) {
            InputValue.NullValue -> RuntimeValueResult.Ready(null)
            is InputValue.Text -> when (rawTypeName) {
                "java.lang.String", "String" -> RuntimeValueResult.Ready(value.value)
                "char", "java.lang.Character" ->
                    if (value.value.length == 1) RuntimeValueResult.Ready(value.value[0]) else typeMismatch()
                else -> typeMismatch()
            }
            is InputValue.RawText -> if (rawTypeName == "java.lang.String" || rawTypeName == "String") {
                RuntimeValueResult.Ready(value.value)
            } else {
                typeMismatch()
            }
            is InputValue.BooleanValue -> when (rawTypeName) {
                "boolean", "java.lang.Boolean" -> RuntimeValueResult.Ready(value.value)
                else -> typeMismatch()
            }
            is InputValue.IntegerValue -> integerRuntimeValue(value.value, rawTypeName)
            is InputValue.DecimalValue -> decimalRuntimeValue(value.value, rawTypeName)
            is InputValue.DateValue -> when (rawTypeName) {
                "java.time.LocalDate" -> RuntimeValueResult.Ready(value.value)
                "java.sql.Date" -> try {
                    val converted = SqlDate.valueOf(value.value)
                    if (converted.toLocalDate() != value.value) outOfRange() else RuntimeValueResult.Ready(converted)
                } catch (_: IllegalArgumentException) {
                    outOfRange()
                }
                else -> typeMismatch()
            }
            is InputValue.TimeValue -> when (rawTypeName) {
                "java.time.LocalTime" -> RuntimeValueResult.Ready(value.value)
                "java.sql.Time" -> try {
                    val converted = SqlTime.valueOf(value.value)
                    if (converted.toLocalTime() != value.value) outOfRange() else RuntimeValueResult.Ready(converted)
                } catch (_: IllegalArgumentException) {
                    outOfRange()
                }
                else -> typeMismatch()
            }
            is InputValue.DateTimeValue -> when (rawTypeName) {
                "java.time.LocalDateTime" -> RuntimeValueResult.Ready(value.value)
                "java.sql.Timestamp" -> try {
                    val converted = SqlTimestamp.valueOf(value.value)
                    if (converted.toLocalDateTime() != value.value) outOfRange() else RuntimeValueResult.Ready(converted)
                } catch (_: IllegalArgumentException) {
                    outOfRange()
                }
                else -> typeMismatch()
            }
            is InputValue.InstantValue -> when (rawTypeName) {
                "java.time.Instant" -> RuntimeValueResult.Ready(value.value)
                "java.util.Date" -> try {
                    val converted = UtilDate.from(value.value)
                    if (converted.toInstant() != value.value) outOfRange() else RuntimeValueResult.Ready(converted)
                } catch (_: IllegalArgumentException) {
                    outOfRange()
                } catch (_: ArithmeticException) {
                    outOfRange()
                }
                else -> typeMismatch()
            }
            is InputValue.OffsetDateTimeValue -> when (rawTypeName) {
                "java.time.OffsetDateTime" -> RuntimeValueResult.Ready(value.value)
                else -> typeMismatch()
            }
            is InputValue.UuidValue -> when (rawTypeName) {
                "java.util.UUID" -> RuntimeValueResult.Ready(value.value)
                else -> typeMismatch()
            }
            is InputValue.ObjectValue -> {
                val map = value.entries.mapValuesTo(linkedMapOf()) {
                    toUntypedRuntimeValue(it.value, tagNestedDtoObjects = tagDtoObjects)
                }
                RuntimeValueResult.Ready(
                    if (tagDtoObjects) AbstractMap.SimpleImmutableEntry(SANDBOX_DTO_ENVELOPE_MARKER, map) else map,
                )
            }
            is InputValue.MapValue -> RuntimeValueResult.Ready(
                value.entries.mapValuesTo(linkedMapOf()) {
                    toUntypedRuntimeValue(it.value, tagNestedDtoObjects = false)
                },
            )
            is InputValue.ListValue -> RuntimeValueResult.Ready(
                value.elements.mapTo(ArrayList(value.elements.size)) {
                    toUntypedRuntimeValue(it, tagNestedDtoObjects = tagDtoObjects)
                },
            )
            is InputValue.ArrayValue -> arrayRuntimeValue(value, rawTypeName, tagDtoObjects)
        }
    }

    private fun toTypedStructuredRuntimeValue(
        value: InputValue,
        declaredType: JavaTypeIdentity?,
        tagDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        val descriptor = declaredType
            ?.takeIf { it.value.length <= MAX_DECLARED_TYPE_LENGTH }
            ?.let { parseDeclaredType(it.value, depth = 0) }
            ?: return unsupportedValue()
        return toTypedRuntimeValue(value, descriptor, tagDtoObjects)
    }

    private fun toTypedRuntimeValue(
        value: InputValue,
        descriptor: DeclaredType,
        tagDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        return when (descriptor) {
            is DeclaredType.Simple -> {
                if (descriptor.name in setOf("java.lang.Object", "Object")) {
                    RuntimeValueResult.Ready(toUntypedRuntimeValue(value, tagDtoObjects))
                } else {
                    val canonicalType = JavaTypeIdentity(descriptor.name)
                    if (
                        descriptor.name in setOf("java.util.List", "java.util.Collection", "java.util.Map") ||
                        resolveSafeJavaType(canonicalType) == null
                    ) {
                        unsupportedValue()
                    } else {
                        toRuntimeValue(value, canonicalType, tagDtoObjects)
                    }
                }
            }
            is DeclaredType.Parameterized -> when (descriptor.rawType) {
                "java.util.List", "java.util.Collection" -> {
                    if (descriptor.arguments.size != 1 || value !is InputValue.ListValue) {
                        typeMismatch()
                    } else {
                        val converted = ArrayList<Any?>(value.elements.size)
                        for (element in value.elements) {
                            when (val item = toTypedRuntimeValue(element, descriptor.arguments.single(), tagDtoObjects)) {
                                is RuntimeValueResult.Ready -> converted += item.value
                                is RuntimeValueResult.Failed -> return item
                            }
                        }
                        RuntimeValueResult.Ready(converted)
                    }
                }
                "java.util.Map" -> {
                    if (
                        descriptor.arguments.size != 2 ||
                        descriptor.arguments.first() !is DeclaredType.Simple ||
                        (descriptor.arguments.first() as DeclaredType.Simple).name !in
                        setOf("java.lang.String", "String") ||
                        value !is InputValue.MapValue
                    ) {
                        typeMismatch()
                    } else {
                        val valueType = descriptor.arguments[1]
                        val converted = linkedMapOf<String, Any?>()
                        for ((key, entryValue) in value.entries) {
                            when (val item = toTypedRuntimeValue(entryValue, valueType, tagDtoObjects)) {
                                is RuntimeValueResult.Ready -> converted[key] = item.value
                                is RuntimeValueResult.Failed -> return item
                            }
                        }
                        RuntimeValueResult.Ready(converted)
                    }
                }
                else -> unsupportedValue()
            }
            is DeclaredType.ArrayType -> {
                if (value !is InputValue.ArrayValue) return typeMismatch()
                val componentClass = runtimeClass(descriptor.component) ?: return unsupportedValue()
                val target = ReflectArray.newInstance(componentClass, value.elements.size)
                for ((index, element) in value.elements.withIndex()) {
                    when (val converted = toTypedRuntimeValue(element, descriptor.component, tagDtoObjects)) {
                        is RuntimeValueResult.Ready -> try {
                            ReflectArray.set(target, index, converted.value)
                        } catch (_: IllegalArgumentException) {
                            return typeMismatch()
                        }
                        is RuntimeValueResult.Failed -> return converted
                    }
                }
                RuntimeValueResult.Ready(target)
            }
        }
    }

    private fun runtimeClass(descriptor: DeclaredType): Class<*>? = when (descriptor) {
        is DeclaredType.Simple -> resolveSafeJavaType(JavaTypeIdentity(descriptor.name))
        is DeclaredType.Parameterized -> resolveSafeJavaType(JavaTypeIdentity(descriptor.rawType))
        is DeclaredType.ArrayType -> runtimeClass(descriptor.component)?.let { ReflectArray.newInstance(it, 0).javaClass }
    }

    private fun parseDeclaredType(text: String, depth: Int): DeclaredType? {
        if (depth > MAX_DECLARED_TYPE_DEPTH) return null
        val canonical = text.trim()
        if (canonical.isEmpty()) return null
        if (canonical.endsWith("[]")) {
            val component = parseDeclaredType(canonical.removeSuffix("[]"), depth + 1) ?: return null
            return DeclaredType.ArrayType(component)
        }

        val genericStart = canonical.indexOf('<')
        if (genericStart < 0) {
            if (canonical.any { it == '>' || it == ',' || it.isWhitespace() }) return null
            return DeclaredType.Simple(canonical)
        }
        if (!canonical.endsWith('>')) return null
        val rawType = canonical.substring(0, genericStart).trim()
        if (rawType.isEmpty() || rawType.any { it == '<' || it == '>' || it == ',' || it.isWhitespace() }) return null
        val argumentsText = canonical.substring(genericStart + 1, canonical.length - 1)
        val argumentTexts = splitTopLevelArguments(argumentsText) ?: return null
        val arguments = argumentTexts.map { parseDeclaredType(it, depth + 1) ?: return null }
        return DeclaredType.Parameterized(rawType, arguments)
    }

    private fun splitTopLevelArguments(text: String): List<String>? {
        if (text.isBlank()) return null
        val arguments = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (index in text.indices) {
            when (text[index]) {
                '<' -> depth++
                '>' -> {
                    depth--
                    if (depth < 0) return null
                }
                ',' -> if (depth == 0) {
                    val argument = text.substring(start, index).trim()
                    if (argument.isEmpty()) return null
                    arguments += argument
                    start = index + 1
                }
            }
        }
        if (depth != 0) return null
        val last = text.substring(start).trim()
        if (last.isEmpty()) return null
        arguments += last
        return arguments
    }

    private fun integerRuntimeValue(value: BigInteger, rawTypeName: String): RuntimeValueResult = try {
        when (rawTypeName) {
            "byte", "java.lang.Byte" -> RuntimeValueResult.Ready(value.byteValueExact())
            "short", "java.lang.Short" -> RuntimeValueResult.Ready(value.shortValueExact())
            "int", "java.lang.Integer" -> RuntimeValueResult.Ready(value.intValueExact())
            "long", "java.lang.Long" -> RuntimeValueResult.Ready(value.longValueExact())
            "java.math.BigInteger" -> RuntimeValueResult.Ready(value)
            else -> typeMismatch()
        }
    } catch (_: ArithmeticException) {
        outOfRange()
    }

    private fun decimalRuntimeValue(value: BigDecimal, rawTypeName: String): RuntimeValueResult = when (rawTypeName) {
        "float", "java.lang.Float" -> {
            val converted = value.toFloat()
            if (converted.isFinite()) RuntimeValueResult.Ready(converted) else outOfRange()
        }
        "double", "java.lang.Double" -> {
            val converted = value.toDouble()
            if (converted.isFinite()) RuntimeValueResult.Ready(converted) else outOfRange()
        }
        "java.math.BigDecimal" -> RuntimeValueResult.Ready(value)
        else -> typeMismatch()
    }

    private fun arrayRuntimeValue(
        value: InputValue.ArrayValue,
        rawTypeName: String,
        tagDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (!rawTypeName.endsWith("[]")) return typeMismatch()
        val componentIdentity = JavaTypeIdentity(rawTypeName.removeSuffix("[]"))
        val componentClass = resolveSafeJavaType(componentIdentity)
            ?: return RuntimeValueResult.Failed(
                PreparationFailure(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, UNSUPPORTED_VALUE),
            )
        val target = ReflectArray.newInstance(componentClass, value.elements.size)
        for ((index, element) in value.elements.withIndex()) {
            val converted = toRuntimeValue(element, componentIdentity, tagDtoObjects)
            if (converted is RuntimeValueResult.Failed) return converted
            try {
                ReflectArray.set(target, index, (converted as RuntimeValueResult.Ready).value)
            } catch (_: IllegalArgumentException) {
                return typeMismatch()
            }
        }
        return RuntimeValueResult.Ready(target)
    }

    private fun toUntypedRuntimeValue(
        value: InputValue,
        tagNestedDtoObjects: Boolean = false,
    ): Any? = when (value) {
        InputValue.NullValue -> null
        is InputValue.Text -> value.value
        is InputValue.RawText -> value.value
        is InputValue.BooleanValue -> value.value
        is InputValue.IntegerValue -> value.value
        is InputValue.DecimalValue -> value.value
        is InputValue.DateValue -> value.value
        is InputValue.TimeValue -> value.value
        is InputValue.DateTimeValue -> value.value
        is InputValue.InstantValue -> value.value
        is InputValue.OffsetDateTimeValue -> value.value
        is InputValue.UuidValue -> value.value
        is InputValue.ObjectValue -> {
            val map = value.entries.mapValuesTo(linkedMapOf()) {
                toUntypedRuntimeValue(it.value, tagNestedDtoObjects)
            }
            if (tagNestedDtoObjects) {
                AbstractMap.SimpleImmutableEntry(SANDBOX_NESTED_DTO_ENVELOPE_MARKER, map)
            } else {
                map
            }
        }
        is InputValue.MapValue -> value.entries.mapValuesTo(linkedMapOf()) {
            toUntypedRuntimeValue(it.value, tagNestedDtoObjects = false)
        }
        is InputValue.ListValue -> value.elements.mapTo(ArrayList(value.elements.size)) {
            toUntypedRuntimeValue(it, tagNestedDtoObjects)
        }
        is InputValue.ArrayValue -> value.elements.map {
            toUntypedRuntimeValue(it, tagNestedDtoObjects)
        }.toTypedArray()
    }

    private fun typeMismatch() = RuntimeValueResult.Failed(
        PreparationFailure(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, VALUE_TYPE_MISMATCH),
    )

    private fun outOfRange() = RuntimeValueResult.Failed(
        PreparationFailure(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, VALUE_OUT_OF_RANGE),
    )

    private fun unsupportedValue() = RuntimeValueResult.Failed(
        PreparationFailure(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, UNSUPPORTED_VALUE),
    )

    private sealed interface DeclaredType {
        data class Simple(
            val name: String,
        ) : DeclaredType

        data class Parameterized(
            val rawType: String,
            val arguments: List<DeclaredType>,
        ) : DeclaredType

        data class ArrayType(
            val component: DeclaredType,
        ) : DeclaredType
    }

    sealed interface RuntimeValueResult {
        data class Ready(
            val value: Any?,
        ) : RuntimeValueResult

        data class Failed(
            val failure: PreparationFailure,
        ) : RuntimeValueResult
    }
}
