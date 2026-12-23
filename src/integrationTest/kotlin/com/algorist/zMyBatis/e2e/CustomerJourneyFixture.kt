package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.RemoteMouseButton
import com.intellij.driver.sdk.Document
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.isDialogOpened
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.components.elements.popup
import com.intellij.driver.sdk.ui.components.elements.popupMenu
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.components.elements.textField
import com.intellij.driver.sdk.ui.components.elements.waitForNoOpenedDialogs
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val CUSTOMER_MAPPER = "CustomerMapper.xml"
private const val NESTED_XML_MAPPER = "XmlOnlyInputValidationMapper.xml"
private const val CUSTOMER_SQL = "SELECT * FROM customers"
private const val CUSTOMER_PREVIEW = "zMyBatis — SQL Preview"
private const val JDBC_CONSOLE_CLASS = "com.intellij.database.console.JdbcConsole"

@Remote("com.intellij.database.console.session.DatabaseSessionManager", plugin = "com.intellij.database/intellij.database.connectivity")
private interface CustomerDatabaseSessionsRemote {
    fun getSessions(project: Project, dataSource: FixtureLocalDataSource): List<CustomerDatabaseSessionRemote>
}

@Remote("com.intellij.database.console.session.DatabaseSession", plugin = "com.intellij.database/intellij.database.connectivity")
private interface CustomerDatabaseSessionRemote {
    fun getClients(): Array<CustomerDatabaseSessionClientRemote>
}

@Remote("com.intellij.database.console.client.DatabaseSessionClient", plugin = "com.intellij.database/intellij.database.connectivity")
private interface CustomerDatabaseSessionClientRemote

@Remote("com.intellij.database.console.JdbcConsoleCore", plugin = "com.intellij.database/intellij.database.core.impl")
private interface CustomerJdbcConsoleCoreRemote {
    fun isValid(): Boolean
    fun getVirtualFile(): VirtualFile
}

private data class CustomerConsoleIdentity(val virtualFilePath: String, val jvmIdentity: Int)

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

private fun Driver.countValidCustomerJdbcConsoles(projectDir: Path): Int =
    validCustomerJdbcConsoleIdentities(projectDir).size

private fun Driver.validCustomerJdbcConsoleIdentities(projectDir: Path): Set<CustomerConsoleIdentity> = withContext(OnDispatcher.EDT) {
    val project = singleProject()
    val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(project)
    val source = facade.getDataSources().single()
    check(source.getName() == POSTGRES_E2E_DATA_SOURCE_NAME)
    val local = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
    check(local.getUniqueId() == readPostgreSqlDataSourceId(projectDir))
    // Match production's session inventory and validity predicate. Ref.className
    // is the concrete runtime type (JdbcConsole is final). Read validity through
    // its core interface; the implementation class moves across IDE builds.
    utility(CustomerDatabaseSessionsRemote::class).getSessions(project, local)
        .flatMap { it.getClients().asList() }
        .filter { (it as RefWrapper).getRef().className() == JDBC_CONSOLE_CLASS }
        // Driver assigns a new transport handle on each read. Pair the stable
        // virtual-file path with the actual console object's JVM identity instead.
        .mapNotNullTo(mutableSetOf()) { client ->
            val console = cast(client, CustomerJdbcConsoleCoreRemote::class)
            if (!console.isValid()) null else CustomerConsoleIdentity(
                cast(console.getVirtualFile(), VirtualFile::class).getPath(),
                (client as RefWrapper).getRef().identityHashCode(),
            )
        }
}

/**
 * Cold zero-console invocation on a freshly provisioned project datasource with sqlPreview=false.
 * Verifies the exact reported resultMap-bearing zero-binding SELECT reaches the visible native
 * result grid without any test-side tab click while preserving editor and disk state.
 */
internal fun Driver.executeColdCustomerJourney(
    projectDir: Path,
    data: CustomerJourneyData,
) {
    val expected = data.rows()
    assertTrue(expected.isNotEmpty())
    assertEquals(0, exactCustomerGridCount(expected), "stale visible grid cannot certify cold customer invocation")
    openFile(CUSTOMER_MAPPER)
    val editor = ui.codeEditorForFile(CUSTOMER_MAPPER)
    val original = Files.readString(projectDir.resolve(CUSTOMER_MAPPER))

    editor.clickOn(CUSTOMER_SQL)
    editor.clickOn(CUSTOMER_SQL, RemoteMouseButton.RIGHT)
    val item = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
    assertEquals("Execute (zMyBatis)", item.getText())
    val before = savedCustomerEditorState(projectDir)
    assertFalse(before.unsaved)
    assertEquals(original, before.text)
    assertEquals(original, before.diskText)
    assertEquals(0, countValidCustomerJdbcConsoles(projectDir),
        "the first mapper invocation must start without a valid native console")
    item.click()
    waitFor("cold customer mapper context menu closes", timeout = 10.seconds) {
        ui.popups().list().none { it.hasText("Execute (zMyBatis)") }
    }
    waitFor("cold customer datasource chooser or explicit refusal", timeout = 30.seconds) {
        customerFailureVisible() || ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
    }
    assertFalse(customerFailureVisible())
    val list = ui.popup().list()
    list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
    list.setFocus()
    list.keyboard { right() }
    waitFor("cold customer explicit public schema or refusal", timeout = 3.minutes) {
        customerFailureVisible() || ui.popups().list().lastOrNull()?.hasText("public") == true
    }
    assertFalse(customerFailureVisible())
    ui.popups().list().last().waitOneText("public").click()

    waitFor("fresh visible cold customer result or refusal", timeout = 2.minutes) {
        customerFailureVisible() || try {
            exactCustomerGridCount(expected) == 1
        } catch (_: com.intellij.driver.sdk.WaitForException) {
            false
        }
    }
    assertFalse(customerFailureVisible())
    assertFalse(ui.isDialogOpened("//div[@title='$CUSTOMER_PREVIEW']"), "sqlPreview=false read-only SELECT must not open preview")
    assertEquals(1, exactCustomerGridCount(expected))
    assertEquals(1, countValidCustomerJdbcConsoles(projectDir),
        "the cold result must be backed by one valid native console")
    println("ZMYBATIS_573_COLD_CUSTOMER valid_console_count_before=0 valid_console_count_after=1")
    ui.waitForNoOpenedDialogs()
    assertEquals(
        before,
        savedCustomerEditorState(projectDir),
        "cold customer execution must preserve source, revision, caret, selection, editor set and disk state",
    )
    println("ZMYBATIS_573_COLD_CUSTOMER native_grid_verified=true editor_preserved=true")
}

internal fun writeNestedXmlInputJourneyMapper(projectDir: Path) {
    Files.writeString(projectDir.resolve(NESTED_XML_MAPPER), """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
        <mapper namespace="fixture.XmlOnlyInputValidationMapper">
            <select id="findByIdJSON">
                SELECT #{test,jdbcType=BIGINT}::BIGINT AS result_value
                <if test="user.id == 1">, 1::BIGINT AS user_match</if>
                <if test="cust.name == 'test'">, 1::BIGINT AS customer_match</if>
            </select>
        </mapper>
    """.trimIndent())
}

internal fun Driver.executeNestedXmlInputJourney(projectDir: Path) {
    val originalIdentities = validCustomerJdbcConsoleIdentities(projectDir)
    assertEquals(1, originalIdentities.size, "the preceding cold mapper owns the only eligible console")
    val mapperPath = projectDir.resolve(NESTED_XML_MAPPER)
    val before = Files.readString(mapperPath)
    openFile(NESTED_XML_MAPPER)
    val editor = ui.codeEditorForFile(NESTED_XML_MAPPER)
    val select = "SELECT #{test,jdbcType=BIGINT}"
    fun execute(expected: List<String>, selectTarget: Boolean, fill: com.intellij.driver.sdk.ui.Finder.() -> Unit) {
        assertEquals(0, exactCustomerGridCount(listOf(expected)), "a stale result cannot satisfy M18")
        editor.clickOn(select)
        editor.clickOn(select, RemoteMouseButton.RIGHT)
        ui.popupMenu().findMenuItemByText("Execute (zMyBatis)").click()
        if (selectTarget) {
            waitFor("M18 datasource chooser or refusal", timeout = 30.seconds) {
                customerFailureVisible() || ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
            }
            assertFalse(customerFailureVisible(), "M18 should reach the fixture datasource chooser")
            val list = ui.popups().list().single { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }.list()
            list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            list.setFocus()
            list.keyboard { right() }
            waitFor("M18 explicit public schema", timeout = 30.seconds) {
                ui.popups().list().lastOrNull()?.hasText("public") == true
            }
            ui.popups().list().last().waitOneText("public").click()
        }
        ui.dialog(title = "Enter MyBatis Parameters") {
            fill(this)
            button("OK").click()
        }
        waitFor("M18 exact native result or refusal", timeout = 2.minutes) {
            customerFailureVisible() || try {
                exactCustomerGridCount(listOf(expected)) == 1
            } catch (_: com.intellij.driver.sdk.WaitForException) {
                false
            }
        }
        assertFalse(customerFailureVisible(), "M18 needs a native result, not a refusal")
        assertEquals(1, exactCustomerGridCount(listOf(expected)))
        assertEquals(originalIdentities, validCustomerJdbcConsoleIdentities(projectDir), "M18 must reuse the live console")
        val manager = service(FileEditorManager::class, singleProject())
        val selected = checkNotNull(manager.getSelectedTextEditor())
        assertEquals(mapperPath.toString(), selected.getVirtualFile().getPath())
        assertEquals(before, selected.getDocument().getText())
        assertEquals(before, Files.readString(mapperPath))
    }
    execute(listOf("42042", "1", "1"), selectTarget = true) {
        for ((path, value) in listOf("test" to "42042", "user.id" to "1", "cust.name" to "test")) {
            val field = textField { byType("javax.swing.JTextField") and byAccessibleName(path) }
            field.click()
            field.keyboard { typeText(value) }
        }
    }
    execute(listOf("43043"), selectTarget = false) {
        val tabs = x(UiComponent::class.java) { byType("javax.swing.JTabbedPane") }
        tabs.setFocus()
        tabs.keyboard { right() }
        val json = textArea()
        waitFor("real M18 JSON editor is selected", timeout = 10.seconds) { json.component.isShowing() }
        val template = json.text
        assertTrue(listOf("\"test\"", "\"user\"", "\"id\"", "\"cust\"", "\"name\"").all(template::contains))
        json.click()
        json.keyboard {
            hotKey(KeyEvent.VK_CONTROL, KeyEvent.VK_A)
            typeText("""{"user":{"id":2},"cust":{"name":"different"},"test":43043}""")
        }
    }
    println("ZMYBATIS_M18 fields_native=true json_native=true same_console=true editor_preserved=true")
}

/**
 * Bounded oracle for the pinned fixture's observed UTF-8 .sql history.
 * A complete framed body must equal one of the known single-line statements.
 * This is not a general SQL parser or a maintained IDE storage contract.
 */
internal fun framedNativeHistoryRecords(bytes: ByteArray, expected: Set<String>): List<String> {
    val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    check('\u0000' !in text) { "native SQL history contains NUL" }
    val lines = text.lines()
    // The pinned fixture records have a ;-- metadata -- separator on its own
    // line. Do not infer a timestamp grammar or parse arbitrary SQL here.
    val boundaries = lines.indices.filter { i ->
        val line = lines[i].trim()
        line.startsWith(";-- ") && line.endsWith("--") &&
            line.length > ";-- ".length + "--".length &&
            line.substring(";-- ".length, line.length - "--".length).isNotBlank()
    }
    return boundaries.mapIndexedNotNull { index, start ->
        val end = boundaries.getOrElse(index + 1) { lines.size }
        val body = lines.subList(start + 1, end).joinToString("\n").trim()
        expected.firstOrNull { body == "$it;" }
    }
}

internal fun framedNativeHistoryMatches(bytes: ByteArray, expected: Set<String>): Set<String> =
    framedNativeHistoryRecords(bytes, expected).toSet()

private fun verifyCustomerHistoryOracleControls(base: String, edited: String, cancelled: String) {
    val expected = setOf(base, edited, cancelled)
    val header = ";-- fixture metadata --"
    fun records(text: String) = framedNativeHistoryRecords(text.toByteArray(Charsets.UTF_8), expected)
    fun matches(text: String) = framedNativeHistoryMatches(text.toByteArray(Charsets.UTF_8), expected)
    check(matches("$header\n$edited;") == setOf(edited))
    check(records("$header\n$base;\n$header\n$edited;\n$header\n$base;") == listOf(base, edited, base))
    check(matches("$header\n$base;\n$header\n$edited;\n$header\n$base;") == setOf(base, edited))
    check(matches("$header\n$cancelled;") == setOf(cancelled))
    check(matches("$base;\n$edited;").isEmpty())
    check(matches("$header\n-- $base;\n$header\n/*\n$edited;\n*/").isEmpty())
    check(matches("$header\n$base;\nSELECT 1;\n$header\nSELECT '$edited';").isEmpty())
    check(matches("$header\n$base;\n$header\n$edited;\n") == setOf(base, edited))
    check(matches("$header\r\n$base;\r\n$header\r\n$edited;") == setOf(base, edited))
    check(runCatching { framedNativeHistoryMatches(byteArrayOf(0xc3.toByte(), 0x28), expected) }.isFailure)
    check(runCatching { matches("$header\n$base;\u0000") }.isFailure)
}

/** Run only after normal close of the disposable Starter application. */
internal fun assertCustomerJourneyNativeHistory(
    configDir: Path,
    cancelledSql: String,
) {
    val history = configDir.resolve("consoles/.history")
    assertTrue(Files.isDirectory(history), "native history must exist after normal IDE close")
    val editedSql = "$CUSTOMER_SQL WHERE id = 2"
    val defaultSql = "$CUSTOMER_SQL WHERE id = 1"
    val expected = setOf(CUSTOMER_SQL, editedSql, defaultSql, cancelledSql)
    check(expected.size == 4 && expected.all { sql -> sql.all { it.code in 32..126 } })
    verifyCustomerHistoryOracleControls(CUSTOMER_SQL, editedSql, cancelledSql)
    val files = Files.walk(history).use { paths ->
        paths.filter { Files.readAttributes(it, java.nio.file.attribute.BasicFileAttributes::class.java).isRegularFile }
            .toList()
    }
    val perFileMatches = mutableListOf<Set<String>>()
    var sqlFiles = 0
    for (file in files) {
        val bytes = Files.readAllBytes(file)
        // Retain conservative cancellation evidence across all history files,
        // even ones outside the observed text representation.
        assertFalse(cancelledSql in bytes.toString(Charsets.ISO_8859_1),
            "cancelled SQL must not enter native history")
        if (file.fileName.toString().endsWith(".sql", ignoreCase = true)) {
            sqlFiles++
            perFileMatches.add(framedNativeHistoryMatches(bytes, expected))
        }
    }
    assertTrue(sqlFiles > 0, "observed native SQL history representation must exist")
    assertFalse(perFileMatches.any { cancelledSql in it }, "cancelled record must not enter native history")
    val savedRecords = setOf(CUSTOMER_SQL, editedSql, defaultSql)
    // Require all three saved-journey statements in the same console history file so a
    // separate datasource's cold execution of CUSTOMER_SQL cannot mask a missing saved record.
    assertTrue(
        perFileMatches.any { it.containsAll(savedRecords) },
        "complete framed base, edited and default-policy records must appear together in the saved console history",
    )
    println("ZMYBATIS_SAVE_PROBE history_framed_records=verified sql_files=$sqlFiles " +
        "base=true edited=true default=true cancelled=false same_console_file=true oracle_controls=verified")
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
    val autosave = service(CustomerJourneyGeneralSettings::class)
    val originalFrame = autosave.isSaveOnFrameDeactivation()
    val originalIdle = autosave.isAutoSaveIfInactive()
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
            // First isolate execution-triggered saves and calibrate the trace.
            // Then restore the actual IDE policy and exercise another real invocation.
            // The original default-policy RED remains preserved on #591/#601.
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

            // Establish the original disk baseline outside the observation.
            trace.phase("default_baseline_reset") {
                editor.text = original
                invokeAction("SaveAll")
                waitFor("restore original mapper baseline before default policy", timeout = 30.seconds) {
                    val state = savedCustomerEditorState(projectDir)
                    !state.unsaved && state.text == original && state.diskText == original
                }
            }
            // Exercise stock policy. Normal saves may race with UI interaction.
            // Never claim dirty-at-dispatch from an earlier editor snapshot.
            trace.phase("default_execution") {
                check(autosave.isSaveOnFrameDeactivation() == originalFrame &&
                    autosave.isAutoSaveIfInactive() == originalIdle)
                val defaultSql = "$CUSTOMER_SQL WHERE id = 1"
                val defaultText = original.replace(CUSTOMER_SQL, defaultSql)
                check(defaultText != original && defaultText != edited && Files.readString(path) == original)
                data.advanceNames()
                val expectedDefault = data.rows().filter { it.first() == "1" }
                assertEquals(listOf(listOf("1", "alice_next_next_next")), expectedDefault)
                assertEquals(0, exactCustomerGridCount(expectedDefault))
                editor.text = defaultText
                fun coherentDefaultState(): SavedCustomerEditorState =
                    waitFor("coherent default mapper state", timeout = 10.seconds,
                        getter = { savedCustomerEditorState(projectDir) },
                        checker = { state ->
                            state.text == defaultText &&
                                state.diskText == if (state.unsaved) original else defaultText
                        })


                val justEdited = coherentDefaultState()
                println("ZMYBATIS_SAVE_PROBE default_dirty_at_edit_snapshot=${justEdited.unsaved}")
                editor.clickOn(defaultSql)
                editor.clickOn(defaultSql, RemoteMouseButton.RIGHT)
                val item = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
                assertEquals("Execute (zMyBatis)", item.getText())
                val before = coherentDefaultState()
                item.click()
                waitFor("default-policy customer preview or refusal", timeout = 30.seconds) {
                    customerFailureVisible() || ui.isDialogOpened("//div[@title='$CUSTOMER_PREVIEW']")
                }
                assertFalse(customerFailureVisible())
                ui.dialog(title = CUSTOMER_PREVIEW) {
                    assertEquals(defaultSql, textArea().text.trim())
                    button("Execute").click()
                }
                waitFor("default-policy fresh customer grid or refusal", timeout = 2.minutes) {
                    customerFailureVisible() || try {
                        exactCustomerGridCount(expectedDefault) == 1
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                assertFalse(customerFailureVisible())
                assertEquals(1, exactCustomerGridCount(expectedDefault))
                ui.waitForNoOpenedDialogs()
                val after = coherentDefaultState()
                assertEquals(before, after.copy(unsaved = before.unsaved, diskText = before.diskText),
                    "normal autosave may change only dirty/disk state")
                check(autosave.isSaveOnFrameDeactivation() == originalFrame &&
                    autosave.isAutoSaveIfInactive() == originalIdle)
                cancelProbe.assertNotExecuted()
                trace.observeDefaultMapperState(saved = !after.unsaved)
                println("ZMYBATIS_SAVE_PROBE default_native_execution=verified frame=$originalFrame idle=$originalIdle " +
                    "dirty_at_action_snapshot=${before.unsaved} dirty_at_dispatch=unverified dirty_after=${after.unsaved}")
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
