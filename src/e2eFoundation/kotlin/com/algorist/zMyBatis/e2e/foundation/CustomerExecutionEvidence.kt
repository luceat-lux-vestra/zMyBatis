package com.algorist.zMyBatis.e2e.foundation

import java.util.Locale

internal const val FOUNDATION_CUSTOMER_SQL = "SELECT * FROM customers"

internal data class CustomerStatementEntry(val queryId: Long, val query: String, val calls: Long)

internal data class CustomerStatsEpoch(val dealloc: Long, val reset: String)

internal fun canonicalCustomerRows(rows: List<List<String>>): List<List<String>> =
    rows.sortedWith(compareBy<List<String>> { it.firstOrNull().orEmpty() }.thenBy { it.joinToString("\u0000") })

private fun normalizedCustomerQuery(query: String): String =
    query.trim().removeSuffix(";").trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

internal fun isLiteralCustomerQuery(entry: CustomerStatementEntry): Boolean =
    normalizedCustomerQuery(entry.query) == normalizedCustomerQuery(FOUNDATION_CUSTOMER_SQL)

/** Fail closed on changed identity, missing/ambiguous entries, wrong role counts or lost stats. */
internal fun verifyCustomerCompleted(
    queryId: Long,
    baseline: CustomerStatsEpoch,
    before: CustomerStatsEpoch,
    after: CustomerStatsEpoch,
    targetEntries: List<CustomerStatementEntry>,
    decoyEntries: List<CustomerStatementEntry>,
    expected: Long,
) {
    require(queryId != 0L && expected in 0 until Long.MAX_VALUE)
    check(before == baseline && after == baseline) { "Execution statistics reset or evicted" }
    fun count(entries: List<CustomerStatementEntry>): Long {
        val row = entries.filter { it.queryId == queryId || isLiteralCustomerQuery(it) }.single()
        check(row.queryId == queryId && isLiteralCustomerQuery(row)) { "Unexpected parsed relation or query identity" }
        return row.calls
    }
    val selected = count(targetEntries)
    val decoy = count(decoyEntries)
    check(selected == expected + 1 && decoy == 1L) {
        "Expected $expected completed customer executions after calibration; selected=${selected - 1}, decoy=${decoy - 1}"
    }
}
