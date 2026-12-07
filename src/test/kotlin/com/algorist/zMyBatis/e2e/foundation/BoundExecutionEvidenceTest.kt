package com.algorist.zMyBatis.e2e.foundation

import org.junit.Test

class BoundExecutionEvidenceTest {
    private fun rejects(block: () -> Unit) = check(runCatching(block).isFailure)

    @Test fun explainIdentifiesExactlyOneNonzeroSignedQueryId() {
        check(explainQueryId(listOf("Seq Scan on products", "Query Identifier: 8")) == 8L)
        check(explainQueryId(listOf("Result", "  Query Identifier: -9223372036854775808")) == Long.MIN_VALUE)
        rejects { explainQueryId(listOf("Result")) }
        rejects { explainQueryId(listOf("Query Identifier: 0")) }
        rejects { explainQueryId(listOf("Query Identifier: 8", "Query Identifier: 9")) }
        rejects { explainQueryId(listOf("Query Identifier: invalid")) }
    }

    @Test fun identifiedQueryMustAdvanceExactlyOneDespiteHousekeeping() {
        requireCompletedQuery(8L, mapOf(8L to 1L), mapOf(8L to 2L, 9L to 1L))
        requireCompletedQuery(8L, emptyMap(), mapOf(8L to 1L, 9L to 4L))
        rejects { requireCompletedQuery(8L, mapOf(8L to 1L), mapOf(8L to 3L)) }
        rejects { requireCompletedQuery(8L, emptyMap(), mapOf(9L to 1L)) }
        rejects { requireCompletedQuery(8L, mapOf(8L to 1L), emptyMap()) }
        rejects { requireCompletedQuery(8L, emptyMap(), emptyMap()) }
    }

    @Test fun repeatedShapeCountsAreCumulativeAndDecoyMustStayUnchanged() {
        val baseline = mapOf(8L to 2L, 9L to 1L)
        verifyBoundCounts(baseline, mapOf(8L to 4L, 9L to 2L), listOf(8L, 9L, 8L))
        verifyBoundCounts(baseline, baseline, emptyList())
        rejects { verifyBoundCounts(baseline, mapOf(8L to 3L, 9L to 2L), listOf(8L, 9L, 8L)) }
        rejects { verifyBoundCounts(baseline, mapOf(8L to 5L, 9L to 2L), listOf(8L, 9L, 8L)) }
        rejects { verifyBoundCounts(baseline, mapOf(8L to 3L, 9L to 1L), emptyList()) }
        rejects { verifyBoundCounts(baseline, mapOf(8L to 2L), emptyList()) }
        rejects { verifyBoundCounts(baseline, baseline, listOf(10L)) }
    }

    @Test fun previewPreservesLiteralValuesAndBindingOrder() {
        val sql = "SELECT CAST('2' AS bigint), CAST('1' AS bigint)"
        val metadata = "\n\nBinding metadata (values materialized in SQL above):\n" +
            "#1 property=id javaType=java.lang.Long jdbcType=BIGINT handler=LongHandler\n" +
            "#2 property=id javaType=java.lang.Long jdbcType=BIGINT handler=LongHandler"
        verifyBoundPreview("SELECT CAST('2' AS bigint) ,\n CAST('1' AS bigint)$metadata", sql, listOf("id", "id"))
        rejects { verifyBoundPreview(sql.replace("'2'", "'1'") + metadata, sql, listOf("id", "id")) }
        rejects { verifyBoundPreview(sql + metadata.replace("#2", "#1"), sql, listOf("id", "id")) }
        rejects { verifyBoundPreview(sql, sql, listOf("id", "id")) }
        rejects { verifyBoundPreview("SELECT 'a b'", "SELECT 'ab'", emptyList()) }
    }
}
