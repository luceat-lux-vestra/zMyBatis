package com.algorist.zMyBatis.execution

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Real IDE Documents, not a simulated revision counter. No native DB dispatch in this fixture. */
class NativeConsoleOwnershipProjectFixtureTest : LightJavaCodeInsightFixtureTestCase() {
    private fun document() = requireNotNull(myFixture.configureByText("OwnershipProbe.sql", "SELECT 0").viewProvider.document)

    fun testOwnedMutationCanBeRestored() {
        val doc = document()
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 1") }
        val revision = doc.modificationStamp
        assertTrue(restoreOwnedConsoleDocument(project, doc, "SELECT 0", "SELECT 1", revision) { true })
        assertEquals("SELECT 0", doc.text)
        assertTrue(PsiDocumentManager.getInstance(project).isCommitted(doc))
    }

    fun testInterveningEditIsNotOverwrittenEvenWhenTextReturnsToApprovedSql() {
        val doc = document()
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 1") }
        val revision = doc.modificationStamp
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 2") }
        assertFalse(restoreOwnedConsoleDocument(project, doc, "SELECT 0", "SELECT 1", revision) { true })
        assertEquals("SELECT 2", doc.text)
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 1") }
        assertTrue(doc.modificationStamp != revision)
        assertFalse(restoreOwnedConsoleDocument(project, doc, "SELECT 0", "SELECT 1", revision) { true })
        assertEquals("SELECT 1", doc.text)
    }

    fun testInvalidatedSurfaceCannotBeRestored() {
        val doc = document()
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 1") }
        assertFalse(restoreOwnedConsoleDocument(project, doc, "SELECT 0", "SELECT 1", doc.modificationStamp) { false })
        assertEquals("SELECT 1", doc.text)
    }

    fun testNestedCleanupPreservesCancellationAndReleaseOrder() {
        val calls = mutableListOf<String>()
        val cancellation = ProcessCanceledException()
        val editorFailure = IllegalStateException("synthetic editor release failure")
        val leaseFailure = IllegalStateException("synthetic lease release failure")
        val result = runCatching {
            withNativeExecutionCleanup({
                calls.add("lease")
                throw leaseFailure
            }) {
                withNativeExecutionCleanup({
                    calls.add("editor")
                    throw editorFailure
                }) {
                    calls.add("dispatch")
                    throw cancellation
                }
            }
        }
        assertSame(cancellation, result.exceptionOrNull())
        assertEquals(listOf("dispatch", "editor", "lease"), calls)
        assertEquals(listOf(editorFailure, leaseFailure), cancellation.suppressed.toList())
    }

    fun testNestedCleanupAlsoRunsAfterNormalAndEarlyReturn() {
        val calls = mutableListOf<String>()
        fun execute(refuse: Boolean) {
            withNativeExecutionCleanup({ calls.add("lease") }) {
                if (refuse) return
                withNativeExecutionCleanup({ calls.add("editor") }) { calls.add("dispatch") }
            }
        }
        execute(true)
        execute(false)
        assertEquals(listOf("lease", "dispatch", "editor", "lease"), calls)
    }
}
