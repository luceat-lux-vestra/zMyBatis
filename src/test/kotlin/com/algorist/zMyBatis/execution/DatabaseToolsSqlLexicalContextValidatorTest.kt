package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidationResult
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Verifies [DatabaseToolsSqlLexicalContextValidator] against JetBrains Database Tools' real
 * `SqlLanguageDialect` lexers across all 6 supported SQL dialect families (PostgreSQL, MySQL,
 * Oracle, MSSQL, H2, SQLite), including #630 regressions and fail-closed lexical guards.
 */
class DatabaseToolsSqlLexicalContextValidatorTest : BasePlatformTestCase() {

    fun testPostgreSqlStandardConformingStringsJsonbAndContextRejection() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        // #630 regressions: trailing backslash in standard_conforming_strings literal + JSONB '?'
        val pathSql = "SELECT 'C:\\', ? FROM items WHERE payload ? 'flag' AND id = ?"
        val pathOffsets = listOf(pathSql.indexOf(", ?") + 2, pathSql.lastIndexOf('?'))
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(pathSql, SqlDialect.POSTGRESQL, pathOffsets),
        )

        val escapeSql = "SELECT 'a\\', ?, 'b?c', E'x\\'y', ? FETCH FIRST ? ROWS ONLY"
        val escapeOffsets = listOf(
            escapeSql.indexOf("?, 'b?c'"),
            escapeSql.indexOf(", ? FETCH") + 2,
            escapeSql.indexOf("FIRST ?") + 6,
        )
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(escapeSql, SqlDialect.POSTGRESQL, escapeOffsets),
        )

        val intervalSql = "SELECT NOW() + INTERVAL ? DAY"
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(
                intervalSql,
                SqlDialect.POSTGRESQL,
                listOf(intervalSql.indexOf('?')),
            ),
        )

        // Reject bind markers inside strings, E-strings, dollar-quoted strings, identifiers, comments
        val rejectedCases = listOf(
            SQL_SELECT_QUOTED_Q,
            "SELECT E'\\'' || E'?'",
            "SELECT \$\$?\$\$",
            "SELECT \$tag\$?\$tag\$",
            SQL_SELECT_DOUBLE_QUOTED_Q,
            SQL_SELECT_LINE_COMMENT_Q,
            SQL_SELECT_BLOCK_COMMENT_Q,
            "SELECT 1 /* outer /* ? */ still comment */",
            "SELECT 'unclosed string ?",
        )
        rejectedCases.forEach { sql ->
            val offset = sql.lastIndexOf('?')
            assertEquals(
                "PostgreSQL must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.POSTGRESQL, listOf(offset)),
            )
        }
    }

    fun testMySqlCommentsBackticksConditionalCommentsAndAmbiguousBackslash() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val validSql = "SELECT `col?`, 'ok', 'a\\\\', ? FROM t WHERE id = ? # ?\n-- ?\n/* ? */"
        val validOffsets = listOf(
            validSql.indexOf(", ? FROM") + 2,
            validSql.indexOf("id = ?") + 5,
        )
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(validSql, SqlDialect.MYSQL, validOffsets),
        )

        // Reject offsets inside strings/identifiers/comments
        listOf(
            SQL_SELECT_QUOTED_Q,
            SQL_SELECT_DOUBLE_QUOTED_Q,
            SQL_SELECT_BACKTICK_Q,
            "SELECT 1 # ?",
            SQL_SELECT_LINE_COMMENT_Q,
            SQL_SELECT_BLOCK_COMMENT_Q,
        ).forEach { sql ->
            assertEquals(
                "MySQL must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.MYSQL, listOf(sql.lastIndexOf('?'))),
            )
        }

        // Fail closed on executable conditional comments /*! ... */ and /*M! ... */
        val pragmaSql = "SELECT /*!50001 1 */ ? FROM t"
        assertEquals(
            SqlLexicalContextValidationResult.REJECTED,
            validator.validateBindMarkerOffsets(pragmaSql, SqlDialect.MYSQL, listOf(pragmaSql.indexOf('?'))),
        )
        val mariaPragmaSql = "SELECT /*M! 1 */ ? FROM t"
        assertEquals(
            SqlLexicalContextValidationResult.REJECTED,
            validator.validateBindMarkerOffsets(mariaPragmaSql, SqlDialect.MYSQL, listOf(mariaPragmaSql.indexOf('?'))),
        )

        // Fail closed on ambiguous backslash-before-quote when NO_BACKSLASH_ESCAPES is unknown
        for (ambiguousSql in listOf(
            "SELECT 'a\\'' , ? FROM t",
            "SELECT N'a\\'' , ? FROM t",
            "SELECT _utf8'a\\'' , ? FROM t",
        )) {
            assertEquals(
                ambiguousSql,
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(ambiguousSql, SqlDialect.MYSQL, listOf(ambiguousSql.indexOf('?'))),
            )
        }
        val quotedIdentSql = "SELECT `a\\'b\\'c`, ? FROM t"
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(quotedIdentSql, SqlDialect.MYSQL, listOf(quotedIdentSql.indexOf('?'))),
        )
    }

    fun testOracleAlternativeQuotingAndComments() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val validSql = "SELECT q'[?]', q'{?}', nq'<?>', \"?\", ? FROM dual -- ?\n/* ? */"
        val bindOffset = validSql.indexOf(BIND_AFTER_QUOTED_IDENT) + 3
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(validSql, SqlDialect.ORACLE, listOf(bindOffset)),
        )

        listOf(
            "SELECT '?' FROM dual",
            "SELECT q'[?]' FROM dual",
            "SELECT q'{?}' FROM dual",
            "SELECT \"?\" FROM dual",
            "SELECT 1 FROM dual -- ?",
            "SELECT 1 FROM dual /* ? */",
        ).forEach { sql ->
            assertEquals(
                "Oracle must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.ORACLE, listOf(sql.lastIndexOf('?'))),
            )
        }
    }

    fun testMssqlBracketsNationalStringsAndNestedComments() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val validSql = "SELECT [col?], N'?', \"?\", ? FROM [orders] /* /* ? */ */ -- ?"
        val bindOffset = validSql.indexOf(BIND_AFTER_QUOTED_IDENT) + 3
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(validSql, SqlDialect.MSSQL, listOf(bindOffset)),
        )

        listOf(
            SQL_SELECT_QUOTED_Q,
            "SELECT N'?'",
            "SELECT [?]",
            SQL_SELECT_DOUBLE_QUOTED_Q,
            "SELECT 1 /* outer /* ? */ */",
            SQL_SELECT_LINE_COMMENT_Q,
        ).forEach { sql ->
            assertEquals(
                "MSSQL must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.MSSQL, listOf(sql.lastIndexOf('?'))),
            )
        }
    }

    fun testH2ArrayConstructorsKeepExternalMarkersExecutable() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        for (sql in listOf("SELECT ARRAY [1], ?", "SELECT ArRaY /* list */ [1, 2], ?", "SELECT ARRAY[ARRAY[1]], ?")) {
            assertEquals(
                sql,
                SqlLexicalContextValidationResult.VALID,
                validator.validateBindMarkerOffsets(sql, SqlDialect.H2, listOf(sql.lastIndexOf('?'))),
            )
        }
        for (sql in listOf("SELECT ARRAY [?]", "SELECT ARRAY [1, ?", "SELECT arr[id], ?", "SELECT ARRAY [1], [id], ?")) {
            assertEquals(
                sql,
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.H2, listOf(sql.lastIndexOf('?'))),
            )
        }
    }

    fun testH2DollarQuotesSlashCommentsBackticksAndCompatBracketRefusal() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val validSql = "SELECT \$\$?\$\$, `?`, \"?\", ? FROM t // ?\n-- ?\n/* /* ? */ */"
        val bindOffset = validSql.indexOf(BIND_AFTER_QUOTED_IDENT) + 3
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(validSql, SqlDialect.H2, listOf(bindOffset)),
        )

        listOf(
            SQL_SELECT_QUOTED_Q,
            "SELECT \$\$?\$\$",
            SQL_SELECT_BACKTICK_Q,
            SQL_SELECT_DOUBLE_QUOTED_Q,
            "SELECT 1 // ?",
            SQL_SELECT_LINE_COMMENT_Q,
            "SELECT 1 /* outer /* ? */ */",
        ).forEach { sql ->
            assertEquals(
                "H2 must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.H2, listOf(sql.lastIndexOf('?'))),
            )
        }

        // Compatibility-mode bracket quoting must fail closed in H2
        val compatSql = "SELECT [id], ? FROM t"
        assertEquals(
            SqlLexicalContextValidationResult.REJECTED,
            validator.validateBindMarkerOffsets(compatSql, SqlDialect.H2, listOf(compatSql.indexOf('?'))),
        )
    }

    fun testSqliteQuotesIdentifiersAndAnsiRefusal() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val validSql = "SELECT '?', X'0102', [col?], `?`, \"?\", ? FROM t -- ?\n/* ? */"
        val bindOffset = validSql.indexOf(BIND_AFTER_QUOTED_IDENT) + 3
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets(validSql, SqlDialect.SQLITE, listOf(bindOffset)),
        )

        listOf(
            SQL_SELECT_QUOTED_Q,
            "SELECT [?]",
            SQL_SELECT_BACKTICK_Q,
            SQL_SELECT_DOUBLE_QUOTED_Q,
            SQL_SELECT_LINE_COMMENT_Q,
            SQL_SELECT_BLOCK_COMMENT_Q,
        ).forEach { sql ->
            assertEquals(
                "SQLite must reject non-executable offset in: $sql",
                SqlLexicalContextValidationResult.REJECTED,
                validator.validateBindMarkerOffsets(sql, SqlDialect.SQLITE, listOf(sql.lastIndexOf('?'))),
            )
        }

        // ANSI dialect fails closed for bound plans
        assertEquals(
            SqlLexicalContextValidationResult.REJECTED,
            validator.validateBindMarkerOffsets("SELECT ?", SqlDialect.ANSI, listOf(7)),
        )
        // Empty offsets pass through
        assertEquals(
            SqlLexicalContextValidationResult.VALID,
            validator.validateBindMarkerOffsets("SELECT 1", SqlDialect.ANSI, emptyList()),
        )
    }

    fun testMysqlMariaDbOffsetFetchBareIntegerClassification() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        val rowsSql = "SELECT id FROM t ORDER BY id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY"
        val firstOffset = rowsSql.indexOf('?')
        val secondOffset = rowsSql.lastIndexOf('?')
        val rowsResult = validator.validateBindMarkerOffsets(rowsSql, SqlDialect.MYSQL, listOf(firstOffset, secondOffset))
        assertTrue(rowsResult.isValid)
        assertFalse(rowsResult.isMysqlLimit(firstOffset))
        assertFalse(rowsResult.isMysqlLimit(secondOffset))
        assertTrue(rowsResult.isMysqlBareInteger(firstOffset))
        assertTrue(rowsResult.isMysqlBareInteger(secondOffset))

        val rowTiesSql = "SELECT id FROM t ORDER BY id OFFSET ? ROW FETCH FIRST ? ROW WITH TIES"
        val rowOffsets = listOf(rowTiesSql.indexOf('?'), rowTiesSql.lastIndexOf('?'))
        val rowResult = validator.validateBindMarkerOffsets(rowTiesSql, SqlDialect.MYSQL, rowOffsets)
        assertTrue(rowResult.isValid)
        assertTrue(rowResult.isMysqlBareInteger(rowOffsets[0]))
        assertTrue(rowResult.isMysqlBareInteger(rowOffsets[1]))

        val percentSql = "SELECT id FROM t ORDER BY id FETCH FIRST ? PERCENT ROWS ONLY"
        val percentOffset = percentSql.indexOf('?')
        val percentResult = validator.validateBindMarkerOffsets(percentSql, SqlDialect.MYSQL, listOf(percentOffset))
        assertTrue(percentResult.isValid)
        assertFalse(percentResult.isMysqlBareInteger(percentOffset))

        val colSql = "SELECT id FROM t WHERE offset = ?"
        val colOffset = colSql.indexOf('?')
        val colResult = validator.validateBindMarkerOffsets(colSql, SqlDialect.MYSQL, listOf(colOffset))
        assertTrue(colResult.isValid)
        assertFalse(colResult.isMysqlBareInteger(colOffset))
    }

    private companion object {
        private const val SQL_SELECT_QUOTED_Q = "SELECT '?'"
        private const val SQL_SELECT_DOUBLE_QUOTED_Q = "SELECT \"?\""
        private const val SQL_SELECT_LINE_COMMENT_Q = "SELECT 1 -- ?"
        private const val SQL_SELECT_BLOCK_COMMENT_Q = "SELECT 1 /* ? */"
        private const val SQL_SELECT_BACKTICK_Q = "SELECT `?`"
        private const val BIND_AFTER_QUOTED_IDENT = "\", ? FROM"
    }
}
