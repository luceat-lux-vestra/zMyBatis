package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.materialization.SqlDialectLiteralRenderer.RenderResult
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object SqlTemporalLiteralRenderer {
    // PostgreSQL uses Julian day zero through the last microsecond of 294276 AD.
    private val postgresStart = LocalDateTime.of(-4713, 11, 24, 0, 0)
    private val postgresEnd = LocalDateTime.of(294277, 1, 1, 0, 0)
    private val postgresLastDate = LocalDate.of(5874897, 12, 31)
    private val postgresDate = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val oracleOffsets = ZoneOffset.of("-12:59").totalSeconds..ZoneOffset.ofHours(14).totalSeconds
    private const val MSSQL_MIN_YEAR = 1
    private const val MSSQL_MAX_YEAR = 9999
    private const val MYSQL_MIN_YEAR = 1000
    private const val MYSQL_MAX_YEAR = 9999
    // Oracle has no year zero. A signed ISO proleptic year would shift the BC era.
    private const val ORACLE_MIN_YEAR = 1
    private const val ORACLE_MAX_YEAR = 9999
    private const val MSSQL_MAX_OFFSET_SECONDS = 14 * 3600
    private const val MSSQL_MIN_NANO_STEP = 100
    private const val NANOS_PER_MICROSECOND = 1_000

    private fun dateLiteral(formatted: String): RenderResult =
        RenderResult.Ready("DATE '$formatted'")

    private fun timestampLiteral(datePart: String, timeAndOffsetPart: String): RenderResult =
        RenderResult.Ready("TIMESTAMP '$datePart $timeAndOffsetPart'")

    fun renderDate(dialect: SqlDialect, value: LocalDate): RenderResult {
        val formatted = DateTimeFormatter.ISO_LOCAL_DATE.format(value)
        return when (dialect) {
            SqlDialect.POSTGRESQL -> renderPostgresDate(value)
            SqlDialect.H2 -> dateLiteral(formatted)
            SqlDialect.MYSQL ->
                if (!isSupportedMysqlYear(value.year)) RenderResult.ValueUnsupported else dateLiteral(formatted)
            SqlDialect.ORACLE ->
                if (!isSupportedOracleYear(value.year)) RenderResult.ValueUnsupported else dateLiteral(formatted)
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(value.year)) return RenderResult.ValueUnsupported
                RenderResult.Ready("CAST('$formatted' AS date)")
            }
            SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    fun renderTime(dialect: SqlDialect, value: LocalTime): RenderResult = when (dialect) {
        SqlDialect.H2 -> RenderResult.Ready("TIME '${formatLocalTime(value)}'")
        SqlDialect.POSTGRESQL, SqlDialect.MYSQL -> {
            if (value.nano % NANOS_PER_MICROSECOND != 0) return RenderResult.ValueUnsupported
            RenderResult.Ready("TIME '${formatLocalTime(value)}'")
        }
        SqlDialect.MSSQL -> {
            if (value.nano % MSSQL_MIN_NANO_STEP != 0) return RenderResult.ValueUnsupported
            RenderResult.Ready("CAST('${formatLocalTime(value)}' AS time)")
        }
        SqlDialect.ORACLE, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
    }

    fun renderDateTime(dialect: SqlDialect, value: LocalDateTime): RenderResult {
        val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(value.toLocalDate())
        return when (dialect) {
            SqlDialect.H2 -> timestampLiteral(datePart, formatLocalTime(value.toLocalTime()))
            SqlDialect.POSTGRESQL -> renderPostgresTimestamp(value, zoned = false)
            SqlDialect.MYSQL -> {
                if (value.nano % NANOS_PER_MICROSECOND != 0 || !isSupportedMysqlYear(value.year)) {
                    return RenderResult.ValueUnsupported
                }
                timestampLiteral(datePart, formatLocalTime(value.toLocalTime()))
            }
            SqlDialect.ORACLE -> {
                if (!isSupportedOracleYear(value.year)) return RenderResult.ValueUnsupported
                timestampLiteral(datePart, formatLocalTime(value.toLocalTime()))
            }
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(value.year) || value.nano % MSSQL_MIN_NANO_STEP != 0) {
                    return RenderResult.ValueUnsupported
                }
                val mssqlTime = formatLocalTime(value.toLocalTime())
                RenderResult.Ready("CAST('${datePart}T$mssqlTime' AS datetime2)")
            }
            SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    fun renderInstant(dialect: SqlDialect, value: Instant): RenderResult {
        if (dialect == SqlDialect.SQLITE || dialect == SqlDialect.ANSI) {
            return RenderResult.MetadataUnsupported
        }
        if (dialect == SqlDialect.MYSQL) {
            // MySQL has no timezone-aware TIMESTAMP literal independent of session time_zone;
            // FROM_UNIXTIME produces a session-local DATETIME that collapses instants across DST
            // fallback transitions unless a UTC session is guaranteed.
            return RenderResult.ValueUnsupported
        }
        val utc = try {
            value.atOffset(ZoneOffset.UTC)
        } catch (_: DateTimeException) {
            return RenderResult.ValueUnsupported
        }
        return when (dialect) {
            // pgjdbc setTimestamp leaves the type unspecified. A TIMESTAMPTZ literal
            // changes local timestamp and date casts when the server and JVM zones differ.
            SqlDialect.POSTGRESQL -> RenderResult.ValueUnsupported
            SqlDialect.ORACLE -> {
                if (!isSupportedOracleYear(utc.year)) return RenderResult.ValueUnsupported
                val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(utc.toLocalDate())
                val timePart = formatLocalTime(utc.toLocalTime())
                timestampLiteral(datePart, "$timePart +00:00")
            }
            SqlDialect.MSSQL -> {
                if (!isSupportedMssqlYear(utc.year) || value.nano % MSSQL_MIN_NANO_STEP != 0) {
                    return RenderResult.ValueUnsupported
                }
                val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(utc.toLocalDate())
                val timePart = formatLocalTime(utc.toLocalTime())
                RenderResult.Ready("CAST('${datePart}T$timePart+00:00' AS datetimeoffset)")
            }
            // InstantTypeHandler uses setTimestamp. H2 converts it to a session-local
            // TIMESTAMP, whose wall time cannot be derived without the session zone.
            SqlDialect.H2 -> RenderResult.ValueUnsupported
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    fun renderOffsetDateTime(dialect: SqlDialect, value: OffsetDateTime): RenderResult {
        if (dialect == SqlDialect.MYSQL) {
            return RenderResult.ValueUnsupported
        }
        val datePart = DateTimeFormatter.ISO_LOCAL_DATE.format(value.toLocalDate())
        val timePart = formatLocalTime(value.toLocalTime())
        return when (dialect) {
            SqlDialect.POSTGRESQL -> renderPostgresOffset(value, datePart, timePart)
            SqlDialect.ORACLE -> {
                val utcYear = try {
                    value.withOffsetSameInstant(ZoneOffset.UTC).year
                } catch (_: DateTimeException) {
                    return RenderResult.ValueUnsupported
                }
                if (value.offset.totalSeconds !in oracleOffsets ||
                    !isSupportedOracleYear(value.year) || !isSupportedOracleYear(utcYear)
                ) {
                    return RenderResult.ValueUnsupported
                }
                val offsetText = formatNumericOffset(value.offset, allowSeconds = false)
                    ?: return RenderResult.ValueUnsupported
                timestampLiteral(datePart, "$timePart $offsetText")
            }
            SqlDialect.MSSQL -> renderMssqlOffsetDateTime(value, datePart, timePart)
            SqlDialect.H2 -> {
                val offsetText = formatNumericOffset(value.offset, allowSeconds = true)
                    ?: return RenderResult.ValueUnsupported
                RenderResult.Ready("TIMESTAMP WITH TIME ZONE '$datePart $timePart$offsetText'")
            }
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderPostgresOffset(value: OffsetDateTime, date: String, time: String): RenderResult {
        // Normalize extended years and offsets beyond PostgreSQL's 15:59:59 displacement
        // to UTC. A local date outside the timestamp range can still represent a valid instant.
        if (value.year !in 1..9999 || kotlin.math.abs(value.offset.totalSeconds) >= 16 * 3600) {
            val utc = try {
                value.withOffsetSameInstant(ZoneOffset.UTC)
            } catch (_: DateTimeException) {
                return RenderResult.ValueUnsupported
            }
            return renderPostgresTimestamp(utc.toLocalDateTime(), zoned = true)
        }
        if (value.nano % NANOS_PER_MICROSECOND != 0) return RenderResult.ValueUnsupported
        val offset = formatNumericOffset(value.offset, allowSeconds = true) ?: return RenderResult.ValueUnsupported
        return RenderResult.Ready("TIMESTAMPTZ '${date}T$time$offset'")
    }

    private fun renderPostgresDate(value: LocalDate): RenderResult {
        if (value < postgresStart.toLocalDate() || value > postgresLastDate) return RenderResult.ValueUnsupported
        return dateLiteral(postgresDate.format(value).removePrefix("+") + postgresEra(value.year))
    }

    private fun postgresEra(year: Int): String = if (year <= 0) " BC" else ""

    private fun renderPostgresTimestamp(value: LocalDateTime, zoned: Boolean): RenderResult {
        if (value < postgresStart || value >= postgresEnd || value.nano % NANOS_PER_MICROSECOND != 0) {
            return RenderResult.ValueUnsupported
        }
        val date = postgresDate.format(value).removePrefix("+")
        val era = postgresEra(value.year)
        if (zoned) {
            val time = DateTimeFormatter.ISO_INSTANT.format(value.toInstant(ZoneOffset.UTC)).substringAfter('T')
            return RenderResult.Ready("TIMESTAMPTZ '${date}T$time$era'")
        }
        return timestampLiteral(date, formatLocalTime(value.toLocalTime()) + era)
    }

    private fun renderMssqlOffsetDateTime(value: OffsetDateTime, datePart: String, timePart: String): RenderResult {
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
        return RenderResult.Ready("CAST('${datePart}T$timePart$offsetText' AS datetimeoffset)")
    }

    // Precision is validated before rendering. Never round or truncate the caller's value.
    private fun formatLocalTime(time: LocalTime): String = DateTimeFormatter.ISO_LOCAL_TIME.format(time)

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

    private fun isSupportedMssqlYear(year: Int): Boolean =
        year in MSSQL_MIN_YEAR..MSSQL_MAX_YEAR

    private fun isSupportedMysqlYear(year: Int): Boolean =
        year in MYSQL_MIN_YEAR..MYSQL_MAX_YEAR

    private fun isSupportedOracleYear(year: Int): Boolean =
        year in ORACLE_MIN_YEAR..ORACLE_MAX_YEAR
}
