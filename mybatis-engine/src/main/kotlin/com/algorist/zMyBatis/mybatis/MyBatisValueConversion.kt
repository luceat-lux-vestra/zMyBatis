package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ExpectedInputType
import com.algorist.zMyBatis.core.input.InputAlias
import com.algorist.zMyBatis.core.input.InputCodec
import com.algorist.zMyBatis.core.input.InputDecodeResult
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputNullability
import com.algorist.zMyBatis.core.input.InputRequirement
import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.JavaParameterTypeContract
import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.source.JavaDtoProperties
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
    private const val JAVA_LANG_STRING = "java.lang.String"
    private const val SHORT_STRING = "String"
    private const val JAVA_UTIL_LIST = "java.util.List"
    private const val JAVA_UTIL_COLLECTION = "java.util.Collection"

    private val SAFE_JAVA_TYPES: Map<String, Class<*>> = mapOf(
        "boolean" to Boolean::class.javaPrimitiveType!!,
        "byte" to Byte::class.javaPrimitiveType!!,
        "short" to Short::class.javaPrimitiveType!!,
        "int" to Int::class.javaPrimitiveType!!,
        "long" to Long::class.javaPrimitiveType!!,
        "float" to Float::class.javaPrimitiveType!!,
        "double" to Double::class.javaPrimitiveType!!,
        "char" to Char::class.javaPrimitiveType!!,
        "java.lang.Boolean" to Boolean::class.javaObjectType,
        "java.lang.Byte" to Byte::class.javaObjectType,
        "java.lang.Short" to Short::class.javaObjectType,
        "java.lang.Integer" to Int::class.javaObjectType,
        "java.lang.Long" to Long::class.javaObjectType,
        "java.lang.Float" to Float::class.javaObjectType,
        "java.lang.Double" to Double::class.javaObjectType,
        "java.lang.Character" to Char::class.javaObjectType,
        JAVA_LANG_STRING to String::class.java,
        "java.math.BigInteger" to BigInteger::class.java,
        "java.math.BigDecimal" to BigDecimal::class.java,
        "java.util.UUID" to UUID::class.java,
        "java.time.LocalDate" to LocalDate::class.java,
        "java.time.LocalTime" to LocalTime::class.java,
        "java.time.LocalDateTime" to LocalDateTime::class.java,
        "java.time.Instant" to Instant::class.java,
        "java.time.OffsetDateTime" to OffsetDateTime::class.java,
        "java.sql.Date" to SqlDate::class.java,
        "java.sql.Time" to SqlTime::class.java,
        "java.sql.Timestamp" to SqlTimestamp::class.java,
        "java.util.Date" to UtilDate::class.java,
        JAVA_UTIL_LIST to List::class.java,
        JAVA_UTIL_COLLECTION to Collection::class.java,
    )

    // A single-element JVM array supplies the correctly boxed zero for each primitive.
    private val primitiveDefaults = SAFE_JAVA_TYPES.filterValues { it.isPrimitive }
        .mapValues { (_, type) -> ReflectArray.get(ReflectArray.newInstance(type, 1), 0) }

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
    internal const val SANDBOX_AMBIGUOUS_DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_nested_dto_v1__"
    internal const val SANDBOX_UNTYPED_DTO_ENVELOPE_MARKER = "__zmybatis_sandbox_untyped_dto_v1__"
    internal const val SANDBOX_ENUM_ENVELOPE_MARKER = "__zmybatis_sandbox_enum_v2__"

    fun invocationRuntimeValue(
        value: InputValue,
        expectedType: ExpectedInputType,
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
            return enumRuntimeValue(value, expectedType, tagDtoObjects)
        }

        val declaredType = expectedType.javaTypeIdentity?.declarationName
        if (declaredType != null && (expectedType.shape == InputShape.SCALAR || expectedType.shape == InputShape.TEMPORAL)) {
            // Nested DTO properties have not passed the top-level input shape check.
            return typedScalar(value, declaredType, tagDtoObjects)
        }

        val tagDtoForThisParam = tagDtoObjects && expectedType.shape == InputShape.OBJECT
        // Neither an XML-only type hint nor Object distinguishes a bean from a Map.
        if (tagDtoForThisParam && value is InputValue.ObjectValue) {
            if (declaredType == null) {
                val map = untypedEntries(value.entries, tagNestedDtoObjects = true)
                return RuntimeValueResult.Ready(
                    AbstractMap.SimpleImmutableEntry(SANDBOX_UNTYPED_DTO_ENVELOPE_MARKER, map),
                )
            }
            if (isObjectType(declaredType)) {
                return RuntimeValueResult.Ready(toUntypedRuntimeValue(value, tagNestedDtoObjects = true))
            }
        }
        return if (
            expectedType.shape in setOf(InputShape.LIST, InputShape.MAP, InputShape.ARRAY) &&
            expectedType.javaTypeIdentity != null
        ) {
            toTypedStructuredRuntimeValue(value, expectedType.javaTypeIdentity, tagDtoObjects)
        } else {
            toRuntimeValue(value, expectedType.javaTypeIdentity, tagDtoForThisParam)
        }
    }

    // Convert before OGNL runs so aliases and foreach locals see the declared runtime type too.
    fun dtoRuntimeValue(
        value: InputValue.ObjectValue,
        properties: JavaDtoProperties,
        requirement: InputRequirement,
    ): RuntimeValueResult {
        if (!inputComplexityIsBounded(listOf(value))) {
            return RuntimeValueResult.Failed(PreparationFailure(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, VALUE_TOO_COMPLEX))
        }
        val converted = linkedMapOf<String, Any?>()
        for ((name, entry) in value.entries) {
            val type = properties.types[name] ?: return unsupportedValue()
            when (val result = dtoPropertyRuntimeValue(entry, type, requirement)) {
                is RuntimeValueResult.Ready -> converted[name] = result.value
                is RuntimeValueResult.Failed -> return result
            }
        }
        for ((name, type) in properties.types) {
            if (name in converted) continue
            // Unproven omitted properties (computed getters, initialized fields, or classes
            // with constructors/initializers) remain absent and fail closed if read.
            if (name in properties.defaultFields) {
                converted[name] = primitiveDefaults[type.declarationName]
            }
        }
        return RuntimeValueResult.Ready(AbstractMap.SimpleImmutableEntry(SANDBOX_DTO_ENVELOPE_MARKER, converted))
    }

    private fun dtoPropertyRuntimeValue(
        entry: InputValue,
        type: JavaTypeIdentity,
        requirement: InputRequirement,
    ): RuntimeValueResult {
        val expected = JavaParameterTypeContract.expectedType(type, InputKind.BOUND)
        // A null reference needs no class or enum metadata for an OGNL null check.
        // Active null bindings still lack a proven handler for the declared property.
        if (entry == InputValue.NullValue) {
            return if (expected.nullability == InputNullability.NON_NULL) typeMismatch() else RuntimeValueResult.Ready(null)
        }
        if (expected.shape == InputShape.OBJECT) {
            // Only an explicit java.lang.Object permits an untyped value. Application
            // beans and enums without captured constants cannot be inferred from JSON.
            if (!isObjectType(type.declarationName)) return unsupportedValue()
            return RuntimeValueResult.Ready(toUntypedRuntimeValue(entry, tagNestedDtoObjects = true))
        }
        val input = when {
            entry is InputValue.Text && (expected.shape == InputShape.TEMPORAL || expected.scalarType == InputScalarType.UUID) -> {
                val field = requirement.copy(kind = InputKind.BOUND, expectedType = expected)
                (InputCodec.decode(entry.value, field) as? InputDecodeResult.Success)?.value ?: return typeMismatch()
            }
            entry is InputValue.ArrayValue && expected.shape == InputShape.LIST -> InputValue.ListValue(entry.elements)
            else -> entry
        }
        return invocationRuntimeValue(input, expected, tagDtoObjects = true)
    }

    private fun enumRuntimeValue(
        value: InputValue,
        expectedType: ExpectedInputType,
        sandboxed: Boolean,
    ): RuntimeValueResult {
        if (value == InputValue.NullValue) return RuntimeValueResult.Ready(null)
        if (value !is InputValue.Text) return typeMismatch()

        val constants = expectedType.enumConstants
        val ordinal = constants?.indexOf(value.value) ?: -1
        if (constants != null && ordinal < 0) return typeMismatch()
        if (!sandboxed) return RuntimeValueResult.Ready(value.value)

        // SandboxEnumValue reads these JDK-owned fields in order without loading the application enum.
        val fields = arrayListOf<Any?>(
            expectedType.javaTypeIdentity?.value ?: "enum",
            value.value,
            expectedType.enumOverridesToString,
            ordinal,
            ArrayList(expectedType.enumPropertyNames),
        )
        return RuntimeValueResult.Ready(AbstractMap.SimpleImmutableEntry(SANDBOX_ENUM_ENVELOPE_MARKER, fields))
    }

    fun toCoreValue(
        value: Any?,
        requirement: InputRequirement?,
        property: String,
        alias: InputAlias?,
    ): InputValue? = when (value) {
        null -> InputValue.NullValue
        is String -> InputValue.Text(value)
        is Char -> InputValue.Text(value.toString())
        is Boolean -> InputValue.BooleanValue(value)
        is Number -> numberToCoreValue(value)
        is LocalDate, is LocalTime, is LocalDateTime, is Instant, is OffsetDateTime,
        is SqlDate, is SqlTime, is SqlTimestamp, is UtilDate,
        -> temporalToCoreValue(value)
        is UUID -> InputValue.UuidValue(value)
        is Map<*, *> -> mapToCoreValue(value, requirement, property, alias)
        is List<*> -> listToCoreValue(value, property)
        else -> arrayToCoreValue(value, property)
    }

    // BigDecimal cannot preserve the sign of negative zero, including a value
    // produced by a dynamic expression rather than the caller's input.
    private fun Double.canCaptureDecimal(): Boolean = isFinite() && toBits() != (-0.0).toBits()

    private fun numberToCoreValue(value: Number): InputValue? = when (value) {
        is BigInteger -> InputValue.IntegerValue(value)
        is Byte -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
        is Short -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
        is Int -> InputValue.IntegerValue(BigInteger.valueOf(value.toLong()))
        is Long -> InputValue.IntegerValue(BigInteger.valueOf(value))
        is BigDecimal -> InputValue.DecimalValue(value)
        is Float -> if (value.toDouble().canCaptureDecimal()) InputValue.DecimalValue(BigDecimal(value.toString())) else null
        is Double -> if (value.canCaptureDecimal()) InputValue.DecimalValue(BigDecimal(value.toString())) else null
        else -> null
    }

    private fun temporalToCoreValue(value: Any): InputValue? = when (value) {
        is LocalDate -> InputValue.DateValue(value)
        is LocalTime -> InputValue.TimeValue(value)
        is LocalDateTime -> InputValue.DateTimeValue(value)
        is Instant -> InputValue.InstantValue(value)
        is OffsetDateTime -> InputValue.OffsetDateTimeValue(value)
        is SqlDate -> InputValue.DateValue(value.toLocalDate())
        is SqlTime -> InputValue.TimeValue(value.toLocalTime())
        is SqlTimestamp -> InputValue.DateTimeValue(value.toLocalDateTime())
        is UtilDate -> InputValue.InstantValue(value.toInstant())
        else -> null
    }

    private fun mapToCoreValue(
        value: Map<*, *>,
        requirement: InputRequirement?,
        property: String,
        alias: InputAlias?,
    ): InputValue? {
        val entries = linkedMapOf<String, InputValue>()
        for ((key, item) in value) {
            if (key !is String) return null
            entries[key] = toCoreValue(item, null, property, null) ?: return null
        }
        val isObjectAlias = requirement?.expectedType?.shape == InputShape.OBJECT &&
            alias != null &&
            property == alias.name
        return if (isObjectAlias) InputValue.ObjectValue(entries) else InputValue.MapValue(entries)
    }

    private fun listToCoreValue(value: List<*>, property: String): InputValue? {
        val elements = ArrayList<InputValue>(value.size)
        for (item in value) {
            elements += toCoreValue(item, null, property, null) ?: return null
        }
        return InputValue.ListValue(elements)
    }

    private fun arrayToCoreValue(value: Any, property: String): InputValue? {
        if (!value.javaClass.isArray) return null
        val length = ReflectArray.getLength(value)
        val elements = ArrayList<InputValue>(length)
        for (index in 0 until length) {
            elements += toCoreValue(ReflectArray.get(value, index), null, property, null) ?: return null
        }
        return InputValue.ArrayValue(elements)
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
        val canonical = typeIdentity.declarationName
        if (canonical.endsWith("[]")) {
            val component = resolveSafeJavaType(JavaTypeIdentity(canonical.removeSuffix("[]"))) ?: return null
            return ReflectArray.newInstance(component, 0).javaClass
        }
        val rawType = canonical.substringBefore('<').trim()
        return if (JavaParameterTypeContract.isSupportedMap(rawType)) Map::class.java else SAFE_JAVA_TYPES[rawType]
    }

    internal fun toRuntimeValue(
        value: InputValue,
        declaredType: JavaTypeIdentity?,
        tagDtoObjects: Boolean = false,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        val rawTypeName = declaredType?.declarationName.orEmpty().substringBefore('<').trim()
        return when (value) {
            InputValue.NullValue -> RuntimeValueResult.Ready(null)
            is InputValue.Text -> textRuntimeValue(value.value, rawTypeName)
            is InputValue.RawText -> stringOnlyRuntimeValue(value.value, rawTypeName)
            is InputValue.BooleanValue -> booleanRuntimeValue(value.value, rawTypeName)
            is InputValue.IntegerValue -> integerRuntimeValue(value.value, rawTypeName, value.negativeZero)
            is InputValue.DecimalValue -> decimalRuntimeValue(value.value, rawTypeName, value.negativeZero)
            is InputValue.DateValue,
            is InputValue.TimeValue,
            is InputValue.DateTimeValue,
            is InputValue.InstantValue,
            is InputValue.OffsetDateTimeValue,
            -> temporalRuntimeValue(value, rawTypeName)
            is InputValue.UuidValue -> uuidRuntimeValue(value.value, rawTypeName)
            is InputValue.ObjectValue,
            is InputValue.MapValue,
            is InputValue.ListValue,
            is InputValue.ArrayValue,
            -> structuredRuntimeValue(value, rawTypeName, tagDtoObjects)
        }
    }

    private fun textRuntimeValue(text: String, rawTypeName: String): RuntimeValueResult = when (rawTypeName) {
        JAVA_LANG_STRING, SHORT_STRING -> RuntimeValueResult.Ready(text)
        "char", "java.lang.Character" -> if (text.length == 1) RuntimeValueResult.Ready(text[0]) else typeMismatch()
        else -> typeMismatch()
    }

    private fun stringOnlyRuntimeValue(text: String, rawTypeName: String): RuntimeValueResult =
        if (rawTypeName == JAVA_LANG_STRING || rawTypeName == SHORT_STRING) {
            RuntimeValueResult.Ready(text)
        } else {
            typeMismatch()
        }

    private fun booleanRuntimeValue(flag: Boolean, rawTypeName: String): RuntimeValueResult =
        if (rawTypeName == "boolean" || rawTypeName == "java.lang.Boolean") {
            RuntimeValueResult.Ready(flag)
        } else {
            typeMismatch()
        }

    private fun uuidRuntimeValue(uuid: UUID, rawTypeName: String): RuntimeValueResult =
        if (rawTypeName == "java.util.UUID") RuntimeValueResult.Ready(uuid) else typeMismatch()

    private fun temporalRuntimeValue(value: InputValue, rawTypeName: String): RuntimeValueResult = when (value) {
        is InputValue.DateValue -> dateRuntimeValue(value.value, rawTypeName)
        is InputValue.TimeValue -> timeRuntimeValue(value.value, rawTypeName)
        is InputValue.DateTimeValue -> dateTimeRuntimeValue(value.value, rawTypeName)
        is InputValue.InstantValue -> instantRuntimeValue(value.value, rawTypeName)
        is InputValue.OffsetDateTimeValue ->
            if (rawTypeName == "java.time.OffsetDateTime") RuntimeValueResult.Ready(value.value) else typeMismatch()
        else -> typeMismatch()
    }

    private fun dateRuntimeValue(date: LocalDate, rawTypeName: String): RuntimeValueResult = when (rawTypeName) {
        "java.time.LocalDate" -> RuntimeValueResult.Ready(date)
        "java.sql.Date" -> convertLegacyTemporal({ SqlDate.valueOf(date) }) { it.toLocalDate() == date }
        else -> typeMismatch()
    }

    private fun timeRuntimeValue(time: LocalTime, rawTypeName: String): RuntimeValueResult = when (rawTypeName) {
        "java.time.LocalTime" -> RuntimeValueResult.Ready(time)
        "java.sql.Time" -> convertLegacyTemporal({ SqlTime.valueOf(time) }) { it.toLocalTime() == time }
        else -> typeMismatch()
    }

    private fun dateTimeRuntimeValue(dateTime: LocalDateTime, rawTypeName: String): RuntimeValueResult =
        when (rawTypeName) {
            "java.time.LocalDateTime" -> RuntimeValueResult.Ready(dateTime)
            "java.sql.Timestamp" ->
                convertLegacyTemporal({ SqlTimestamp.valueOf(dateTime) }) { it.toLocalDateTime() == dateTime }
            else -> typeMismatch()
        }

    private fun instantRuntimeValue(instant: Instant, rawTypeName: String): RuntimeValueResult = when (rawTypeName) {
        "java.time.Instant" -> RuntimeValueResult.Ready(instant)
        "java.util.Date" -> convertLegacyTemporal({ UtilDate.from(instant) }) { it.toInstant() == instant }
        else -> typeMismatch()
    }

    private inline fun <T> convertLegacyTemporal(
        convert: () -> T,
        roundTrips: (T) -> Boolean,
    ): RuntimeValueResult = try {
        val converted = convert()
        if (roundTrips(converted)) RuntimeValueResult.Ready(converted) else outOfRange()
    } catch (_: IllegalArgumentException) {
        outOfRange()
    }

    private fun structuredRuntimeValue(
        value: InputValue,
        rawTypeName: String,
        tagDtoObjects: Boolean,
    ): RuntimeValueResult = when (value) {
        is InputValue.ObjectValue -> {
            val map = untypedEntries(value.entries, tagDtoObjects)
            RuntimeValueResult.Ready(
                if (tagDtoObjects) AbstractMap.SimpleImmutableEntry(SANDBOX_UNTYPED_DTO_ENVELOPE_MARKER, map) else map,
            )
        }
        is InputValue.MapValue -> RuntimeValueResult.Ready(
            untypedEntries(value.entries, tagDtoObjects),
        )
        is InputValue.ListValue -> RuntimeValueResult.Ready(
            value.elements.mapTo(ArrayList(value.elements.size)) {
                toUntypedRuntimeValue(it, tagNestedDtoObjects = tagDtoObjects)
            },
        )
        is InputValue.ArrayValue -> arrayRuntimeValue(value, rawTypeName, tagDtoObjects)
        else -> typeMismatch()
    }

    private fun toTypedStructuredRuntimeValue(
        value: InputValue,
        declaredType: JavaTypeIdentity?,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        val descriptor = declaredType
            ?.takeIf { it.value.length <= MAX_DECLARED_TYPE_LENGTH }
            ?.let { parseDeclaredType(it.declarationName, depth = 0) }
            ?: return unsupportedValue()
        return toTypedRuntimeValue(value, descriptor, tagNestedDtoObjects)
    }

    private fun toTypedRuntimeValue(
        value: InputValue,
        descriptor: DeclaredType,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (value is InputValue.NullValue) return RuntimeValueResult.Ready(null)
        return when (descriptor) {
            is DeclaredType.Simple -> typedScalar(value, descriptor.name, tagNestedDtoObjects)
            is DeclaredType.ArrayType -> typedArray(value, descriptor.component, tagNestedDtoObjects)
            is DeclaredType.Parameterized -> when {
                descriptor.rawType == JAVA_UTIL_LIST || descriptor.rawType == JAVA_UTIL_COLLECTION ->
                    typedList(value, descriptor.arguments, tagNestedDtoObjects)
                JavaParameterTypeContract.isSupportedMap(descriptor.rawType) ->
                    typedMap(value, descriptor.arguments, tagNestedDtoObjects)
                else -> unsupportedValue()
            }
        }
    }

    internal fun isObjectType(name: String): Boolean = name == "java.lang.Object" || name == "Object"

    private fun typedScalar(
        value: InputValue,
        name: String,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        if (isObjectType(name)) {
            return RuntimeValueResult.Ready(toUntypedRuntimeValue(value, tagNestedDtoObjects))
        }
        // A raw concrete Map leaves the types of its entries unknown.
        if (JavaParameterTypeContract.isConcreteMap(name)) {
            val entries = mapEntries(value) ?: return typeMismatch()
            return RuntimeValueResult.Ready(untypedEntries(entries, tagNestedDtoObjects))
        }
        if (name == JAVA_UTIL_LIST || name == JAVA_UTIL_COLLECTION || JavaParameterTypeContract.isSupportedMap(name)) {
            return unsupportedValue()
        }
        val type = JavaTypeIdentity(name)
        if (resolveSafeJavaType(type) == null) return unsupportedValue()
        // The JSON codec validates the outer shape. Enforce scalar element types here.
        return when (value) {
            is InputValue.ObjectValue, is InputValue.MapValue, is InputValue.ListValue, is InputValue.ArrayValue -> typeMismatch()
            else -> toRuntimeValue(value, type)
        }
    }

    private fun typedList(
        value: InputValue,
        arguments: List<DeclaredType>,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        val elementType = arguments.singleOrNull() ?: return typeMismatch()
        if (value !is InputValue.ListValue) return typeMismatch()
        val elements = value.elements
        val converted = ArrayList<Any?>(elements.size)
        for (element in elements) {
            when (val item = toTypedRuntimeValue(element, elementType, tagNestedDtoObjects)) {
                is RuntimeValueResult.Ready -> converted += item.value
                is RuntimeValueResult.Failed -> return item
            }
        }
        return RuntimeValueResult.Ready(converted)
    }

    private fun typedMap(
        value: InputValue,
        arguments: List<DeclaredType>,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        val key = arguments.firstOrNull() as? DeclaredType.Simple ?: return typeMismatch()
        if (arguments.size != 2 || key.name !in setOf(JAVA_LANG_STRING, SHORT_STRING)) return typeMismatch()
        // The JSON codec adapts only the root. Interpret nested objects as maps only
        // where the declared generic signature proves a supported string-keyed map.
        val entries = mapEntries(value) ?: return typeMismatch()
        val converted = linkedMapOf<String, Any?>()
        for ((name, entry) in entries) {
            when (val item = toTypedRuntimeValue(entry, arguments[1], tagNestedDtoObjects)) {
                is RuntimeValueResult.Ready -> converted[name] = item.value
                is RuntimeValueResult.Failed -> return item
            }
        }
        return RuntimeValueResult.Ready(converted)
    }

    private fun typedArray(
        value: InputValue,
        component: DeclaredType,
        tagNestedDtoObjects: Boolean,
    ): RuntimeValueResult {
        // InputCodec adapts a root array, but nested JSON arrays arrive as lists.
        val elements = when (value) {
            is InputValue.ArrayValue -> value.elements
            is InputValue.ListValue -> value.elements
            else -> return typeMismatch()
        }
        val componentClass = runtimeClass(component) ?: return unsupportedValue()
        val target = ReflectArray.newInstance(componentClass, elements.size)
        for ((index, element) in elements.withIndex()) {
            when (val converted = toTypedRuntimeValue(element, component, tagNestedDtoObjects)) {
                is RuntimeValueResult.Ready -> try {
                    ReflectArray.set(target, index, converted.value)
                } catch (_: IllegalArgumentException) {
                    return typeMismatch()
                }
                is RuntimeValueResult.Failed -> return converted
            }
        }
        return RuntimeValueResult.Ready(target)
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

    private fun integerRuntimeValue(value: BigInteger, rawTypeName: String, negativeZero: Boolean): RuntimeValueResult = try {
        when (rawTypeName) {
            "byte", "java.lang.Byte" -> RuntimeValueResult.Ready(value.byteValueExact())
            "short", "java.lang.Short" -> RuntimeValueResult.Ready(value.shortValueExact())
            "int", "java.lang.Integer" -> RuntimeValueResult.Ready(value.intValueExact())
            "long", "java.lang.Long" -> RuntimeValueResult.Ready(value.longValueExact())
            "java.math.BigInteger" -> RuntimeValueResult.Ready(value)
            // Whole JSON numbers also satisfy decimal declarations. Convert exactly
            // before applying the existing finite checks for Float and Double.
            else -> decimalRuntimeValue(value.toBigDecimal(), rawTypeName, negativeZero)
        }
    } catch (_: ArithmeticException) {
        outOfRange()
    }

    private fun decimalRuntimeValue(value: BigDecimal, rawTypeName: String, negativeZero: Boolean): RuntimeValueResult = when (rawTypeName) {
        "float", "java.lang.Float" -> {
            val converted = value.toFloat()
            if (!negativeZero && converted.toDouble().canCaptureDecimal()) RuntimeValueResult.Ready(converted) else outOfRange()
        }
        "double", "java.lang.Double" -> {
            val converted = value.toDouble()
            if (!negativeZero && converted.canCaptureDecimal()) RuntimeValueResult.Ready(converted) else outOfRange()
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

    private fun mapEntries(value: InputValue): Map<String, InputValue>? = when (value) {
        is InputValue.MapValue -> value.entries
        is InputValue.ObjectValue -> value.entries
        else -> null
    }

    private fun untypedEntries(entries: Map<String, InputValue>, tagNestedDtoObjects: Boolean): Map<String, Any?> =
        entries.mapValuesTo(linkedMapOf()) { toUntypedRuntimeValue(it.value, tagNestedDtoObjects) }

    private fun toUntypedRuntimeValue(
        value: InputValue,
        tagNestedDtoObjects: Boolean,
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
            val map = untypedEntries(value.entries, tagNestedDtoObjects)
            if (tagNestedDtoObjects) {
                AbstractMap.SimpleImmutableEntry(SANDBOX_AMBIGUOUS_DTO_ENVELOPE_MARKER, map)
            } else {
                map
            }
        }
        is InputValue.MapValue -> untypedEntries(value.entries, tagNestedDtoObjects)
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
