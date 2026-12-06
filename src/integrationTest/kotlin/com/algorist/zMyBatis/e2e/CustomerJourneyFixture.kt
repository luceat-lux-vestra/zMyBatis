package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.RemoteMouseButton
import com.intellij.driver.sdk.Document
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.getModules
import com.intellij.driver.sdk.getOrderEntries
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.plugins.maven.importMavenProject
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.postgresql.Driver as PostgreSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val CUSTOMER_MAPPER = "src/main/resources/mappers/CustomerMapper.xml"
private const val CUSTOMER_SQL = "SELECT * FROM customers"
private const val EDITED_SQL = "SELECT * FROM customers WHERE id = 2"
private const val PREVIEW = "zMyBatis — SQL Preview"

@Remote("com.intellij.openapi.fileEditor.FileDocumentManager")
interface JourneyFileDocumentManager {
    fun getInstance(): JourneyFileDocumentManager
    fun isDocumentUnsaved(document: Document): Boolean
}

@Remote("com.intellij.psi.JavaPsiFacade", plugin = "com.intellij.java")
interface JourneyJavaPsiFacadeUtility {
    fun getInstance(project: Project): JourneyJavaPsiFacade
}

@Remote("com.intellij.psi.JavaPsiFacade", plugin = "com.intellij.java")
interface JourneyJavaPsiFacade {
    fun findClass(qualifiedName: String, scope: JourneyGlobalSearchScope): JourneyPsiClass?
}

@Remote("com.intellij.psi.search.GlobalSearchScope")
interface JourneyGlobalSearchScope {
    fun allScope(project: Project): JourneyGlobalSearchScope
}

@Remote("com.intellij.psi.PsiClass", plugin = "com.intellij.java")
interface JourneyPsiClass {
    fun getContainingFile(): JourneyPsiFile?
}

@Remote("com.intellij.psi.PsiFile")
interface JourneyPsiFile {
    fun getVirtualFile(): VirtualFile?
}

/** Require real Maven order entry and resolved Java PSI from the declared dependency. */
internal fun Driver.importAcceptanceMavenProject(projectDir: Path) {
    val pom = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(projectDir.resolve("pom.xml").toFile())
    val dependencies = pom.getElementsByTagName("dependency")
    val mybatis = (0 until dependencies.length).map { dependencies.item(it) as org.w3c.dom.Element }
        .single { it.getElementsByTagName("groupId").item(0).textContent == "org.mybatis" &&
            it.getElementsByTagName("artifactId").item(0).textContent == "mybatis" }
    val version = mybatis.getElementsByTagName("version").item(0).textContent.trim()
    val coordinate = "org.mybatis:mybatis:$version"
    fun attached(): Boolean = getModules().any { module ->
        getOrderEntries(module).any { entry -> entry.getPresentableName().contains(coordinate) }
    }
    val project = singleProject()
    val expectedJar = "/mybatis-$version.jar!/"
    val mapperPath = projectDir.resolve("src/main/java/fixture/CustomerMapper.java").toAbsolutePath().normalize()
    fun resolved(): Boolean = withReadAction {
        val scope = utility(JourneyGlobalSearchScope::class).allScope(project)
        val facade = utility(JourneyJavaPsiFacadeUtility::class).getInstance(project)
        val annotation = facade.findClass("org.apache.ibatis.annotations.Select", scope)
            ?.getContainingFile()?.getVirtualFile()?.getPath()
        val mapper = facade.findClass("fixture.CustomerMapper", scope)
            ?.getContainingFile()?.getVirtualFile()?.getPath()
        annotation?.contains(expectedJar) == true &&
            mapper != null && Path.of(mapper).toAbsolutePath().normalize() == mapperPath
    }
    if (!attached() || !resolved()) importMavenProject()
    waitFor("real Maven MyBatis library and Java mapper resolved", timeout = 5.minutes) {
        attached() && resolved()
    }
    println("ZMYBATIS_E2E_JOURNEY phase=real_mybatis_classpath_ready")
}

/** Owns only a freshly created customer table on the disposable CI database. */
internal class CustomerJourneyData private constructor() : AutoCloseable {
    fun rows(): List<List<String>> = connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id, name FROM public.customers ORDER BY id").use { rows ->
                buildList {
                    while (rows.next()) add(listOf(rows.getString(1), rows.getString(2)))
                }
            }
        }
    }

    fun advanceNames() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(2, statement.executeUpdate("UPDATE public.customers SET name = name || '_next'"))
            }
        }
    }

    override fun close() {
        connect().use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE public.customers")
            }
            connection.commit()
        }
    }

    companion object {
        private fun connect(): Connection = checkNotNull(
            PostgreSqlDriver().connect(
                POSTGRES_E2E_URL,
                Properties().apply { setProperty("user", "zmybatis") },
            ),
        )

        fun create(initSql: Path): CustomerJourneyData {
            connect().use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.execute(Files.readString(initSql))
                }
                connection.commit()
            }
            return CustomerJourneyData()
        }
    }
}

private data class MapperEditorState(
    val text: String,
    val caret: Int,
    val selection: String?,
    val unsaved: Boolean,
    val activeFile: String,
    val openFiles: Set<String>,
    val diskText: String,
)

private fun Driver.mapperEditorState(projectDir: Path): MapperEditorState {
    val mapper = projectDir.resolve(CUSTOMER_MAPPER)
    val diskText = Files.readString(mapper)
    return withContext(OnDispatcher.EDT) {
        val manager = service(FileEditorManager::class, singleProject())
        val selected = checkNotNull(manager.getSelectedTextEditor())
        val path = selected.getVirtualFile().getPath()
        assertEquals(mapper.toAbsolutePath().normalize(), Path.of(path).toAbsolutePath().normalize())
        val document = selected.getDocument()
        MapperEditorState(
            text = document.getText(),
            caret = selected.getCaretModel().getOffset(),
            selection = selected.getSelectionModel().getSelectedText(false),
            unsaved = utility(JourneyFileDocumentManager::class).getInstance().isDocumentUnsaved(document),
            activeFile = path,
            openFiles = manager.getOpenFiles().map { it.getPath() }.toSet(),
            diskText = diskText,
        )
    }
}

private fun resultMatrix(grid: Map<Int, Map<Int, String>>): List<List<String>> =
    grid.toSortedMap().values.map { row -> row.toSortedMap().values.map(String::trim) }
        .sortedBy { it.firstOrNull().orEmpty() }

private fun Driver.visibleExecutionFailure(): String? = listOf(
    "zMyBatis: Execution Context Unavailable",
    "zMyBatis: Mapper Source Resolution Interrupted",
    "zMyBatis: Mapper Source Not Executable",
    "zMyBatis: Execution Target Unavailable",
    "zMyBatis: Database Console Unavailable",
    "zMyBatis: Database Console Selection Unavailable",
    "zMyBatis: Execution Refused",
    "zMyBatis: Query Result",
).firstOrNull { title -> ui.isDialogOpened("//div[@title='$title']") }

/**
 * One user journey in the existing class-owned IDE. Preserve the reported
 * ordinary SELECT literally; successive DB data revisions and exact result
 * matrices distinguish current results from previous visible grids.
 */
internal fun Driver.executeCustomerJourney(
    projectDir: Path,
    data: CustomerJourneyData,
    visibleResults: () -> List<Map<Int, Map<Int, String>>>,
) {
    openFile(CUSTOMER_MAPPER)
    val mapper = ui.codeEditorForFile("CustomerMapper.xml")
    val original = Files.readString(projectDir.resolve(CUSTOMER_MAPPER))

    fun execute(sql: String, expected: List<List<String>>, selectTarget: Boolean, unsaved: Boolean) {
        check(expected.isNotEmpty())
        assertFalse(visibleResults().any { resultMatrix(it) == expected }, "previous native result cannot certify this invocation")
        mapper.clickOn(sql)
        mapper.clickOn(sql, RemoteMouseButton.RIGHT)
        val item = ui.popupMenu().findMenuItemByText("Execute (zMyBatis)")
        assertEquals("Execute (zMyBatis)", item.getText())
        val before = mapperEditorState(projectDir)
        assertEquals(unsaved, before.unsaved)
        assertEquals(original, before.diskText)
        item.click()
        waitFor("real mapper context menu closes", timeout = 10.seconds) {
            ui.popups().list().none { it.hasText("Execute (zMyBatis)") }
        }
        if (selectTarget) {
            waitFor("explicit datasource chooser or visible refusal", timeout = 30.seconds) {
                visibleExecutionFailure() != null ||
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
            }
            assertNull(visibleExecutionFailure())
            val list = ui.popup().list()
            list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            list.setFocus()
            list.keyboard { right() }
            waitFor("customer query explicit public schema", timeout = 3.minutes) {
                ui.popups().list().last().hasText("public")
            }
            ui.popups().list().last().waitOneText("public").click()
        }
        waitFor("exact SQL preview or visible refusal", timeout = 30.seconds) {
            visibleExecutionFailure() != null || ui.isDialogOpened("//div[@title='$PREVIEW']")
        }
        assertNull(visibleExecutionFailure())
        assertTrue(ui.popups().list().isEmpty(), "unexpected target or console chooser")
        ui.dialog(title = PREVIEW) {
            assertEquals(sql, textArea().text.trim())
            button("Execute").click()
        }
        waitFor("fresh exact customer result or explicit refusal", timeout = 2.minutes) {
            visibleExecutionFailure() != null || visibleResults().count { resultMatrix(it) == expected } == 1
        }
        assertNull(visibleExecutionFailure())
        assertEquals(1, visibleResults().count { resultMatrix(it) == expected })
        ui.waitForNoOpenedDialogs()
        assertEquals(before, mapperEditorState(projectDir), "execution must preserve mapper, selection, caret, active/open editors and unsaved disk state")
    }

    val initial = data.rows()
    assertEquals(listOf(listOf("1", "alice"), listOf("2", "bob")), initial)
    execute(CUSTOMER_SQL, initial, selectTarget = true, unsaved = false)
    data.advanceNames()
    val changed = data.rows()
    assertEquals(listOf(listOf("1", "alice_next"), listOf("2", "bob_next")), changed)
    execute(CUSTOMER_SQL, changed, selectTarget = false, unsaved = false)

    // A new DB data revision and unsaved source are independently required.
    data.advanceNames()
    val editedRows = data.rows().filter { it.first() == "2" }
    assertEquals(listOf(listOf("2", "bob_next_next")), editedRows)
    try {
        mapper.text = original.replace(CUSTOMER_SQL, EDITED_SQL)
        assertTrue(mapperEditorState(projectDir).unsaved)
        execute(EDITED_SQL, editedRows, selectTarget = false, unsaved = true)
    } finally {
        // Restore only the disposable editor, after the assertions.
        mapper.text = original
    }
}
