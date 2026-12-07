package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.RemoteMouseButton
import com.intellij.driver.sdk.Document
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

internal const val CUSTOMER_MAPPER = "src/main/resources/mappers/CustomerMapper.xml"

@Remote("com.intellij.openapi.fileEditor.FileDocumentManager")
interface FoundationFileDocumentManager {
    fun getInstance(): FoundationFileDocumentManager
    fun isDocumentUnsaved(document: Document): Boolean
}

internal data class MapperEditorSnapshot(
    val text: String,
    val caret: Int,
    val selection: String?,
    val unsaved: Boolean,
    val activeFile: String,
    val openFiles: Set<String>,
    val diskText: String,
)

internal fun Driver.mapperEditorSnapshot(projectDir: Path, mapperPath: String): MapperEditorSnapshot {
    val mapper = projectDir.resolve(mapperPath)
    val diskText = Files.readString(mapper)
    return withContext(OnDispatcher.EDT) {
        val manager = service(FileEditorManager::class, singleProject())
        val selected = checkNotNull(manager.getSelectedTextEditor())
        val path = selected.getVirtualFile().getPath()
        check(Path.of(path).toAbsolutePath().normalize() == mapper.toAbsolutePath().normalize())
        val document = selected.getDocument()
        MapperEditorSnapshot(
            document.getText(), selected.getCaretModel().getOffset(),
            selected.getSelectionModel().getSelectedText(false),
            utility(FoundationFileDocumentManager::class).getInstance().isDocumentUnsaved(document),
            path, manager.getOpenFiles().map { it.getPath() }.toSet(), diskText,
        )
    }
}

internal fun Driver.invokeMapperContextMenu(projectDir: Path, mapperPath: String, anchor: String): MapperEditorSnapshot {
    openFile(mapperPath)
    val mapper = ui.codeEditorForFile(Path.of(mapperPath).fileName.toString())
    mapper.clickOn(anchor)
    mapper.clickOn(anchor, RemoteMouseButton.RIGHT)
    val action = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
    check(action.getText() == "Execute (zMyBatis)")
    val before = mapperEditorSnapshot(projectDir, mapperPath)
    check(!before.unsaved && before.text == before.diskText) { "Expected original saved mapper" }
    action.click()
    waitFor("mapper context menu closes", timeout = 10.seconds) {
        ui.popups().list().none { it.hasText("Execute (zMyBatis)") }
    }
    return before
}
