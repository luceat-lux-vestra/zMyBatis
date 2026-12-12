package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.source.ActiveEditorSourceCaptureResult
import com.algorist.zMyBatis.source.ActiveEditorSourceSnapshotAdapter
import com.algorist.zMyBatis.source.SourceGraphRevalidationResult
import com.algorist.zMyBatis.source.StatementSourceGraphRevalidator
import com.intellij.injected.editor.DocumentWindow
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture

class NativeConsoleSurfaceProjectFixtureTest : LightJavaCodeInsightFixtureTestCase() {
    override fun getTempDirFixture(): TempDirTestFixture =
        IdeaTestFixtureFactory.getFixtureFactory().createTempDirTestFixture()

    fun testAttachedMapperAndMismatchedConsoleDocumentAreRejectedWithoutSourceMutation() {
        val mapper = myFixture.addFileToProject(
            "fixture/CustomerMapper.xml",
            """<mapper namespace="fixture.CustomerMapper"><select id="findAll">SELECT * FROM customers</select></mapper>""",
        )
        myFixture.configureFromExistingVirtualFile(mapper.virtualFile)
        val editor = myFixture.editor
        val document = editor.document
        val offset = document.text.indexOf("SELECT")
        editor.caretModel.moveToOffset(offset)
        editor.selectionModel.setSelection(offset, offset + "SELECT".length)
        val capture = ActiveEditorSourceSnapshotAdapter.capture(editor) as ActiveEditorSourceCaptureResult.Captured
        val snapshot = capture.capture.snapshot
        val sourceIds = setOf(snapshot.fileId)
        val selectionStart = editor.selectionModel.selectionStart
        val selectionEnd = editor.selectionModel.selectionEnd

        val sqlFile = myFixture.addFileToProject("fixture/Query.sql", "SELECT 1")
        val sqlDocument = requireNotNull(sqlFile.viewProvider.document)

        assertFalse(isStandaloneSqlConsoleSurface(mapper, document, sourceIds))
        assertFalse(isStandaloneSqlConsoleSurface(mapper, document, emptySet()))
        assertFalse(isStandaloneSqlConsoleSurface(sqlFile, document, sourceIds))
        assertFalse(isStandaloneSqlConsoleSurface(mapper, sqlDocument, sourceIds))
        assertTrue(isStandaloneSqlConsoleSurface(sqlFile, sqlDocument, sourceIds))
        assertFalse(isStandaloneSqlConsoleSurface(
            sqlFile,
            sqlDocument,
            setOf(SourceFileId("vfs:${sqlFile.viewProvider.virtualFile.url}")),
        ))

        assertEquals(snapshot.content, document.text)
        assertEquals(capture.capture.caretOffset, editor.caretModel.offset)
        assertEquals(selectionStart, editor.selectionModel.selectionStart)
        assertEquals(selectionEnd, editor.selectionModel.selectionEnd)
        assertSame(SourceGraphRevalidationResult.Current, StatementSourceGraphRevalidator.revalidateSnapshots(listOf(snapshot)))

        // Negative control: an actual edit of the same captured document remains stale;
        // the console isolation policy never relaxes source-revision authority.
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(0, " ")
        }
        assertTrue(StatementSourceGraphRevalidator.revalidateSnapshots(listOf(snapshot)) is SourceGraphRevalidationResult.Failed)
    }

    fun testRealInjectedSqlWindowCannotBecomeWritableConsoleSurface() {
        val sqlType = FileTypeManager.getInstance().getFileTypeByExtension("sql") as LanguageFileType
        val sql = "SELECT * FROM customers"
        val injectionManager = InjectedLanguageManager.getInstance(project)
        // The light fixture checks for registered injectors before disposing its test root.
        val injectorLifetime = Disposer.newDisposable("zMyBatis SQL injection fixture")
        try {
            injectionManager.registerMultiHostInjector(object : MultiHostInjector {
                override fun elementsToInjectIn(): List<Class<out PsiElement>> =
                    listOf(PsiLiteralExpression::class.java)

                override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
                    val host = context as? PsiLanguageInjectionHost ?: return
                    if (host.text != "\"$sql\"") return
                    registrar.startInjecting(sqlType.language)
                        .addPlace(null, null, host, TextRange(1, host.textLength - 1))
                        .doneInjecting()
                }
            }, injectorLifetime)

            val mapper = myFixture.addFileToProject(
                "fixture/InjectionMapper.java",
                """package fixture; interface InjectionMapper { String SQL = "$sql"; }""",
            )
            myFixture.configureFromExistingVirtualFile(mapper.virtualFile)
            val editor = myFixture.editor
            val document = editor.document
            val offset = document.text.indexOf(sql)
            assertTrue(offset >= 0)
            editor.caretModel.moveToOffset(offset)
            editor.selectionModel.setSelection(offset, offset + sql.length)
            val capture = ActiveEditorSourceSnapshotAdapter.capture(editor) as ActiveEditorSourceCaptureResult.Captured
            val snapshot = capture.capture.snapshot
            val selectionStart = editor.selectionModel.selectionStart
            val selectionEnd = editor.selectionModel.selectionEnd
            val injected = requireNotNull(injectionManager.findInjectedElementAt(mapper, offset + 1)).containingFile
            val window = requireNotNull(injected.viewProvider.document)
            assertTrue(injectionManager.isInjectedFragment(injected))
            assertTrue(window is DocumentWindow)
            assertSame(mapper, injectionManager.getTopLevelFile(injected))
            assertEquals(sql, window.text)

            // Even with no protected source IDs, the actual injected PSI/document cannot be used.
            assertFalse(isStandaloneSqlConsoleSurface(injected, window, emptySet()))
            assertFalse(isStandaloneSqlConsoleSurface(injected, window, setOf(snapshot.fileId)))
            assertEquals(snapshot.content, document.text)
            assertEquals(snapshot.revision, SourceRevision("document:${document.modificationStamp}"))
            assertEquals(capture.capture.caretOffset, editor.caretModel.offset)
            assertEquals(selectionStart, editor.selectionModel.selectionStart)
            assertEquals(selectionEnd, editor.selectionModel.selectionEnd)
            assertSame(SourceGraphRevalidationResult.Current, StatementSourceGraphRevalidator.revalidateSnapshots(listOf(snapshot)))
        } finally {
            Disposer.dispose(injectorLifetime)
        }
    }

    fun testCreatedConsoleUsesRegisteredSqlFileTypeNotFilenameExtension() {
        val sqlType = FileTypeManager.getInstance().getFileTypeByExtension("sql")
        val virtualFile = LightVirtualFile("Mapper.xml - zMyBatis", sqlType, "SELECT 1")
        val file = requireNotNull(PsiManager.getInstance(project).findFile(virtualFile))
        val document = requireNotNull(FileDocumentManager.getInstance().getDocument(virtualFile))
        assertTrue(isStandaloneSqlConsoleSurface(file, document, emptySet()))
    }
}
