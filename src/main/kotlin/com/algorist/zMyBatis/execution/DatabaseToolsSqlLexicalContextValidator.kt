package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidationResult
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidator
import com.intellij.database.Dbms
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.openapi.project.Project
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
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
private fun com.intellij.lexer.Lexer.matchesSqlKeyword(keyword: String): Boolean =
    tokenEnd - tokenStart == keyword.length && tokenSequence.contentEquals(keyword, ignoreCase = true)

internal class DatabaseToolsSqlLexicalContextValidator(
    private val project: Project,
) : SqlLexicalContextValidator {

    override fun validateBindMarkerOffsets(
        sql: String,
        dialect: SqlDialect,
        bindMarkerOffsets: List<Int>,
    ): SqlLexicalContextValidationResult {
        if (bindMarkerOffsets.isEmpty()) return SqlLexicalContextValidationResult.VALID
        val lexer = createSqlLexer(dialect) ?: return SqlLexicalContextValidationResult.REJECTED
        val expectedOffsets = validatedMarkerOffsetSet(sql, bindMarkerOffsets)
            ?: return SqlLexicalContextValidationResult.REJECTED

        val mysqlIntegers = if (dialect == SqlDialect.MYSQL) MysqlIntegerContext() else null
        val arrays = if (dialect == SqlDialect.H2) H2Arrays() else null
        var matchedOffsets = 0
        lexer.start(sql)
        while (true) {
            val tokenType = lexer.tokenType ?: break
            val start = lexer.tokenStart
            val end = lexer.tokenEnd
            if (isUnsafeToken(sql, dialect, tokenType, start, end)) {
                return SqlLexicalContextValidationResult.REJECTED
            }
            val isMarker = tokenType == SqlCommonTokens.SQL_QUESTION_MARK && end == start + 1 && start in expectedOffsets
            if (arrays?.accepts(lexer, tokenType, isMarker) == false) return SqlLexicalContextValidationResult.REJECTED
            if (isMarker) matchedOffsets++
            mysqlIntegers?.observe(lexer, tokenType, isMarker)
            lexer.advance()
        }
        if (arrays?.isOpen == true || matchedOffsets != expectedOffsets.size) return SqlLexicalContextValidationResult.REJECTED
        return SqlLexicalContextValidationResult.validWithMysqlLimits(
            mysqlIntegers?.limitOffsets.orEmpty(),
            mysqlIntegers?.bareIntegerOffsets.orEmpty(),
        )
    }

    // Only an ARRAY constructor establishes bracket context. A compatibility mode can
    // read its contents as an identifier, so never substitute a marker inside it.
    private class H2Arrays {
        private var afterArray = false
        private var depth = 0
        val isOpen: Boolean get() = depth > 0

        fun accepts(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean): Boolean {
            if (token in SqlTokens.WS_OR_COMMENTS) return true
            val text = lexer.tokenSequence
            when (text.firstOrNull()) {
                '[' -> {
                    if (!afterArray || text.length != 1) return false
                    depth++
                }
                ']' -> {
                    if (!isOpen || text.length != 1) return false
                    depth--
                }
            }
            afterArray = text.contentEquals("ARRAY", ignoreCase = true)
            return !isMarker || !isOpen
        }
    }

    /** Match LIMIT count, LIMIT offset, count and LIMIT count OFFSET offset on executable tokens. */
    private class MysqlPagination {
        val offsets = mutableSetOf<Int>()
        private enum class Position { OUTSIDE, FIRST, SEPARATOR, SECOND }
        private var position = Position.OUTSIDE

        fun observe(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean) {
            if (token in SqlTokens.WS_OR_COMMENTS) return
            if (lexer.matchesSqlKeyword("LIMIT")) {
                position = Position.FIRST
                return
            }
            position = when (position) {
                Position.OUTSIDE -> Position.OUTSIDE
                Position.FIRST, Position.SECOND -> {
                    if (isMarker) offsets.add(lexer.tokenStart)
                    if (position == Position.FIRST && (isMarker || token == SqlTokens.SQL_INTEGER_TOKEN)) {
                        Position.SEPARATOR
                    } else {
                        Position.OUTSIDE
                    }
                }
                Position.SEPARATOR -> if (token == SqlCommonTokens.SQL_COMMA || lexer.matchesSqlKeyword("OFFSET")) {
                    Position.SECOND
                } else {
                    Position.OUTSIDE
                }
            }
        }
    }

    /** Match MariaDB standard `OFFSET ? ROW(S)` and `FETCH FIRST|NEXT ? ROW(S)` bare-integer slots. */
    private class MysqlFetchOffset {
        val offsets = mutableSetOf<Int>()
        private enum class State { OUTSIDE, AFTER_OFFSET, AFTER_FETCH, AFTER_FETCH_DIR, PENDING_MARKER }
        private var state = State.OUTSIDE
        private var pendingMarker: Int? = null

        fun observe(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean) {
            if (token in SqlTokens.WS_OR_COMMENTS) return
            when {
                lexer.matchesSqlKeyword("OFFSET") -> reset(State.AFTER_OFFSET)
                lexer.matchesSqlKeyword("FETCH") -> reset(State.AFTER_FETCH)
                state == State.AFTER_FETCH &&
                    (lexer.matchesSqlKeyword("FIRST") || lexer.matchesSqlKeyword("NEXT")) -> reset(State.AFTER_FETCH_DIR)
                (state == State.AFTER_OFFSET || state == State.AFTER_FETCH_DIR) && isMarker -> {
                    pendingMarker = lexer.tokenStart
                    state = State.PENDING_MARKER
                }
                state == State.PENDING_MARKER &&
                    (lexer.matchesSqlKeyword("ROW") || lexer.matchesSqlKeyword("ROWS")) -> {
                    pendingMarker?.let(offsets::add)
                    reset(State.OUTSIDE)
                }
                else -> reset(State.OUTSIDE)
            }
        }

        private fun reset(next: State) {
            pendingMarker = null
            state = next
        }
    }

    /**
     * Collect MySQL bind markers proven to require bare integer literals (`LIMIT`/`OFFSET`,
     * MariaDB `OFFSET`/`FETCH` row counts, `ROWS`/`RANGE` window-frame bounds, and
     * `LAG`/`LEAD`/`NTILE`/`NTH_VALUE` literal-only args).
     * All other non-negative MySQL integers fail closed to `(n + 0)`.
     */
    private class MysqlIntegerContext {
        private val pagination = MysqlPagination()
        private val fetchOffset = MysqlFetchOffset()
        private val windowFrame = MysqlWindowFrame()
        private val windowFunctionArg = MysqlWindowFunctionArg()
        val limitOffsets: Set<Int> get() = pagination.offsets
        val bareIntegerOffsets: Set<Int> get() = windowFrame.offsets + windowFunctionArg.offsets + fetchOffset.offsets

        fun observe(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean) {
            pagination.observe(lexer, token, isMarker)
            fetchOffset.observe(lexer, token, isMarker)
            windowFrame.observe(lexer, token, isMarker)
            windowFunctionArg.observe(lexer, token, isMarker)
        }
    }

    /**
     * Match MySQL `ROWS` and `RANGE` window-frame bounds inside `OVER (...)` and
     * comma-separated `WINDOW w1 AS (...), w2 AS (...)` definitions.
     */
    private class MysqlWindowFrame {
        val offsets = mutableSetOf<Int>()
        private enum class Scope { NONE, AFTER_OVER, WINDOW_NAME, AFTER_WINDOW_NAME, EXPECT_OPEN, AFTER_WINDOW_SPEC }
        private enum class Frame {
            OUTSIDE,
            AFTER_UNIT,
            SINGLE_MARKER,
            BETWEEN_FIRST,
            BETWEEN_FIRST_MARKER,
            BETWEEN_AFTER_UNBOUNDED,
            BETWEEN_AFTER_CURRENT,
            BETWEEN_EXPECT_AND,
            BETWEEN_SECOND,
            BETWEEN_SECOND_MARKER,
        }

        private data class WindowState(
            val depth: Int,
            val inNamedWindow: Boolean,
            var frame: Frame = Frame.OUTSIDE,
            var pendingMarker: Int? = null,
        )

        private var scope = Scope.NONE
        private var parenDepth = 0
        private val windows = ArrayDeque<WindowState>()

        fun observe(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean) {
            if (token in SqlTokens.WS_OR_COMMENTS) return
            if (trackWindowDepth(lexer)) return
            val current = windows.lastOrNull()
            if (current != null && current.depth == parenDepth) {
                advanceFrame(current, lexer, token, isMarker)
            } else {
                current?.let(::resetFrame)
            }
            scope = nextScope(lexer, token)
        }

        private fun trackWindowDepth(lexer: com.intellij.lexer.Lexer): Boolean {
            if (lexer.tokenEnd - lexer.tokenStart != 1) return false
            return when (lexer.tokenSequence.firstOrNull()) {
                '(' -> {
                    openParen()
                    true
                }
                ')' -> {
                    closeParen()
                    true
                }
                else -> false
            }
        }

        private fun openParen() {
            parenDepth++
            if (scope == Scope.AFTER_OVER || scope == Scope.EXPECT_OPEN) {
                windows.addLast(WindowState(parenDepth, inNamedWindow = scope == Scope.EXPECT_OPEN))
            } else {
                windows.lastOrNull()?.let(::resetFrame)
            }
            scope = Scope.NONE
        }

        private fun closeParen() {
            val closed = windows.lastOrNull()?.takeIf { it.depth == parenDepth }?.let { windows.removeLast() }
            if (parenDepth > 0) parenDepth--
            scope = if (closed?.inNamedWindow == true) Scope.AFTER_WINDOW_SPEC else Scope.NONE
            windows.lastOrNull()?.let(::resetFrame)
        }

        private fun nextScope(lexer: com.intellij.lexer.Lexer, token: IElementType): Scope = when {
            lexer.matchesSqlKeyword("OVER") -> Scope.AFTER_OVER
            lexer.matchesSqlKeyword("WINDOW") -> Scope.WINDOW_NAME
            scope == Scope.AFTER_WINDOW_SPEC && token == SqlCommonTokens.SQL_COMMA -> Scope.WINDOW_NAME
            scope == Scope.WINDOW_NAME -> Scope.AFTER_WINDOW_NAME
            scope == Scope.AFTER_WINDOW_NAME && lexer.matchesSqlKeyword("AS") -> Scope.EXPECT_OPEN
            else -> Scope.NONE
        }

        private fun advanceFrame(
            state: WindowState,
            lexer: com.intellij.lexer.Lexer,
            token: IElementType,
            isMarker: Boolean,
        ) {
            if (isFrameUnit(lexer)) {
                state.pendingMarker = null
                state.frame = Frame.AFTER_UNIT
                return
            }
            state.frame = when (state.frame) {
                Frame.OUTSIDE -> Frame.OUTSIDE
                Frame.AFTER_UNIT -> afterFrameUnit(state, lexer, isMarker)
                Frame.SINGLE_MARKER -> recordDirection(state, lexer, Frame.OUTSIDE)
                Frame.BETWEEN_FIRST -> betweenFirst(state, lexer, token, isMarker)
                Frame.BETWEEN_FIRST_MARKER -> recordDirection(state, lexer, Frame.BETWEEN_EXPECT_AND)
                Frame.BETWEEN_AFTER_UNBOUNDED -> expect(isDirection(lexer), Frame.BETWEEN_EXPECT_AND)
                Frame.BETWEEN_AFTER_CURRENT -> expect(lexer.matchesSqlKeyword("ROW"), Frame.BETWEEN_EXPECT_AND)
                Frame.BETWEEN_EXPECT_AND -> expect(lexer.matchesSqlKeyword("AND"), Frame.BETWEEN_SECOND)
                Frame.BETWEEN_SECOND -> betweenSecond(state, lexer, isMarker)
                Frame.BETWEEN_SECOND_MARKER -> recordDirection(state, lexer, Frame.OUTSIDE)
            }
        }

        private fun expect(matched: Boolean, next: Frame): Frame = if (matched) next else Frame.OUTSIDE

        private fun betweenSecond(state: WindowState, lexer: com.intellij.lexer.Lexer, isMarker: Boolean): Frame =
            if (isMarker) mark(state, lexer, Frame.BETWEEN_SECOND_MARKER) else Frame.OUTSIDE

        private fun afterFrameUnit(state: WindowState, lexer: com.intellij.lexer.Lexer, isMarker: Boolean): Frame = when {
            isMarker -> mark(state, lexer, Frame.SINGLE_MARKER)
            lexer.matchesSqlKeyword("BETWEEN") -> Frame.BETWEEN_FIRST
            else -> Frame.OUTSIDE
        }

        private fun betweenFirst(
            state: WindowState,
            lexer: com.intellij.lexer.Lexer,
            token: IElementType,
            isMarker: Boolean,
        ): Frame = when {
            isMarker -> mark(state, lexer, Frame.BETWEEN_FIRST_MARKER)
            isNumericLiteral(token) -> {
                state.pendingMarker = null
                Frame.BETWEEN_FIRST_MARKER
            }
            lexer.matchesSqlKeyword("UNBOUNDED") -> Frame.BETWEEN_AFTER_UNBOUNDED
            lexer.matchesSqlKeyword("CURRENT") -> Frame.BETWEEN_AFTER_CURRENT
            else -> Frame.OUTSIDE
        }

        private fun isNumericLiteral(token: IElementType): Boolean =
            token == SqlTokens.SQL_INTEGER_TOKEN ||
                token == SqlTokens.SQL_FLOAT_TOKEN ||
                token == SqlTokens.SQL_DOT_INTS

        private fun mark(state: WindowState, lexer: com.intellij.lexer.Lexer, next: Frame): Frame {
            state.pendingMarker = lexer.tokenStart
            return next
        }

        private fun recordDirection(state: WindowState, lexer: com.intellij.lexer.Lexer, matched: Frame): Frame {
            val recorded = isDirection(lexer)
            if (recorded) state.pendingMarker?.let(offsets::add)
            state.pendingMarker = null
            return if (recorded) matched else Frame.OUTSIDE
        }

        private fun resetFrame(state: WindowState) {
            state.pendingMarker = null
            state.frame = Frame.OUTSIDE
        }

        private fun isFrameUnit(lexer: com.intellij.lexer.Lexer): Boolean =
            lexer.matchesSqlKeyword("ROWS") || lexer.matchesSqlKeyword("RANGE")

        private fun isDirection(lexer: com.intellij.lexer.Lexer): Boolean =
            lexer.matchesSqlKeyword("PRECEDING") || lexer.matchesSqlKeyword("FOLLOWING")
    }

    /** Match MySQL literal-only window-function arguments (`NTILE(n)`, `LAG/LEAD/NTH_VALUE(x, n)`). */
    private class MysqlWindowFunctionArg {
        val offsets = mutableSetOf<Int>()
        private data class CallFrame(
            val targetArg: Int,
            val depth: Int,
            var argIndex: Int = 0,
            var tokenCount: Int = 0,
            var loneMarker: Int? = null,
        )

        private var parenDepth = 0
        private var pendingTargetArg: Int? = null
        private val calls = ArrayDeque<CallFrame>()

        fun observe(lexer: com.intellij.lexer.Lexer, token: IElementType, isMarker: Boolean) {
            if (token in SqlTokens.WS_OR_COMMENTS) return
            if (handleDelimiter(lexer, token)) return
            recordToken(lexer, isMarker)
            pendingTargetArg = targetArgFor(lexer)
        }

        private fun handleDelimiter(lexer: com.intellij.lexer.Lexer, token: IElementType): Boolean {
            if (lexer.tokenEnd - lexer.tokenStart != 1) return false
            return when (lexer.tokenSequence.firstOrNull()) {
                '(' -> {
                    onOpenParen()
                    true
                }
                ')' -> {
                    onCloseParen()
                    true
                }
                ',' -> {
                    onComma(token)
                    true
                }
                else -> false
            }
        }

        private fun onOpenParen() {
            parenDepth++
            val target = pendingTargetArg
            pendingTargetArg = null
            if (target != null) {
                calls.addLast(CallFrame(target, parenDepth))
            } else {
                markNonMarkerToken(parenDepth - 1)
            }
        }

        private fun onCloseParen() {
            if (calls.lastOrNull()?.depth == parenDepth) {
                flush(calls.removeLast())
            }
            if (parenDepth > 0) parenDepth--
            pendingTargetArg = null
        }

        private fun onComma(token: IElementType) {
            if (token == SqlCommonTokens.SQL_COMMA) {
                calls.lastOrNull()?.takeIf { it.depth == parenDepth }?.let { top ->
                    flush(top)
                    top.argIndex++
                    top.tokenCount = 0
                    top.loneMarker = null
                }
            }
            pendingTargetArg = null
        }

        private fun recordToken(lexer: com.intellij.lexer.Lexer, isMarker: Boolean) {
            calls.lastOrNull()?.takeIf { it.depth == parenDepth }?.let { top ->
                top.tokenCount++
                top.loneMarker = if (isMarker && top.tokenCount == 1) lexer.tokenStart else null
            }
        }

        private fun markNonMarkerToken(depth: Int) {
            calls.lastOrNull()?.takeIf { it.depth == depth }?.let { top ->
                top.tokenCount++
                top.loneMarker = null
            }
        }

        private fun flush(frame: CallFrame) {
            if (frame.argIndex == frame.targetArg && frame.tokenCount == 1) {
                frame.loneMarker?.let(offsets::add)
            }
        }

        private fun targetArgFor(lexer: com.intellij.lexer.Lexer): Int? = when {
            lexer.matchesSqlKeyword("NTILE") -> 0
            lexer.matchesSqlKeyword("LAG") || lexer.matchesSqlKeyword("LEAD") || lexer.matchesSqlKeyword("NTH_VALUE") -> 1
            else -> null
        }
    }

    private fun createSqlLexer(dialect: SqlDialect): com.intellij.lexer.Lexer? {
        if (dialect == SqlDialect.ANSI) return null
        val dbms = dbmsFor(dialect) ?: return null
        val languageDialect = SqlLanguageDialect.EP.forDbms(dbms) ?: return null
        val parserDefinition = LanguageParserDefinitions.INSTANCE.forLanguage(languageDialect) ?: return null
        return parserDefinition.createLexer(project)
    }

    private fun validatedMarkerOffsetSet(sql: String, bindMarkerOffsets: List<Int>): Set<Int>? {
        val expectedOffsets = HashSet<Int>(bindMarkerOffsets.size)
        for (offset in bindMarkerOffsets) {
            if (offset !in sql.indices || sql[offset] != '?') return null
            expectedOffsets += offset
        }
        return expectedOffsets
    }

    private fun isUnsafeToken(
        sql: String,
        dialect: SqlDialect,
        tokenType: IElementType,
        start: Int,
        end: Int,
    ): Boolean = when {
        tokenType == SqlTokens.SQL_UNCLOSED_TOKEN || tokenType == TokenType.BAD_CHARACTER -> true
        dialect == SqlDialect.MYSQL -> isUnsafeMySqlToken(sql, tokenType, start, end)
        else -> false
    }

    private fun isUnsafeMySqlToken(
        sql: String,
        tokenType: IElementType,
        start: Int,
        end: Int,
    ): Boolean = when {
        tokenType == SqlTokens.MYSQL_PRAGMA_BEGIN || tokenType == SqlTokens.MYSQL_PRAGMA_END -> true
        tokenType in SqlTokens.BLOCK_COMMENT_TOKENS -> isMySqlConditionalComment(sql, start, end)
        tokenType in SqlTokens.STRING_TOKENS || tokenType == SqlTokens.SQL_IDENT_DELIMITED ->
            hasAmbiguousMySqlBackslashQuote(sql, start, end)
        else -> false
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
        if (start >= end || sql[start] == '`') return false
        var quoteIndex = start
        while (quoteIndex < end && sql[quoteIndex] != '\'' && sql[quoteIndex] != '"') {
            quoteIndex++
        }
        if (quoteIndex >= end - 1) return false
        val quote = sql[quoteIndex]
        var trailingBackslashes = 0
        for (i in (quoteIndex + 1) until end) {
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
