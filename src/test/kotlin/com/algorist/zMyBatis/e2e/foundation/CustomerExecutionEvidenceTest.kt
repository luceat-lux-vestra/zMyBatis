package com.algorist.zMyBatis.e2e.foundation

import org.junit.Test

class CustomerExecutionEvidenceTest {
    private val epoch = CustomerStatsEpoch(0, "initial")
    private fun entry(calls: Long, id: Long = 41, sql: String = FOUNDATION_CUSTOMER_SQL) =
        CustomerStatementEntry(id, sql, calls)

    private fun verify(target: List<CustomerStatementEntry>, decoy: List<CustomerStatementEntry> = listOf(entry(1)),
                       expected: Long = 2, before: CustomerStatsEpoch = epoch, after: CustomerStatsEpoch = epoch) =
        verifyCustomerCompleted(41, epoch, before, after, target, decoy, expected)

    private fun rejects(block: () -> Unit) = check(runCatching(block).isFailure)

    @Test fun independentCompletedCountsAndUnrelatedStatements() {
        for (count in 0L..2L) {
            verify(listOf(entry(count + 1, sql = "select  *\nFROM customers;"), entry(9, 99, "SELECT 1")), expected = count)
        }
    }

    @Test fun wrongRoleMissingAndDuplicateExecutionRejected() {
        rejects { verify(listOf(entry(2))) }
        rejects { verify(listOf(entry(4))) }
        rejects { verify(listOf(entry(3)), listOf(entry(2))) }
        rejects { verify(emptyList()) }
        rejects { verify(listOf(entry(3)), emptyList()) }
    }

    @Test fun wrongRelationAndAmbiguousIdentityRejected() {
        rejects { verify(listOf(entry(3, 42))) }
        rejects { verify(listOf(entry(3, sql = "SELECT id FROM customers"))) }
        rejects { verify(listOf(entry(3), entry(1, 42))) }
        rejects { verify(listOf(entry(3), entry(1))) }
    }

    @Test fun resetOrEvictionRejectedOnBothSidesOfRead() {
        rejects { verify(listOf(entry(3)), before = epoch.copy(dealloc = 1)) }
        rejects { verify(listOf(entry(3)), after = epoch.copy(reset = "later")) }
    }

    @Test fun unorderedRowsRetainEveryCellAndDuplicate() {
        val rows = listOf(listOf("2", "bob"), listOf("1", "alice"), listOf("1", "alice"))
        check(canonicalCustomerRows(rows) == listOf(rows[1], rows[2], rows[0]))
        check(canonicalCustomerRows(rows).size == 3)
    }
}
