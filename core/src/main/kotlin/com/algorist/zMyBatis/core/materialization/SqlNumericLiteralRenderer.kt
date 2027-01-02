package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.materialization.SqlDialectLiteralRenderer.RenderResult
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import java.math.BigDecimal
import java.math.BigInteger

internal object SqlNumericLiteralRenderer {
    val BYTE_MIN: BigInteger = BigInteger.valueOf(Byte.MIN_VALUE.toLong())
    val BYTE_MAX: BigInteger = BigInteger.valueOf(Byte.MAX_VALUE.toLong())
    private val SHORT_MIN = BigInteger.valueOf(Short.MIN_VALUE.toLong())
    private val SHORT_MAX = BigInteger.valueOf(Short.MAX_VALUE.toLong())
    private val INT_MIN = BigInteger.valueOf(Int.MIN_VALUE.toLong())
    private val INT_MAX = BigInteger.valueOf(Int.MAX_VALUE.toLong())
    private val LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
    private val LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)

    private const val POSTGRESQL_MAX_NUMERIC_INTEGER_DIGITS = 131_072
    private const val POSTGRESQL_MAX_NUMERIC_SCALE = 16_383
    private const val MSSQL_MAX_DECIMAL_PRECISION = 38
    private const val H2_MAX_NUMERIC_PRECISION = 100_000
    private const val MYSQL_MAX_DECIMAL_PRECISION = 65
    private const val MYSQL_MAX_DECIMAL_SCALE = 30
    private const val ORACLE_MAX_NUMBER_DIGITS = 38
    private const val ORACLE_MIN_NUMBER_EXPONENT = -130
    private const val ORACLE_MAX_NUMBER_EXPONENT = 125
    private const val SQL_BIGINT = "bigint"
    private const val DOUBLE_MANTISSA_BITS = 52
    private const val DOUBLE_EXPONENT_BIAS = 1023
    private const val DOUBLE_EXPONENT_MASK = 0x7ffL
    private const val DOUBLE_MANTISSA_MASK = 0x000f_ffff_ffff_ffffL
    private const val SQLITE_MAX_BINARY_SHIFT = 62

    fun renderInteger(
        dialect: SqlDialect,
        semanticType: SqlLiteralSemanticType,
        binding: PreparedBinding,
        value: BigInteger,
        mysqlBareInteger: Boolean = false,
    ): RenderResult {
        val rangeCheck = validateIntegerRange(semanticType, binding.metadata.jdbcTypeIdentity, value)
        if (rangeCheck != null) return rangeCheck

        val text = value.toString()
        val isNegative = value < BigInteger.ZERO
        return when (dialect) {
            SqlDialect.POSTGRESQL -> renderPostgresInteger(semanticType, text, isNegative)
            SqlDialect.MSSQL -> renderMssqlInteger(semanticType, value, text, isNegative)
            SqlDialect.ORACLE -> renderOracleInteger(semanticType, value, text, isNegative)
            SqlDialect.SQLITE -> renderSqliteInteger(semanticType, value, text)
            SqlDialect.MYSQL -> renderMysqlInteger(semanticType, value, text, isNegative, mysqlBareInteger)
            SqlDialect.H2 -> renderH2Integer(semanticType, value, text)
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    fun renderDecimal(
        dialect: SqlDialect,
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
        mysqlBareInteger: Boolean = false,
    ): RenderResult {
        if (dialect == SqlDialect.MYSQL && mysqlBareInteger) return RenderResult.ValueUnsupported
        val rangeCheck = validateDecimalRange(semanticType, value)
        if (rangeCheck != null) return rangeCheck

        val isNegative = value.signum() < 0
        return when (dialect) {
            SqlDialect.POSTGRESQL -> renderPostgresDecimal(semanticType, value)
            SqlDialect.ORACLE -> renderOracleDecimal(semanticType, value, isNegative)
            SqlDialect.MSSQL -> renderMssqlDecimal(semanticType, value)
            SqlDialect.H2 -> renderH2Decimal(semanticType, value)
            SqlDialect.MYSQL -> renderMysqlDecimal(semanticType, value)
            SqlDialect.SQLITE -> renderSqliteDecimal(semanticType, value)
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun validateIntegerRange(
        semanticType: SqlLiteralSemanticType,
        jdbcType: String?,
        value: BigInteger,
    ): RenderResult? = when (semanticType) {
        SqlLiteralSemanticType.BYTE -> if (value !in BYTE_MIN..BYTE_MAX) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.SHORT -> if (value !in SHORT_MIN..SHORT_MAX) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.INTEGER -> if (value !in INT_MIN..INT_MAX) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.LONG -> if (value !in LONG_MIN..LONG_MAX) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.BIG_INTEGER ->
            if (jdbcType == SqlSemanticTypeResolver.JDBC_BIGINT && value !in LONG_MIN..LONG_MAX) {
                RenderResult.ValueUnsupported
            } else {
                null
            }
        else -> RenderResult.MetadataUnsupported
    }

    private fun validateDecimalRange(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult? = when (semanticType) {
        SqlLiteralSemanticType.FLOAT -> if (!value.toFloat().isFinite()) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.DOUBLE -> if (!value.toDouble().isFinite()) RenderResult.ValueUnsupported else null
        SqlLiteralSemanticType.BIG_DECIMAL -> null
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderPostgresInteger(
        semanticType: SqlLiteralSemanticType,
        text: String,
        isNegative: Boolean,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.BYTE, SqlLiteralSemanticType.SHORT -> RenderResult.Ready(castLiteral(text, "smallint"))
        SqlLiteralSemanticType.INTEGER -> RenderResult.Ready(castLiteral(text, "integer"))
        SqlLiteralSemanticType.LONG -> RenderResult.Ready(castLiteral(text, SQL_BIGINT))
        SqlLiteralSemanticType.BIG_INTEGER -> {
            val digits = if (isNegative) text.length - 1 else text.length
            if (digits > POSTGRESQL_MAX_NUMERIC_INTEGER_DIGITS) RenderResult.ValueUnsupported
            else RenderResult.Ready(castLiteral(text, "numeric"))
        }
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderMssqlInteger(
        semanticType: SqlLiteralSemanticType,
        value: BigInteger,
        text: String,
        isNegative: Boolean,
    ): RenderResult = when (semanticType) {
        // Microsoft JDBC setByte transmits the low eight bits as unsigned TINYINT.
        SqlLiteralSemanticType.BYTE -> RenderResult.Ready(castValue(value.toByte().toUByte().toString(), "tinyint"))
        SqlLiteralSemanticType.SHORT -> RenderResult.Ready(castValue(text, "smallint"))
        SqlLiteralSemanticType.INTEGER -> RenderResult.Ready(
            when {
                value == INT_MIN -> castLiteral(text, "int")
                isNegative -> parenthesized(text)
                else -> castValue(text, "int")
            },
        )
        SqlLiteralSemanticType.LONG -> RenderResult.Ready(
            if (value == LONG_MIN) castLiteral(text, SQL_BIGINT) else castValue(text, SQL_BIGINT),
        )
        SqlLiteralSemanticType.BIG_INTEGER -> renderMssqlExact(BigDecimal(value))
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderOracleInteger(
        semanticType: SqlLiteralSemanticType,
        value: BigInteger,
        text: String,
        isNegative: Boolean,
    ): RenderResult =
        if (semanticType == SqlLiteralSemanticType.BIG_INTEGER && !isRepresentableInOracleNumber(BigDecimal(value))) {
            RenderResult.ValueUnsupported
        } else {
            RenderResult.Ready(if (isNegative) parenthesized(text) else plusZero(text))
        }

    private fun renderSqliteInteger(
        semanticType: SqlLiteralSemanticType,
        value: BigInteger,
        text: String,
    ): RenderResult = when {
        value !in LONG_MIN..LONG_MAX -> RenderResult.ValueUnsupported
        // MyBatis BigIntegerTypeHandler uses setBigDecimal. Xerial binds its digits as
        // TEXT, which matters even for small values in expressions without column affinity.
        semanticType == SqlLiteralSemanticType.BIG_INTEGER -> RenderResult.Ready("'$text'")
        // SQLite parses -9223372036854775808 as unary minus on a REAL literal.
        value == LONG_MIN -> RenderResult.Ready("(-9223372036854775807 - 1)")
        // Avoid bare integer literals, which SQLite treats as result-column ordinals
        // in ORDER BY / GROUP BY; `(+ 0)` preserves INTEGER value without adding affinity.
        else -> RenderResult.Ready(plusZero(text))
    }

    private fun renderMysqlInteger(
        semanticType: SqlLiteralSemanticType,
        value: BigInteger,
        text: String,
        isNegative: Boolean,
        mysqlBareInteger: Boolean,
    ): RenderResult = when {
        mysqlBareInteger -> if (isNegative || value > LONG_MAX) {
            RenderResult.ValueUnsupported
        } else {
            RenderResult.Ready(text)
        }
        semanticType == SqlLiteralSemanticType.BIG_INTEGER -> renderMysqlExact(BigDecimal(value))
        isNegative -> RenderResult.Ready(parenthesized(text))
        else -> RenderResult.Ready(plusZero(text))
    }

    private fun renderH2Integer(
        semanticType: SqlLiteralSemanticType,
        value: BigInteger,
        text: String,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.BYTE -> RenderResult.Ready(castLiteral(text, "TINYINT"))
        SqlLiteralSemanticType.SHORT -> RenderResult.Ready(castLiteral(text, "SMALLINT"))
        SqlLiteralSemanticType.INTEGER -> RenderResult.Ready(castLiteral(text, "INTEGER"))
        SqlLiteralSemanticType.LONG -> RenderResult.Ready(castLiteral(text, "BIGINT"))
        SqlLiteralSemanticType.BIG_INTEGER -> {
            val digits = value.abs().toString().length.coerceAtLeast(1)
            if (digits > H2_MAX_NUMERIC_PRECISION) {
                RenderResult.ValueUnsupported
            } else {
                RenderResult.Ready(castLiteral(text, "NUMERIC($digits, 0)"))
            }
        }
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderPostgresDecimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.FLOAT -> RenderResult.Ready(castLiteral(value.toFloat().toString(), "real"))
        SqlLiteralSemanticType.DOUBLE -> RenderResult.Ready(castLiteral(value.toDouble().toString(), "double precision"))
        SqlLiteralSemanticType.BIG_DECIMAL -> {
            val formatted = boundedPlainString(
                value,
                maxIntegerDigits = POSTGRESQL_MAX_NUMERIC_INTEGER_DIGITS,
                maxScale = POSTGRESQL_MAX_NUMERIC_SCALE,
            ) ?: return RenderResult.ValueUnsupported
            RenderResult.Ready(castLiteral(formatted, "numeric"))
        }
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderOracleDecimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
        isNegative: Boolean,
    ): RenderResult = when (semanticType) {
        // Oracle JDBC defaults to NUMBER, but SetFloatAndDoubleUseBinary changes the
        // setter type. The plan cannot prove the connection mode or NUMBER conversion.
        SqlLiteralSemanticType.FLOAT, SqlLiteralSemanticType.DOUBLE -> RenderResult.ValueUnsupported
        SqlLiteralSemanticType.BIG_DECIMAL -> {
            if (!isRepresentableInOracleNumber(value)) {
                RenderResult.ValueUnsupported
            } else {
                val formatted = boundedPlainString(
                    value,
                    maxIntegerDigits = ORACLE_MAX_NUMBER_EXPONENT + 1,
                    maxScale = -ORACLE_MIN_NUMBER_EXPONENT + ORACLE_MAX_NUMBER_DIGITS,
                ) ?: return RenderResult.ValueUnsupported
                val rendered = if (!isNegative && '.' !in formatted) {
                    plusZero(formatted)
                } else {
                    safeNumericToken(formatted, isNegative)
                }
                RenderResult.Ready(rendered)
            }
        }
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderMssqlDecimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult = when (semanticType) {
        // The ordinary Microsoft driver declares setFloat as float and widens the REAL input.
        SqlLiteralSemanticType.FLOAT -> RenderResult.Ready(castValue(value.toFloat().toDouble().toString(), "float"))
        SqlLiteralSemanticType.DOUBLE -> RenderResult.Ready(castValue(value.toDouble().toString(), "float"))
        SqlLiteralSemanticType.BIG_DECIMAL -> renderMssqlExact(value)
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderMssqlExact(value: BigDecimal): RenderResult {
        val (formatted, precision, scale) = boundedDecimalFormat(
            value,
            maxPrecision = MSSQL_MAX_DECIMAL_PRECISION,
            maxScale = MSSQL_MAX_DECIMAL_PRECISION,
        ) ?: return RenderResult.ValueUnsupported
        // setBigDecimal defaults to precision 38. The plan lacks calcBigDecimalPrecision,
        // so only emit a cast when the calculated declaration agrees with that default.
        if (precision != MSSQL_MAX_DECIMAL_PRECISION) return RenderResult.ValueUnsupported
        return RenderResult.Ready(castLiteral(formatted, "decimal($precision, $scale)"))
    }

    private fun renderH2Decimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.FLOAT -> RenderResult.Ready(castLiteral(value.toFloat().toString(), "REAL"))
        SqlLiteralSemanticType.DOUBLE -> RenderResult.Ready(castLiteral(value.toDouble().toString(), "DOUBLE PRECISION"))
        SqlLiteralSemanticType.BIG_DECIMAL -> {
            val (formatted, precision, scale) = boundedDecimalFormat(
                value,
                maxPrecision = H2_MAX_NUMERIC_PRECISION,
                maxScale = H2_MAX_NUMERIC_PRECISION,
            ) ?: return RenderResult.ValueUnsupported
            RenderResult.Ready(castLiteral(formatted, "NUMERIC($precision, $scale)"))
        }
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderMysqlDecimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.FLOAT -> {
            // Client preparation sends decimal text. Server preparation sends binary32.
            val number = value.toFloat()
            val text = number.toString()
            if (text.toDouble() != number.toDouble()) return RenderResult.ValueUnsupported
            val token = approximateNumericToken(text)
            RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
        }
        SqlLiteralSemanticType.DOUBLE -> {
            val token = approximateNumericToken(value.toDouble().toString())
            RenderResult.Ready(safeNumericToken(token, token.startsWith("-")))
        }
        SqlLiteralSemanticType.BIG_DECIMAL -> renderMysqlExact(value)
        else -> RenderResult.MetadataUnsupported
    }

    // Prepared LIMIT markers accept values, but native SQL requires unsigned integer
    // tokens. Avoid rounding, narrowing and expansion of unbounded decimal exponents.
    fun renderMysqlLimit(semanticType: SqlLiteralSemanticType, binding: PreparedBinding): RenderResult {
        val integer: BigInteger = when (val input = binding.value) {
            is InputValue.IntegerValue -> {
                validateIntegerRange(semanticType, binding.metadata.jdbcTypeIdentity, input.value)?.let { return it }
                input.value
            }
            is InputValue.DecimalValue -> {
                if (semanticType != SqlLiteralSemanticType.BIG_DECIMAL) return RenderResult.ValueUnsupported
                mysqlLimitInteger(input.value) ?: return RenderResult.ValueUnsupported
            }
            else -> return RenderResult.ValueUnsupported
        }
        if (integer.signum() < 0 || integer.bitLength() > Long.SIZE_BITS) return RenderResult.ValueUnsupported
        return RenderResult.Ready(integer.toString(10))
    }

    private fun mysqlLimitInteger(value: BigDecimal): BigInteger? {
        val (formatted) = boundedDecimalFormat(value, MYSQL_MAX_DECIMAL_PRECISION, MYSQL_MAX_DECIMAL_SCALE)
            ?: return null
        return try {
            BigDecimal(formatted).toBigIntegerExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun renderMysqlExact(value: BigDecimal): RenderResult {
        val (formatted, precision, scale) = boundedDecimalFormat(
            value,
            maxPrecision = MYSQL_MAX_DECIMAL_PRECISION,
            maxScale = MYSQL_MAX_DECIMAL_SCALE,
        ) ?: return RenderResult.ValueUnsupported
        return RenderResult.Ready(castLiteral(formatted, "DECIMAL($precision, $scale)"))
    }

    private fun approximateNumericToken(text: String): String =
        if ('E' in text) text else "${text}E0"

    private fun renderSqliteDecimal(
        semanticType: SqlLiteralSemanticType,
        value: BigDecimal,
    ): RenderResult = when (semanticType) {
        SqlLiteralSemanticType.FLOAT -> renderSqliteReal(value.toFloat().toDouble())
        SqlLiteralSemanticType.DOUBLE -> renderSqliteReal(value.toDouble())
        // SQLite has no lossless exact DECIMAL storage class: fractional numeric literals are
        // rounded to IEEE-754 64-bit REAL, and JDBC BigDecimal binding semantics depend on column
        // affinity. Fail closed so precision and scale are never silently altered.
        SqlLiteralSemanticType.BIG_DECIMAL -> RenderResult.ValueUnsupported
        else -> RenderResult.MetadataUnsupported
    }

    // Render finite normal IEEE-754 reals as exact integer-cast binary ratios so SQLite < 3.44
    // never rounds decimal tokens via sqlite3AtoF, stripping CAST affinity with unary '+'.
    private fun renderSqliteReal(value: Double): RenderResult {
        if (value == 0.0) return RenderResult.Ready("(+${sqliteRealCast(0L)})")
        val bits = value.toRawBits()
        val negative = bits < 0
        val biasedExponent = ((bits ushr DOUBLE_MANTISSA_BITS) and DOUBLE_EXPONENT_MASK).toInt()
        if (biasedExponent == 0 || biasedExponent == DOUBLE_EXPONENT_MASK.toInt()) {
            return RenderResult.ValueUnsupported
        }
        val rawMantissa = (1L shl DOUBLE_MANTISSA_BITS) or (bits and DOUBLE_MANTISSA_MASK)
        val trailingZeros = java.lang.Long.numberOfTrailingZeros(rawMantissa)
        val mantissa = rawMantissa ushr trailingZeros
        val exponent = biasedExponent - DOUBLE_EXPONENT_BIAS - DOUBLE_MANTISSA_BITS + trailingZeros
        val signed = if (negative) -mantissa else mantissa
        if (exponent == 0) return RenderResult.Ready("(+${sqliteRealCast(signed)})")
        var expression = sqliteRealCast(signed)
        var remaining = kotlin.math.abs(exponent)
        val operator = if (exponent > 0) "*" else "/"
        while (remaining > 0) {
            val step = minOf(remaining, SQLITE_MAX_BINARY_SHIFT)
            expression = "($expression $operator ${sqliteRealCast(1L shl step)})"
            remaining -= step
        }
        return RenderResult.Ready(expression)
    }

    private fun sqliteRealCast(value: Long): String = "CAST($value AS REAL)"

    private fun castLiteral(text: String, sqlType: String): String = "CAST('$text' AS $sqlType)"

    private fun castValue(text: String, sqlType: String): String = "CAST($text AS $sqlType)"

    private fun plusZero(text: String): String = "($text + 0)"

    private fun parenthesized(text: String): String = "($text)"

    private fun safeNumericToken(text: String, isNegative: Boolean): String =
        if (isNegative || text.startsWith("-")) parenthesized(text) else text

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
}
