package com.algorist.zMyBatis.e2e.foundation

import org.junit.Test

class BoundExecutionEvidenceTest {
    private fun rejects(block: () -> Unit) = check(runCatching(block).isFailure)

    @Test fun calibratedQueryMustAdvanceExactlyOne() {
        check(completedQueryId(mapOf(8L to 1L), mapOf(8L to 2L)) == 8L)
        check(completedQueryId(emptyMap(), mapOf(8L to 1L)) == 8L)
        rejects { completedQueryId(mapOf(8L to 1L), mapOf(8L to 3L)) }
        rejects { completedQueryId(emptyMap(), mapOf(8L to 1L, 9L to 1L)) }
        rejects { completedQueryId(mapOf(8L to 1L), emptyMap()) }
        rejects { completedQueryId(emptyMap(), emptyMap()) }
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
