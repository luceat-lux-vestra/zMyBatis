package com.algorist.zMyBatis.core.input

import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.JavaTypeIdentity

object JavaParameterTypeContract {
    fun expectedType(
        type: JavaTypeIdentity,
        kind: InputKind,
        enumMetadata: JavaEnumMetadata? = null,
    ): ExpectedInputType {
        val nullability = if (isPrimitive(type)) InputNullability.NON_NULL else InputNullability.UNKNOWN
        if (kind == InputKind.RAW_INTERPOLATION) {
            return ExpectedInputType(
                shape = InputShape.RAW_TEXT,
                scalarType = InputScalarType.STRING,
                javaTypeIdentity = type,
                nullability = nullability,
            )
        }

        if (enumMetadata != null) {
            return ExpectedInputType(
                shape = InputShape.SCALAR,
                scalarType = InputScalarType.ENUM,
                javaTypeIdentity = type,
                nullability = nullability,
                enumConstants = enumMetadata.constantNames,
                enumOverridesToString = enumMetadata.overridesToString,
                enumDefinesNamePropertyGetter = enumMetadata.definesNamePropertyGetter,
                enumDefinesOrdinalPropertyGetter = enumMetadata.definesOrdinalPropertyGetter,
            )
        }

        val canonical = type.declarationName
        if (canonical.endsWith("[]")) {
            return ExpectedInputType(
                shape = InputShape.ARRAY,
                javaTypeIdentity = type,
                nullability = nullability,
            )
        }

        val rawType = canonical.substringBefore('<').trim()
        nonTemporalScalarType(rawType)?.let { scalarType ->
            return ExpectedInputType(
                shape = InputShape.SCALAR,
                scalarType = scalarType,
                javaTypeIdentity = type,
                nullability = nullability,
            )
        }

        temporalScalarType(rawType)?.let { temporalType ->
            return ExpectedInputType(
                shape = InputShape.TEMPORAL,
                scalarType = temporalType,
                javaTypeIdentity = type,
                nullability = nullability,
            )
        }

        return ExpectedInputType(
            shape = structuredInputShape(rawType),
            javaTypeIdentity = type,
            nullability = nullability,
        )
    }

    private fun nonTemporalScalarType(rawType: String): InputScalarType? = NON_TEMPORAL_SCALAR_TYPES[rawType]

    private fun temporalScalarType(rawType: String): InputScalarType? = TEMPORAL_SCALAR_TYPES[rawType]

    // These declarations can use the sandbox's insertion-ordered JDK map representation.
    private val concreteMaps = setOf("java.util.HashMap", "java.util.LinkedHashMap")
    private val supportedMaps = concreteMaps + "java.util.Map"

    fun isConcreteMap(rawType: String): Boolean = rawType in concreteMaps

    fun isSupportedMap(rawType: String): Boolean = rawType in supportedMaps

    private fun structuredInputShape(rawType: String): InputShape = when (rawType) {
        "java.util.List", "java.util.Collection" -> InputShape.LIST
        in supportedMaps -> InputShape.MAP
        else -> InputShape.OBJECT
    }

    private val NON_TEMPORAL_SCALAR_TYPES: Map<String, InputScalarType> = mapOf(
        "java.lang.String" to InputScalarType.STRING,
        "char" to InputScalarType.CHAR,
        "java.lang.Character" to InputScalarType.CHAR,
        "boolean" to InputScalarType.BOOLEAN,
        "java.lang.Boolean" to InputScalarType.BOOLEAN,
        "byte" to InputScalarType.INTEGER,
        "short" to InputScalarType.INTEGER,
        "int" to InputScalarType.INTEGER,
        "long" to InputScalarType.INTEGER,
        "java.lang.Byte" to InputScalarType.INTEGER,
        "java.lang.Short" to InputScalarType.INTEGER,
        "java.lang.Integer" to InputScalarType.INTEGER,
        "java.lang.Long" to InputScalarType.INTEGER,
        "java.math.BigInteger" to InputScalarType.INTEGER,
        "float" to InputScalarType.DECIMAL,
        "double" to InputScalarType.DECIMAL,
        "java.lang.Float" to InputScalarType.DECIMAL,
        "java.lang.Double" to InputScalarType.DECIMAL,
        "java.math.BigDecimal" to InputScalarType.DECIMAL,
        "java.util.UUID" to InputScalarType.UUID,
    )

    private val TEMPORAL_SCALAR_TYPES: Map<String, InputScalarType> = mapOf(
        "java.time.LocalDate" to InputScalarType.DATE,
        "java.sql.Date" to InputScalarType.DATE,
        "java.time.LocalTime" to InputScalarType.TIME,
        "java.sql.Time" to InputScalarType.TIME,
        "java.time.LocalDateTime" to InputScalarType.DATE_TIME,
        "java.sql.Timestamp" to InputScalarType.DATE_TIME,
        "java.time.Instant" to InputScalarType.INSTANT,
        "java.util.Date" to InputScalarType.INSTANT,
        "java.time.OffsetDateTime" to InputScalarType.OFFSET_DATE_TIME,
    )

    fun isString(type: JavaTypeIdentity): Boolean = type.value == "java.lang.String"

    private fun isPrimitive(type: JavaTypeIdentity): Boolean = type.value in setOf(
        "boolean", "byte", "short", "int", "long", "float", "double", "char",
    )
}
