package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.preparation.PreparedBinding
import java.nio.charset.StandardCharsets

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

    private const val NULL_LITERAL = "NULL"
    private const val ORACLE_MAX_VARCHAR2_BYTES = 4000
    private const val ORACLE_MAX_RAW_BYTES = ORACLE_MAX_VARCHAR2_BYTES / 2
    private const val HEX_DIGITS = "0123456789abcdef"

    private const val SQL_SMALLINT_LOWER = "smallint"
    private const val SQL_BIGINT_LOWER = "bigint"
    private const val SQL_NUMERIC_LOWER = "numeric"
    private const val SQL_REAL_LOWER = "real"
    private const val SQL_DATE_LOWER = "date"
    private const val SQL_TIME_LOWER = "time"
    private const val SQL_TIMESTAMPTZ_LOWER = "timestamptz"
    private const val SQL_UUID_LOWER = "uuid"
    private const val SQL_NUMBER_UPPER = "NUMBER"
    private const val SQL_ORACLE_VARCHAR2 = "VARCHAR2(4000)"
    private const val SQL_DATE_UPPER = "DATE"
    private const val SQL_TIMESTAMP_UPPER = "TIMESTAMP"
    private const val SQL_TIMESTAMP_WITH_TIME_ZONE = "TIMESTAMP WITH TIME ZONE"
    private const val SQL_MSSQL_DECIMAL = "decimal(38, 0)"
    private const val SQL_MSSQL_DATETIMEOFFSET = "datetimeoffset"

    private val POSTGRES_NULL_TYPES = mapOf(
        SqlLiteralSemanticType.BYTE to SQL_SMALLINT_LOWER,
        SqlLiteralSemanticType.SHORT to SQL_SMALLINT_LOWER,
        SqlLiteralSemanticType.INTEGER to "integer",
        SqlLiteralSemanticType.LONG to SQL_BIGINT_LOWER,
        SqlLiteralSemanticType.BIG_INTEGER to SQL_NUMERIC_LOWER,
        SqlLiteralSemanticType.BIG_DECIMAL to SQL_NUMERIC_LOWER,
        SqlLiteralSemanticType.FLOAT to SQL_REAL_LOWER,
        SqlLiteralSemanticType.DOUBLE to "double precision",
        SqlLiteralSemanticType.BOOLEAN to "boolean",
        SqlLiteralSemanticType.STRING to "varchar",
        SqlLiteralSemanticType.BINARY to "bytea",
        SqlLiteralSemanticType.LOCAL_DATE to SQL_DATE_LOWER,
        SqlLiteralSemanticType.LOCAL_TIME to SQL_TIME_LOWER,
        SqlLiteralSemanticType.LOCAL_DATE_TIME to "timestamp",
        SqlLiteralSemanticType.INSTANT to SQL_TIMESTAMPTZ_LOWER,
        SqlLiteralSemanticType.OFFSET_DATE_TIME to SQL_TIMESTAMPTZ_LOWER,
        SqlLiteralSemanticType.UUID to SQL_UUID_LOWER,
    )

    private val ORACLE_NULL_TYPES = mapOf(
        SqlLiteralSemanticType.BYTE to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.SHORT to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.INTEGER to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.LONG to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.BIG_INTEGER to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.BIG_DECIMAL to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.BOOLEAN to SQL_NUMBER_UPPER,
        // Oracle JDBC setNull maps standard REAL, FLOAT and DOUBLE to VARNUM.
        SqlLiteralSemanticType.FLOAT to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.DOUBLE to SQL_NUMBER_UPPER,
        SqlLiteralSemanticType.STRING to SQL_ORACLE_VARCHAR2,
        SqlLiteralSemanticType.UUID to SQL_ORACLE_VARCHAR2,
        SqlLiteralSemanticType.BINARY to "RAW(2000)",
        SqlLiteralSemanticType.LOCAL_DATE to SQL_DATE_UPPER,
        SqlLiteralSemanticType.LOCAL_DATE_TIME to SQL_TIMESTAMP_UPPER,
        SqlLiteralSemanticType.INSTANT to SQL_TIMESTAMP_WITH_TIME_ZONE,
        SqlLiteralSemanticType.OFFSET_DATE_TIME to SQL_TIMESTAMP_WITH_TIME_ZONE,
    )

    private val MSSQL_NULL_TYPES = mapOf(
        SqlLiteralSemanticType.BYTE to SQL_SMALLINT_LOWER,
        SqlLiteralSemanticType.SHORT to SQL_SMALLINT_LOWER,
        SqlLiteralSemanticType.INTEGER to "int",
        SqlLiteralSemanticType.LONG to SQL_BIGINT_LOWER,
        SqlLiteralSemanticType.FLOAT to SQL_REAL_LOWER,
        SqlLiteralSemanticType.DOUBLE to "float",
        SqlLiteralSemanticType.BOOLEAN to "bit",
        SqlLiteralSemanticType.LOCAL_DATE to SQL_DATE_LOWER,
        SqlLiteralSemanticType.LOCAL_TIME to SQL_TIME_LOWER,
        SqlLiteralSemanticType.LOCAL_DATE_TIME to "datetime2",
        SqlLiteralSemanticType.INSTANT to SQL_MSSQL_DATETIMEOFFSET,
        SqlLiteralSemanticType.OFFSET_DATE_TIME to SQL_MSSQL_DATETIMEOFFSET,
        SqlLiteralSemanticType.UUID to "uniqueidentifier",
    )

    fun render(
        dialect: SqlDialect,
        binding: PreparedBinding,
        mysqlLimit: Boolean = false,
        bindingModes: JdbcBindingModes = JdbcBindingModes(),
    ): RenderResult {
        val metadata = binding.metadata
        if (metadata.parameterMode != "IN" || metadata.numericScale != null) {
            return RenderResult.MetadataUnsupported
        }

        val semanticType = SqlSemanticTypeResolver.resolve(dialect, binding)
            ?: return RenderResult.MetadataUnsupported

        if (mysqlLimit) return SqlNumericLiteralRenderer.renderMysqlLimit(semanticType, binding)
        // Microsoft JDBC changes parameter declarations for both setObject and setNull.
        if (dialect == SqlDialect.MSSQL) {
            if (semanticType == SqlLiteralSemanticType.LOCAL_TIME && !bindingModes.mssqlTime) return RenderResult.ValueUnsupported
            if (semanticType == SqlLiteralSemanticType.LOCAL_DATE_TIME && !bindingModes.mssqlDateTime2) return RenderResult.ValueUnsupported
        }
        if (binding.value == InputValue.NullValue) {
            return renderNull(dialect, semanticType, metadata.jdbcTypeIdentity ?: metadata.effectiveJdbcTypeIdentity)
        }

        // pgjdbc setFloat sends float8 in text mode even for an explicit REAL hint.
        if (dialect == SqlDialect.POSTGRESQL && semanticType == SqlLiteralSemanticType.FLOAT &&
            !bindingModes.postgresBinaryFloat4
        ) return RenderResult.ValueUnsupported

        // SQL Server setTime and setTimestamp depend on sendTimeAsDatetime and datetimeParameterType.
        val restrictLegacySetters = when (dialect) {
            SqlDialect.MSSQL -> semanticType != SqlLiteralSemanticType.LOCAL_DATE
            SqlDialect.H2, SqlDialect.POSTGRESQL -> true
            else -> false
        }
        if (restrictLegacySetters && SqlSemanticTypeResolver.usesLegacyLocalSetter(semanticType, metadata)) {
            return RenderResult.ValueUnsupported
        }
        return renderNonNull(dialect, semanticType, binding, bindingModes.mysqlFractionalSeconds)
    }

    private fun renderNonNull(
        dialect: SqlDialect,
        semanticType: SqlLiteralSemanticType,
        binding: PreparedBinding,
        mysqlFractionalSeconds: Boolean,
    ): RenderResult = when (val value = binding.value) {
        is InputValue.IntegerValue -> SqlNumericLiteralRenderer.renderInteger(dialect, semanticType, binding, value.value)
        is InputValue.DecimalValue -> SqlNumericLiteralRenderer.renderDecimal(dialect, semanticType, value.value)
        is InputValue.BooleanValue -> renderBoolean(dialect, value.value)
        is InputValue.Text -> renderString(dialect, binding, value.value)
        is InputValue.ArrayValue -> renderBinary(dialect, value)
        is InputValue.DateValue -> SqlTemporalLiteralRenderer.renderDate(dialect, value.value)
        is InputValue.TimeValue -> SqlTemporalLiteralRenderer.renderTime(dialect, value.value, mysqlFractionalSeconds)
        is InputValue.DateTimeValue -> SqlTemporalLiteralRenderer.renderDateTime(dialect, value.value, mysqlFractionalSeconds)
        is InputValue.InstantValue -> SqlTemporalLiteralRenderer.renderInstant(dialect)
        is InputValue.OffsetDateTimeValue -> SqlTemporalLiteralRenderer.renderOffsetDateTime(dialect, value.value)
        is InputValue.UuidValue -> renderUuid(dialect, value.value.toString())
        else -> RenderResult.MetadataUnsupported
    }

    private fun renderBoolean(dialect: SqlDialect, value: Boolean): RenderResult = when (dialect) {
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
        if (binding.metadata.typeHandlerIdentity == SqlSemanticTypeResolver.CHAR_HANDLER && value.length != 1) {
            return RenderResult.ValueUnsupported
        }
        // pgjdbc has no setNString. An Oracle database character set need not
        // represent national text. UnknownTypeHandler may select the national
        // setter at runtime for a String with an explicit national JDBC type.
        val metadata = binding.metadata
        val national = metadata.typeHandlerIdentity == SqlSemanticTypeResolver.NSTRING_HANDLER ||
            (metadata.typeHandlerIdentity == SqlSemanticTypeResolver.UNKNOWN_HANDLER &&
                (metadata.jdbcTypeIdentity == SqlSemanticTypeResolver.JDBC_NCHAR ||
                    metadata.jdbcTypeIdentity == SqlSemanticTypeResolver.JDBC_NVARCHAR))
        if (national && (dialect == SqlDialect.POSTGRESQL || dialect == SqlDialect.ORACLE)) {
            return RenderResult.ValueUnsupported
        }
        if (!isWellFormedUtf16(value)) {
            return RenderResult.ValueUnsupported
        }
        return when (dialect) {
            SqlDialect.POSTGRESQL -> renderPostgresString(value)
            SqlDialect.MYSQL -> renderMysqlString(value)
            SqlDialect.ORACLE -> renderOracleString(value)
            SqlDialect.MSSQL -> {
                // Only setNString guarantees Unicode independently of sendStringParametersAsUnicode.
                // A JDBC type hint alone cannot change the setter used by StringTypeHandler.
                if (binding.metadata.typeHandlerIdentity != SqlSemanticTypeResolver.NSTRING_HANDLER || '\u0000' in value) {
                    RenderResult.ValueUnsupported
                } else {
                    RenderResult.Ready("N${singleQuoted(value)}")
                }
            }
            SqlDialect.H2, SqlDialect.SQLITE ->
                if ('\u0000' in value) RenderResult.ValueUnsupported else RenderResult.Ready(singleQuoted(value))
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderPostgresString(value: String): RenderResult {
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
        return RenderResult.Ready("CAST($escaped AS varchar)")
    }

    private fun renderMysqlString(value: String): RenderResult {
        // Mode-safe across both NO_BACKSLASH_ESCAPES=OFF and NO_BACKSLASH_ESCAPES=ON:
        // plain single-quoted strings when free of '\' and NUL; hex CONVERT otherwise.
        if ('\\' !in value && '\u0000' !in value) {
            return RenderResult.Ready(singleQuoted(value))
        }
        val hex = bytesToHex(value.toByteArray(StandardCharsets.UTF_8))
        // Decode the bytes first, then restore character_set_connection and
        // collation_connection instead of retaining utf8mb4's default collation.
        return RenderResult.Ready("CAST(CONVERT(X'$hex' USING utf8mb4) AS CHAR)")
    }

    private fun renderOracleString(value: String): RenderResult {
        if ('\u0000' in value) return RenderResult.ValueUnsupported
        if (value.toByteArray(StandardCharsets.UTF_8).size > ORACLE_MAX_VARCHAR2_BYTES) {
            return RenderResult.ValueUnsupported
        }
        // Cast to VARCHAR2 so Oracle uses non-padded VARCHAR2 comparison semantics matching
        // stock JDBC setString instead of CHAR blank-padded literal semantics.
        return RenderResult.Ready("CAST(${oracleStringLiteral(value)} AS VARCHAR2($ORACLE_MAX_VARCHAR2_BYTES))")
    }

    private fun renderBinary(dialect: SqlDialect, value: InputValue.ArrayValue): RenderResult {
        if (dialect == SqlDialect.ORACLE && value.elements.size > ORACLE_MAX_RAW_BYTES) {
            return RenderResult.ValueUnsupported
        }
        val hex = StringBuilder(value.elements.size * 2)
        for (element in value.elements) {
            val integer = (element as? InputValue.IntegerValue)?.value
                ?: return RenderResult.ValueUnsupported
            if (integer !in SqlNumericLiteralRenderer.BYTE_MIN..SqlNumericLiteralRenderer.BYTE_MAX) {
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

    private fun renderUuid(dialect: SqlDialect, uuid: String): RenderResult = when (dialect) {
        SqlDialect.POSTGRESQL, SqlDialect.H2 -> RenderResult.Ready("CAST('$uuid' AS uuid)")
        // Connector/J serializes UUID as binary. Oracle setObject may reject it.
        SqlDialect.MYSQL, SqlDialect.ORACLE -> RenderResult.ValueUnsupported
        SqlDialect.SQLITE -> RenderResult.Ready("'$uuid'")
        SqlDialect.MSSQL -> RenderResult.Ready("CAST('$uuid' AS uniqueidentifier)")
        SqlDialect.ANSI -> RenderResult.MetadataUnsupported
    }

    private fun renderNull(
        dialect: SqlDialect,
        semanticType: SqlLiteralSemanticType,
        jdbcType: String?,
    ): RenderResult {
        if (semanticType == SqlLiteralSemanticType.UNTYPED_NULL) {
            return RenderResult.Ready(NULL_LITERAL)
        }
        return when (dialect) {
            // H2 setNull leaves type inference to the expression. Casting can coerce
            // an unrelated COALESCE fallback to the caller's declared JDBC type.
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.H2 -> RenderResult.Ready(NULL_LITERAL)
            SqlDialect.POSTGRESQL -> when (jdbcType) {
                // pgjdbc setNull distinguishes BPCHAR from VARCHAR and OID from BYTEA.
                SqlSemanticTypeResolver.JDBC_CHAR -> castNull("character")
                SqlSemanticTypeResolver.JDBC_BLOB -> castNull("oid")
                else -> castNull(POSTGRES_NULL_TYPES[semanticType])
            }
            SqlDialect.ORACLE -> castNull(ORACLE_NULL_TYPES[semanticType])
            SqlDialect.MSSQL -> renderMssqlNull(semanticType, jdbcType)
            SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderMssqlNull(semanticType: SqlLiteralSemanticType, jdbcType: String?): RenderResult = when {
        // The declared width determines how ISNULL converts a longer fallback.
        semanticType == SqlLiteralSemanticType.BINARY -> when (jdbcType) {
            SqlSemanticTypeResolver.JDBC_BINARY, SqlSemanticTypeResolver.JDBC_VARBINARY -> castNull("varbinary(8000)")
            SqlSemanticTypeResolver.JDBC_LONGVARBINARY, SqlSemanticTypeResolver.JDBC_BLOB -> castNull("varbinary(max)")
            else -> RenderResult.ValueUnsupported
        }
        jdbcType == SqlSemanticTypeResolver.JDBC_TINYINT -> castNull("tinyint")
        // Microsoft JDBC 13.2 Parameter.getTypeDefinition uses FLOAT for a REAL
        // null under ordinary unencrypted parameter binding (no Always Encrypted).
        jdbcType == SqlSemanticTypeResolver.JDBC_REAL -> castNull("float")
        // A fresh setNull(DECIMAL/NUMERIC) has scale zero. A Java exact-number
        // type with the default OTHER null does not prove a decimal declaration.
        jdbcType == SqlSemanticTypeResolver.JDBC_DECIMAL || jdbcType == SqlSemanticTypeResolver.JDBC_NUMERIC ->
            castNull(SQL_MSSQL_DECIMAL)
        semanticType == SqlLiteralSemanticType.BIG_INTEGER || semanticType == SqlLiteralSemanticType.BIG_DECIMAL ->
            RenderResult.ValueUnsupported
        semanticType != SqlLiteralSemanticType.STRING -> castNull(MSSQL_NULL_TYPES[semanticType])
        jdbcType == SqlSemanticTypeResolver.JDBC_NVARCHAR || jdbcType == SqlSemanticTypeResolver.JDBC_NCHAR ->
            castNull("nvarchar(4000)")
        // The connection's sendStringParametersAsUnicode flag also affects setNull.
        else -> RenderResult.ValueUnsupported
    }

    private fun castNull(sqlType: String?): RenderResult =
        if (sqlType == null) RenderResult.MetadataUnsupported else RenderResult.Ready("CAST(NULL AS $sqlType)")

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

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX_DIGITS[v ushr 4])
            sb.append(HEX_DIGITS[v and 0x0f])
        }
        return sb.toString()
    }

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
}
