package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidationResult
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidator
import com.intellij.database.Dbms
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.openapi.project.Project
import com.intellij.psi.TokenType
import com.intellij.sql.dialects.SqlLanguageDialect
import com.intellij.sql.psi.SqlCommonTokens
import com.intellij.sql.psi.SqlTokens

/**
 * Authoritative IDE implementation of [SqlLexicalContextValidator] backed by JetBrains Database
 * Tools' official per-dialect SQL lexer ([SqlLanguageDialect.EP] + [LanguageParserDefinitions]).
 *
 * Eliminates hand-rolled per-dialect SQL lexers while adding fail-closed guards for
 * session-mode-dependent constructs that no static lexer can resolve safely without live server
 * session state:
 * - Unclosed or malformed tokens (`SQL_UNCLOSED_TOKEN`, `BAD_CHARACTER`)
 * - MySQL/MariaDB executable conditional comments (`/*!...*/`, `/*M!...*/`)
 * - MySQL/MariaDB ambiguous backslash-before-quote when `NO_BACKSLASH_ESCAPES` is unknown
 * - H2 compatibility-mode-only bracket quoting (`[...]`)
 */
internal class DatabaseToolsSqlLexicalContextValidator(
    private val project: Project,
) : SqlLexicalContextValidator {

    override fun validateBindMarkerOffsets(
        sql: String,
        dialect: SqlDialect,
        bindMarkerOffsets: List<Int>,
    ): SqlLexicalContextValidationResult {
        if (bindMarkerOffsets.isEmpty()) return SqlLexicalContextValidationResult.VALID
        if (dialect == SqlDialect.ANSI) return SqlLexicalContextValidationResult.REJECTED

        val dbms = dbmsFor(dialect) ?: return SqlLexicalContextValidationResult.REJECTED
        val languageDialect = SqlLanguageDialect.EP.forDbms(dbms)
            ?: return SqlLexicalContextValidationResult.REJECTED
        val parserDefinition = LanguageParserDefinitions.INSTANCE.forLanguage(languageDialect)
            ?: return SqlLexicalContextValidationResult.REJECTED
        val lexer = parserDefinition.createLexer(project)

        val expectedOffsets = HashSet<Int>(bindMarkerOffsets.size)
        for (offset in bindMarkerOffsets) {
            if (offset !in sql.indices || sql[offset] != '?') {
                return SqlLexicalContextValidationResult.REJECTED
            }
            expectedOffsets += offset
        }

        var matchedOffsets = 0
        lexer.start(sql)
        while (true) {
            val tokenType = lexer.tokenType ?: break
            val start = lexer.tokenStart
            val end = lexer.tokenEnd

            if (tokenType == SqlTokens.SQL_UNCLOSED_TOKEN || tokenType == TokenType.BAD_CHARACTER) {
                return SqlLexicalContextValidationResult.REJECTED
            }

            if (dialect == SqlDialect.MYSQL) {
                if (tokenType == SqlTokens.MYSQL_PRAGMA_BEGIN || tokenType == SqlTokens.MYSQL_PRAGMA_END) {
                    return SqlLexicalContextValidationResult.REJECTED
                }
                if (tokenType in SqlTokens.BLOCK_COMMENT_TOKENS) {
                    if (isMySqlConditionalComment(sql, start, end)) {
                        return SqlLexicalContextValidationResult.REJECTED
                    }
                }
                if (tokenType == SqlTokens.SQL_STRING_TOKEN || tokenType == SqlTokens.SQL_IDENT_DELIMITED) {
                    if (hasAmbiguousMySqlBackslashQuote(sql, start, end)) {
                        return SqlLexicalContextValidationResult.REJECTED
                    }
                }
            }

            if (dialect == SqlDialect.H2) {
                if (start < end && sql[start] == '[') {
                    return SqlLexicalContextValidationResult.REJECTED
                }
            }

            if (tokenType == SqlCommonTokens.SQL_QUESTION_MARK && end == start + 1 && start in expectedOffsets) {
                matchedOffsets++
            }

            lexer.advance()
        }

        return if (matchedOffsets == expectedOffsets.size) {
            SqlLexicalContextValidationResult.VALID
        } else {
            SqlLexicalContextValidationResult.REJECTED
        }
    }

    private fun dbmsFor(dialect: SqlDialect): Dbms? = when (dialect) {
        SqlDialect.POSTGRESQL -> Dbms.POSTGRES
        SqlDialect.MYSQL -> Dbms.MYSQL
        SqlDialect.ORACLE -> Dbms.ORACLE
        SqlDialect.MSSQL -> Dbms.MSSQL
        SqlDialect.H2 -> Dbms.H2
        SqlDialect.SQLITE -> Dbms.SQLITE
        SqlDialect.ANSI -> null
    }

    private fun isMySqlConditionalComment(sql: String, start: Int, end: Int): Boolean {
        val len = end - start
        if (len >= 3 && sql[start] == '/' && sql[start + 1] == '*' && sql[start + 2] == '!') {
            return true
        }
        return len >= 4 &&
            sql[start] == '/' &&
            sql[start + 1] == '*' &&
            (sql[start + 2] == 'M' || sql[start + 2] == 'm') &&
            sql[start + 3] == '!'
    }

    /**
     * When `NO_BACKSLASH_ESCAPES` is unknown in MySQL/MariaDB, an odd run of backslashes
     * immediately before a quote character inside a single- or double-quoted literal changes where
     * the literal terminates between modes. Fail closed on such tokens.
     */
    private fun hasAmbiguousMySqlBackslashQuote(sql: String, start: Int, end: Int): Boolean {
        if (end - start < 2) return false
        val quote = sql[start]
        if (quote != '\'' && quote != '"') return false
        var trailingBackslashes = 0
        for (i in (start + 1) until end) {
            val c = sql[i]
            if (c == '\\') {
                trailingBackslashes++
            } else if (c == quote) {
                if (trailingBackslashes % 2 == 1) {
                    return true
                }
                trailingBackslashes = 0
            } else {
                trailingBackslashes = 0
            }
        }
        return false
    }
}
