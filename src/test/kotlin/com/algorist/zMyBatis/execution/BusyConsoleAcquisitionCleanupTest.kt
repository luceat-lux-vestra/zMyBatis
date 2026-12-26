package com.algorist.zMyBatis.execution

import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BusyConsoleAcquisitionCleanupTest {
    @Test
    fun `same source stays leased during cleanup and may reacquire before callback`() {
        var leased = true
        val steps = mutableListOf<String>()
        finishBusyConsoleAcquisition(
            releaseSourceLease = { leased = false; steps += "release" },
            reportOrdinary = { throw AssertionError("Unexpected cleanup failure", it) },
            disposeUnclaimed = {
                assertTrue("A same-source attempt must not enter while disposing", leased)
                steps += "dispose"
            },
            notifyBusy = {
                assertFalse("Busy callback must see the source lease released", leased)
                steps += "busy"
            },
        )
        assertEquals(listOf("dispose", "release", "busy"), steps)
    }

    @Test
    fun `ordinary cleanup exception still delivers typed busy once after release`() {
        val failure = IllegalStateException("fixture close failed")
        val steps = mutableListOf<String>()
        finishBusyConsoleAcquisition(
            releaseSourceLease = { steps += "release" },
            reportOrdinary = { assertSame(failure, it); steps += "report" },
            disposeUnclaimed = { steps += "dispose"; throw failure },
            notifyBusy = { steps += "busy" },
        )
        assertEquals(listOf("dispose", "report", "release", "busy"), steps)
    }

    @Test
    fun `cancellation releases lease and propagates without busy callback`() {
        assertPropagates(ProcessCanceledException())
    }

    @Test
    fun `fatal cleanup releases lease and propagates without busy callback`() {
        assertPropagates(AssertionError("fixture fatal cleanup"))
    }

    private fun <T : Throwable> assertPropagates(failure: T) {
        val steps = mutableListOf<String>()
        val thrown = assertThrows(failure.javaClass) {
            finishBusyConsoleAcquisition(
                releaseSourceLease = { steps += "release" },
                reportOrdinary = { steps += "report" },
                disposeUnclaimed = { steps += "dispose"; throw failure },
                notifyBusy = { steps += "busy" },
            )
        }
        assertSame(failure, thrown)
        assertEquals(listOf("dispose", "release"), steps)
    }
}
