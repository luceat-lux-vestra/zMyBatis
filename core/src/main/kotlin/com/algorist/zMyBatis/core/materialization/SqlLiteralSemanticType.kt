package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import com.algorist.zMyBatis.core.preparation.PreparedBindingMetadata

internal enum class SqlLiteralSemanticType {
    BYTE,
    SHORT,
    INTEGER,
    LONG,
    BIG_INTEGER,
    FLOAT,
    DOUBLE,
    BIG_DECIMAL,
    BOOLEAN,
    STRING,
    BINARY,
    LOCAL_DATE,
    LOCAL_TIME,
    LOCAL_DATE_TIME,
    INSTANT,
    OFFSET_DATE_TIME,
    UUID,
    UNTYPED_NULL,
}

internal object SqlSemanticTypeResolver {
    const val STRING_HANDLER = "org.apache.ibatis.type.StringTypeHandler"
    const val NSTRING_HANDLER = "org.apache.ibatis.type.NStringTypeHandler"
    const val CHAR_HANDLER = "org.apache.ibatis.type.CharacterTypeHandler"
    const val JDBC_BIGINT = "BIGINT"

    private const val OBJECT_TYPE = "java.lang.Object"
    private const val STRING_TYPE = "java.lang.String"
    private const val BIG_INTEGER_TYPE = "java.math.BigInteger"
    private const val BIG_DECIMAL_TYPE = "java.math.BigDecimal"
    private const val LOCAL_DATE_TYPE = "java.time.LocalDate"
    private const val LOCAL_DATE_HANDLER = "org.apache.ibatis.type.LocalDateTypeHandler"
    private const val LOCAL_TIME_TYPE = "java.time.LocalTime"
    private const val LOCAL_TIME_HANDLER = "org.apache.ibatis.type.LocalTimeTypeHandler"
    private const val LOCAL_DATE_TIME_TYPE = "java.time.LocalDateTime"
    private const val LOCAL_DATE_TIME_HANDLER = "org.apache.ibatis.type.LocalDateTimeTypeHandler"
    private const val INSTANT_TYPE = "java.time.Instant"
    private const val UTIL_DATE_TYPE = "java.util.Date"
    private const val OFFSET_DATETIME_TYPE = "java.time.OffsetDateTime"
    private const val UUID_TYPE = "java.util.UUID"

    const val JDBC_TINYINT = "TINYINT"
    private const val JDBC_SMALLINT = "SMALLINT"
    private const val JDBC_INTEGER = "INTEGER"
    const val JDBC_NUMERIC = "NUMERIC"
    const val JDBC_DECIMAL = "DECIMAL"
    const val JDBC_REAL = "REAL"
    private const val JDBC_FLOAT = "FLOAT"
    private const val JDBC_DOUBLE = "DOUBLE"
    private const val JDBC_BOOLEAN = "BOOLEAN"
    private const val JDBC_BIT = "BIT"
    const val JDBC_VARCHAR = "VARCHAR"
    const val JDBC_CHAR = "CHAR"
    const val JDBC_NVARCHAR = "NVARCHAR"
    const val JDBC_NCHAR = "NCHAR"
    private const val JDBC_LONGVARCHAR = "LONGVARCHAR"
    const val JDBC_VARBINARY = "VARBINARY"
    const val JDBC_BINARY = "BINARY"
    const val JDBC_LONGVARBINARY = "LONGVARBINARY"
    const val JDBC_BLOB = "BLOB"
    private const val JDBC_DATE = "DATE"
    private const val JDBC_TIME = "TIME"
    private const val JDBC_TIMESTAMP = "TIMESTAMP"
    private const val JDBC_TIMESTAMP_WITH_TIMEZONE = "TIMESTAMP_WITH_TIMEZONE"
    const val JDBC_OTHER = "OTHER"

    const val UNKNOWN_HANDLER = "org.apache.ibatis.type.UnknownTypeHandler"
    private const val OBJECT_HANDLER = "org.apache.ibatis.type.ObjectTypeHandler"
    private const val BYTE_HANDLER = "org.apache.ibatis.type.ByteTypeHandler"
    private const val SHORT_HANDLER = "org.apache.ibatis.type.ShortTypeHandler"
    private const val INTEGER_HANDLER = "org.apache.ibatis.type.IntegerTypeHandler"
    private const val LONG_HANDLER = "org.apache.ibatis.type.LongTypeHandler"
    private const val BIG_INTEGER_HANDLER = "org.apache.ibatis.type.BigIntegerTypeHandler"
    private const val FLOAT_HANDLER = "org.apache.ibatis.type.FloatTypeHandler"
    private const val DOUBLE_HANDLER = "org.apache.ibatis.type.DoubleTypeHandler"
    private const val BIG_DECIMAL_HANDLER = "org.apache.ibatis.type.BigDecimalTypeHandler"
    private const val BOOLEAN_HANDLER = "org.apache.ibatis.type.BooleanTypeHandler"
    private const val ENUM_HANDLER = "org.apache.ibatis.type.EnumTypeHandler"
    private const val OFFSET_DATETIME_HANDLER = "org.apache.ibatis.type.OffsetDateTimeTypeHandler"

    private val BYTE_TYPES = setOf("byte", "java.lang.Byte")
    private val SHORT_TYPES = setOf("short", "java.lang.Short")
    private val INT_TYPES = setOf("int", "java.lang.Integer")
    private val LONG_TYPES = setOf("long", "java.lang.Long")
    private val FLOAT_TYPES = setOf("float", "java.lang.Float")
    private val DOUBLE_TYPES = setOf("double", "java.lang.Double")
    private val BOOLEAN_TYPES = setOf("boolean", "java.lang.Boolean")
    private val CHAR_TYPES = setOf("char", "java.lang.Character")
    private val BINARY_TYPES = setOf("[B", "byte[]")
    private val DATE_TYPES = setOf(LOCAL_DATE_TYPE, "java.sql.Date", UTIL_DATE_TYPE)
    private val TIME_TYPES = setOf(LOCAL_TIME_TYPE, "java.sql.Time", UTIL_DATE_TYPE)
    private val DATETIME_TYPES = setOf(LOCAL_DATE_TIME_TYPE, "java.sql.Timestamp")
    private val INSTANT_TYPES = setOf(INSTANT_TYPE, UTIL_DATE_TYPE)

    private val GENERIC_HANDLERS = setOf(UNKNOWN_HANDLER, OBJECT_HANDLER)
    private val STRING_HANDLERS = setOf(
        STRING_HANDLER,
        NSTRING_HANDLER,
    )
    private val BINARY_HANDLERS = setOf(
        "org.apache.ibatis.type.ByteArrayTypeHandler",
        "org.apache.ibatis.type.BlobTypeHandler",
    )
    private val DATE_HANDLERS = setOf(
        LOCAL_DATE_HANDLER,
        "org.apache.ibatis.type.SqlDateTypeHandler",
        "org.apache.ibatis.type.DateOnlyTypeHandler",
    )
    private val TIME_HANDLERS = setOf(
        LOCAL_TIME_HANDLER,
        "org.apache.ibatis.type.SqlTimeTypeHandler",
        "org.apache.ibatis.type.TimeOnlyTypeHandler",
    )
    private val DATETIME_HANDLERS = setOf(
        LOCAL_DATE_TIME_HANDLER,
        "org.apache.ibatis.type.SqlTimestampTypeHandler",
    )
    private val INSTANT_HANDLERS = setOf(
        "org.apache.ibatis.type.InstantTypeHandler",
        "org.apache.ibatis.type.DateTypeHandler",
    )

    private val STRING_JDBC_TYPES = setOf(JDBC_VARCHAR, JDBC_CHAR, JDBC_NVARCHAR, JDBC_NCHAR, JDBC_LONGVARCHAR)
    private val BINARY_JDBC_TYPES = setOf(JDBC_VARBINARY, JDBC_BINARY, JDBC_LONGVARBINARY, JDBC_BLOB)

    private data class ScalarTypeRule(
        val semanticType: SqlLiteralSemanticType,
        val allowedJdbc: Set<String>,
        val javaTypes: Set<String>,
        val handlers: Set<String>,
        val fallbackHandlers: Set<String> = setOf(UNKNOWN_HANDLER),
    )

    private data class NumericTypeRule(
        val semanticType: SqlLiteralSemanticType,
        val expectedHandler: String,
        val allowedJdbc: Set<String>,
    )

    private val BOOLEAN_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.BOOLEAN,
        allowedJdbc = setOf(JDBC_BOOLEAN, JDBC_BIT),
        javaTypes = BOOLEAN_TYPES,
        handlers = setOf(BOOLEAN_HANDLER),
    )
    private val BINARY_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.BINARY,
        allowedJdbc = BINARY_JDBC_TYPES,
        javaTypes = BINARY_TYPES,
        handlers = BINARY_HANDLERS,
    )
    private val DATE_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.LOCAL_DATE,
        allowedJdbc = setOf(JDBC_DATE),
        javaTypes = DATE_TYPES,
        handlers = DATE_HANDLERS,
    )
    private val TIME_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.LOCAL_TIME,
        allowedJdbc = setOf(JDBC_TIME),
        javaTypes = TIME_TYPES,
        handlers = TIME_HANDLERS,
    )
    private val DATETIME_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.LOCAL_DATE_TIME,
        allowedJdbc = setOf(JDBC_TIMESTAMP),
        javaTypes = DATETIME_TYPES,
        handlers = DATETIME_HANDLERS,
    )
    private val INSTANT_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.INSTANT,
        allowedJdbc = setOf(JDBC_TIMESTAMP, JDBC_TIMESTAMP_WITH_TIMEZONE),
        javaTypes = INSTANT_TYPES,
        handlers = INSTANT_HANDLERS,
    )
    private val OFFSET_DATETIME_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.OFFSET_DATE_TIME,
        allowedJdbc = setOf(JDBC_TIMESTAMP_WITH_TIMEZONE, JDBC_TIMESTAMP),
        javaTypes = setOf(OFFSET_DATETIME_TYPE),
        handlers = setOf(OFFSET_DATETIME_HANDLER),
    )
    private val UUID_RULE = ScalarTypeRule(
        semanticType = SqlLiteralSemanticType.UUID,
        allowedJdbc = setOf(JDBC_OTHER, JDBC_VARCHAR, JDBC_CHAR),
        javaTypes = setOf(UUID_TYPE),
        handlers = GENERIC_HANDLERS,
        fallbackHandlers = GENERIC_HANDLERS,
    )

    private val INTEGER_RULES: Map<String, NumericTypeRule> = buildMap {
        val byteRule = NumericTypeRule(
            SqlLiteralSemanticType.BYTE,
            BYTE_HANDLER,
            setOf(JDBC_TINYINT, JDBC_SMALLINT, JDBC_INTEGER, JDBC_BIGINT),
        )
        val shortRule = NumericTypeRule(
            SqlLiteralSemanticType.SHORT,
            SHORT_HANDLER,
            setOf(JDBC_SMALLINT, JDBC_INTEGER, JDBC_BIGINT),
        )
        val intRule = NumericTypeRule(
            SqlLiteralSemanticType.INTEGER,
            INTEGER_HANDLER,
            setOf(JDBC_INTEGER, JDBC_BIGINT),
        )
        val longRule = NumericTypeRule(
            SqlLiteralSemanticType.LONG,
            LONG_HANDLER,
            setOf(JDBC_BIGINT),
        )
        val bigIntRule = NumericTypeRule(
            SqlLiteralSemanticType.BIG_INTEGER,
            BIG_INTEGER_HANDLER,
            setOf(JDBC_BIGINT, JDBC_NUMERIC, JDBC_DECIMAL),
        )
        BYTE_TYPES.forEach { put(it, byteRule) }
        SHORT_TYPES.forEach { put(it, shortRule) }
        INT_TYPES.forEach { put(it, intRule) }
        LONG_TYPES.forEach { put(it, longRule) }
        put(BIG_INTEGER_TYPE, bigIntRule)
    }

    private val DECIMAL_RULES: Map<String, NumericTypeRule> = buildMap {
        val floatRule = NumericTypeRule(
            SqlLiteralSemanticType.FLOAT,
            FLOAT_HANDLER,
            setOf(JDBC_REAL, JDBC_FLOAT, JDBC_DOUBLE),
        )
        val doubleRule = NumericTypeRule(
            SqlLiteralSemanticType.DOUBLE,
            DOUBLE_HANDLER,
            setOf(JDBC_DOUBLE, JDBC_FLOAT),
        )
        val bigDecRule = NumericTypeRule(
            SqlLiteralSemanticType.BIG_DECIMAL,
            BIG_DECIMAL_HANDLER,
            setOf(JDBC_DECIMAL, JDBC_NUMERIC),
        )
        FLOAT_TYPES.forEach { put(it, floatRule) }
        DOUBLE_TYPES.forEach { put(it, doubleRule) }
        put(BIG_DECIMAL_TYPE, bigDecRule)
    }

    private val JDBC_TO_NULL_SEMANTIC: Map<String, SqlLiteralSemanticType> = mapOf(
        JDBC_TINYINT to SqlLiteralSemanticType.BYTE,
        JDBC_SMALLINT to SqlLiteralSemanticType.SHORT,
        JDBC_INTEGER to SqlLiteralSemanticType.INTEGER,
        JDBC_BIGINT to SqlLiteralSemanticType.LONG,
        JDBC_REAL to SqlLiteralSemanticType.FLOAT,
        JDBC_DOUBLE to SqlLiteralSemanticType.DOUBLE,
        JDBC_FLOAT to SqlLiteralSemanticType.DOUBLE,
        JDBC_DECIMAL to SqlLiteralSemanticType.BIG_DECIMAL,
        JDBC_NUMERIC to SqlLiteralSemanticType.BIG_DECIMAL,
        JDBC_BOOLEAN to SqlLiteralSemanticType.BOOLEAN,
        JDBC_BIT to SqlLiteralSemanticType.BOOLEAN,
        JDBC_VARCHAR to SqlLiteralSemanticType.STRING,
        JDBC_CHAR to SqlLiteralSemanticType.STRING,
        JDBC_NVARCHAR to SqlLiteralSemanticType.STRING,
        JDBC_NCHAR to SqlLiteralSemanticType.STRING,
        JDBC_LONGVARCHAR to SqlLiteralSemanticType.STRING,
        JDBC_VARBINARY to SqlLiteralSemanticType.BINARY,
        JDBC_BINARY to SqlLiteralSemanticType.BINARY,
        JDBC_LONGVARBINARY to SqlLiteralSemanticType.BINARY,
        JDBC_BLOB to SqlLiteralSemanticType.BINARY,
        JDBC_DATE to SqlLiteralSemanticType.LOCAL_DATE,
        JDBC_TIME to SqlLiteralSemanticType.LOCAL_TIME,
        JDBC_TIMESTAMP to SqlLiteralSemanticType.LOCAL_DATE_TIME,
        JDBC_TIMESTAMP_WITH_TIMEZONE to SqlLiteralSemanticType.OFFSET_DATE_TIME,
    )

    private val JAVA_TYPE_TO_NULL_SEMANTIC: Map<String, SqlLiteralSemanticType> = mapOf(
        OBJECT_TYPE to SqlLiteralSemanticType.UNTYPED_NULL,
        "byte" to SqlLiteralSemanticType.BYTE,
        "java.lang.Byte" to SqlLiteralSemanticType.BYTE,
        "short" to SqlLiteralSemanticType.SHORT,
        "java.lang.Short" to SqlLiteralSemanticType.SHORT,
        "int" to SqlLiteralSemanticType.INTEGER,
        "java.lang.Integer" to SqlLiteralSemanticType.INTEGER,
        "long" to SqlLiteralSemanticType.LONG,
        "java.lang.Long" to SqlLiteralSemanticType.LONG,
        BIG_INTEGER_TYPE to SqlLiteralSemanticType.BIG_INTEGER,
        "float" to SqlLiteralSemanticType.FLOAT,
        "java.lang.Float" to SqlLiteralSemanticType.FLOAT,
        "double" to SqlLiteralSemanticType.DOUBLE,
        "java.lang.Double" to SqlLiteralSemanticType.DOUBLE,
        BIG_DECIMAL_TYPE to SqlLiteralSemanticType.BIG_DECIMAL,
        "boolean" to SqlLiteralSemanticType.BOOLEAN,
        "java.lang.Boolean" to SqlLiteralSemanticType.BOOLEAN,
        STRING_TYPE to SqlLiteralSemanticType.STRING,
        "char" to SqlLiteralSemanticType.STRING,
        "java.lang.Character" to SqlLiteralSemanticType.STRING,
        "[B" to SqlLiteralSemanticType.BINARY,
        "byte[]" to SqlLiteralSemanticType.BINARY,
        LOCAL_DATE_TYPE to SqlLiteralSemanticType.LOCAL_DATE,
        "java.sql.Date" to SqlLiteralSemanticType.LOCAL_DATE,
        LOCAL_TIME_TYPE to SqlLiteralSemanticType.LOCAL_TIME,
        "java.sql.Time" to SqlLiteralSemanticType.LOCAL_TIME,
        LOCAL_DATE_TIME_TYPE to SqlLiteralSemanticType.LOCAL_DATE_TIME,
        "java.sql.Timestamp" to SqlLiteralSemanticType.LOCAL_DATE_TIME,
        INSTANT_TYPE to SqlLiteralSemanticType.INSTANT,
        UTIL_DATE_TYPE to SqlLiteralSemanticType.INSTANT,
        OFFSET_DATETIME_TYPE to SqlLiteralSemanticType.OFFSET_DATE_TIME,
        UUID_TYPE to SqlLiteralSemanticType.UUID,
    )

    // Core values lose the distinction between java.sql and java.time. H2 applies
    // the session zone to legacy setters. pgjdbc sends their offsets as unspecified
    // parameters, so casts to zoned types can also differ from local SQL literals.
    private data class LocalMapping(val javaType: String, val handler: String)

    private val localTemporalMappings = mapOf(
        SqlLiteralSemanticType.LOCAL_DATE to LocalMapping(LOCAL_DATE_TYPE, LOCAL_DATE_HANDLER),
        SqlLiteralSemanticType.LOCAL_TIME to LocalMapping(LOCAL_TIME_TYPE, LOCAL_TIME_HANDLER),
        SqlLiteralSemanticType.LOCAL_DATE_TIME to LocalMapping(LOCAL_DATE_TIME_TYPE, LOCAL_DATE_TIME_HANDLER),
    )

    fun usesLegacyLocalSetter(type: SqlLiteralSemanticType, metadata: PreparedBindingMetadata): Boolean {
        val local = localTemporalMappings[type] ?: return false
        if (metadata.mappingJavaTypeIdentity == OBJECT_TYPE && metadata.typeHandlerIdentity == UNKNOWN_HANDLER) {
            return metadata.declaredJavaTypeIdentity?.value != local.javaType
        }
        return metadata.mappingJavaTypeIdentity != local.javaType || metadata.typeHandlerIdentity != local.handler
    }

    fun resolve(dialect: SqlDialect, binding: PreparedBinding): SqlLiteralSemanticType? {
        val metadata = binding.metadata
        val declaredJdbc = metadata.jdbcTypeIdentity
        val effectiveJdbc = metadata.effectiveJdbcTypeIdentity

        if (declaredJdbc != null && effectiveJdbc != null && declaredJdbc != effectiveJdbc) {
            return null
        }
        if (binding.value == InputValue.NullValue) {
            // Oracle drivers can reject setNull(Types.OTHER) before executing the statement.
            if (dialect == SqlDialect.ORACLE && (declaredJdbc ?: effectiveJdbc) == JDBC_OTHER) return null
            val explicitJdbc = declaredJdbc ?: effectiveJdbc?.takeIf { it != JDBC_OTHER }
            val semantic = resolveNull(
                explicitJdbc = explicitJdbc,
                mappingJavaType = metadata.mappingJavaTypeIdentity,
                declaredJavaType = metadata.declaredJavaTypeIdentity?.value,
                handler = metadata.typeHandlerIdentity,
            ) ?: return null
            return if (dialect == SqlDialect.POSTGRESQL) {
                postgresNullType(declaredJdbc ?: effectiveJdbc, semantic)
            } else {
                semantic
            }
        }
        // Non-null values cannot spontaneously acquire an effectiveJdbcType different from jdbcType.
        if (declaredJdbc == null && effectiveJdbc != null) {
            return null
        }

        val mappingType = metadata.mappingJavaTypeIdentity
        val declaredType = metadata.declaredJavaTypeIdentity?.value
        val handler = metadata.typeHandlerIdentity
        return resolveNonNull(binding.value, declaredJdbc, mappingType, declaredType, handler)
    }

    private fun resolveNonNull(
        value: InputValue,
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SqlLiteralSemanticType? = when (value) {
        is InputValue.IntegerValue -> resolveNumeric(INTEGER_RULES, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.DecimalValue -> resolveNumeric(DECIMAL_RULES, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.BooleanValue -> matchScalarRule(BOOLEAN_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.Text -> resolveText(declaredJdbc, mappingType, declaredType, handler)
        is InputValue.ArrayValue -> matchScalarRule(BINARY_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.DateValue -> matchScalarRule(DATE_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.TimeValue -> matchScalarRule(TIME_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.DateTimeValue -> matchScalarRule(DATETIME_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.InstantValue -> matchScalarRule(INSTANT_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.OffsetDateTimeValue -> matchScalarRule(OFFSET_DATETIME_RULE, declaredJdbc, mappingType, declaredType, handler)
        is InputValue.UuidValue -> matchScalarRule(UUID_RULE, declaredJdbc, mappingType, declaredType, handler)
        else -> null
    }

    private fun matchScalarRule(
        rule: ScalarTypeRule,
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SqlLiteralSemanticType? {
        if (declaredJdbc != null && declaredJdbc !in rule.allowedJdbc) return null
        val directMatch = mappingType in rule.javaTypes && handler in rule.handlers
        val fallbackMatch = mappingType == OBJECT_TYPE &&
            handler in rule.fallbackHandlers &&
            declaredType in rule.javaTypes
        return if (directMatch || fallbackMatch) rule.semanticType else null
    }

    private fun resolveText(
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SqlLiteralSemanticType? {
        if (declaredJdbc != null && declaredJdbc !in STRING_JDBC_TYPES) return null
        val directMatch = (mappingType == STRING_TYPE && handler in STRING_HANDLERS) ||
            (mappingType in CHAR_TYPES && handler == CHAR_HANDLER) ||
            (handler == ENUM_HANDLER && (declaredJdbc == null || declaredJdbc == JDBC_VARCHAR))
        val fallbackMatch = mappingType == OBJECT_TYPE &&
            handler == UNKNOWN_HANDLER &&
            (declaredType == STRING_TYPE || declaredType in CHAR_TYPES)
        return if (directMatch || fallbackMatch) SqlLiteralSemanticType.STRING else null
    }

    private fun resolveNumeric(
        rules: Map<String, NumericTypeRule>,
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SqlLiteralSemanticType? {
        val isUnknownObject = mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER
        val effectiveType = if (isUnknownObject) declaredType else mappingType
        val rule = effectiveType?.let(rules::get) ?: return null
        if (!isUnknownObject && handler != rule.expectedHandler) return null
        if (declaredJdbc != null && declaredJdbc !in rule.allowedJdbc) return null
        return rule.semanticType
    }

    // pgjdbc rejects national character nulls and leaves these temporal types
    // and MyBatis's default OTHER null unspecified for server-side inference.
    private fun postgresNullType(jdbc: String?, semantic: SqlLiteralSemanticType): SqlLiteralSemanticType? =
        when (jdbc) {
            JDBC_NCHAR, JDBC_NVARCHAR -> null
            JDBC_TIME, JDBC_TIMESTAMP, JDBC_TIMESTAMP_WITH_TIMEZONE, JDBC_OTHER -> SqlLiteralSemanticType.UNTYPED_NULL
            else -> semantic
        }

    private fun resolveNull(
        explicitJdbc: String?,
        mappingJavaType: String?,
        declaredJavaType: String?,
        handler: String,
    ): SqlLiteralSemanticType? {
        if (explicitJdbc != null) {
            val jdbcSemantic = JDBC_TO_NULL_SEMANTIC[explicitJdbc] ?: return null
            val genericNull = mappingJavaType == OBJECT_TYPE && handler in GENERIC_HANDLERS
            val typedNull = isHandlerCompatible(jdbcSemantic, mappingJavaType, handler)
            return if (genericNull || typedNull) jdbcSemantic else null
        }

        // Untyped NULL (jdbcType == null): use declared/mapping Java type if known, else UNTYPED_NULL.
        if (handler !in GENERIC_HANDLERS && !handler.startsWith("org.apache.ibatis.type.")) {
            return null
        }
        val javaType = mappingJavaType?.takeIf { it != OBJECT_TYPE } ?: declaredJavaType
        return javaType?.let { JAVA_TYPE_TO_NULL_SEMANTIC[it] ?: SqlLiteralSemanticType.UNTYPED_NULL }
            ?: SqlLiteralSemanticType.UNTYPED_NULL
    }

    private fun isHandlerCompatible(
        semanticType: SqlLiteralSemanticType,
        mappingType: String?,
        handler: String,
    ): Boolean = when (semanticType) {
        SqlLiteralSemanticType.BYTE -> mappingType in BYTE_TYPES && handler == BYTE_HANDLER
        SqlLiteralSemanticType.SHORT -> mappingType in SHORT_TYPES && handler == SHORT_HANDLER
        SqlLiteralSemanticType.INTEGER -> mappingType in INT_TYPES && handler == INTEGER_HANDLER
        SqlLiteralSemanticType.LONG -> mappingType in LONG_TYPES && handler == LONG_HANDLER
        SqlLiteralSemanticType.BIG_INTEGER -> mappingType == BIG_INTEGER_TYPE && handler == BIG_INTEGER_HANDLER
        SqlLiteralSemanticType.FLOAT -> mappingType in FLOAT_TYPES && handler == FLOAT_HANDLER
        SqlLiteralSemanticType.DOUBLE -> mappingType in DOUBLE_TYPES && handler == DOUBLE_HANDLER
        SqlLiteralSemanticType.BIG_DECIMAL -> mappingType == BIG_DECIMAL_TYPE && handler == BIG_DECIMAL_HANDLER
        SqlLiteralSemanticType.BOOLEAN -> mappingType in BOOLEAN_TYPES && handler == BOOLEAN_HANDLER
        SqlLiteralSemanticType.STRING -> (mappingType == STRING_TYPE && handler in STRING_HANDLERS) ||
            (mappingType in CHAR_TYPES && handler == CHAR_HANDLER) ||
            handler == ENUM_HANDLER
        SqlLiteralSemanticType.BINARY -> mappingType in BINARY_TYPES && handler in BINARY_HANDLERS
        SqlLiteralSemanticType.LOCAL_DATE -> mappingType in DATE_TYPES && handler in DATE_HANDLERS
        SqlLiteralSemanticType.LOCAL_TIME -> mappingType in TIME_TYPES && handler in TIME_HANDLERS
        SqlLiteralSemanticType.LOCAL_DATE_TIME -> mappingType in DATETIME_TYPES && handler in DATETIME_HANDLERS
        SqlLiteralSemanticType.INSTANT -> mappingType in INSTANT_TYPES && handler in INSTANT_HANDLERS
        SqlLiteralSemanticType.OFFSET_DATE_TIME -> mappingType == OFFSET_DATETIME_TYPE && handler == OFFSET_DATETIME_HANDLER
        SqlLiteralSemanticType.UUID -> mappingType == UUID_TYPE && handler in GENERIC_HANDLERS
        SqlLiteralSemanticType.UNTYPED_NULL -> true
    }
}
