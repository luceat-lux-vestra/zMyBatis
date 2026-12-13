package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.RemoteMouseButton
import com.intellij.driver.sdk.Document
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.isDialogOpened
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.components.elements.popup
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.components.elements.waitForNoOpenedDialogs
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val CUSTOMER_MAPPER = "CustomerMapper.xml"
private const val CUSTOMER_SQL = "SELECT * FROM customers"
private const val CUSTOMER_PREVIEW = "zMyBatis — SQL Preview"

@Remote("com.intellij.openapi.fileEditor.FileDocumentManager")
interface CustomerJourneyFileDocumentManager {
    fun getInstance(): CustomerJourneyFileDocumentManager
    fun isDocumentUnsaved(document: Document): Boolean
}

@Remote("com.intellij.ide.GeneralSettings")
interface CustomerJourneyGeneralSettings {
    fun isSaveOnFrameDeactivation(): Boolean
    fun setSaveOnFrameDeactivation(value: Boolean)
    fun isAutoSaveIfInactive(): Boolean
    fun setAutoSaveIfInactive(value: Boolean)
}

@Remote("com.intellij.openapi.editor.Document")
interface CustomerJourneyDocumentRevision {
    fun getModificationStamp(): Long
}

@Remote("com.intellij.openapi.editor.SelectionModel")
interface CustomerJourneySelectionRange {
    fun getSelectionStart(): Int
    fun getSelectionEnd(): Int
}

/** The reported statement is deliberately unchanged, including its resultMap. */
internal fun writeCustomerJourneyMapper(projectDir: Path) {
    Files.writeString(projectDir.resolve(CUSTOMER_MAPPER), """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
        <mapper namespace="fixture.CustomerMapper">
            <resultMap id="CustomerResultMap" type="fixture.Customer">
                <id property="id" column="id"/>
                <result property="name" column="name"/>
            </resultMap>
            <select id="findAll" resultMap="CustomerResultMap">
                SELECT * FROM customers
            </select>
        </mapper>
    """.trimIndent())
    val javaPackage = Files.createDirectories(projectDir.resolve("fixture"))
    Files.writeString(javaPackage.resolve("Customer.java"), """
        package fixture;
        public final class Customer {
            private Long id;
            private String name;
            public Long getId() { return id; }
            public void setId(Long id) { this.id = id; }
            public String getName() { return name; }
            public void setName(String name) { this.name = name; }
        }
    """.trimIndent())
    Files.writeString(javaPackage.resolve("CustomerMapper.java"), """
        package fixture;
        import java.util.List;
        public interface CustomerMapper {
            List<Customer> findAll();
        }
    """.trimIndent())
}

private data class SavedCustomerEditorState(
    val editorIdentity: Int,
    val editorClass: String,
    val text: String,
    val revision: Long,
    val caret: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val selection: String?,
    val unsaved: Boolean,
    val activeFile: String,
    val openFiles: Set<String>,
    val diskText: String,
)

private fun Driver.savedCustomerEditorState(projectDir: Path): SavedCustomerEditorState {
    val mapper = projectDir.resolve(CUSTOMER_MAPPER)
    return withContext(OnDispatcher.EDT) {
        val manager = service(FileEditorManager::class, singleProject())
        val selected = checkNotNull(manager.getSelectedTextEditor())
        val path = selected.getVirtualFile().getPath()
        assertEquals(mapper.toAbsolutePath().normalize(), Path.of(path).toAbsolutePath().normalize())
        val document = selected.getDocument()
        val selection = selected.getSelectionModel()
        val range = cast(selection, CustomerJourneySelectionRange::class)
        // Driver transport provides IDE-side identity, not the local proxy's.
        // An identity hash is corroborating evidence, not collision-free proof.
        val ref = (selected as RefWrapper).getRef()
        SavedCustomerEditorState(
            editorIdentity = ref.identityHashCode(),
            editorClass = ref.className(),
            text = document.getText(),
            revision = cast(document, CustomerJourneyDocumentRevision::class).getModificationStamp(),
            caret = selected.getCaretModel().getOffset(),
            selectionStart = range.getSelectionStart(),
            selectionEnd = range.getSelectionEnd(),
            selection = selection.getSelectedText(false),
            unsaved = utility(CustomerJourneyFileDocumentManager::class).getInstance().isDocumentUnsaved(document),
            activeFile = path,
            openFiles = manager.getOpenFiles().map { it.getPath() }.toSet(),
            diskText = Files.readString(mapper),
        )
    }
}

private fun customerMatrix(grid: Map<Int, Map<Int, String>>): List<List<String>> =
    grid.toSortedMap().values.map { row -> row.toSortedMap().values.map(String::trim) }
        .sortedBy { it.firstOrNull().orEmpty() }

private fun Driver.exactCustomerGridCount(expected: List<List<String>>): Int =
    visibleNativeResults().count { customerMatrix(it) == expected }

private fun Driver.customerFailureVisible(): Boolean =
    openZMyBatisExecutionFailureTitle() != null || ui.isDialogOpened("//div[@title='zMyBatis: Query Result']")

/** Two real registered context-menu invocations; no result-tab activation by the test. */
internal fun Driver.executeSavedCustomerJourney(projectDir: Path, data: CustomerJourneyData) {
    openFile(CUSTOMER_MAPPER)
    val editor = ui.codeEditorForFile(CUSTOMER_MAPPER)
    val original = Files.readString(projectDir.resolve(CUSTOMER_MAPPER))

    fun execute(expected: List<List<String>>, selectTarget: Boolean) {
        assertTrue(expected.isNotEmpty())
        assertEquals(0, exactCustomerGridCount(expected), "stale visible grid cannot certify a customer invocation")
        editor.clickOn(CUSTOMER_SQL)
        editor.clickOn(CUSTOMER_SQL, RemoteMouseButton.RIGHT)
        val item = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
        assertEquals("Execute (zMyBatis)", item.getText())
        val before = savedCustomerEditorState(projectDir)
        assertFalse(before.unsaved)
        assertEquals(original, before.text)
        assertEquals(original, before.diskText)
        item.click()
        waitFor("real customer mapper context menu closes", timeout = 10.seconds) {
            ui.popups().list().none { it.hasText("Execute (zMyBatis)") }
        }
        if (selectTarget) {
            waitFor("customer datasource chooser or explicit refusal", timeout = 30.seconds) {
                customerFailureVisible() || ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
            }
            assertFalse(customerFailureVisible())
            val list = ui.popup().list()
            list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            list.setFocus()
            list.keyboard { right() }
            waitFor("customer explicit public schema or refusal", timeout = 3.minutes) {
                customerFailureVisible() || ui.popups().list().lastOrNull()?.hasText("public") == true
            }
            assertFalse(customerFailureVisible())
            ui.popups().list().last().waitOneText("public").click()
        }
        waitFor("exact customer preview or explicit refusal", timeout = 30.seconds) {
            customerFailureVisible() || ui.isDialogOpened("//div[@title='$CUSTOMER_PREVIEW']")
        }
        assertFalse(customerFailureVisible())
        assertTrue(ui.popups().list().isEmpty(), "unexpected target or console chooser")
        ui.dialog(title = CUSTOMER_PREVIEW) {
            assertEquals(CUSTOMER_SQL, textArea().text.trim())
            button("Execute").click()
        }
        waitFor("fresh exact visible customer result or refusal", timeout = 2.minutes) {
            customerFailureVisible() || try {
                exactCustomerGridCount(expected) == 1
            } catch (_: com.intellij.driver.sdk.WaitForException) {
                false
            }
        }
        assertFalse(customerFailureVisible())
        assertEquals(1, exactCustomerGridCount(expected))
        ui.waitForNoOpenedDialogs()
        assertEquals(before, savedCustomerEditorState(projectDir),
            "saved customer execution must preserve source, revision, caret, selection, editor set and disk state")
    }

    val initial = data.rows()
    assertEquals(listOf(listOf("1", "alice"), listOf("2", "bob")), initial)
    execute(initial, selectTarget = true)
    data.advanceNames()
    val changed = data.rows()
    assertEquals(listOf(listOf("1", "alice_next"), listOf("2", "bob_next")), changed)
    execute(changed, selectTarget = false)
}

/**
 * Independent literal history evidence, not an exactly-once counter or a
 * claim about the private on-disk record format. Capture safe shape metadata
 * for the pinned SDK before implementing a complete-record decoder.
 */
internal fun assertCustomerJourneyNativeHistory(configDir: Path, cancelledSql: String) {
    val history = configDir.resolve("consoles/.history")
    assertTrue(Files.isDirectory(history), "native history must exist after normal IDE close")
    val editedSql = "$CUSTOMER_SQL WHERE id = 2"
    val queries = mapOf("base" to CUSTOMER_SQL, "edited" to editedSql, "cancelled" to cancelledSql)
    check(queries.values.all { sql -> sql.all { it.code <= 127 } })
    val files = Files.walk(history).use { paths ->
        paths.filter { Files.readAttributes(it, java.nio.file.attribute.BasicFileAttributes::class.java).isRegularFile }
            .toList()
    }
    val contents = files.map { Files.readString(it, Charsets.ISO_8859_1) }
    fun boundary(value: Char?): String = when {
        value == null -> "edge"
        value == '\u0000' -> "nul"
        value.isWhitespace() -> "whitespace"
        value in "<>\"'" -> "xml_delimiter"
        value.isISOControl() -> "control"
        else -> "other"
    }
    // Report only format hints and the positions of known synthetic SQL.
    // Never print file names, history contents or adjacent byte values.
    println("ZMYBATIS_SAVE_PROBE history_files=${contents.size}")
    for ((index, content) in contents.withIndex()) {
        val format = if (content.trimStart().startsWith("<")) "xml_like" else "other"
        for ((label, sql) in queries) {
            var from = 0
            while (true) {
                val start = content.indexOf(sql, from)
                if (start < 0) break
                val end = start + sql.length
                val utfLengthPrefix = start >= 2 &&
                    (content[start - 2].code shl 8 or content[start - 1].code) == sql.length
                println("ZMYBATIS_SAVE_PROBE history_match=$label file_index=$index format=$format " +
                    "before=${boundary(content.getOrNull(start - 1))} after=${boundary(content.getOrNull(end))} " +
                    "utf_length_prefix=$utfLengthPrefix")
                from = end
            }
        }
    }
    assertTrue(contents.any { editedSql in it }, "edited unsaved SQL must enter native Database Tools history")
    assertFalse(contents.any { cancelledSql in it }, "cancelled SQL must not enter native history")
    // Mask the longer known statements without joining adjacent bytes. An
    // edited-only history can no longer satisfy the base statement assertion.
    assertTrue(contents.any { content ->
        CUSTOMER_SQL in content.replace(editedSql, "\u0000".repeat(editedSql.length))
            .replace(cancelledSql, "\u0000".repeat(cancelledSql.length))
    }, "independent base customer SQL bytes must enter native history")
    println("ZMYBATIS_SAVE_PROBE history_independent_literals=verified record_format=unverified")
}

/**
 * Control only the independently owned, disposable Starter application.
 * Never change shipping settings or suppress an explicit SaveAll call.
 */
private fun Driver.withControlledAutosave(body: () -> Unit) {
    val settings = service(CustomerJourneyGeneralSettings::class)
    val frame = settings.isSaveOnFrameDeactivation()
    val idle = settings.isAutoSaveIfInactive()
    println("ZMYBATIS_SAVE_PROBE autosave_original frame=$frame idle=$idle")
    var failure: Throwable? = null
    try {
        withContext(OnDispatcher.EDT) {
            settings.setSaveOnFrameDeactivation(false)
            settings.setAutoSaveIfInactive(false)
            check(!settings.isSaveOnFrameDeactivation() && !settings.isAutoSaveIfInactive())
        }
        println("ZMYBATIS_SAVE_PROBE autosave_controlled frame=false idle=false")
        body()
    } catch (primary: Throwable) {
        failure = primary
        throw primary
    } finally {
        try {
            withContext(OnDispatcher.EDT) {
                try {
                    settings.setSaveOnFrameDeactivation(frame)
                } finally {
                    settings.setAutoSaveIfInactive(idle)
                }
                check(settings.isSaveOnFrameDeactivation() == frame && settings.isAutoSaveIfInactive() == idle)
            }
            println("ZMYBATIS_SAVE_PROBE autosave_restored=verified")
        } catch (restoreFailure: Throwable) {
            if (failure != null) failure.addSuppressed(restoreFailure) else throw restoreFailure
        }
    }
}

/** #592 diagnostic candidate only. Preserve the original strict dirty/disk contract. */
internal fun Driver.diagnoseUnsavedCustomerSave(
    projectDir: Path,
    data: CustomerJourneyData,
    wrapperPid: String,
    configDir: Path,
    cancelProbe: PostgreSqlExecutionProbe,
    cancelledSql: String,
) {
    val path = projectDir.resolve(CUSTOMER_MAPPER)
    val original = Files.readString(path)
    val editedSql = "$CUSTOMER_SQL WHERE id = 2"
    val edited = original.replace(CUSTOMER_SQL, editedSql)
    val cancelled = original.replace(CUSTOMER_SQL, cancelledSql)
    check(edited != original && cancelled != original && edited != cancelled)
    val editor = ui.codeEditorForFile(CUSTOMER_MAPPER)
    val cancelledRows = data.rows().filter { it.first() == "1" }
    assertEquals(listOf(listOf("1", "alice_next")), cancelledRows)
    cancelProbe.assertNotExecuted()

    val trace = MapperSaveTrace(wrapperPid, path, configDir)
    fun assertDirty(stage: String, expectedText: String = edited): SavedCustomerEditorState {
        val state = savedCustomerEditorState(projectDir)
        println("ZMYBATIS_SAVE_PROBE stage=$stage dirty=${state.unsaved} original_disk=${state.diskText == original} edited_disk=${state.diskText == expectedText}")
        assertTrue(state.unsaved, "$stage: mapper must remain unsaved")
        assertEquals(original, state.diskText, "$stage: no forced disk save")
        assertEquals(expectedText, state.text)
        return state
    }

    fun openEditedPreview(stage: String, query: String, expectedText: String): SavedCustomerEditorState {
        editor.clickOn(query)
        editor.clickOn(query, RemoteMouseButton.RIGHT)
        val item = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
        assertEquals("Execute (zMyBatis)", item.getText())
        val before = assertDirty(stage, expectedText)
        item.click()
        waitFor("edited customer preview or explicit refusal", timeout = 30.seconds) {
            customerFailureVisible() || ui.isDialogOpened("//div[@title='$CUSTOMER_PREVIEW']")
        }
        assertFalse(customerFailureVisible())
        ui.dialog(title = CUSTOMER_PREVIEW) {
            assertEquals(query, textArea().text.trim())
        }
        assertDirty("preview_open", expectedText)
        return before
    }

    var primary: Throwable? = null
    try {
        trace.record {
            // The original default-policy RED is preserved on #591/#601.
            // This candidate isolates only execution-triggered saves; ordinary
            // platform autosave is not a shipping behavior we suppress.
            withControlledAutosave {
                trace.phase("controlled_edit") {
                    editor.text = cancelled
                    assertDirty("controlled_after_cancel_edit", cancelled)
                }
                val controlledBeforeCancel = trace.phase("controlled_cancel_prepare") {
                    assertEquals(0, exactCustomerGridCount(cancelledRows))
                    openEditedPreview("controlled_before_cancel", cancelledSql, cancelled)
                }
                trace.phase("controlled_cancel") {
                    ui.dialog(title = CUSTOMER_PREVIEW) { button("Cancel").click() }
                    ui.waitForNoOpenedDialogs()
                    assertEquals(0, exactCustomerGridCount(cancelledRows))
                    assertEquals(controlledBeforeCancel, assertDirty("controlled_after_cancel", cancelled))
                    cancelProbe.assertNotExecuted()
                }
                val expected = trace.phase("controlled_approved_edit") {
                    data.advanceNames()
                    editor.text = edited
                    assertDirty("controlled_after_approved_edit")
                    data.rows().filter { it.first() == "2" }.also {
                        assertEquals(listOf(listOf("2", "bob_next_next")), it)
                    }
                }
                val beforeDispatch = trace.phase("controlled_dispatch_prepare") {
                    assertEquals(0, exactCustomerGridCount(expected))
                    openEditedPreview("before_execute", editedSql, edited)
                }
                trace.phase("controlled_dispatch_approved") {
                    ui.dialog(title = CUSTOMER_PREVIEW) { button("Execute").click() }
                    waitFor("fresh edited customer grid or refusal", timeout = 2.minutes) {
                        customerFailureVisible() || try {
                            exactCustomerGridCount(expected) == 1
                        } catch (_: com.intellij.driver.sdk.WaitForException) {
                            false
                        }
                    }
                    assertFalse(customerFailureVisible())
                    assertEquals(1, exactCustomerGridCount(expected))
                    ui.waitForNoOpenedDialogs()
                    assertEquals(beforeDispatch, assertDirty("controlled_after_dispatch"))
                    cancelProbe.assertNotExecuted()
                    println("ZMYBATIS_SAVE_PROBE controlled_native_execution=verified")
                }
                trace.phase("explicit_save_control") {
                    // Only after preservation has been proven, deliberately save
                    // the disposable mapper to calibrate the file-write observation.
                    invokeAction("SaveAll")
                    waitFor("explicit save control changes the disposable disk", timeout = 30.seconds) {
                        !savedCustomerEditorState(projectDir).unsaved && Files.readString(path) == edited
                    }
                    println("ZMYBATIS_SAVE_PROBE explicit_save_control=verified")
                }
            }

        }
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        // Collect the trace before restoring the disposable editor. Cleanup
        // must not contaminate diagnostic windows or mask the first failure.
        try {
            editor.text = original
            invokeAction("SaveAll")
            waitFor("restore original disposable mapper", timeout = 30.seconds) {
                val state = savedCustomerEditorState(projectDir)
                !state.unsaved && state.text == original && state.diskText == original
            }
        } catch (cleanupFailure: Throwable) {
            if (primary != null) primary.addSuppressed(cleanupFailure) else throw cleanupFailure
        }
    }
}
