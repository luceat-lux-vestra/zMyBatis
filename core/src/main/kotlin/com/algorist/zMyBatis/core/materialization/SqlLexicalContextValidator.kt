package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect

/** Marker roles come from the same lexer pass that proved the offsets executable. */
class SqlLexicalContextValidationResult private constructor(
    val isValid: Boolean,
    private val mysqlLimitOffsets: Set<Int>,
    private val mysqlBareIntegerOffsets: Set<Int> = emptySet(),
) {
    fun isMysqlLimit(offset: Int): Boolean = offset in mysqlLimitOffsets
    fun isMysqlBareInteger(offset: Int): Boolean = offset in mysqlBareIntegerOffsets

    companion object {
        val VALID = SqlLexicalContextValidationResult(true, emptySet())
        val REJECTED = SqlLexicalContextValidationResult(false, emptySet())

        fun validWithMysqlLimits(
            offsets: Set<Int>,
            bareIntegerOffsets: Set<Int> = emptySet(),
        ): SqlLexicalContextValidationResult =
            if (offsets.isEmpty() && bareIntegerOffsets.isEmpty()) VALID
            else SqlLexicalContextValidationResult(true, offsets.toSet(), bareIntegerOffsets.toSet())
    }
}

/**
 * Pure `:core` SPI for dialect-aware SQL lexical-context validation of slot-tracked bind markers.
 *
 * Production IDE execution injects `DatabaseToolsSqlLexicalContextValidator`, which delegates
 * tokenization to JetBrains Database Tools' official `SqlLanguageDialect` lexers rather than
 * maintaining a hand-rolled SQL tokenizer inside `:core`.
 */
fun interface SqlLexicalContextValidator {
    fun validateBindMarkerOffsets(
        sql: String,
        dialect: SqlDialect,
        bindMarkerOffsets: List<Int>,
    ): SqlLexicalContextValidationResult

    companion object {
        val FAIL_CLOSED: SqlLexicalContextValidator = SqlLexicalContextValidator { _, _, offsets ->
            if (offsets.isEmpty()) {
                SqlLexicalContextValidationResult.VALID
            } else {
                SqlLexicalContextValidationResult.REJECTED
            }
        }
    }
}
