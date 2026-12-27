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
    private const val MSSQL_MIN_YEAR = 1
    private const val MSSQL_MAX_YEAR = 9999
    private const val MSSQL_MAX_OFFSET_SECONDS = 14 * 3600
    private const val MSSQL_MIN_NANO_STEP = 100
    private const val MYSQL_MIN_UNIXTIME_SEC = 0L
    private const val MYSQL_MAX_UNIXTIME_SEC = 2_147_483_647L

    fun renderDate(dialect: SqlDialect, value: LocalDate): RenderResult {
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

    fun renderTime(dialect: SqlDialect, value: LocalTime): RenderResult = when (dialect) {
        SqlDialect.POSTGRESQL, SqlDialect.MYSQL, SqlDialect.H2 ->
            RenderResult.Ready("TIME '${formatLocalTime(value)}'")
        SqlDialect.MSSQL -> {
            if (value.nano % MSSQL_MIN_NANO_STEP != 0) return RenderResult.ValueUnsupported
            RenderResult.Ready("CAST('${formatLocalTime(value, maxFractionDigits = 7)}' AS time)")
        }
        SqlDialect.ORACLE, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
    }

    fun renderDateTime(dialect: SqlDialect, value: LocalDateTime): RenderResult {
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

    fun renderInstant(dialect: SqlDialect, value: Instant): RenderResult {
        if (dialect == SqlDialect.SQLITE || dialect == SqlDialect.ANSI) {
            return RenderResult.MetadataUnsupported
        }
        if (dialect == SqlDialect.MYSQL) {
            return renderMysqlInstant(value)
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

    fun renderOffsetDateTime(dialect: SqlDialect, value: OffsetDateTime): RenderResult {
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
            SqlDialect.MSSQL -> renderMssqlOffsetDateTime(value, datePart)
            SqlDialect.H2 -> {
                val offsetText = formatNumericOffset(value.offset, allowSeconds = true)
                    ?: return RenderResult.ValueUnsupported
                RenderResult.Ready("TIMESTAMP WITH TIME ZONE '$datePart $timePart$offsetText'")
            }
            SqlDialect.MYSQL, SqlDialect.SQLITE, SqlDialect.ANSI -> RenderResult.MetadataUnsupported
        }
    }

    private fun renderMysqlInstant(value: Instant): RenderResult {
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

    private fun renderMssqlOffsetDateTime(value: OffsetDateTime, datePart: String): RenderResult {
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
        return RenderResult.Ready("CAST('${datePart}T$mssqlTime$offsetText' AS datetimeoffset)")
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

    private fun isSupportedMssqlYear(year: Int): Boolean =
        year in MSSQL_MIN_YEAR..MSSQL_MAX_YEAR
}
