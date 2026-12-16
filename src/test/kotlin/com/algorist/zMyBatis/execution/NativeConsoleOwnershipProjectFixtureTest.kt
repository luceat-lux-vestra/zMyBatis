package com.algorist.zMyBatis.execution

import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Real IDE Documents, not a simulated revision counter. No native DB dispatch in this fixture. */
class NativeConsoleOwnershipProjectFixtureTest : LightJavaCodeInsightFixtureTestCase() {
    private fun document() = requireNotNull(myFixture.configureByText("OwnershipProbe.sql", "SELECT 0").viewProvider.document)

    fun testNativeTargetFenceRequiresReferenceIdentityAndExactPathValue() {
        // Synthetic boundary values exercise the shipping comparison, not a
        // claim about real Database Tools SearchPath or remote schema semantics.
        data class Session(val id: Int)
        data class Path(val names: List<String>)
        val approved = Session(1)
        val approvedPath = Path(listOf("a", "b"))
        assertTrue(nativeTargetMatches(approved, approvedPath, approved, Path(listOf("a", "b"))))
        assertFalse(nativeTargetMatches(approved, approvedPath, Session(1), approvedPath))
        assertFalse(nativeTargetMatches(approved, approvedPath, approved, Path(listOf("b", "a"))))
        assertFalse(nativeTargetMatches(approved, approvedPath, approved, Path(listOf("b"))))
        assertFalse(nativeTargetMatches(approved, approvedPath, null, approvedPath))
        assertFalse(nativeTargetMatches(approved, approvedPath, approved, null))
    }

    fun testBorrowedPositionOwnershipRejectsSamePositionAfterIndependentChanges() {
        val doc = document()
        val editor = myFixture.editor as com.intellij.openapi.editor.ex.EditorEx
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 123456789") }
        editor.caretModel.moveToOffset(5)
        editor.selectionModel.setSelection(2, 6)
        BorrowedConsolePositionGuard(editor).use { guard ->
            guard.observe()
            guard.captureOriginal()
            editor.selectionModel.setSelection(0, doc.textLength)
            editor.caretModel.moveToOffset(0)
            guard.markPrepared()
            assertTrue(guard.stillOwned())
            val prepared = editor.caretModel.caretsAndSelections
            editor.caretModel.moveToOffset(8)
            editor.selectionModel.setSelection(7, 9)
            assertFalse(guard.stillOwned())
            editor.caretModel.setCaretsAndSelections(prepared, false)
            assertFalse("position ABA cannot restore ownership", guard.stillOwned())
        }
        assertFalse(editor.isDisposed)
    }

    fun testOwnedBorrowedPositionRestoresSingleCaretAndSelection() {
        val doc = document()
        val editor = myFixture.editor as EditorEx
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 123456789") }
        val model = editor.caretModel
        model.moveToOffset(5)
        editor.selectionModel.setSelection(2, 6)
        fun state() = listOf(model.offset, editor.selectionModel.selectionStart,
            editor.selectionModel.selectionEnd, model.primaryCaret.leadSelectionOffset)
        fun verifyRestore(expectedLead: Int) {
            val original = state()
            assertEquals(listOf(5, 2, 6, expectedLead), original)
            BorrowedConsolePositionGuard(editor).use { guard ->
                guard.observe()
                guard.captureOriginal()
                editor.selectionModel.setSelection(0, doc.textLength)
                model.moveToOffset(0)
                guard.markPrepared()
                assertTrue(guard.stillOwned())
                guard.restoreOriginal()
                assertEquals(original, state())
            }
        }
        // The pinned IDE's plain setter anchors at the selection end for an
        // interior caret. A visual-aware setter also exercises the other direction.
        verifyRestore(6)
        model.primaryCaret.setSelection(
            editor.offsetToVisualPosition(2), 2, editor.offsetToVisualPosition(6), 6, false,
        )
        verifyRestore(2)
        assertFalse(editor.isDisposed)
    }

    fun testOwnedBorrowedPositionRestoresMultipleCaretsAcrossTextRollback() {
        val original = "SELECT 12345;\nSELECT 67890;"
        val injected = "SELECT 1"
        val doc = document()
        val editor = myFixture.editor as EditorEx
        WriteCommandAction.runWriteCommandAction(project) { doc.setText(original) }
        val model = editor.caretModel
        assertTrue("fixture must support multiple carets", model.supportsMultipleCarets())
        val first = model.primaryCaret
        first.moveToOffset(7)
        first.setSelection(7, 10)
        val second = requireNotNull(model.addCaret(editor.logicalToVisualPosition(LogicalPosition(1, 10))))
        val secondOffset = doc.getLineStartOffset(1)
        second.setSelection(secondOffset + 7, secondOffset + 10)

        // Compare actual editor state, not equality of CaretState snapshot
        // objects. Capture anchor and primary identity as well as offsets.
        fun positions() = model.allCarets.map { caret ->
            listOf(caret.offset, caret.selectionStart, caret.selectionEnd, caret.leadSelectionOffset,
                if (caret === model.primaryCaret) 1 else 0)
        }
        val expected = positions()
        assertEquals(2, expected.size)
        assertTrue(expected.all { it[1] < it[2] })
        assertEquals(1, expected.count { it.last() == 1 })

        BorrowedConsolePositionGuard(editor).use { position ->
            ConsoleDocumentChangeGuard(doc).use { changes ->
                position.observe()
                WriteCommandAction.runWriteCommandAction(project) {
                    position.captureOriginal()
                    doc.setText(injected)
                    editor.selectionModel.setSelection(0, doc.textLength)
                    model.moveToOffset(0)
                    PsiDocumentManager.getInstance(project).commitDocument(doc)
                    position.markPrepared()
                }
                assertTrue(position.stillOwned())
                assertFalse(expected == positions())
                val revision = doc.modificationStamp
                val generation = changes.generation
                var restorePosition = false
                assertTrue(restoreOwnedConsoleDocument(project, doc, original, injected, revision, onRestored = {
                    if (restorePosition && changes.generation - generation == 1L && doc.text == original) {
                        position.restoreOriginal()
                    }
                }) {
                    restorePosition = changes.unchangedSince(generation) && position.stillOwned()
                    changes.unchangedSince(generation)
                })
                assertTrue(restorePosition)
                assertEquals(original, doc.text)
                assertEquals("restore all caret offsets, selections, anchors and primary", expected, positions())
            }
        }
        assertFalse(editor.isDisposed)
    }

    fun testBorrowedPositionOwnershipRejectsIndependentSecondaryCaretRemoval() {
        val doc = document()
        val editor = myFixture.editor as EditorEx
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("SELECT 12345;\nSELECT 67890;") }
        val model = editor.caretModel
        model.moveToOffset(3)
        val second = requireNotNull(model.addCaret(editor.logicalToVisualPosition(LogicalPosition(1, 4))))
        BorrowedConsolePositionGuard(editor).use { guard ->
            guard.observe()
            guard.captureOriginal()
            guard.markPrepared()
            assertTrue(guard.stillOwned())
            assertTrue(model.removeCaret(second))
            assertFalse("independent caret removal must revoke ownership", guard.stillOwned())
            assertEquals(1, model.allCarets.size)
        }
        assertFalse(editor.isDisposed)
    }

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

    fun testUndoDoesNotReestablishOwnership() {
        val doc = document()
        WriteCommandAction.runWriteCommandAction(project, "Own probe SQL", null, { doc.setText("SELECT 1") })
        ConsoleDocumentChangeGuard(doc).use { guard ->
            val revision = doc.modificationStamp
            val generation = guard.generation
            WriteCommandAction.runWriteCommandAction(project, "Intervening probe edit", null, { doc.setText("SELECT 2") })
            myFixture.performEditorAction(IdeActions.ACTION_UNDO)
            assertEquals("SELECT 1", doc.text)
            assertFalse(guard.unchangedSince(generation))
            assertFalse(restoreOwnedConsoleDocument(project, doc, "SELECT 0", "SELECT 1", revision) {
                guard.unchangedSince(generation)
            })
            assertEquals("SELECT 1", doc.text)
            assertFalse("undo cannot restore invocation ownership", guard.unchangedSince(generation))
        }
    }

    fun testRollbackFailureKeepsOrdinaryPrimaryAndPropagatesCancellationOrFatal() {
        val ordinary = IllegalStateException("preparation failed")
        val rollback = IllegalArgumentException("rollback failed")
        preserveNativeRollbackFailure(ordinary, { fail("primary must retain rollback") }) { throw rollback }
        assertEquals(listOf(rollback), ordinary.suppressed.toList())

        val cancellation = ProcessCanceledException()
        val canceled = runCatching {
            preserveNativeRollbackFailure(ordinary, { fail("must propagate") }) { throw cancellation }
        }.exceptionOrNull()
        assertSame(cancellation, canceled)
        assertEquals(listOf(ordinary), cancellation.suppressed.toList())

        val fatal = AssertionError("rollback fatal")
        val failed = runCatching {
            preserveNativeRollbackFailure(ordinary, { fail("must propagate") }) { throw fatal }
        }.exceptionOrNull()
        assertSame(fatal, failed)
        assertEquals(listOf(ordinary), fatal.suppressed.toList())

        val primaryCancel = ProcessCanceledException()
        preserveNativeRollbackFailure(primaryCancel, { fail("must retain primary") }) { throw rollback }
        assertEquals(listOf(rollback), primaryCancel.suppressed.toList())
    }

    fun testRollbackFailureWithNoPrimaryPreservesTypedRefusalReporting() {
        val ordinary = IllegalStateException("rollback failed")
        val reported = mutableListOf<Exception>()
        preserveNativeRollbackFailure(null, { reported.add(it) }) { throw ordinary }
        assertEquals(listOf(ordinary), reported)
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

    fun testExceptionalCleanupSupersedesOrdinaryFailureAndStillReleasesLease() {
        for (exceptional in listOf(ProcessCanceledException(), AssertionError("synthetic fatal cleanup"))) {
            val calls = mutableListOf<String>()
            val ordinary = IllegalStateException("synthetic refusal callback failure")
            val outer = IllegalArgumentException("synthetic lease cleanup failure")
            val result = runCatching {
                withNativeExecutionCleanup({
                    calls.add("lease")
                    throw outer
                }) {
                    withNativeExecutionCleanup({
                        calls.add("editor")
                        throw exceptional
                    }) {
                        withNativeExecutionCleanup({ calls.add("listener") }) {
                            calls.add("callback")
                            throw ordinary
                        }
                    }
                }
            }
            assertSame(exceptional, result.exceptionOrNull())
            assertEquals(listOf("callback", "listener", "editor", "lease"), calls)
            assertEquals(listOf(ordinary, outer), exceptional.suppressed.toList())
        }
    }

    fun testOrdinaryCleanupRetainsOrdinaryPrimaryAndStandaloneFailurePropagates() {
        val primary = IllegalStateException("synthetic primary")
        val cleanup = IllegalArgumentException("synthetic cleanup")
        assertSame(primary, runCatching {
            withNativeExecutionCleanup({ throw cleanup }) { throw primary }
        }.exceptionOrNull())
        assertEquals(listOf(cleanup), primary.suppressed.toList())

        val cancellation = ProcessCanceledException()
        assertSame(cancellation, runCatching {
            withNativeExecutionCleanup({ throw cancellation }) { Unit }
        }.exceptionOrNull())

        val shared = IllegalStateException("synthetic same throwable")
        assertSame(shared, runCatching {
            withNativeExecutionCleanup({ throw shared }) { throw shared }
        }.exceptionOrNull())
        assertTrue(shared.suppressed.isEmpty())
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
