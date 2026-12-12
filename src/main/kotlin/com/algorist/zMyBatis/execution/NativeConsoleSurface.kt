package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.source.SourceFileId
import com.intellij.injected.editor.DocumentWindow
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.psi.PsiFile

/**
 * A session client is not necessarily a standalone SQL console: Database Tools also attaches
 * clients to source files and injected SQL. Only a standalone SQL PSI/document pair disjoint
 * from the complete approved source authority can be used as a mutable execution surface.
 * The virtual file's actual registered file type, not its name or extension, is authoritative.
 */
internal fun isStandaloneSqlConsoleSurface(
    consoleFile: PsiFile,
    consoleDocument: Document,
    protectedSourceIds: Set<SourceFileId>,
): Boolean = ReadAction.compute<Boolean, RuntimeException> {
    if (!consoleFile.isValid || consoleDocument is DocumentWindow ||
        InjectedLanguageManager.getInstance(consoleFile.project).isInjectedFragment(consoleFile)
    ) {
        return@compute false
    }

    val provider = consoleFile.viewProvider
    val virtualFile = provider.virtualFile
    if (!virtualFile.isValid || virtualFile.isDirectory ||
        virtualFile.fileType != FileTypeManager.getInstance().getFileTypeByExtension("sql")
    ) {
        return@compute false
    }
    if (SourceFileId("vfs:${virtualFile.url}") in protectedSourceIds ||
        provider.document !== consoleDocument
    ) {
        return@compute false
    }

    val mappedFile = FileDocumentManager.getInstance().getFile(consoleDocument)
    // A LightVirtualFile console may not have a FileDocumentManager reverse mapping. Its exact
    // view-provider document identity above remains mandatory even in that case.
    mappedFile == null || mappedFile === virtualFile
}
