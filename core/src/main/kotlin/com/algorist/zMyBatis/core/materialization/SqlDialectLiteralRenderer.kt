package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Multi-dialect SQL literal renderer supporting PostgreSQL, MySQL/MariaDB, Oracle, MSSQL, H2, and
 * SQLite with deterministic `jdbcType == null` resolution, token-boundary-safe signed numerics, and
 * practical Java scalar/temporal types.
 */
internal object SqlDialectLiteralRenderer {
    sealed interface RenderResult {
        data class Ready(val literal: String) : RenderResult
        data object MetadataUnsupported : RenderResult
        data object ValueUnsupported : RenderResult
    }

    private enum class SemanticType {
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

    fun render(dialect: SqlDialect, binding: PreparedBinding): RenderResult {
        val metadata = binding.metadata
        if (metadata.parameterMode != "IN" || metadata.numericScale != null) {
            return RenderResult.MetadataUnsupported
        }

        val semanticType = resolveSemanticType(binding)
            ?: return RenderResult.MetadataUnsupported

        if (binding.value == InputValue.NullValue) {
            return renderNull(dialect, semanticType)
        }

        return when (val value = binding.value) {
            is InputValue.IntegerValue -> renderInteger(dialect, semanticType, binding, value.value)
            is InputValue.DecimalValue -> renderDecimal(dialect, semanticType, value.value)
            is InputValue.BooleanValue -> renderBoolean(dialect, value.value)
            is InputValue.Text -> renderString(dialect, binding, value.value)
            is InputValue.ArrayValue -> renderBinary(dialect, value)
            is InputValue.DateValue -> renderDate(dialect, value.value)
            is InputValue.TimeValue -> renderTime(dialect, value.value)
            is InputValue.DateTimeValue -> renderDateTime(dialect, value.value)
            is InputValue.InstantValue -> renderInstant(dialect, value.value)
            is InputValue.OffsetDateTimeValue -> renderOffsetDateTime(dialect, value.value)
            is InputValue.UuidValue -> renderUuid(dialect, value.value.toString())
            else -> RenderResult.MetadataUnsupported
        }
    }

    private fun resolveSemanticType(binding: PreparedBinding): SemanticType? {
        val metadata = binding.metadata
        val declaredJdbc = metadata.jdbcTypeIdentity
        val effectiveJdbc = metadata.effectiveJdbcTypeIdentity

        if (binding.value == InputValue.NullValue) {
            if (declaredJdbc != null && effectiveJdbc != null && declaredJdbc != effectiveJdbc) {
                return null
            }
            val explicitJdbc = declaredJdbc ?: effectiveJdbc?.takeIf { it != "OTHER" }
            return resolveNullSemanticType(
                explicitJdbc = explicitJdbc,
                mappingJavaType = metadata.mappingJavaTypeIdentity,
                declaredJavaType = metadata.declaredJavaTypeIdentity?.value,
                handler = metadata.typeHandlerIdentity,
            )
        }

        // Non-null values cannot spontaneously acquire an effectiveJdbcType different from jdbcType.
        if (declaredJdbc == null && effectiveJdbc != null) {
            return null
        }
        if (declaredJdbc != null && effectiveJdbc != null && declaredJdbc != effectiveJdbc) {
            return null
        }

        val mappingType = metadata.mappingJavaTypeIdentity
        val declaredType = metadata.declaredJavaTypeIdentity?.value
        val handler = metadata.typeHandlerIdentity

        return when (binding.value) {
            is InputValue.IntegerValue -> resolveIntegerSemanticType(
                declaredJdbc,
                mappingType,
                declaredType,
                handler,
            )
            is InputValue.DecimalValue -> resolveDecimalSemanticType(
                declaredJdbc,
                mappingType,
                declaredType,
                handler,
            )
            is InputValue.BooleanValue -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc in setOf("BOOLEAN", "BIT")
                val matches = (mappingType in BOOLEAN_TYPES && handler == BOOLEAN_HANDLER) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in BOOLEAN_TYPES)
                if (allowedJdbc && matches) SemanticType.BOOLEAN else null
            }
            is InputValue.Text -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc in STRING_JDBC_TYPES
                val matches =
                    (mappingType == STRING_TYPE && handler in STRING_HANDLERS) ||
                        (mappingType in CHAR_TYPES && handler == CHAR_HANDLER) ||
                        (handler == ENUM_HANDLER) ||
                        (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER &&
                            (declaredType == STRING_TYPE || declaredType in CHAR_TYPES))
                if (allowedJdbc && matches) SemanticType.STRING else null
            }
            is InputValue.ArrayValue -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc in BINARY_JDBC_TYPES
                val matches = (mappingType in BINARY_TYPES && handler in BINARY_HANDLERS) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in BINARY_TYPES)
                if (allowedJdbc && matches) SemanticType.BINARY else null
            }
            is InputValue.DateValue -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc == "DATE"
                val matches = (mappingType in DATE_TYPES && handler in DATE_HANDLERS) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in DATE_TYPES)
                if (allowedJdbc && matches) SemanticType.LOCAL_DATE else null
            }
            is InputValue.TimeValue -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc == "TIME"
                val matches = (mappingType in TIME_TYPES && handler in TIME_HANDLERS) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in TIME_TYPES)
                if (allowedJdbc && matches) SemanticType.LOCAL_TIME else null
            }
            is InputValue.DateTimeValue -> {
                val allowedJdbc = declaredJdbc == null || declaredJdbc == "TIMESTAMP"
                val matches = (mappingType in DATETIME_TYPES && handler in DATETIME_HANDLERS) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in DATETIME_TYPES)
                if (allowedJdbc && matches) SemanticType.LOCAL_DATE_TIME else null
            }
            is InputValue.InstantValue -> {
                val allowedJdbc = declaredJdbc == null ||
                    declaredJdbc in setOf("TIMESTAMP", "TIMESTAMP_WITH_TIMEZONE")
                val matches = (mappingType in INSTANT_TYPES && handler in INSTANT_HANDLERS) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType in INSTANT_TYPES)
                if (allowedJdbc && matches) SemanticType.INSTANT else null
            }
            is InputValue.OffsetDateTimeValue -> {
                val allowedJdbc = declaredJdbc == null ||
                    declaredJdbc in setOf("TIMESTAMP_WITH_TIMEZONE", "TIMESTAMP")
                val matches = (mappingType == OFFSET_DATETIME_TYPE && handler == OFFSET_DATETIME_HANDLER) ||
                    (mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER && declaredType == OFFSET_DATETIME_TYPE)
                if (allowedJdbc && matches) SemanticType.OFFSET_DATE_TIME else null
            }
            is InputValue.UuidValue -> {
                val allowedJdbc = declaredJdbc == null ||
                    declaredJdbc in setOf("OTHER", "VARCHAR", "CHAR")
                val matches = (mappingType == UUID_TYPE && handler in setOf(OBJECT_HANDLER, UNKNOWN_HANDLER)) ||
                    (mappingType == OBJECT_TYPE && handler in setOf(OBJECT_HANDLER, UNKNOWN_HANDLER) &&
                        declaredType == UUID_TYPE)
                if (allowedJdbc && matches) SemanticType.UUID else null
            }
            else -> null
        }
    }

    private fun resolveIntegerSemanticType(
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SemanticType? {
        if (mappingType == BIG_INTEGER_TYPE && handler == BIG_INTEGER_HANDLER) {
            return if (declaredJdbc == null || declaredJdbc in setOf("BIGINT", "NUMERIC", "DECIMAL")) {
                SemanticType.BIG_INTEGER
            } else {
                null
            }
        }
        val effectiveType = when {
            mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER -> declaredType
            else -> mappingType
        }
        val expectedHandler = when (effectiveType) {
            "byte", "java.lang.Byte" -> BYTE_HANDLER
            "short", "java.lang.Short" -> SHORT_HANDLER
            "int", "java.lang.Integer" -> INTEGER_HANDLER
            "long", "java.lang.Long" -> LONG_HANDLER
            BIG_INTEGER_TYPE -> BIG_INTEGER_HANDLER
            else -> return null
        }
        if (handler != expectedHandler && !(mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER)) {
            return null
        }
        return when (effectiveType) {
            "byte", "java.lang.Byte" ->
                if (declaredJdbc == null || declaredJdbc in setOf("TINYINT", "SMALLINT", "INTEGER", "BIGINT")) {
                    SemanticType.BYTE
                } else {
                    null
                }
            "short", "java.lang.Short" ->
                if (declaredJdbc == null || declaredJdbc in setOf("SMALLINT", "INTEGER", "BIGINT")) {
                    SemanticType.SHORT
                } else {
                    null
                }
            "int", "java.lang.Integer" ->
                if (declaredJdbc == null || declaredJdbc in setOf("INTEGER", "BIGINT")) {
                    SemanticType.INTEGER
                } else {
                    null
                }
            "long", "java.lang.Long" ->
                if (declaredJdbc == null || declaredJdbc == "BIGINT") {
                    SemanticType.LONG
                } else {
                    null
                }
            BIG_INTEGER_TYPE ->
                if (declaredJdbc == null || declaredJdbc in setOf("BIGINT", "NUMERIC", "DECIMAL")) {
                    SemanticType.BIG_INTEGER
                } else {
                    null
                }
            else -> null
        }
    }

    private fun resolveDecimalSemanticType(
        declaredJdbc: String?,
        mappingType: String?,
        declaredType: String?,
        handler: String,
    ): SemanticType? {
        val effectiveType = when {
            mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER -> declaredType
            else -> mappingType
        }
        val expectedHandler = when (effectiveType) {
            "float", "java.lang.Float" -> FLOAT_HANDLER
            "double", "java.lang.Double" -> DOUBLE_HANDLER
            BIG_DECIMAL_TYPE -> BIG_DECIMAL_HANDLER
            else -> return null
        }
        if (handler != expectedHandler && !(mappingType == OBJECT_TYPE && handler == UNKNOWN_HANDLER)) {
            return null
        }
        return when (effectiveType) {
            "float", "java.lang.Float" ->
                if (declaredJdbc == null || declaredJdbc in setOf("REAL", "FLOAT", "DOUBLE")) {
                    SemanticType.FLOAT
                } else {
                    null
                }
            "double", "java.lang.Double" ->
                if (declaredJdbc == null || declaredJdbc in setOf("DOUBLE", "FLOAT")) {
                    SemanticType.DOUBLE
                } else {
                    null
                }
            BIG_DECIMAL_TYPE ->
                if (declaredJdbc == null || declaredJdbc in setOf("DECIMAL", "NUMERIC")) {
                    SemanticType.BIG_DECIMAL
                } else {
                    null
                }
            else -> null
        }
    }

    private fun resolveNullSemanticType(
        explicitJdbc: String?,
        mappingJavaType: String?,
        declaredJavaType: String?,
        handler: String,
    ): SemanticType? {
        if (explicitJdbc != null) {
            val jdbcSemantic = when (explicitJdbc) {
                "TINYINT" -> SemanticType.BYTE
                "SMALLINT" -> SemanticType.SHORT
                "INTEGER" -> SemanticType.INTEGER
                "BIGINT" -> SemanticType.LONG
                "REAL" -> SemanticType.FLOAT
                "DOUBLE", "FLOAT" -> SemanticType.DOUBLE
                "DECIMAL", "NUMERIC" -> SemanticType.BIG_DECIMAL
                "BOOLEAN", "BIT" -> SemanticType.BOOLEAN
                "VARCHAR", "CHAR", "NVARCHAR", "NCHAR", "LONGVARCHAR" -> SemanticType.STRING
                "VARBINARY", "BINARY", "LONGVARBINARY", "BLOB" -> SemanticType.BINARY
                "DATE" -> SemanticType.LOCAL_DATE
                "TIME" -> SemanticType.LOCAL_TIME
                "TIMESTAMP" -> SemanticType.LOCAL_DATE_TIME
                "TIMESTAMP_WITH_TIMEZONE" -> SemanticType.OFFSET_DATE_TIME
                else -> return null
            }
            val genericNull = mappingJavaType == OBJECT_TYPE && handler in setOf(UNKNOWN_HANDLER, OBJECT_HANDLER)
            val typedNull = isHandlerCompatibleWithSemanticType(jdbcSemantic, mappingJavaType, handler)
            return if (genericNull || typedNull) jdbcSemantic else null
        }

        // Untyped NULL (jdbcType == null): use declared/mapping Java type if known, else UNTYPED_NULL.
        if (handler !in setOf(UNKNOWN_HANDLER, OBJECT_HANDLER) && !handler.startsWith("org.apache.ibatis.type.")) {
            return null
        }
        val javaType = mappingJavaType?.takeIf { it != OBJECT_TYPE } ?: declaredJavaType
        return when (javaType) {
            null, OBJECT_TYPE -> SemanticType.UNTYPED_NULL
            "byte", "java.lang.Byte" -> SemanticType.BYTE
            "short", "java.lang.Short" -> SemanticType.SHORT
            "int", "java.lang.Integer" -> SemanticType.INTEGER
            "long", "java.lang.Long" -> SemanticType.LONG
            BIG_INTEGER_TYPE -> SemanticType.BIG_INTEGER
            "float", "java.lang.Float" -> SemanticType.FLOAT
            "double", "java.lang.Double" -> SemanticType.DOUBLE
            BIG_DECIMAL_TYPE -> SemanticType.BIG_DECIMAL
            "boolean", "java.lang.Boolean" -> SemanticType.BOOLEAN
            STRING_TYPE, "char", "java.lang.Character" -> SemanticType.STRING
            "[B", "byte[]" -> SemanticType.BINARY
            "java.time.LocalDate", "java.sql.Date" -> SemanticType.LOCAL_DATE
            "java.time.LocalTime", "java.sql.Time" -> SemanticType.LOCAL_TIME
            "java.time.LocalDateTime", "java.sql.Timestamp" -> SemanticType.LOCAL_DATE_TIME
            INSTANT_TYPE, UTIL_DATE_TYPE -> SemanticType.INSTANT
            OFFSET_DATETIME_TYPE -> SemanticType.OFFSET_DATE_TIME
            UUID_TYPE -> SemanticType.UUID
            else -> SemanticType.UNTYPED_NULL
        }
    }

    private fun isHandlerCompatibleWithSemanticType(
        semanticType: SemanticType,
        mappingType: String?,
        handler: String,
    ): Boolean = when (semanticType) {
        SemanticType.BYTE -> mappingType in setOf("byte", "java.lang.Byte") && handler == BYTE_HANDLER
        SemanticType.SHORT -> mappingType in setOf("short", "java.lang.Short") && handler == SHORT_HANDLER
        SemanticType.INTEGER -> mappingType in setOf("int", "java.lang.Integer") && handler == INTEGER_HANDLER
        SemanticType.LONG -> mappingType in setOf("long", "java.lang.Long") && handler == LONG_HANDLER
        SemanticType.BIG_INTEGER -> mappingType == BIG_INTEGER_TYPE && handler == BIG_INTEGER_HANDLER
        SemanticType.FLOAT -> mappingType in setOf("float", "java.lang.Float") && handler == FLOAT_HANDLER
        SemanticType.DOUBLE -> mappingType in setOf("double", "java.lang.Double") && handler == DOUBLE_HANDLER
        SemanticType.BIG_DECIMAL -> mappingType == BIG_DECIMAL_TYPE && handler == BIG_DECIMAL_HANDLER
        SemanticType.BOOLEAN -> mappingType in BOOLEAN_TYPES && handler == BOOLEAN_HANDLER
        SemanticType.STRING -> (mappingType == STRING_TYPE && handler in STRING_HANDLERS) ||
            (mappingType in CHAR_TYPES && handler == CHAR_HANDLER) ||
            handler == ENUM_HANDLER
        SemanticType.BINARY -> mappingType in BINARY_TYPES && handler in BINARY_HANDLERS
        SemanticType.LOCAL_DATE -> mappingType in DATE_TYPES && handler in DATE_HANDLERS
        SemanticType.LOCAL_TIME -> mappingType in TIME_TYPES && handler in TIME_HANDLERS
        SemanticType.LOCAL_DATE_TIME -> mappingType in DATETIME_TYPES && handler in DATETIME_HANDLERS
        SemanticType.INSTANT -> mappingType in INSTANT_TYPES && handler in INSTANT_HANDLERS
        SemanticType.OFFSET_DATE_TIME -> mappingType == OFFSET_DATETIME_TYPE && handler == OFFSET_DATETIME_HANDLER
        SemanticType.UUID -> mappingType == UUID_TYPE && handler in setOf(OBJECT_HANDLER, UNKNOWN_HANDLER)
        SemanticType.UNTYPED_NULL -> true
    }

    private fun renderInteger(
        dialect: SqlDialect,
        semanticType: SemanticType,
        binding: PreparedBinding,
        value: BigInteger,
    ): RenderResult {
        when (semanticType) {
            SemanticType.BYTE -> if (value !in BYTE_MIN..BYTE_MAX) return RenderResult.ValueUnsupported
            SemanticType.SHORT -> if (value !in SHORT_MIN..SHORT_MAX) return RenderResult.ValueUnsupported
            SemanticType.INTEGER -> if (value !in INT_MIN..INT_MAX) return RenderResult.ValueUnsupported
            SemanticType.LONG -> if (value !in LONG_MIN..LONG_MAX) return RenderResult.ValueUnsupported
            SemanticType.BIG_INTEGER -> {
                if (binding.metadata.jdbcTypeIdentity == "BIGINT" && value !in LONG_MIN..LONG_MAX) {
                    return RenderResult.ValueUnsupported
                }
            }
            else -> return RenderResult.MetadataUnsupported
        }

        val text = value.toString()
        val isNegative = value < BigInteger.ZERO
        return when (dialect) {
            SqlDialect.POSTGRESQL -> when (semanticType) {
                SemanticType.BYTE, SemanticType.SHORT -> RenderResult.Ready("CAST('$text' AS smallint)")
                SemanticType.INTEGER -> RenderResult.Ready(
                    if (isNegative) "CAST('$text' AS integer)" else text,
                )
                SemanticType.LONG -> RenderResult.Ready("CAST('$text' AS bigint)")
                SemanticType.BIG_INTEGER -> RenderResult.Ready("CAST('$text' AS numeric)")
            }
            SqlDialect.MSSQL -> when (semanticType) {
                SemanticType.BYTE, SemanticType.SHORT -> RenderResult.Ready("CAST($text AS smallint)")
                SemanticType.INTEGER -> RenderResult.Ready(
                    when {
                        value == INT_MIN -> "CAST('$text' AS int)"
                        isNegative -> "($text)"
                        else -> text
                    },
                )
                SemanticType.LONG -> RenderResult.Ready(
                    if (value == LONG_MIN) "CAST('$text' AS bigint)" else "CAST($text AS bigint)",
                )
                SemanticType.BIG_INTEGER -> {
                    val digits = value.abs().toString().length.coerceAtLeast(1)
                    if (digits > MSSQL_MAX_DECIMAL_PRECISION) {
                        RenderResult.ValueUnsupported
                    } else {
                        RenderResult.Ready("CAST('$text' AS decimal($digits, 0))")
                    }
                }
            }
            SqlDialect.ORACLE -> {
                if (semanticType == SemanticType.BIG_INTEGER && !isRepresentableInOracleNumber(BigDecimal(value))) {
                    RenderResult.ValueUnsupported
                } else {
                    RenderResult.Ready(safeNumericToken(text, isNegative))
                }
            }
            SqlDialect.SQLITE -> {
                if (value !in LONG_MIN..LONG_MAX) {
                    RenderResult.ValueUnsupported
                } else if (value == LONG_MIN) {
                    // SQLite parses -9223372036854775808 as unary minus on a REAL literal.
                    RenderResult.Ready("(-9223372036854775807 - 1)")
                } else {
                    RenderResult.Ready(safeNumericToken(text, isNegative))
                }
            }
            SqlDialect.MYSQL -> {
                if (semanticType == SemanticType.BIG_INTEGER &&
                    value.abs().toString().length > MYSQL_MAX_DECIMAL_PRECISION
                ) {
                    RenderResult.ValueUnsupported
                } else {
                    RenderResult.Ready(safeNumericToken(text, isNegative))
                }
            }
            SqlDialect.H2 -> when (semanticType) {
                SemanticType.BYTE -> RenderResult.Ready("CAST('$text' AS TINYINT)")
                SemanticType.SHORT -> RenderResult.Ready("CAST('$text' AS SMALLINT)")
                SemanticType.INTEGER -> RenderResult.Ready("CAST('$text' AS INTEGER)")
                SemanticType.LONG -> RenderResult.Ready("CAST('$text' AS BIGINT)")
                SemanticType.BIG_INTEGER -> {
                    val digits = value.abs().toString().length.coerceAtLeast(1)
                    if (digits > H2_MAX_NUMERIC_PRECISION) {
                        RenderResult.ValueUnsupported
                    } else {
                        RenderResult.Ready("CAST('$text' AS NUMERIC($digits, 0))")
                    }
                }
            }
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderDecimal(
        dialect: SqlDialect,
        semanticType: SemanticType,
        value: BigDecimal,
    ): RenderResult {
        when (semanticType) {
            SemanticType.FLOAT -> if (!value.toFloat().isFinite()) return RenderResult.ValueUnsupported
            SemanticType.DOUBLE -> if (!value.toDouble().isFinite()) return RenderResult.ValueUnsupported
            SemanticType.BIG_DECIMAL -> Unit
            else -> return RenderResult.MetadataUnsupported
        }

        val isNegative = value.signum() < 0
        return when (dialect) {
            SqlDialect.POSTGRESQL -> when (semanticType) {
                SemanticType.FLOAT -> RenderResult.Ready("CAST('${value.toFloat()}' AS real)")
                SemanticType.DOUBLE -> RenderResult.Ready("CAST('${value.toDouble()}' AS double precision)")
                SemanticType.BIG_DECIMAL -> {
                    val formatted = boundedPlainString(
                        value,
                        maxIntegerDigits = POSTGRESQL_MAX_NUMERIC_INTEGER_DIGITS,
                        maxScale = POSTGRESQL_MAX_NUMERIC_SCALE,
                    ) ?: return RenderResult.ValueUnsupported
                    RenderResult.Ready("CAST('$formatted' AS numeric)")
                }
            }
            SqlDialect.ORACLE -> when (semanticType) {
                // Native Oracle IEEE-754 f/d numeric literals are parsed directly as BINARY_FLOAT /
                // BINARY_DOUBLE independent of session NLS_NUMERIC_CHARACTERS and without NUMBER
                // exponent overflow.
                SemanticType.FLOAT -> {
                    val token = "${value.toFloat()}f"
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.DOUBLE -> {
                    val token = "${value.toDouble()}d"
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.BIG_DECIMAL -> {
                    if (!isRepresentableInOracleNumber(value)) {
                        RenderResult.ValueUnsupported
                    } else {
                        val formatted = boundedPlainString(
                            value,
                            maxIntegerDigits = ORACLE_MAX_NUMBER_EXPONENT + 1,
                            maxScale = -ORACLE_MIN_NUMBER_EXPONENT + ORACLE_MAX_NUMBER_DIGITS,
                        ) ?: return RenderResult.ValueUnsupported
                        RenderResult.Ready(safeNumericToken(formatted, isNegative))
                    }
                }
            }
            SqlDialect.MSSQL -> when (semanticType) {
                SemanticType.FLOAT -> RenderResult.Ready("CAST(${value.toFloat()} AS real)")
                SemanticType.DOUBLE -> RenderResult.Ready("CAST(${value.toDouble()} AS float)")
                SemanticType.BIG_DECIMAL -> {
                    val (formatted, precision, scale) = boundedDecimalFormat(
                        value,
                        maxPrecision = MSSQL_MAX_DECIMAL_PRECISION,
                        maxScale = MSSQL_MAX_DECIMAL_PRECISION,
                    ) ?: return RenderResult.ValueUnsupported
                    RenderResult.Ready("CAST('$formatted' AS decimal($precision, $scale))")
                }
            }
            SqlDialect.H2 -> when (semanticType) {
                SemanticType.FLOAT -> RenderResult.Ready("CAST('${value.toFloat()}' AS REAL)")
                SemanticType.DOUBLE -> RenderResult.Ready("CAST('${value.toDouble()}' AS DOUBLE PRECISION)")
                SemanticType.BIG_DECIMAL -> {
                    val (formatted, precision, scale) = boundedDecimalFormat(
                        value,
                        maxPrecision = H2_MAX_NUMERIC_PRECISION,
                        maxScale = H2_MAX_NUMERIC_PRECISION,
                    ) ?: return RenderResult.ValueUnsupported
                    RenderResult.Ready("CAST('$formatted' AS NUMERIC($precision, $scale))")
                }
            }
            SqlDialect.MYSQL -> when (semanticType) {
                SemanticType.FLOAT -> {
                    val token = value.toFloat().toString()
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.DOUBLE -> {
                    val token = value.toDouble().toString()
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.BIG_DECIMAL -> {
                    val (formatted) = boundedDecimalFormat(
                        value,
                        maxPrecision = MYSQL_MAX_DECIMAL_PRECISION,
                        maxScale = MYSQL_MAX_DECIMAL_SCALE,
                    ) ?: return RenderResult.ValueUnsupported
                    RenderResult.Ready(safeNumericToken(formatted, isNegative))
                }
            }
            SqlDialect.SQLITE -> when (semanticType) {
                SemanticType.FLOAT -> {
                    val token = value.toFloat().toString()
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.DOUBLE -> {
                    val token = value.toDouble().toString()
                    RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
                }
                SemanticType.BIG_DECIMAL -> {
                    val formatted = boundedPlainString(
                        value,
                        maxIntegerDigits = SQLITE_MAX_PLAIN_DECIMAL_DIGITS,
                        maxScale = SQLITE_MAX_PLAIN_DECIMAL_DIGITS,
                    ) ?: return RenderResult.ValueUnsupported
                    RenderResult.Ready(safeNumericToken(formatted, isNegative))
                }
            }
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderBoolean(dialect: SqlDialect, value: Boolean): RenderResult =
        when (dialect) {
            SqlDialect.POSTGRESQL, SqlDialect.MYSQL, SqlDialect.H2 ->
                RenderResult.Ready(if (value) "TRUE" else "FALSE")
            SqlDialect.ORACLE, SqlDialect.SQLITE ->
                RenderResult.Ready(if (value) "1" else "0")
            SqlDialect.MSSQL ->
                RenderResult.Ready(if (value) "CAST(1 AS bit)" else "CAST(0 AS bit)")
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }

    private fun renderString(
        dialect: SqlDialect,
        binding: PreparedBinding,
        value: String,
    ): RenderResult {
        if (binding.metadata.typeHandlerIdentity == CHAR_HANDLER && value.length != 1) {
            return RenderResult.ValueUnsupported
        }
        if (!isWellFormedUtf16(value)) {
            return RenderResult.ValueUnsupported
        }
        return when (dialect) {
            SqlDialect.POSTGRESQL -> {
                if ('\u0000' in value) return RenderResult.ValueUnsupported
                val escaped = buildString(value.length + 3) {
                    append("E'")
                    value.forEach { c ->
                        when (c) {
                            '\\' -> append("\\\\")
                            '\'' -> append("''")
                            else -> append(c)
                        }
                    }
                    append('\'')
                }
                RenderResult.Ready("CAST($escaped AS varchar)")
            }
            SqlDialect.MYSQL -> {
                // Mode-safe across both NO_BACKSLASH_ESCAPES=OFF and NO_BACKSLASH_ESCAPES=ON:
                // plain single-quoted strings when free of '\' and NUL; hex CONVERT otherwise.
                if ('\\' !in value && '\u0000' !in value) {
                    RenderResult.Ready(singleQuoted(value))
                } else {
                    val hex = bytesToHex(value.toByteArray(StandardCharsets.UTF_8))
                    RenderResult.Ready("CONVERT(X'$hex' USING utf8mb4)")
                }
            }
            SqlDialect.ORACLE -> {
                if ('\u0000' in value) return RenderResult.ValueUnsupported
                if (value.toByteArray(StandardCharsets.UTF_8).size > ORACLE_MAX_VARCHAR2_BYTES) {
                    return RenderResult.ValueUnsupported
                }
                // Cast to VARCHAR2 so Oracle uses non-padded VARCHAR2 comparison semantics matching
                // stock JDBC setString instead of CHAR blank-padded literal semantics.
                RenderResult.Ready("CAST(${oracleStringLiteral(value)} AS VARCHAR2($ORACLE_MAX_VARCHAR2_BYTES))")
            }
            SqlDialect.MSSQL -> {
                if ('\u0000' in value) return RenderResult.ValueUnsupported
                RenderResult.Ready("N${singleQuoted(value)}")
            }
            SqlDialect.H2 -> {
                if ('\u0000' in value) return RenderResult.ValueUnsupported
                RenderResult.Ready(singleQuoted(value))
            }
            SqlDialect.SQLITE -> {
                if ('\u0000' in value) return RenderResult.ValueUnsupported
                RenderResult.Ready(singleQuoted(value))
            }
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderBinary(dialect: SqlDialect, value: InputValue.ArrayValue): RenderResult {
        if (dialect == SqlDialect.ORACLE && value.elements.size > ORACLE_MAX_RAW_BYTES) {
            return RenderResult.ValueUnsupported
        }
        val hex = StringBuilder(value.elements.size * 2)
        for (element in value.elements) {
            val integer = (element as? InputValue.IntegerValue)?.value
                ?: return RenderResult.ValueUnsupported
            if (integer !in BYTE_MIN..BYTE_MAX) {
                return RenderResult.ValueUnsupported
            }
            val byte = integer.toInt() and 0xff
            hex.append(HEX_DIGITS[byte ushr 4])
            hex.append(HEX_DIGITS[byte and 0x0f])
        }
        val hexString = hex.toString()
        return when (dialect) {
            SqlDialect.POSTGRESQL -> RenderResult.Ready("decode('$hexString', 'hex')")
            SqlDialect.MYSQL, SqlDialect.H2, SqlDialect.SQLITE -> RenderResult.Ready("X'$hexString'")
            SqlDialect.ORACLE -> RenderResult.Ready("HEXTORAW('$hexString')")
            SqlDialect.MSSQL -> RenderResult.Ready("0x$hexString")
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderDate(dialect: SqlDialect, value: LocalDate): RenderResult {
        val formatted = DateTimeFormatter.ISO_LOCAL_DATE.format(value)
        return when (dialect) {
            SqlDialect.POSTGRESQL, SqlDialect.MYSQL, SqlDialect.ORACLE, SqlDialect.H2 ->
                RenderResult.Ready("DATE '$formatted'")
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(value.year)) return RenderResult.ValueUnsupported
                RenderResult.Ready("CAST('$formatted' AS date)")
            }
            SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderTime(dialect: SqlDialect, value: LocalTime): RenderResult {
        return when (dialect) {
            SqlDialect.POSTGRESQL, SqlDialect.MYSQL, SqlDialect.H2 ->
                RenderResult.Ready("TIME '${formatLocalTime(value)}'")
            SqlDialect.MSSQL -> {
                if (value.nano % MSSQL_MIN_NANO_STEP != 0) return RenderResult.ValueUnsupported
                RenderResult.Ready("CAST('${formatLocalTime(value, maxFractionDigits = 7)}' AS time)")
            }
            SqlDialect.ORACLE, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderDateTime(dialect: SqlDialect, value: LocalDateTime): RenderResult {
        val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(value.toLocalDate())
        return when (dialect) {
            SqlDialect.POSTGRESQL, SqlDialect.MYSQL, SqlDialect.ORACLE, SqlDialect.H2 ->
                RenderResult.Ready("TIMESTAMP '$datePart ${formatLocalTime(value.toLocalTime())}'")
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(value.year) || value.nano % MSSQL_MIN_NANO_STEP != 0) {
                    return RenderResult.ValueUnsupported
                }
                val mssqlTime = formatLocalTime(value.toLocalTime(), maxFractionDigits = 7)
                RenderResult.Ready("CAST('${datePart}T$mssqlTime' AS datetime2)")
            }
            SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderInstant(dialect: SqlDialect, value: Instant): RenderResult {
        if (dialect == SqlDialect.SQLITE || dialect == SqlDialect.ANSI) {
            return RenderResult.MetadataUnsupported
        }
        if (dialect == SqlDialect.MYSQL) {
            // FROM_UNIXTIME interprets its argument as UTC epoch seconds and converts into the
            // active MySQL session time_zone, preserving the exact instant regardless of session offset.
            val epochSec = value.epochSecond
            val nano = value.nano
            if (epochSec !in MYSQL_MIN_UNIXTIME_SEC..MYSQL_MAX_UNIXTIME_SEC || nano % 1_000 != 0) {
                return RenderResult.ValueUnsupported
            }
            val literal = if (nano == 0) {
                "FROM_UNIXTIME($epochSec)"
            } else {
                val micros = String.format(Locale.ROOT, "%06d", nano / 1_000).trimEnd('0')
                "FROM_UNIXTIME($epochSec.$micros)"
            }
            return RenderResult.Ready(literal)
        }
        val utc = try {
            value.atOffset(ZoneOffset.UTC)
        } catch (_: DateTimeException) {
            return RenderResult.ValueUnsupported
        }
        return when (dialect) {
            SqlDialect.POSTGRESQL -> RenderResult.Ready("TIMESTAMPTZ '${DateTimeFormatter.ISO_INSTANT.format(value)}'")
            SqlDialect.ORACLE -> {
                val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(utc.toLocalDate())
                val timePart = formatLocalTime(utc.toLocalTime())
                RenderResult.Ready("TIMESTAMP '$datePart $timePart +00:00'")
            }
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(utc.year) || value.nano % MSSQL_MIN_NANO_STEP != 0) {
                    return RenderResult.ValueUnsupported
                }
                val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(utc.toLocalDate())
                val timePart = formatLocalTime(utc.toLocalTime(), maxFractionDigits = 7)
                RenderResult.Ready("CAST('${datePart}T$timePart+00:00' AS datetimeoffset)")
            }
            SqlDialect.H2 -> {
                val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(utc.toLocalDate())
                val timePart = formatLocalTime(utc.toLocalTime())
                RenderResult.Ready("TIMESTAMP WITH TIME ZONE '$datePart $timePart+00:00'")
            }
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderOffsetDateTime(dialect: SqlDialect, value: OffsetDateTime): RenderResult {
        if (dialect == SqlDialect.MYSQL) {
            return renderInstant(dialect, value.toInstant())
        }
        val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(value.toLocalDate())
        val timePart = formatLocalTime(value.toLocalTime())
        return when (dialect) {
            SqlDialect.POSTGRESQL -> {
                val offsetText = formatNumericOffset(value.offset, allowSeconds = true)
                    ?: return RenderResult.ValueUnsupported
                RenderResult.Ready("TIMESTAMPTZ '${datePart}T$timePart$offsetText'")
            }
            SqlDialect.ORACLE -> {
                val offsetText = formatNumericOffset(value.offset, allowSeconds = false)
                    ?: return RenderResult.ValueUnsupported
                RenderResult.Ready("TIMESTAMP '$datePart $timePart $offsetText'")
            }
            SqlDialect.MSSQL -> {
                if (value.nano % MSSQL_MIN_NANO_STEP != 0) return RenderResult.ValueUnsupported
                if (kotlin.math.abs(value.offset.totalSeconds) > MSSQL_MAX_OFFSET_SECONDS) {
                    return RenderResult.ValueUnsupported
                }
                val utcYear = try {
                    value.withOffsetSameInstant(ZoneOffset.UTC).year
                } catch (_: DateTimeException) {
                    return RenderResult.ValueUnsupported
                }
                if (!isSupportedMssqlYear(value.year) || !isSupportedMssqlYear(utcYear)) {
                    return RenderResult.ValueUnsupported
                }
                val offsetText = formatNumericOffset(value.offset, allowSeconds = false)
                    ?: return RenderResult.ValueUnsupported
                val mssqlTime = formatLocalTime(value.toLocalTime(), maxFractionDigits = 7)
                RenderResult.Ready("CAST('${datePart}T$mssqlTime$offsetText' AS datetimeoffset)")
            }
            SqlDialect.H2 -> {
                val offsetText = formatNumericOffset(value.offset, allowSeconds = true)
                    ?: return RenderResult.ValueUnsupported
                RenderResult.Ready("TIMESTAMP WITH TIME ZONE '$datePart $timePart$offsetText'")
            }
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderUuid(dialect: SqlDialect, uuid: String): RenderResult =
        when (dialect) {
            SqlDialect.POSTGRESQL, SqlDialect.H2 -> RenderResult.Ready("CAST('$uuid' AS uuid)")
            SqlDialect.MYSQL, SqlDialect.ORACLE, SqlDialect.SQLITE -> RenderResult.Ready("'$uuid'")
            SqlDialect.MSSQL -> RenderResult.Ready("CAST('$uuid' AS uniqueidentifier)")
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }

    private fun renderNull(dialect: SqlDialect, semanticType: SemanticType): RenderResult {
        if (semanticType == SemanticType.UNTYPED_NULL) {
            return RenderResult.Ready("NULL")
        }
        return when (dialect) {
            SqlDialect.MYSQL, SqlDialect.SQLITE -> RenderResult.Ready("NULL")
            SqlDialect.POSTGRESQL -> {
                val pgType = when (semanticType) {
                    SemanticType.BYTE, SemanticType.SHORT -> "smallint"
                    SemanticType.INTEGER -> "integer"
                    SemanticType.LONG -> "bigint"
                    SemanticType.BIG_INTEGER, SemanticType.BIG_DECIMAL -> "numeric"
                    SemanticType.FLOAT -> "real"
                    SemanticType.DOUBLE -> "double precision"
                    SemanticType.BOOLEAN -> "boolean"
                    SemanticType.STRING -> "varchar"
                    SemanticType.BINARY -> "bytea"
                    SemanticType.LOCAL_DATE -> "date"
                    SemanticType.LOCAL_TIME -> "time"
                    SemanticType.LOCAL_DATE_TIME -> "timestamp"
                    SemanticType.INSTANT, SemanticType.OFFSET_DATE_TIME -> "timestamptz"
                    SemanticType.UUID -> "uuid"
                    SemanticType.UNTYPED_NULL -> return RenderResult.Ready("NULL")
                }
                RenderResult.Ready("CAST(NULL AS $pgType)")
            }
            SqlDialect.ORACLE -> {
                val oraType = when (semanticType) {
                    SemanticType.BYTE, SemanticType.SHORT, SemanticType.INTEGER,
                    SemanticType.LONG, SemanticType.BIG_INTEGER, SemanticType.BIG_DECIMAL,
                    SemanticType.BOOLEAN,
                    -> "NUMBER"
                    SemanticType.FLOAT -> "BINARY_FLOAT"
                    SemanticType.DOUBLE -> "BINARY_DOUBLE"
                    SemanticType.STRING, SemanticType.UUID -> "VARCHAR2(4000)"
                    SemanticType.BINARY -> "RAW(2000)"
                    SemanticType.LOCAL_DATE -> "DATE"
                    SemanticType.LOCAL_TIME -> return RenderResult.MetadataUnsupported
                    SemanticType.LOCAL_DATE_TIME -> "TIMESTAMP"
                    SemanticType.INSTANT, SemanticType.OFFSET_DATE_TIME -> "TIMESTAMP WITH TIME ZONE"
                    SemanticType.UNTYPED_NULL -> return RenderResult.Ready("NULL")
                }
                RenderResult.Ready("CAST(NULL AS $oraType)")
            }
            SqlDialect.MSSQL -> {
                val tsqlType = when (semanticType) {
                    SemanticType.BYTE, SemanticType.SHORT -> "smallint"
                    SemanticType.INTEGER -> "int"
                    SemanticType.LONG -> "bigint"
                    SemanticType.BIG_INTEGER, SemanticType.BIG_DECIMAL -> "decimal(38, 10)"
                    SemanticType.FLOAT -> "real"
                    SemanticType.DOUBLE -> "float"
                    SemanticType.BOOLEAN -> "bit"
                    SemanticType.STRING -> "nvarchar(max)"
                    SemanticType.BINARY -> "varbinary(max)"
                    SemanticType.LOCAL_DATE -> "date"
                    SemanticType.LOCAL_TIME -> "time"
                    SemanticType.LOCAL_DATE_TIME -> "datetime2"
                    SemanticType.INSTANT, SemanticType.OFFSET_DATE_TIME -> "datetimeoffset"
                    SemanticType.UUID -> "uniqueidentifier"
                    SemanticType.UNTYPED_NULL -> return RenderResult.Ready("NULL")
                }
                RenderResult.Ready("CAST(NULL AS $tsqlType)")
            }
            SqlDialect.H2 -> {
                val h2Type = when (semanticType) {
                    SemanticType.BYTE -> "TINYINT"
                    SemanticType.SHORT -> "SMALLINT"
                    SemanticType.INTEGER -> "INTEGER"
                    SemanticType.LONG -> "BIGINT"
                    SemanticType.BIG_INTEGER, SemanticType.BIG_DECIMAL -> "NUMERIC"
                    SemanticType.FLOAT -> "REAL"
                    SemanticType.DOUBLE -> "DOUBLE PRECISION"
                    SemanticType.BOOLEAN -> "BOOLEAN"
                    SemanticType.STRING -> "VARCHAR"
                    SemanticType.BINARY -> "VARBINARY"
                    SemanticType.LOCAL_DATE -> "DATE"
                    SemanticType.LOCAL_TIME -> "TIME"
                    SemanticType.LOCAL_DATE_TIME -> "TIMESTAMP"
                    SemanticType.INSTANT, SemanticType.OFFSET_DATE_TIME -> "TIMESTAMP WITH TIME ZONE"
                    SemanticType.UUID -> "UUID"
                    SemanticType.UNTYPED_NULL -> return RenderResult.Ready("NULL")
                }
                RenderResult.Ready("CAST(NULL AS $h2Type)")
            }
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun safeNumericToken(text: String, isNegative: Boolean): String =
        if (isNegative || text.startsWith("-")) "($text)" else text

    private fun singleQuoted(value: String): String = buildString(value.length + 2) {
        append('\'')
        value.forEach { c ->
            if (c == '\'') append("''") else append(c)
        }
        append('\'')
    }

    private fun oracleStringLiteral(value: String): String {
        if (value.none { it.code < 0x20 }) {
            return singleQuoted(value)
        }
        val parts = mutableListOf<String>()
        val segment = StringBuilder()
        fun flushSegment() {
            if (segment.isNotEmpty()) {
                parts += singleQuoted(segment.toString())
                segment.setLength(0)
            }
        }
        for (c in value) {
            if (c.code < 0x20) {
                flushSegment()
                parts += "CHR(${c.code})"
            } else {
                segment.append(c)
            }
        }
        flushSegment()
        return parts.joinToString(" || ")
    }

    private fun boundedPlainString(
        value: BigDecimal,
        maxIntegerDigits: Int,
        maxScale: Int,
    ): String? {
        val scale = value.scale().toLong()
        if (scale < 0L) {
            if (value.signum() == 0) return "0"
            val integerDigits = value.precision().toLong() - scale
            if (integerDigits > maxIntegerDigits.toLong()) return null
            return value.setScale(0).toPlainString()
        }
        if (scale > maxScale.toLong()) return null
        val integerDigits = if (value.signum() == 0) {
            1L
        } else {
            (value.precision().toLong() - scale).coerceAtLeast(1L)
        }
        if (integerDigits > maxIntegerDigits.toLong()) return null
        return value.toPlainString()
    }

    private fun boundedDecimalFormat(
        value: BigDecimal,
        maxPrecision: Int,
        maxScale: Int,
    ): Triple<String, Int, Int>? {
        val scale = value.scale().toLong()
        if (scale < 0L) {
            if (value.signum() == 0) {
                return Triple("0", 1, 0)
            }
            val expandedDigits = value.precision().toLong() - scale
            if (expandedDigits > maxPrecision.toLong()) return null
            val normalized = value.setScale(0)
            val precision = expandedDigits.toInt().coerceAtLeast(1)
            return Triple(normalized.toPlainString(), precision, 0)
        }
        if (scale > maxScale.toLong()) return null
        val digits = value.precision().toLong()
        val precision = maxOf(digits, scale).coerceAtLeast(1L)
        if (precision > maxPrecision.toLong()) return null
        return Triple(value.toPlainString(), precision.toInt(), scale.toInt())
    }

    private fun isRepresentableInOracleNumber(value: BigDecimal): Boolean {
        if (value.signum() == 0) return true
        // Leading-digit exponent (precision - 1 - scale) is invariant under stripTrailingZeros(),
        // so reject out-of-range exponents in Long arithmetic before normalization (whose int
        // scale can overflow on inputs like 100E+2147483647).
        val exponent = value.precision().toLong() - 1L - value.scale().toLong()
        if (exponent !in ORACLE_MIN_NUMBER_EXPONENT.toLong()..ORACLE_MAX_NUMBER_EXPONENT.toLong()) {
            return false
        }
        val stripped = try {
            value.stripTrailingZeros()
        } catch (_: ArithmeticException) {
            return false
        }
        return stripped.precision() <= ORACLE_MAX_NUMBER_DIGITS
    }

    private fun formatLocalTime(time: LocalTime, maxFractionDigits: Int = 9): String {
        val base = String.format(Locale.ROOT, "%02d:%02d:%02d", time.hour, time.minute, time.second)
        val nano = time.nano
        if (nano == 0) return base
        val full = String.format(Locale.ROOT, "%09d", nano)
        val clipped = if (maxFractionDigits < 9) full.substring(0, maxFractionDigits) else full
        val trimmed = clipped.trimEnd('0')
        return if (trimmed.isEmpty()) base else "$base.$trimmed"
    }

    private fun formatNumericOffset(offset: ZoneOffset, allowSeconds: Boolean): String? {
        val totalSeconds = offset.totalSeconds
        val sign = if (totalSeconds < 0) "-" else "+"
        val abs = kotlin.math.abs(totalSeconds)
        val hours = abs / 3600
        val minutes = (abs % 3600) / 60
        val seconds = abs % 60
        if (seconds != 0) {
            if (!allowSeconds) return null
            return String.format(Locale.ROOT, "%s%02d:%02d:%02d", sign, hours, minutes, seconds)
        }
        return String.format(Locale.ROOT, "%s%02d:%02d", sign, hours, minutes)
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0f])
        }
        return sb.toString()
    }

    private fun isSupportedMssqlYear(year: Int): Boolean =
        year in MSSQL_MIN_YEAR..MSSQL_MAX_YEAR

    private fun isWellFormedUtf16(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val current = value[index]
            when {
                current.isHighSurrogate() -> {
                    if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) return false
                    index += 2
                }
                current.isLowSurrogate() -> return false
                else -> index += 1
            }
        }
        return true
    }

    private val BYTE_MIN = BigInteger.valueOf(Byte.MIN_VALUE.toLong())
    private val BYTE_MAX = BigInteger.valueOf(Byte.MAX_VALUE.toLong())
    private val SHORT_MIN = BigInteger.valueOf(Short.MIN_VALUE.toLong())
    private val SHORT_MAX = BigInteger.valueOf(Short.MAX_VALUE.toLong())
    private val INT_MIN = BigInteger.valueOf(Int.MIN_VALUE.toLong())
    private val INT_MAX = BigInteger.valueOf(Int.MAX_VALUE.toLong())
    private val LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
    private val LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)

    private const val POSTGRESQL_MAX_NUMERIC_INTEGER_DIGITS = 131_072
    private const val POSTGRESQL_MAX_NUMERIC_SCALE = 16_383
    private const val MSSQL_MAX_DECIMAL_PRECISION = 38
    private const val MSSQL_MIN_YEAR = 1
    private const val MSSQL_MAX_YEAR = 9999
    private const val MSSQL_MAX_OFFSET_SECONDS = 14 * 3600
    private const val MSSQL_MIN_NANO_STEP = 100
    private const val H2_MAX_NUMERIC_PRECISION = 100_000
    private const val MYSQL_MAX_DECIMAL_PRECISION = 65
    private const val MYSQL_MAX_DECIMAL_SCALE = 30
    private const val SQLITE_MAX_PLAIN_DECIMAL_DIGITS = 400
    private const val ORACLE_MAX_NUMBER_DIGITS = 38
    private const val ORACLE_MIN_NUMBER_EXPONENT = -130
    private const val ORACLE_MAX_NUMBER_EXPONENT = 125
    private const val ORACLE_MAX_VARCHAR2_BYTES = 4000
    private const val ORACLE_MAX_RAW_BYTES = ORACLE_MAX_VARCHAR2_BYTES / 2
    private const val MYSQL_MIN_UNIXTIME_SEC = 0L
    private const val MYSQL_MAX_UNIXTIME_SEC = 2_147_483_647L
    private const val HEX_DIGITS = "0123456789abcdef"

    private const val OBJECT_TYPE = "java.lang.Object"
    private const val STRING_TYPE = "java.lang.String"
    private const val BIG_INTEGER_TYPE = "java.math.BigInteger"
    private const val BIG_DECIMAL_TYPE = "java.math.BigDecimal"
    private const val INSTANT_TYPE = "java.time.Instant"
    private const val UTIL_DATE_TYPE = "java.util.Date"
    private const val OFFSET_DATETIME_TYPE = "java.time.OffsetDateTime"
    private const val UUID_TYPE = "java.util.UUID"

    private const val UNKNOWN_HANDLER = "org.apache.ibatis.type.UnknownTypeHandler"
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
    private const val CHAR_HANDLER = "org.apache.ibatis.type.CharacterTypeHandler"
    private const val ENUM_HANDLER = "org.apache.ibatis.type.EnumTypeHandler"
    private const val OFFSET_DATETIME_HANDLER = "org.apache.ibatis.type.OffsetDateTimeTypeHandler"

    private val BOOLEAN_TYPES = setOf("boolean", "java.lang.Boolean")
    private val CHAR_TYPES = setOf("char", "java.lang.Character")
    private val BINARY_TYPES = setOf("[B", "byte[]")
    private val DATE_TYPES = setOf("java.time.LocalDate", "java.sql.Date", "java.util.Date")
    private val TIME_TYPES = setOf("java.time.LocalTime", "java.sql.Time", "java.util.Date")
    private val DATETIME_TYPES = setOf("java.time.LocalDateTime", "java.sql.Timestamp")
    private val INSTANT_TYPES = setOf(INSTANT_TYPE, UTIL_DATE_TYPE)

    private val STRING_HANDLERS = setOf(
        "org.apache.ibatis.type.StringTypeHandler",
        "org.apache.ibatis.type.NStringTypeHandler",
    )
    private val BINARY_HANDLERS = setOf(
        "org.apache.ibatis.type.ByteArrayTypeHandler",
        "org.apache.ibatis.type.BlobTypeHandler",
    )
    private val DATE_HANDLERS = setOf(
        "org.apache.ibatis.type.LocalDateTypeHandler",
        "org.apache.ibatis.type.SqlDateTypeHandler",
        "org.apache.ibatis.type.DateOnlyTypeHandler",
    )
    private val TIME_HANDLERS = setOf(
        "org.apache.ibatis.type.LocalTimeTypeHandler",
        "org.apache.ibatis.type.SqlTimeTypeHandler",
        "org.apache.ibatis.type.TimeOnlyTypeHandler",
    )
    private val DATETIME_HANDLERS = setOf(
        "org.apache.ibatis.type.LocalDateTimeTypeHandler",
        "org.apache.ibatis.type.SqlTimestampTypeHandler",
    )
    private val INSTANT_HANDLERS = setOf(
        "org.apache.ibatis.type.InstantTypeHandler",
        "org.apache.ibatis.type.DateTypeHandler",
    )

    private val STRING_JDBC_TYPES = setOf("VARCHAR", "CHAR", "NVARCHAR", "NCHAR", "LONGVARCHAR")
    private val BINARY_JDBC_TYPES = setOf("VARBINARY", "BINARY", "LONGVARBINARY", "BLOB")
}
