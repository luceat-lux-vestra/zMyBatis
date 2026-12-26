package com.algorist.zMyBatis.core.materialization

import com.algorist.zMyBatis.core.execution.SqlDialect

enum class SqlLexicalContextValidationResult {
    VALID,
    REJECTED,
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
