package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.components.elements.isDialogOpened
import com.intellij.driver.sdk.ui.components.elements.popup
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.components.elements.waitForNoOpenedDialogs
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

private val schemaPhases = listOf("a1", "b", "a2")

private fun schemaMapper(phase: String): String = "SchemaJourney_${phase}.xml"

private fun schemaSql(phase: String): String =
    "SELECT 'zmb592_$phase' AS probe_phase, marker, current_schema(), current_setting('search_path'), " +
        "(current_schemas(false))[1], pg_backend_pid(), current_setting('transaction_isolation'), " +
        "current_setting('transaction_read_only') FROM schema_probe"

/** Separate real mapper sources keep target choice explicit on all three calls. */
internal fun writeSchemaJourneyMappers(projectDir: Path) {
    for (phase in schemaPhases) {
        Files.writeString(projectDir.resolve(schemaMapper(phase)), """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.SchemaJourney_$phase">
            <select id="probe">${schemaSql(phase)}</select>
            </mapper>
        """.trimIndent())
    }
}

/** Actual native results, not JDBC observations from a different connection. */
internal fun Driver.executeSchemaJourney(data: SchemaJourneyData) {
    val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(singleProject())
    val source = facade.getDataSources().single()
    val sourceId = checkNotNull(cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class).getUniqueId())
    // Schema DDL belongs to this claim only. Refresh the existing datasource
    // with the same native introspection API used by ordinary fixture setup.
    val delegate = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
    val loader = utility(FixtureLoaderContextUtility::class).selectGeneralTask(singleProject(), delegate)
    checkNotNull(utility(FixtureDataSourceIntrospection::class).performAutoIntrospection(loader, true)) {
        "schema journey introspection must return its SyncResult"
    }
    val schemas = waitFor("schema journey live model exposes both owned schemas", timeout = 3.minutes,
        getter = {
            val current = facade.getDataSources().single()
            assertEquals(sourceId, cast(checkNotNull(current.getDelegateDataSource()), FixtureLocalDataSource::class).getUniqueId())
            utility(FixtureDasUtil::class).getSchemas(current).toList().map { it.getName() }
        },
        checker = { names -> names.count { it == data.schemaA } == 1 && names.count { it == data.schemaB } == 1 })
    assertEquals(1, schemas.count { it == data.schemaA }, "fixture schema A not exposed by live Database Tools model")
    assertEquals(1, schemas.count { it == data.schemaB }, "fixture schema B not exposed by live Database Tools model")
    println("ZMYBATIS_592_SCHEMA live_schemas=verified datasource=single")
    var firstSession: List<String>? = null
    for (phase in schemaPhases) {
        val expectedSchema = if (phase == "b") data.schemaB else data.schemaA
        val expectedMarker = if (phase == "b") "marker_b" else "marker_a"
        val token = "zmb592_$phase"
        fun matchingRows(): List<List<List<String>>> = visibleNativeResults().map { grid ->
            grid.toSortedMap().values.map { row -> row.toSortedMap().values.map(String::trim) }
        }.filter { matrix -> matrix.any { row -> token in row } }
        assertTrue(matchingRows().isEmpty(), "stale native result cannot certify $phase")
        val mapper = schemaMapper(phase)
        openFile(mapper)
        ui.codeEditorForFile(mapper).clickOn("SELECT 'zmb592_$phase'")
        ideFrame { invokeAction("zMyBatis.Execute", now = false) }
        waitFor("schema journey datasource chooser $phase", timeout = 30.seconds) {
            ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
        }
        val list = ui.popup().list()
        list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
        list.setFocus()
        list.keyboard { right() }
        waitFor("schema journey explicit schema $phase", timeout = 3.minutes) {
            ui.popups().list().any { it.hasText(expectedSchema) }
        }
        ui.popups().list().single { it.hasText(expectedSchema) }.waitOneText(expectedSchema).click()
        ui.dialog(title = "zMyBatis — SQL Preview") {
            assertEquals(schemaSql(phase), textArea().text.trim(), "approved SQL differs")
            button("Execute").click()
        }
        waitFor("fresh schema journey native result $phase", timeout = 2.minutes) {
            try {
                matchingRows().isNotEmpty()
            } catch (_: com.intellij.driver.sdk.WaitForException) {
                false
            }
        }
        val matrix = matchingRows().single()
        val row = matrix.single()
        assertEquals(8, row.size, "exact native result shape")
        assertEquals(listOf(token, expectedMarker, expectedSchema), row.take(3))
        assertTrue(row[3].split(',').any { it.trim().trim('"') == expectedSchema },
            "actual search_path must include explicit schema")
        assertEquals(expectedSchema, row[4], "first effective server schema")
        assertTrue((row[5].toLongOrNull() ?: 0L) > 0, "actual PostgreSQL backend PID")
        assertTrue(row[6].isNotBlank(), "transaction isolation")
        assertTrue(row[7] in setOf("on", "off"), "transaction read-only setting")
        val session = row.subList(5, 8).toList()
        if (firstSession == null) firstSession = session
        else assertEquals(firstSession, session, "backend PID and transaction settings must remain stable")
        val liveSource = facade.getDataSources().single()
        assertEquals(sourceId, cast(checkNotNull(liveSource.getDelegateDataSource()), FixtureLocalDataSource::class).getUniqueId())
        assertFalse(ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"))
        ui.waitForNoOpenedDialogs()
        println("ZMYBATIS_592_SCHEMA phase=$phase native_row=verified schema=verified search_path=verified backend_settings=verified datasource=verified")
    }
}

/** Bounded history proof after a normal IDE close; not an object-identity oracle. */
internal fun assertSchemaJourneyNativeHistory(configDir: Path) {
    val history = configDir.resolve("consoles/.history")
    assertTrue(Files.isDirectory(history), "native history must exist after normal IDE close")
    val expected = schemaPhases.map(::schemaSql).toSet()
    val matches = Files.walk(history).use { paths ->
        paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql", ignoreCase = true) }
            .toList().flatMap { framedNativeHistoryMatches(Files.readAllBytes(it), expected) }.toSet()
    }
    assertEquals(expected, matches, "each schema phase must enter native history")
    println("ZMYBATIS_592_SCHEMA history=verified exact_object_identity=not_observed")
}
