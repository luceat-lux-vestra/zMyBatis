package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailure
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import org.apache.ibatis.builder.BuilderException
import org.apache.ibatis.builder.ParameterExpression
import org.apache.ibatis.parsing.GenericTokenParser

/**
 * Rejects `#{...}` ParameterMapping options that would require loading arbitrary application or
 * reflective runtime classes.
 *
 * Uses stock MyBatis [GenericTokenParser] and [ParameterExpression] so escaping (`\#{`, `\}`) and
 * option tokenization match MyBatis 3.6.0 across both XML and Java annotation paths.
 */
internal object MyBatisParameterMappingCapabilityAdmission {
    private const val CUSTOM_TYPE_HANDLER_UNSUPPORTED = "mybatis-custom-type-handler-unsupported"
    private const val CUSTOM_JAVA_TYPE_UNSUPPORTED = "mybatis-custom-java-type-unsupported"

    private val boundOpen = String(charArrayOf('#', '{'))
    private val rawOpen = String(charArrayOf('$', '{'))
    private val validStockTypeHandler = Regex("""^org\.apache\.ibatis\.type\.[A-Za-z0-9_$.]+$""")

    private val safeJavaTypeAliases = setOf(
        "_byte", "_char", "_character", "_long", "_short", "_int", "_integer",
        "_double", "_float", "_boolean",
        "byte", "char", "character", "long", "short", "int", "integer",
        "double", "float", "boolean",
        "string", "byte[]", "char[]", "object",
        "date", "decimal", "bigdecimal", "biginteger",
        "map", "hashmap", "list", "arraylist", "collection", "iterator",
    )

    private val safeJdkJavaTypes = setOf(
        "java.lang.Object",
        "java.lang.String",
        "java.lang.CharSequence",
        "java.lang.Boolean",
        "java.lang.Byte",
        "java.lang.Short",
        "java.lang.Integer",
        "java.lang.Long",
        "java.lang.Float",
        "java.lang.Double",
        "java.lang.Character",
        "java.lang.Number",
        "java.math.BigDecimal",
        "java.math.BigInteger",
        "java.time.LocalDate",
        "java.time.LocalTime",
        "java.time.LocalDateTime",
        "java.time.OffsetDateTime",
        "java.time.OffsetTime",
        "java.time.ZonedDateTime",
        "java.time.Instant",
        "java.time.Year",
        "java.time.YearMonth",
        "java.time.MonthDay",
        "java.sql.Date",
        "java.sql.Time",
        "java.sql.Timestamp",
        "java.util.Date",
        "java.util.UUID",
        "java.util.List",
        "java.util.ArrayList",
        "java.util.Collection",
        "java.util.Set",
        "java.util.HashSet",
        "java.util.LinkedHashSet",
        "java.util.Map",
        "java.util.HashMap",
        "java.util.LinkedHashMap",
        "java.util.Iterator",
        "[B",
        "[C",
        "java.lang.Byte[]",
        "java.lang.Character[]",
        "java.lang.String[]",
        "java.lang.Integer[]",
        "java.lang.Long[]",
        "java.lang.Object[]",
    )

    sealed interface Violation {
        data object CustomTypeHandler : Violation
        data object UnsupportedJavaType : Violation
    }

    fun isSafeTypeHandler(value: String): Boolean {
        val trimmed = value.trim()
        return validStockTypeHandler.matches(trimmed) && ".." !in trimmed
    }

    fun isSafeJavaType(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.lowercase() in safeJavaTypeAliases || trimmed in safeJdkJavaTypes
    }

    fun failureForSourceTexts(texts: Iterable<String>): PreparationFailure? {
        for (text in texts) {
            failureForSourceText(text)?.let { return it }
        }
        return null
    }

    fun failureForSourceText(text: String): PreparationFailure? =
        when (inspectSourceText(text)) {
            null -> null
            Violation.CustomTypeHandler -> PreparationFailure(
                kind = PreparationFailureKind.UNSUPPORTED_TYPE_HANDLER,
                code = CUSTOM_TYPE_HANDLER_UNSUPPORTED,
            )
            Violation.UnsupportedJavaType -> PreparationFailure(
                kind = PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                code = CUSTOM_JAVA_TYPE_UNSUPPORTED,
            )
        }

    fun inspectSourceText(text: String): Violation? {
        if (boundOpen !in text) return null
        scanBoundTokens(text)?.let { return it }
        if (rawOpen in text) {
            // Also scan after flattening `${...}` so `#{${field},typeHandler=Evil}` cannot hide
            // options behind the inner `}` delimiter.
            val rawFlattened = GenericTokenParser(rawOpen, "}") { "zmybatis_raw_placeholder" }.parse(text)
            scanBoundTokens(rawFlattened)?.let { return it }
        }
        return null
    }

    private fun scanBoundTokens(text: String): Violation? {
        var violation: Violation? = null
        GenericTokenParser(boundOpen, "}") { payload ->
            if (violation == null) {
                violation = inspectPayload(payload)
            }
            "?"
        }.parse(text)
        return violation
    }

    private fun inspectPayload(payload: String): Violation? {
        val parsed = try {
            ParameterExpression(payload)
        } catch (_: BuilderException) {
            // Stock MyBatis calls ParameterExpression before resolving any class, so malformed
            // placeholder options will fail with BuilderException before class loading.
            return null
        }

        for ((rawKey, rawValue) in parsed) {
            val key = rawKey.trim().lowercase()
            val value = rawValue?.trim().orEmpty()
            when (key) {
                "typehandler" -> if (!isSafeTypeHandler(value)) {
                    return Violation.CustomTypeHandler
                }
                "javatype" -> if (!isSafeJavaType(value)) {
                    return Violation.UnsupportedJavaType
                }
            }
        }
        return null
    }
}
