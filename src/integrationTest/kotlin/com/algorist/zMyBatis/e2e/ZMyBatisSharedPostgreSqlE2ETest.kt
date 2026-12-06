package com.algorist.zMyBatis.e2e

import com.algorist.zMyBatis.e2e.IdeaStarterFixture.assertLoadedZMyBatisCandidate
import com.algorist.zMyBatis.e2e.IdeaStarterFixture.copyAcceptanceProject
import com.algorist.zMyBatis.e2e.IdeaStarterFixture.starterContext
import com.intellij.driver.client.Driver
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.sdk.indicatorsRunningOrDumbMode
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.AccessibleNameCellRendererReader
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.components.elements.popup
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.components.elements.waitForNoOpenedDialogs
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.coroutine.CommonScope
import com.intellij.ide.starter.driver.engine.BackgroundRun
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.junit5.TestCleanupListener
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.Isolated
import org.postgresql.Driver as PostgreSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The shared environment is class-owned; each test independently proves a real new query. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName::class)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class ZMyBatisSharedPostgreSqlE2ETest {
    private var run: BackgroundRun? = null
    private lateinit var projectDir: Path
    private lateinit var dataSourceId: String
    private lateinit var processId: String
    private var customerData: CustomerJourneyData? = null
    private var zeroProbe: PostgreSqlExecutionProbe? = null
    private var variantProbe: PostgreSqlExecutionProbe? = null
    private lateinit var zeroSql: String
    private lateinit var variantSql: String
    private var startedAt = 0L
    private var launch = 0

    private fun phase(phase: String) {
        val ms = (System.nanoTime() - startedAt) / 1_000_000
        println("ZMYBATIS_E2E_PHASE scenario=sharedPostgreSqlReadOnly launch=$launch phase=$phase elapsed_ms=$ms")
    }

    @BeforeAll
    fun startSharedFixture(@TempDir tempDir: Path) {
        startedAt = System.nanoTime()
        phase("scenario_begin")
        try {
            // Inspect the actual loaded framework; do not switch process scope or bypass cleanup.
            check(CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope) {
                "Starter must own the process at class scope before the shared launch"
            }
            listOf(CommonScope::class.java, BackgroundRun::class.java, TestCleanupListener::class.java).forEach { type ->
                val jar = Path.of(type.protectionDomain.codeSource.location.toURI()).fileName
                println("ZMYBATIS_E2E_STARTER_CLASS type=${type.simpleName} artifact=$jar")
            }
            projectDir = copyAcceptanceProject(tempDir.resolve("shared-postgresql-project"))
            customerData = CustomerJourneyData.create(projectDir.resolve("db/customer-journey.sql"))
            val zero = PostgreSqlExecutionProbe.create().also { zeroProbe = it }
            val variant = PostgreSqlExecutionProbe.create().also { variantProbe = it }
            // One real sequence per logical claim prevents a stale result from manufacturing PASS.
            zeroSql = "SELECT 7 AS RESULT_VALUE WHERE ${zero.firstExecutionPredicate()}"
            variantSql = "SELECT 2620 AS RESULT_VALUE WHERE ${variant.firstExecutionPredicate()}"
            val zeroMapper = projectDir.resolve("Query.xml")
            val original = Files.readString(zeroMapper)
            check(original.contains("SELECT 7 AS RESULT_VALUE"))
            Files.writeString(zeroMapper, original.replace("SELECT 7 AS RESULT_VALUE", zeroSql))
            Files.writeString(
                projectDir.resolve("PostgreSqlDatabaseIdQuery.xml"),
                """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.DatabaseIdQueryMapper">
                <select id="ping" databaseId="PostgreSQL">$variantSql</select>
                <select id="ping">SELECT 2600 AS RESULT_VALUE</select>
                </mapper>
                """.trimIndent(),
            )

            val context = starterContext("shared-postgresql-readonly", projectDir)
            val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
            writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)
            launch++
            phase("launch_begin")
            val started = context.runIdeWithDriver().also { run = it }
            processId = started.process.id
            started.driver.withContext {
                phase("driver_connected")
                waitForIndicators(5.minutes)
                phase("indicators_ready")
                assertLoadedZMyBatisCandidate()
                phase("maven_import_begin")
                importAcceptanceMavenProject(projectDir)
                phase("maven_import_ready")
                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(true)
                }
                phase("datasource_begin")
                dataSourceId = preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir)
                phase("datasource_ready")
                assertSharedBoundary()
            }
            println("ZMYBATIS_E2E_SHARED phase=ready process=$processId")
        } catch (failure: Throwable) {
            runCatching { closeSharedFixture() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    @Test
    fun ordinaryCustomerMapperExecutesRepeatedlyWithoutChangingEditor() {
        val started = checkNotNull(run)
        assertTrue(started.process.isAlive)
        assertEquals(processId, started.process.id)
        check(CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope)
        started.driver.withContext {
            assertSharedBoundary()
            executeCustomerJourney(projectDir, checkNotNull(customerData)) { visibleNativeResults() }
            assertSharedBoundary()
        }
        println("ZMYBATIS_E2E_JOURNEY claim=customer_mapper process=$processId result=PASS")
    }

    @Test
    fun registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools() {
        executeReadOnlyClaim(
            claim = "zero_binding",
            mapper = "Query.xml",
            statementLine = 2,
            expectedSql = zeroSql,
            expectedValue = "7",
            probe = checkNotNull(zeroProbe),
        )
    }

    @Test
    fun registeredActionSelectsTargetDatabaseIdVariant() {
        executeReadOnlyClaim(
            claim = "database_id",
            mapper = "PostgreSqlDatabaseIdQuery.xml",
            statementLine = 3,
            expectedSql = variantSql,
            expectedValue = "2620",
            probe = checkNotNull(variantProbe),
        )
    }

    private fun executeReadOnlyClaim(
        claim: String,
        mapper: String,
        statementLine: Int,
        expectedSql: String,
        expectedValue: String,
        probe: PostgreSqlExecutionProbe,
    ) {
        val testStarted = System.nanoTime()
        val started = checkNotNull(run)
        assertTrue(started.process.isAlive)
        assertEquals(processId, started.process.id)
        check(CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope)
        started.driver.withContext {
            assertTrue(isConnected)
            assertSharedBoundary()
            probe.assertNotExecuted()
            // Any previous visible result must not already satisfy this claim.
            assertFalse(visibleNativeResults().any { rows ->
                rows.values.any { row -> row.values.any { it.trim() == expectedValue } }
            }, "stale visible native result must not satisfy a new claim")
            openFile(mapper)
            ui.codeEditorForFile(mapper).clickOnPosition(statementLine, 20)
            ideFrame { invokeAction("zMyBatis.Execute", now = false) }

            waitFor("zMyBatis PostgreSQL datasource chooser", timeout = 30.seconds) {
                ui.popups().list().isNotEmpty()
            }
            val dataSourceList = ui.popup().list()
            dataSourceList.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            dataSourceList.setFocus()
            dataSourceList.keyboard { right() }
            waitFor("PostgreSQL explicit public schema submenu", timeout = 3.minutes) {
                ui.popups().list().last().hasText("public")
            }
            ui.popups().list().last().waitOneText("public").click()

            ui.dialog(title = "zMyBatis — SQL Preview") {
                assertEquals(expectedSql, textArea().text.trim(),
                    "approved SQL must be the exact zero-binding or target-derived PostgreSQL variant")
                probe.assertNotExecuted()
                button("Execute").click()
            }
            waitFor("fresh native result for $claim", timeout = 2.minutes) {
                try {
                    // An unrelated visible result from a preceding claim is allowed.
                    // Multiple matching grids still fail closed; the pre-action guard and
                    // the server-side execution sentinel independently reject stale proof.
                    val rows = visibleNativeResults()
                        .singleOrNull { grid -> grid.values.any { row -> row.values.any { it.trim() == expectedValue } } }
                    rows?.size == 1 && rows.values.single().size == 1 &&
                        rows.values.single().values.single().trim() == expectedValue
                } catch (_: com.intellij.driver.sdk.WaitForException) {
                    false
                }
            }
            assertSharedBoundary()
            probe.assertExecutedOnce()
            // The default databaseId value cannot satisfy the single-cell exact-result assertion.
            val elapsed = (System.nanoTime() - testStarted) / 1_000_000
            println("ZMYBATIS_E2E_SHARED claim=$claim process=$processId result=PASS duration_ms=$elapsed")
        }
    }

    private fun Driver.assertSharedBoundary() {
        ui.waitForNoOpenedDialogs()
        assertTrue(ui.popups().list().isEmpty(), "shared fixture must not retain a chooser or popup")
        val project = singleProject()
        assertEquals(projectDir.toAbsolutePath().normalize(), Path.of(project.getBasePath()).toAbsolutePath().normalize())
        waitFor("shared project has no active indicators or dumb mode", timeout = 2.minutes) {
            !indicatorsRunningOrDumbMode(project)
        }
        val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(project)
        val sources = facade.getDataSources()
        assertEquals(1, sources.size, "shared fixture must contain one real datasource")
        val source = sources.single()
        assertEquals(POSTGRES_E2E_DATA_SOURCE_NAME, source.getName())
        val delegate = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
        assertEquals(dataSourceId, delegate.getUniqueId())
        assertEquals(POSTGRES_E2E_DRIVER_ID, delegate.getDatabaseDriver().getId())
        assertEquals(dataSourceId, readPostgreSqlDataSourceId(projectDir))
        val schemas = utility(FixtureDasUtil::class).getSchemas(source).toList().map { it.getName() }
        assertEquals(1, schemas.count { it == "public" })
        val settings = service(ZMyBatisSettingsRemote::class)
        assertFalse(settings.getAutoFormatSql())
        assertTrue(settings.getSqlPreview())
    }

    // Apply the SDK's accessibleTable renderer to each actual, visible table.
    // Unlike a global first-match locator this cannot mistake a hidden previous console for the current result.
    private fun Driver.visibleNativeResults(): List<Map<Int, Map<Int, String>>> =
        ui.xx(JTableUiComponent::class.java) {
            byType("com.intellij.database.run.ui.table.TableResultView")
        }.list().filter { it.component.isShowing() }.map { table ->
            table.replaceCellRendererReader {
                new(AccessibleNameCellRendererReader::class, rdTarget = (it as RefWrapper).getRef().rdTarget)
            }
            table.content()
        }

    @AfterAll
    fun stopSharedFixture() {
        phase("body_complete")
        closeSharedFixture()
        phase("ide_closed")
        phase("scenario_end")
    }

    private fun closeSharedFixture() {
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        val started = run
        run = null
        if (started != null) {
            attempt {
                try {
                    started.closeIdeAndWait()
                    assertFalse(started.process.isAlive, "shared IDE must terminate normally")
                    println("ZMYBATIS_E2E_SHARED phase=closed process=$processId")
                } finally {
                    // Failure stays a failure; prevent a leaked IDE from corrupting later classes.
                    if (started.process.isAlive) started.forceKill()
                }
            }
        }
        val zero = zeroProbe
        val variant = variantProbe
        zeroProbe = null
        variantProbe = null
        attempt { zero?.close() }
        attempt { variant?.close() }
        val data = customerData
        customerData = null
        attempt { data?.close() }
        failure?.let { throw it }
    }
}
