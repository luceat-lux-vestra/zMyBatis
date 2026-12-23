package com.algorist.zMyBatis.e2e

import com.algorist.zMyBatis.e2e.IdeaStarterFixture.assertLoadedZMyBatisCandidate
import com.algorist.zMyBatis.e2e.IdeaStarterFixture.copySampleProject
import com.algorist.zMyBatis.e2e.IdeaStarterFixture.starterContext
import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.FileEditorManager
import com.intellij.driver.sdk.WaitForException
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.ProjectManager
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.sdk.indicatorsRunningOrDumbMode
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.AccessibleNameCellRendererReader
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.JTreeUiComponent
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.accessibleTable
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.isDialogOpened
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
import com.intellij.ide.starter.runner.IDECommandLine
import com.intellij.ide.starter.runner.IDERunContext
import com.intellij.ide.starter.runner.openTestCaseProject
import java.io.File
import java.awt.event.KeyEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.stream.XMLOutputFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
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
import org.opentest4j.TestAbortedException
import org.postgresql.Driver as PostgreSqlDriver
import org.junit.jupiter.api.Order

/** Owns one class-scoped Starter process and all disposable probes. */
internal class SharedPostgreSqlFixture(private val scenario: String) {
    private var run: BackgroundRun? = null
    lateinit var projectDir: Path
        private set
    lateinit var configDir: Path
        private set
    private var dataSourceId: String? = null
    private lateinit var processId: String
    val starterProcessId: String get() = processId
    private val probes = mutableListOf<PostgreSqlExecutionProbe>()
    private var customerData: CustomerJourneyData? = null
    private var schemaData: SchemaJourneyData? = null
    private data class Obligation(val claim: String, val verify: (() -> Unit)?, var completed: Boolean = false)
    private val obligations = mutableListOf<Obligation>()
    private var startedAt = 0L
    private var launch = 0
    private var closed = false
    private var failedClaim: String? = null
    private lateinit var trustedProjects: Set<Path>
    @Volatile
    private var projectOpenTimedOut = false

    private fun phase(phase: String) {
        val ms = (System.nanoTime() - startedAt) / 1_000_000
        println("ZMYBATIS_E2E_PHASE scenario=$scenario launch=$launch phase=$phase elapsed_ms=$ms")
    }

    fun probe(mutation: Boolean = false): PostgreSqlExecutionProbe =
        PostgreSqlExecutionProbe.reserve(withMutationTable = mutation).also { probes.add(it) }

    fun createCustomerData(): CustomerJourneyData {
        check(customerData == null) { "customer journey fixture must not be provisioned twice" }
        return CustomerJourneyData.create().also { customerData = it }
    }

    fun requireCustomerData(): CustomerJourneyData = customerData ?: createCustomerData()

    fun createSchemaData(): SchemaJourneyData {
        check(schemaData == null) { "schema journey fixture must not be provisioned twice" }
        return SchemaJourneyData.create().also { schemaData = it }
    }

    fun start(tempDir: Path, largeProject: Path, prepare: (Path) -> Unit) {
        startedAt = System.nanoTime()
        phase("scenario_begin")
        try {
            check(CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope)
            listOf(CommonScope::class.java, BackgroundRun::class.java, TestCleanupListener::class.java).forEach { type ->
                val jar = Path.of(type.protectionDomain.codeSource.location.toURI()).fileName
                println("ZMYBATIS_E2E_STARTER_CLASS type=${type.simpleName} artifact=$jar")
            }
            val fixtureRoot = tempDir.toRealPath()
            projectDir = copySampleProject(fixtureRoot.resolve(scenario)).toRealPath()
            val large = largeProject.toRealPath()
            check(projectDir.parent == fixtureRoot && large.parent == fixtureRoot && projectDir != large) {
                "only the two generated sibling fixture projects may be trusted"
            }
            trustedProjects = setOf(projectDir, large)
            prepare(projectDir)
            val context = starterContext(scenario, projectDir)
            configDir = context.paths.configDir
            val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
            writePostgreSqlDatabaseToolsDriverFixture(configDir, postgresJar)
            launch++
            phase("launch_begin")
            val started = context.runIdeWithDriver(commandLine = ::openTrustedFixtureProject).also { run = it }
            processId = started.process.id
            started.driver.withContext {
                phase("driver_connected")
                waitForIndicators(5.minutes)
                phase("indicators_ready")
                assertLoadedZMyBatisCandidate()
                assertFreshProject()
            }
            println("ZMYBATIS_E2E_SHARED phase=ready process=$processId")
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun openTrustedFixtureProject(runContext: IDERunContext): IDECommandLine {
        // Starter initially trusts only its LocalProjectInfo path. Write at the
        // command-line boundary, after context initialization, just for this sandbox.
        val command = openTestCaseProject(runContext)
        check(runContext.testContext.paths.configDir.toAbsolutePath().normalize() == configDir.toAbsolutePath().normalize())
        val file = configDir.resolve("options/trusted-paths.xml")
        Files.createDirectories(file.parent)
        Files.newOutputStream(file).use { output ->
            val writer = XMLOutputFactory.newFactory().createXMLStreamWriter(output, "UTF-8")
            try {
                writer.writeStartDocument("UTF-8", "1.0")
                writer.writeStartElement("application")
                writer.writeStartElement("component")
                writer.writeAttribute("name", "Trusted.Paths")
                writer.writeStartElement("option")
                writer.writeAttribute("name", "TRUSTED_PROJECT_PATHS")
                writer.writeStartElement("map")
                trustedProjects.forEach { path ->
                    writer.writeEmptyElement("entry")
                    writer.writeAttribute("key", path.toString().replace(File.separatorChar, '/'))
                    writer.writeAttribute("value", "true")
                }
                repeat(4) { writer.writeEndElement() }
                writer.writeEndDocument()
            } finally {
                writer.close()
            }
        }
        assertTrustedFixturePaths()
        println("ZMYBATIS_E2E_SHARED phase=trusted_fixture_paths_ready count=${trustedProjects.size}")
        return command
    }

    private fun assertTrustedFixturePaths() {
        val file = configDir.resolve("options/trusted-paths.xml")
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val document = factory.newDocumentBuilder().parse(file.toFile())
        val entries = document.getElementsByTagName("entry")
        val actual = (0 until entries.length).map { index ->
            val entry = entries.item(index) as org.w3c.dom.Element
            check(entry.getAttribute("value") == "true") { "fixture trust entry must be explicitly trusted" }
            entry.getAttribute("key")
        }
        val expected = trustedProjects.map { it.toString().replace(File.separatorChar, '/') }.toSet()
        check(actual.size == expected.size && actual.toSet() == expected) {
            "sandbox trust must contain exactly the two generated fixture paths"
        }
    }

    // A synchronous Driver RPC can block before waitFor is reached. An independent
    // watchdog terminates only this class-owned disposable process on deadline.
    // A forced exit never satisfies the normal-close or deferred-proof contract.
    private fun openProjectWithDeadline(open: () -> Unit) {
        val started = checkNotNull(run)
        val pending = AtomicBoolean(true)
        val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "zmybatis-project-open-watchdog").apply { isDaemon = true }
        }
        val startedAtNanos = System.nanoTime()
        val timeoutNanos = TimeUnit.SECONDS.toNanos(90)
        val deadline = watchdog.schedule({
            if (pending.compareAndSet(true, false)) {
                projectOpenTimedOut = true
                println("ZMYBATIS_E2E_SHARED phase=project_open_timeout timeout_seconds=90")
                runCatching { started.forceKill() }.onFailure {
                    println("ZMYBATIS_E2E_SHARED phase=project_open_kill_failed type=${it.javaClass.simpleName}")
                }
            }
        }, 90, TimeUnit.SECONDS)
        try {
            open()
        } finally {
            val returnedBeforeDeadline = System.nanoTime() - startedAtNanos < timeoutNanos
            if (!pending.compareAndSet(true, false) || !returnedBeforeDeadline) {
                projectOpenTimedOut = true
            }
            deadline.cancel(false)
            watchdog.shutdown()
            // Let a triggered kill complete before the class owner performs cleanup.
            if (projectOpenTimedOut) watchdog.awaitTermination(15, TimeUnit.SECONDS)
        }
        check(!projectOpenTimedOut) { "project open exceeded the fixture deadline" }
    }

    fun claim(
        claim: String,
        preview: Boolean?,
        switchTo: Path? = null,
        afterClose: (() -> Unit)? = null,
        requiredProbes: List<PostgreSqlExecutionProbe> = emptyList(),
        aroundSwitch: (Driver.(() -> Unit) -> Unit)? = null,
        body: Driver.() -> Unit,
    ) {
        // A failed assertion can leave an approval dialog, chooser or native
        // execution in flight. Never attempt another action in that session.
        failedClaim?.let { previous ->
            println("ZMYBATIS_E2E_SHARED claim=$claim result=BLOCKED failed_claim=$previous")
            throw TestAbortedException("Shared session quarantined after $previous; $claim was not executed")
        }
        val obligation = Obligation(claim, afterClose).also { obligations.add(it) }
        val testStarted = System.nanoTime()
        try {
            check(requiredProbes.all { it in probes }) { "claim must use class-owned probes" }
            check(preview != null || requiredProbes.isEmpty()) { "refusal must not provision database probes" }
            requiredProbes.forEach { it.provision() }
            val started = checkNotNull(run)
            assertTrue(started.process.isAlive)
            assertEquals(processId, started.process.id)
            check(CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope)
            started.driver.withContext {
                assertTrue(isConnected)
                ui.waitForNoOpenedDialogs()
                assertTrue(ui.popups().list().isEmpty())
                check(aroundSwitch == null || (switchTo != null && preview != null))
                if (switchTo != null) {
                    if (aroundSwitch != null) {
                        // The old project's live datasource is needed even if
                        // this independently selectable claim runs alone.
                        ensureDataSource()
                        service(ZMyBatisSettingsRemote::class).apply {
                            setAutoFormatSql(false)
                            setSqlPreview(true)
                        }
                        assertSharedBoundary(true)
                    }
                    val previousId = dataSourceId
                    if (aroundSwitch == null) {
                        switchProject(switchTo)
                    } else {
                        aroundSwitch.invoke(this) { switchProject(switchTo) }
                        assertEquals(switchTo.toRealPath(), projectDir)
                    }
                    // No readiness/introspection wait is allowed between
                    // confirmed old-project close and the comparison callback.
                    finishProjectSwitch(previousId)
                }
                if (preview == null) {
                    check(dataSourceId == null) { "no-datasource claim must precede fixture registration" }
                    assertFreshProject()
                    assertTrue(service(ZMyBatisSettingsRemote::class).getAutoFormatSql(),
                        "no-datasource claim must observe the real default setting")
                    body()
                    assertFreshProject()
                } else {
                    ensureDataSource()
                    service(ZMyBatisSettingsRemote::class).apply {
                        setAutoFormatSql(false)
                        setSqlPreview(preview)
                    }
                    assertSharedBoundary(preview)
                    body()
                    assertSharedBoundary(preview)
                }
            }
            obligation.completed = true
            val elapsed = (System.nanoTime() - testStarted) / 1_000_000
            println("ZMYBATIS_E2E_SHARED claim=$claim process=$processId result=BODY_COMPLETE duration_ms=$elapsed")
        } catch (failure: Throwable) {
            failedClaim = claim
            println("ZMYBATIS_E2E_SHARED claim=$claim result=FAIL")
            // Preserve the first exception and leave cleanup to the class owner.
            // Do not blindly dismiss or approve a dialog, or start a new IDE.
            throw failure
        }
    }

    private fun Driver.assertFreshProject() {
        ui.waitForNoOpenedDialogs()
        assertTrue(ui.popups().list().isEmpty())
        val project = singleProject()
        assertEquals(projectDir.toAbsolutePath().normalize(), Path.of(project.getBasePath()).toAbsolutePath().normalize())
        assertTrue(utility(FixtureDbPsiFacadeUtility::class).getInstance(project).getDataSources().isEmpty(),
            "fresh project must not inherit any datasource")
        assertNoNativeGrid("fresh project must not inherit native result grids")
    }

    private fun Driver.ensureDataSource() {
        if (dataSourceId != null) return
        assertFreshProject()
        phase("datasource_begin")
        dataSourceId = preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir)
        phase("datasource_ready")
    }

    private fun Driver.switchProject(destination: Path) {
        val target = destination.toRealPath()
        check(target != projectDir.toAbsolutePath().normalize() && target in trustedProjects)
        assertTrustedFixturePaths()
        val previous = singleProject()
        phase("project_switch_begin")
        // Open the other fixture in the same window through pinned Driver APIs.
        openProjectWithDeadline {
            service(SharedGeneralSettingsRemote::class).setConfirmOpenNewProject(OPEN_PROJECT_SAME_WINDOW)
            checkNotNull(utility(SharedProjectUtilRemote::class).openOrImport(target.toString(), previous, false))
        }
        phase("project_open_returned")
        val manager = service(ProjectManager::class)
        waitFor(
            message = "old project closes and large fixture is sole open project",
            timeout = 2.minutes,
            getter = { manager.getOpenProjects().map { Path.of(it.getBasePath()).toAbsolutePath().normalize() } },
            checker = { it == listOf(target) },
        )
        projectDir = target
        dataSourceId = null
        phase("old_project_close_confirmed")
    }

    private fun Driver.finishProjectSwitch(previousId: String?) {
        waitForIndicators(5.minutes)
        assertLoadedZMyBatisCandidate()
        assertFreshProject()
        ensureDataSource()
        if (previousId != null) assertFalse(previousId == dataSourceId, "new project must own a distinct datasource UUID")
        phase("project_switch_ready")
        println("ZMYBATIS_E2E_SHARED phase=project_switched process=$processId")
    }

    private fun Driver.assertSharedBoundary(preview: Boolean) {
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
        assertEquals(preview, settings.getSqlPreview())
    }

    fun close() {
        if (closed) return
        closed = true
        phase("body_complete")
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
            }
        }
        val started = run
        run = null
        var closedNormally = false
        if (started != null) {
            attempt {
                try {
                    check(!projectOpenTimedOut) { "timed-out project open cannot establish normal shutdown" }
                    started.closeIdeAndWait()
                    assertFalse(started.process.isAlive, "shared IDE must terminate normally")
                    closedNormally = true
                    println("ZMYBATIS_E2E_SHARED phase=closed process=$processId")
                } finally {
                    if (started.process.isAlive) started.forceKill()
                }
            }
        }
        if (closedNormally) {
            phase("ide_closed")
            obligations.forEach { obligation ->
                attempt {
                    check(obligation.completed) { "incomplete deferred proof: ${obligation.claim}" }
                    val verify = obligation.verify
                    if (verify == null) {
                        println("ZMYBATIS_E2E_SHARED claim=${obligation.claim} process=$processId result=BODY_AND_NORMAL_CLOSE deferred_proof=NONE")
                    } else {
                        verify()
                        println("ZMYBATIS_E2E_SHARED claim=${obligation.claim} process=$processId result=PASS deferred_proof=VERIFIED")
                    }
                }
            }
        } else if (obligations.isNotEmpty()) {
            attempt { error("deferred proof requires normal IDE shutdown") }
        }
        obligations.clear()
        probes.asReversed().forEach { probe -> attempt { probe.close() } }
        probes.clear()
        val customers = customerData
        customerData = null
        attempt { customers?.close() }
        val schemas = schemaData
        schemaData = null
        attempt { schemas?.close() }
        phase("scenario_end")
        failure?.let { throw it }
    }
}

@Remote("javax.swing.JTree")
private interface FixtureSwingTree {
    fun getSelectionCount(): Int
    fun getLeadSelectionRow(): Int
}

@Remote("com.intellij.ide.impl.ProjectUtil")
private interface SharedProjectUtilRemote {
    fun openOrImport(path: String, projectToClose: Project?, forceOpenInNewFrame: Boolean): Project?
}

@Remote("com.intellij.ide.GeneralSettings")
private interface SharedGeneralSettingsRemote {
    fun setConfirmOpenNewProject(mode: Int)
}

private const val OPEN_PROJECT_SAME_WINDOW = 1

// Apply the SDK's accessibleTable renderer to each actual, visible table.
// Unlike a global first-match locator this cannot mistake a hidden previous console for the current result.
internal fun Driver.visibleNativeResults(): List<Map<Int, Map<Int, String>>> =
    ui.xx(JTableUiComponent::class.java) {
        byType("com.intellij.database.run.ui.table.TableResultView")
    }.list().filter { it.component.isShowing() }.map { table ->
        table.replaceCellRendererReader {
            new(AccessibleNameCellRendererReader::class, rdTarget = (it as RefWrapper).getRef().rdTarget)
        }
        table.content()
    }

private fun Driver.nativeMatrices(): List<Map<Int, Map<Int, String>>> =
    visibleNativeResults().map { grid -> grid.mapValues { (_, row) -> row.mapValues { (_, cell) -> cell.trim() } } }

private fun Map<Int, Map<Int, String>>.containsNativeValue(value: String): Boolean =
    values.any { row -> value in row.values }

internal fun Driver.freshNativeResult(value: String): Boolean =
    try {
        // Identify the sole grid containing the sentinel BEFORE validating
        // its shape. A second, malformed grid with that value is ambiguous.
        nativeMatrices().singleOrNull { it.containsNativeValue(value) } == mapOf(0 to mapOf(0 to value))
    } catch (_: WaitForException) {
        false
    }

internal fun Driver.rejectStaleResult(value: String) {
    assertFalse(nativeMatrices().any { it.containsNativeValue(value) },
        "stale visible native result must not satisfy a new claim")
}

private fun Driver.assertNoNativeGrid(stage: String) {
    assertTrue(ui.xx(JTableUiComponent::class.java) {
        byType("com.intellij.database.run.ui.table.TableResultView")
    }.list().isEmpty(), stage)
}

/** Thirteen independently selectable ordinary claims, one process and two isolated projects. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Execution(ExecutionMode.SAME_THREAD)
@Isolated
class ZMyBatisSharedPostgreSqlE2ETest {
    private val fixture = SharedPostgreSqlFixture("sharedPostgreSqlOrdinary")
    private var zeroProbe: PostgreSqlExecutionProbe? = null
    private var variantProbe: PostgreSqlExecutionProbe? = null
    private lateinit var zeroSql: String
    private lateinit var variantSql: String
    private lateinit var scriptFirstProbe: PostgreSqlExecutionProbe
    private lateinit var scriptSecondProbe: PostgreSqlExecutionProbe
    private lateinit var multiStatementSql: String
    private lateinit var multiProbe: PostgreSqlExecutionProbe
    private lateinit var builtinProbe: PostgreSqlExecutionProbe
    private lateinit var mutationProbe: PostgreSqlExecutionProbe
    private lateinit var xmlProbe: PostgreSqlExecutionProbe
    private lateinit var javaProbe: PostgreSqlExecutionProbe
    private lateinit var largeProjectDir: Path
    private lateinit var popupZeroProbe: PostgreSqlExecutionProbe
    private lateinit var popupBoundProbe: PostgreSqlExecutionProbe
    private lateinit var largeZeroProbe: PostgreSqlExecutionProbe
    private lateinit var largeBoundProbe: PostgreSqlExecutionProbe
    private lateinit var projectCloseProbe: PostgreSqlExecutionProbe
    private lateinit var checkedCloseProbe: PostgreSqlExecutionProbe
    private lateinit var stockDefaultCloseProbe: PostgreSqlExecutionProbe
    private lateinit var stockCheckedCloseProbe: PostgreSqlExecutionProbe
    private var generatedMapperCount = 0
    private var coldCustomerExecuted = false

    @BeforeAll
    fun startSharedFixture(@TempDir tempDir: Path) {
        largeProjectDir = copySampleProject(tempDir.toRealPath().resolve("large-project")).toRealPath()
        largeZeroProbe = fixture.probe()
        largeBoundProbe = fixture.probe()
        generatedMapperCount = writeLargeCrossDocumentMapperProject(largeProjectDir, largeZeroProbe, largeBoundProbe)
        assertEquals(258, generatedMapperCount, "large-project regression fixture must keep its bounded mapper scale stable")
        writeCustomerJourneyMapper(largeProjectDir)
        writeNestedXmlInputJourneyMapper(largeProjectDir)
        fixture.start(tempDir, largeProjectDir) { projectDir ->
            writeDirectJavaProviderMapper(projectDir)
            writeCustomerJourneyMapper(projectDir)
            writeSchemaJourneyMappers(projectDir)
            projectCloseProbe = fixture.probe()
            Files.writeString(projectDir.resolve("PostgreSqlProjectCloseQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.ProjectCloseMapper">
                <select id="ping">${projectCloseProbe.blockedExecutionSqlForInterval(0)}</select>
                </mapper>
            """.trimIndent())
            checkedCloseProbe = fixture.probe()
            Files.writeString(projectDir.resolve("PostgreSqlCheckedCloseQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.CheckedCloseMapper">
                <select id="ping">${checkedCloseProbe.blockedExecutionSqlForInterval(1000)}</select>
                </mapper>
            """.trimIndent())
            stockDefaultCloseProbe = fixture.probe()
            stockCheckedCloseProbe = fixture.probe()
            scriptFirstProbe = fixture.probe()
            scriptSecondProbe = fixture.probe()
            multiStatementSql = "SELECT 59201 AS RESULT_VALUE WHERE ${scriptFirstProbe.firstExecutionPredicate()}; " +
                "SELECT 59202 AS RESULT_VALUE WHERE ${scriptSecondProbe.firstExecutionPredicate()}"
            Files.writeString(projectDir.resolve("PostgreSqlMultiStatementQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.MultiStatementMapper">
                <select id="ping">$multiStatementSql</select>
                </mapper>
            """.trimIndent())
            popupZeroProbe = fixture.probe()
            popupBoundProbe = fixture.probe()
            writeEditorPopupContextMapperProject(projectDir, zeroResult = 7301L, boundDelta = 1L,
                zeroProbe = popupZeroProbe, boundProbe = popupBoundProbe)
            mutationProbe = fixture.probe(mutation = true)
            xmlProbe = fixture.probe()
            javaProbe = fixture.probe()
            Files.writeString(projectDir.resolve("PostgreSqlMutationQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.MutationQueryMapper">
                <update id="ping">${mutationProbe.mutationSql}</update>
                </mapper>
            """.trimIndent())
            val rawToken = buildString { append(36.toChar()); append("{value}") }
            Files.writeString(projectDir.resolve("PostgreSqlRawQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd"><mapper namespace="fixture.RawQueryMapper">
                <select id="ping">${xmlProbe.rawSql(rawToken)}</select>
                </mapper>
            """.trimIndent())
            writeMapperInterface(projectDir, "java.lang.String", "RawQueryMapper")
            writeDirectJavaRawMapper(projectDir, javaProbe)

            val zero = fixture.probe().also { zeroProbe = it }
            val variant = fixture.probe().also { variantProbe = it }
            // One real sequence per logical claim prevents a stale result from manufacturing PASS.
            zeroSql = "SELECT 7 AS RESULT_VALUE WHERE ${zero.firstExecutionPredicate()}"
            variantSql = "SELECT 2620 AS RESULT_VALUE WHERE ${variant.firstExecutionPredicate()}"
            val zeroMapper = projectDir.resolve("Query.xml")
            val original = Files.readString(zeroMapper)
            check(original.contains("SELECT 7 AS RESULT_VALUE"))
            // Leave canonical Query.xml untouched for the initial refusal.
            Files.writeString(projectDir.resolve("PostgreSqlZeroQuery.xml"), original
                .replace("fixture.QueryMapper", "fixture.ZeroQueryMapper")
                .replace("SELECT 7 AS RESULT_VALUE", zeroSql))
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
            multiProbe = fixture.probe()
            builtinProbe = fixture.probe()
            Files.writeString(projectDir.resolve("PostgreSqlQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.MultiBindingMapper">
                <select id="ping">SELECT #{value,jdbcType=BIGINT}::BIGINT AS RESULT_VALUE, #{value,jdbcType=BIGINT}::BIGINT + 1 AS SECOND_VALUE WHERE ${multiProbe.firstExecutionPredicate()}</select>
                </mapper>
            """.trimIndent())
            writeMapperInterface(projectDir, "long", "MultiBindingMapper")
            Files.writeString(projectDir.resolve("PostgreSqlParameterTypeQuery.xml"), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.BuiltInParameterMapper">
                <select id="ping" parameterType="long">SELECT #{value,jdbcType=BIGINT}::BIGINT AS RESULT_VALUE WHERE ${builtinProbe.firstExecutionPredicate()}</select>
                </mapper>
            """.trimIndent())
            writeMapperInterface(projectDir, "long", "BuiltInParameterMapper")
        }
    }

    @Test
    @Order(1)
    fun registeredActionReachesProductionFailClosedPath() {
        fixture.claim("no_datasource_refusal", preview = null) {
            assertNoDatabaseRefusalState()
            // The shipping application service is reached over Driver JMX/RMI.
            assertTrue(service(ZMyBatisSettingsRemote::class).getAutoFormatSql())
            println("ZMYBATIS_E2E_REFUSAL_CLAIM claim=production_service result=PASS")

            openFile("Query.xml")
            ideFrame {
                // Keep the supported statement's no-datasource refusal as the first action.
                invokeAction("EditorDown")
                invokeAction("zMyBatis.Execute", now = false)
                dialog(title = "zMyBatis: Execution Target Unavailable") {
                    button("OK").click()
                }
                waitForNoOpenedDialogs()
            }
            assertNoDatabaseRefusalState()
            println("ZMYBATIS_E2E_REFUSAL_CLAIM claim=no_datasource result=PASS")

            openFile("JavaProviderMapper.java")
            ui.codeEditorForFile("JavaProviderMapper.java").clickOnPosition(7, 12)
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }
            ui.dialog(title = "zMyBatis: Provider Not Supported") {
                button("OK").click()
            }
            ui.waitForNoOpenedDialogs()
            assertNoDatabaseRefusalState()
            println("ZMYBATIS_E2E_REFUSAL_CLAIM claim=unsupported_provider result=PASS")
        }
    }

    private fun Driver.assertNoDatabaseRefusalState() {
        ui.waitForNoOpenedDialogs()
        val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(singleProject())
        assertTrue(facade.getDataSources().isEmpty(), "refusal scenario must not acquire a datasource")
        assertFalse(ui.accessibleTable {
            byType("com.intellij.database.run.ui.table.TableResultView")
        }.present(), "refusal scenario must not create a native result grid")
        assertTrue(service(ZMyBatisSettingsRemote::class).getAutoFormatSql())
    }

    @Test
    @Order(2)
    fun registeredMutationDeclarationForcesPreviewWhenSettingDisabled() {
        val probe = mutationProbe
        fixture.claim("mutation_cancel", preview = false, requiredProbes = listOf(probe), afterClose = {
            probe.assertNotExecuted()
            probe.proveJdbcPositiveControl(probe.mutationSql, 1L)
        }) {
            probe.assertNotExecuted()
            assertNoNativeGrid("approval cohort must begin without any native result grid")
            openFile("PostgreSqlMutationQuery.xml")
            ui.codeEditorForFile("PostgreSqlMutationQuery.xml").clickOnPosition(3, 20)
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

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
                assertEquals(
                    probe.mutationSql,
                    textArea().text.trim(),
                    "mutation declaration must force final-plan approval when sqlPreview=false",
                )
                button("Cancel").click()
            }
            ui.waitForNoOpenedDialogs()
            probe.assertNotExecuted()

            assertNoNativeGrid("cancelling mandatory mutation approval must not execute the declared mutation")
        }
    }

    @Test
    @Order(3)
    fun registeredRawInterpolationForcesPreviewWhenSettingDisabled() {
        val probe = xmlProbe
        fixture.claim("xml_raw_cancel", preview = false, requiredProbes = listOf(probe), afterClose = {
            probe.assertNotExecuted()
            probe.proveJdbcPositiveControl(probe.rawSql("7"), 7L)
        }) {
            probe.assertNotExecuted()
            assertNoNativeGrid("approval cohort must begin without any native result grid")
            openFile("PostgreSqlRawQuery.xml")
            ui.codeEditorForFile("PostgreSqlRawQuery.xml").clickOnPosition(2, 20)
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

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

            submitRawParameterDialogValue("7")

            ui.dialog(title = "zMyBatis — SQL Preview") {
                val previewSql = textArea().text
                assertTrue(
                    previewSql.trim() == probe.rawSql("7"),
                    "raw interpolation must force final-SQL preview even when sqlPreview=false, got: <$previewSql>",
                )
                button("Cancel").click()
            }
            ui.waitForNoOpenedDialogs()
            probe.assertNotExecuted()

            assertNoNativeGrid("cancelling the mandatory raw-interpolation preview must not execute the query")
        }
    }

    @Test
    @Order(4)
    fun registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql() {
        val probe = javaProbe
        val cancelledSql = probe.rawSql("45001")
        val executedSql = probe.rawSql("45002")
        fixture.claim("java_raw", preview = false, requiredProbes = listOf(probe), afterClose = {
            assertNativePostgreSqlHistoryContainsAndExcludes(fixture.configDir, executedSql, cancelledSql)
            probe.assertExecutedOnce()
        }) {
            probe.assertNotExecuted()
            assertNoNativeGrid("approval cohort must begin without any native result grid")
            rejectStaleResult("45002")
            openFile("JavaRawQueryMapper.java")
            ui.codeEditorForFile("JavaRawQueryMapper.java").clickOn("ping")
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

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

            submitRawParameterDialogValue("45001")

            ui.dialog(title = "zMyBatis — SQL Preview") {
                assertEquals(
                    cancelledSql,
                    textArea().text.trim(),
                    "direct Java raw interpolation must force the exact final SQL preview when sqlPreview=false",
                )
                button("Cancel").click()
            }
            ui.waitForNoOpenedDialogs()
            probe.assertNotExecuted()

            assertNoNativeGrid("cancelling direct Java raw approval must not execute the query")

            openFile("JavaRawQueryMapper.java")
            ui.codeEditorForFile("JavaRawQueryMapper.java").clickOn("ping")
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

            submitRawParameterDialogValue("45002")

            ui.dialog(title = "zMyBatis — SQL Preview") {
                assertEquals(
                    executedSql,
                    textArea().text.trim(),
                    "raw Java input must never be retained across registered-action invocations; " +
                        "approved preview must equal the exact SQL submitted to Database Tools",
                )
                button("Execute").click()
            }

            // Database Tools may leave its Output tab selected even after
            // successfully fetching the first result. Observe the existing
            // native grid, or select the uniquely identified result tab.
            // A missed click permits a bounded retry, never another SQL dispatch.
            // Do not infer result delivery from Output or from the click itself.
            fun canSelectResultTab(attempts: Int, elapsed: Long, noGrid: Boolean, matches: Int): Boolean =
                attempts < 3 && (attempts == 0 || elapsed >= 2.seconds.inWholeNanoseconds) && noGrid && matches == 1
            assertTrue(canSelectResultTab(0, 0, true, 1))
            assertFalse(canSelectResultTab(1, 0, true, 1))
            assertTrue(canSelectResultTab(1, 2.seconds.inWholeNanoseconds, true, 1))
            assertFalse(canSelectResultTab(3, 2.seconds.inWholeNanoseconds, true, 1))
            assertFalse(canSelectResultTab(0, 0, false, 1))
            assertFalse(canSelectResultTab(0, 0, true, 2))
            var resultTabAttempts = 0
            var lastResultTabClick = 0L
            waitFor(
                message = "PostgreSQL Database Tools result grid contains the direct Java raw value",
                timeout = 2.minutes,
            ) {
                try {
                    if (freshNativeResult("45002")) {
                        true
                    } else {
                        if (resultTabAttempts < 3 &&
                            (resultTabAttempts == 0 ||
                                System.nanoTime() - lastResultTabClick >= 2.seconds.inWholeNanoseconds) &&
                            nativeMatrices().isEmpty()) {
                            ideFrame {
                                val tabs = getAllTexts { it.text == "RESULT_VALUE:integer" }
                                if (canSelectResultTab(resultTabAttempts, System.nanoTime() - lastResultTabClick,
                                        nativeMatrices().isEmpty(), tabs.size)) {
                                    // Reserve the attempt before invoking the UI: a timeout
                                    // may mean the click was delivered but not acknowledged.
                                    resultTabAttempts++
                                    try {
                                        tabs.single().click()
                                    } finally {
                                        lastResultTabClick = System.nanoTime()
                                    }
                                }
                            }
                        }
                        false
                    }
                } catch (_: WaitForException) {
                    // Unknown UI state is not an empty grid or a successful
                    // click. Let the next poll observe a fresh snapshot.
                    false
                }
            }
            println("ZMYBATIS_592_JAVA_RAW native_grid_verified=true " +
                "result_tab_click_attempts=$resultTabAttempts")
            ui.waitForNoOpenedDialogs()
            probe.assertExecutedOnce()
        }
    }

    @Test
    @Order(5)
    fun registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools() {
        executeReadOnlyClaim(
            claim = "zero_binding",
            mapper = "PostgreSqlZeroQuery.xml",
            statementLine = 2,
            expectedSql = zeroSql,
            expectedValue = "7",
            probe = checkNotNull(zeroProbe),
        )
    }

    @Test
    @Order(6)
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

    @Test
    @Order(7)
    fun registeredActionExecutesMultiBindingPlanThroughNativeResult() {
        val probe = multiProbe
        fixture.claim("multi_binding", preview = true, requiredProbes = listOf(probe), afterClose = { probe.assertExecutedOnce() }) {
            probe.assertNotExecuted()
            assertFalse(nativeMatrices().any { it == mapOf(0 to mapOf(0 to "7", 1 to "8")) }, "stale multi-binding grid")
            openFile("PostgreSqlQuery.xml")
            ui.codeEditorForFile("PostgreSqlQuery.xml").clickOnPosition(3, 20)
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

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

            submitSingleParameterDialogValue("7")

            ui.dialog(title = "zMyBatis — SQL Preview") {
                val preview = textArea().text.trim()
                val executableSql = preview.substringBefore(
                    "\n\nBinding metadata (values materialized in SQL above):",
                )
                assertEquals(
                    0,
                    executableSql.count { it == '?' },
                    "registered multi-binding execution must approve the exact native SQL artifact",
                )
                assertEquals(
                    "SELECT CAST('7' AS bigint)::BIGINT AS RESULT_VALUE, " +
                        "CAST('7' AS bigint)::BIGINT + 1 AS SECOND_VALUE WHERE ${probe.firstExecutionPredicate()}",
                    executableSql,
                    "materialized preview must retain the complete approved SQL",
                )
                probe.assertColumnLabels(executableSql, listOf("result_value", "second_value"))
                val metadata = preview.substringAfter(
                    "\n\nBinding metadata (values materialized in SQL above):\n",
                    missingDelimiterValue = "",
                ).lines()
                assertEquals(2, metadata.size, "materialized preview must retain exactly two bindings")
                metadata.forEachIndexed { index, entry ->
                    assertTrue(
                        entry.startsWith("#${index + 1} property=value javaType=") &&
                            entry.endsWith(" jdbcType=BIGINT handler=org.apache.ibatis.type.LongTypeHandler"),
                        "binding ${index + 1} must retain its ordinal, property, JDBC type and handler",
                    )
                }
                probe.assertNotExecuted()
                button("Execute").click()
            }

            // The accessible fixture exposes the actual indexed cell matrix.
            // JTable model names/counts are not the visible Database Tools header
            // contract; column labels are independently described above.
            var observedCells: Map<Int, Map<Int, String>>? = null
            try {
                waitFor(
                    message = "Database Tools native result grid contains one exact ordered row",
                    timeout = 2.minutes,
                ) {
                    try {
                        observedCells = nativeMatrices().singleOrNull { it == mapOf(0 to mapOf(0 to "7", 1 to "8")) }
                        observedCells != null
                    } catch (_: WaitForException) {
                        false
                    }
                }
            } finally {
                // Only synthetic isolated fixture results; preserve shape evidence
                // on failure rather than another opaque timeout.
                println("ZMYBATIS_E2E_MULTI_BINDING_RESULT cells=$observedCells")
            }
            assertFalse(
                ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                "bound registered execution must not open the retired zMyBatis result modal",
            )
            ui.waitForNoOpenedDialogs()
            probe.assertExecutedOnce()
        }
    }

    @Test
    @Order(8)
    fun registeredActionExecutesBuiltInParameterTypeThroughNativeResult() {
        val probe = builtinProbe
        fixture.claim("parameter_type", preview = true, requiredProbes = listOf(probe), afterClose = { probe.assertExecutedOnce() }) {
            probe.assertNotExecuted()
            rejectStaleResult("41")
            openFile("PostgreSqlParameterTypeQuery.xml")
            ui.codeEditorForFile("PostgreSqlParameterTypeQuery.xml").clickOnPosition(3, 20)
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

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

            submitSingleParameterDialogValue("41")

            ui.dialog(title = "zMyBatis — SQL Preview") {
                val preview = textArea().text.trim()
                val executableSql = preview.substringBefore(
                    "\n\nBinding metadata (values materialized in SQL above):",
                )
                assertEquals(
                    "SELECT CAST('41' AS bigint)::BIGINT AS RESULT_VALUE WHERE ${probe.firstExecutionPredicate()}",
                    executableSql,
                    "built-in parameterType metadata must materialize the exact native SQL artifact",
                )
                assertTrue(preview.contains("#1 property=value"))
                assertTrue(preview.contains("javaType=java.lang.Long"))
                assertTrue(preview.contains("jdbcType=BIGINT"))
                assertTrue(preview.contains("handler=org.apache.ibatis.type.LongTypeHandler"))
                probe.assertNotExecuted()
                button("Execute").click()
            }

            waitFor(
                message = "Database Tools native result grid contains parameterType-backed value",
                timeout = 2.minutes,
            ) {
                try {
                    freshNativeResult("41")
                } catch (_: WaitForException) {
                    false
                }
            }
            assertFalse(
                ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                "parameterType-backed bound execution must not open the retired zMyBatis result modal",
            )
            ui.waitForNoOpenedDialogs()
            probe.assertExecutedOnce()
        }
    }

    private fun executeReadOnlyClaim(
        claim: String,
        mapper: String,
        statementLine: Int,
        expectedSql: String,
        expectedValue: String,
        probe: PostgreSqlExecutionProbe,
    ) {
        fixture.claim(claim, preview = true, requiredProbes = listOf(probe), afterClose = { probe.assertExecutedOnce() }) {
            probe.assertNotExecuted()
            rejectStaleResult(expectedValue)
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
                freshNativeResult(expectedValue)
            }
            probe.assertExecutedOnce()
        }
    }

    @Test
    @Order(9)
    fun editorPopupMenuPreservesMapperContextForZeroAndBoundExecution() {
        val zeroResult = 7301L
        val boundInput = 41L
        val boundDelta = 1L
        fixture.claim("editor_popup", preview = false, requiredProbes = listOf(popupZeroProbe, popupBoundProbe), afterClose = {
            popupZeroProbe.assertExecutedOnce()
            popupBoundProbe.assertExecutedOnce()
        }) {
            popupZeroProbe.assertNotExecuted()
            popupBoundProbe.assertNotExecuted()
            rejectStaleResult(zeroResult.toString())
            openFile("EditorPopupMapper.xml")
            invokeZMyBatisFromEditorPopup(
                fileName = "EditorPopupMapper.xml",
                statementMarker = "zeroBinding",
            )

            waitFor(
                message = "editor-popup zero-binding target chooser or explicit zMyBatis refusal",
                timeout = 30.seconds,
            ) {
                openZMyBatisExecutionFailureTitle() != null ||
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
            }
            assertNoZMyBatisExecutionFailure("editor-popup zero-binding invocation")
            assertTrue(
                ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) },
                "editor popup invocation must reach the datasource/schema chooser",
            )

            val dataSourceList = ui.popup().list()
            dataSourceList.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            dataSourceList.setFocus()
            dataSourceList.keyboard { right() }
            waitFor("editor-popup explicit public schema submenu", timeout = 3.minutes) {
                ui.popups().list().last().hasText("public")
            }
            ui.popups().list().last().waitOneText("public").click()

            waitFor(
                message = "editor-popup zero-binding native result or explicit zMyBatis refusal",
                timeout = 2.minutes,
            ) {
                freshNativeResult(zeroResult.toString()) ||
                    openZMyBatisExecutionFailureTitle() != null
            }
            assertNoZMyBatisExecutionFailure("editor-popup zero-binding delivery")
            assertTrue(
                freshNativeResult(zeroResult.toString()),
                "editor popup zero-binding execution must land in the native Database Tools result",
            )
            ui.waitForNoOpenedDialogs()

            popupZeroProbe.assertExecutedOnce()
            popupBoundProbe.assertNotExecuted()
            val expectedBoundResult = (boundInput + boundDelta).toString()
            rejectStaleResult(expectedBoundResult)
            invokeZMyBatisFromEditorPopup(
                fileName = "EditorPopupMapper.xml",
                statementMarker = "boundValue",
            )

            waitFor(
                message = "editor-popup bound parameter dialog, unexpected chooser, or explicit refusal",
                timeout = 90.seconds,
            ) {
                ui.isDialogOpened("//div[@title='$PARAMETER_DIALOG_TITLE']") ||
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) } ||
                    openZMyBatisExecutionFailureTitle() != null
            }
            assertNoZMyBatisExecutionFailure("editor-popup bound invocation")
            assertTrue(
                ui.isDialogOpened("//div[@title='$PARAMETER_DIALOG_TITLE']"),
                "real EditorPopupMenu invocation must preserve mapper context through actionPerformed",
            )
            assertFalse(
                ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) },
                "persisted editor-popup target must bypass datasource/schema chooser",
            )

            submitSingleParameterDialogValue(boundInput.toString())
            waitFor(
                message = "editor-popup bound native result or explicit zMyBatis refusal",
                timeout = 2.minutes,
            ) {
                freshNativeResult(expectedBoundResult) ||
                    openZMyBatisExecutionFailureTitle() != null
            }
            assertNoZMyBatisExecutionFailure("editor-popup bound delivery")
            assertTrue(
                freshNativeResult(expectedBoundResult),
                "editor popup bound execution must land in the native Database Tools result",
            )
            assertFalse(
                ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                "editor popup bound execution must remain on the native Database Tools result path",
            )
            ui.waitForNoOpenedDialogs()
        }
    }

    @Test
    @Order(10)
    fun savedCustomerMapperExecutesRepeatedlyWithoutChangingEditor() {
        val cancelProbe = fixture.probe()
        val cancelledSql = "SELECT * FROM customers WHERE id = 1 AND ${cancelProbe.firstExecutionPredicate()}"
        fixture.claim("saved_customer_mapper", preview = true, requiredProbes = listOf(cancelProbe), afterClose = {
            // A sequence is non-transactional: even a late or rolled-back
            // cancelled invocation cannot hide behind unchanged table rows.
            cancelProbe.assertNotExecuted()
            assertCustomerJourneyNativeHistory(fixture.configDir, cancelledSql)
            cancelProbe.proveJdbcPositiveControl(cancelledSql, 1L)
        }) {
            val customers = fixture.createCustomerData()
            executeSavedCustomerJourney(fixture.projectDir, customers)
            diagnoseUnsavedCustomerSave(fixture.projectDir, customers, fixture.starterProcessId, fixture.configDir,
                cancelProbe, cancelledSql)
        }
    }

    @Test
    @Order(11)
    fun registeredActionSwitchesSchemasOnSameBackendConnection() {
        fixture.claim("schema_session_switch", preview = true, afterClose = {
            assertSchemaJourneyNativeHistory(fixture.configDir)
        }) {
            executeSchemaJourney(fixture.createSchemaData())
        }
    }

    @Test
    @Order(12)
    fun registeredActionExecutesFullMultiStatementScript() {
        val probes = listOf(scriptFirstProbe, scriptSecondProbe)
        fixture.claim("multi_statement", preview = true, requiredProbes = probes, afterClose = {
            probes.forEach { it.assertExecutedOnce() }
        }) {
            probes.forEach { it.assertNotExecuted() }
            rejectStaleResult("59201")
            rejectStaleResult("59202")
            openFile("PostgreSqlMultiStatementQuery.xml")
            ui.codeEditorForFile("PostgreSqlMultiStatementQuery.xml").clickOnPosition(3, 20)
            ideFrame { invokeAction("zMyBatis.Execute", now = false) }

            waitFor("multi-statement PostgreSQL datasource chooser or refusal", timeout = 30.seconds) {
                ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) } ||
                    openZMyBatisExecutionFailureTitle() != null
            }
            assertNoZMyBatisExecutionFailure("multi-statement target selection")
            val dataSourceList = ui.popup().list()
            dataSourceList.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            dataSourceList.setFocus()
            dataSourceList.keyboard { right() }
            waitFor("multi-statement explicit public schema submenu", timeout = 3.minutes) {
                ui.popups().list().last().hasText("public")
            }
            ui.popups().list().last().waitOneText("public").click()
            ui.dialog(title = "zMyBatis — SQL Preview") {
                assertEquals(multiStatementSql, textArea().text.trim(), "whole script must be approved")
                probes.forEach { it.assertNotExecuted() }
                button("Execute").click()
            }

            // Both independent non-transactional sentinels prove execution,
            // including late duplicates at normal close. The second result is
            // an exact native grid, not an inference from server-side state.
            waitFor("second native multi-statement result or explicit refusal", timeout = 2.minutes) {
                freshNativeResult("59202") || openZMyBatisExecutionFailureTitle() != null
            }
            assertNoZMyBatisExecutionFailure("multi-statement dispatch")
            assertTrue(freshNativeResult("59202"), "second statement must reach the native result surface")
            assertFalse(ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"))
            ui.waitForNoOpenedDialogs()
            probes.forEach { it.assertExecutedOnce() }
            println("ZMYBATIS_592_MULTI full_approval=verified first_executed_once=true second_executed_once=true second_native_grid=verified")
        }
    }

    /**
     * Characterize the real packaged host while a native query is blocked on
     * an independently held PostgreSQL lock. This is not the pre-dispatch
     * invalidation fixture and does not identify disposed SDK editor objects.
     */
    private data class CloseArm(
        val probe: PostgreSqlExecutionProbe,
        val barrier: PostgreSqlExecutionProbe.ExecutionBarrier,
        val pid: Int,
    ) {
        fun active() = barrier.activeBackendPids()
    }

    private fun Driver.switchWithNativeQueryInFlight(switch: () -> Unit) {
        PostgreSqlExecutionProbe.calibrateClientDisconnect()
        // Four independent datasources avoid serializing two locked queries on
        // one connection. Register only at the final project switch.
        val defaultId = readPostgreSqlDataSourceId(fixture.projectDir)
        val checkedId = preparePostgreSqlFixtureThroughDatabaseToolsApi(
            fixture.projectDir, dataSourceName = POSTGRES_CHECKED_DATA_SOURCE_NAME,
            clientConnectionCheckIntervalMs = 1000,
        )
        val stockDefaultId = preparePostgreSqlFixtureThroughDatabaseToolsApi(
            fixture.projectDir, dataSourceName = POSTGRES_STOCK_DEFAULT_DATA_SOURCE_NAME,
        )
        val stockCheckedId = preparePostgreSqlFixtureThroughDatabaseToolsApi(
            fixture.projectDir, dataSourceName = POSTGRES_STOCK_CHECKED_DATA_SOURCE_NAME,
            clientConnectionCheckIntervalMs = 1000,
        )
        assertEquals(4, setOf(defaultId, checkedId, stockDefaultId, stockCheckedId).size)
        projectCloseProbe.withExecutionBarrier { defaultBarrier ->
            checkedCloseProbe.withExecutionBarrier { checkedBarrier ->
                stockDefaultCloseProbe.withExecutionBarrier { stockDefaultBarrier ->
                    stockCheckedCloseProbe.withExecutionBarrier { stockCheckedBarrier ->
                        val default = CloseArm(projectCloseProbe, defaultBarrier, startBlockedNativeQuery(
                            projectCloseProbe, defaultBarrier, "PostgreSqlProjectCloseQuery.xml",
                            POSTGRES_E2E_DATA_SOURCE_NAME, projectCloseProbe.blockedExecutionSqlForInterval(0),
                        ))
                        val checked = CloseArm(checkedCloseProbe, checkedBarrier, startBlockedNativeQuery(
                            checkedCloseProbe, checkedBarrier, "PostgreSqlCheckedCloseQuery.xml",
                            POSTGRES_CHECKED_DATA_SOURCE_NAME, checkedCloseProbe.blockedExecutionSqlForInterval(1000),
                        ))
                        val stockDefault = CloseArm(stockDefaultCloseProbe, stockDefaultBarrier, startBlockedStockQuery(
                            stockDefaultCloseProbe, stockDefaultBarrier, POSTGRES_STOCK_DEFAULT_DATA_SOURCE_NAME, 0,
                        ))
                        val stockChecked = CloseArm(stockCheckedCloseProbe, stockCheckedBarrier, startBlockedStockQuery(
                            stockCheckedCloseProbe, stockCheckedBarrier, POSTGRES_STOCK_CHECKED_DATA_SOURCE_NAME, 1000,
                        ))
                        observeCloseComparison(default, checked, stockDefault, stockChecked, switch)
                    }
                }
            }
        }
    }

    private enum class CloseState { STOPPED, ORIGINAL_BLOCKED, INVALID }

    private enum class CloseOutcome { BOTH_STOPPED, PLUGIN_STOPPED, BOTH_LINGERING, REJECTED }

    private fun closeState(pid: Int, active: Map<Int, Boolean>): CloseState = when {
        active.isEmpty() -> CloseState.STOPPED
        active == mapOf(pid to true) -> CloseState.ORIGINAL_BLOCKED
        else -> CloseState.INVALID
    }

    private fun closeOutcome(states: List<CloseState>): CloseOutcome {
        require(states.size == 4)
        val (default, checked, stockDefault, stockChecked) = states
        return when {
            CloseState.INVALID in states ||
                checked != CloseState.STOPPED || stockChecked != CloseState.STOPPED -> CloseOutcome.REJECTED
            default == CloseState.STOPPED && stockDefault == CloseState.STOPPED -> CloseOutcome.BOTH_STOPPED
            default == CloseState.STOPPED -> CloseOutcome.PLUGIN_STOPPED
            stockDefault == CloseState.ORIGINAL_BLOCKED -> CloseOutcome.BOTH_LINGERING
            else -> CloseOutcome.REJECTED
        }
    }

    // A lingering result must be bracketed across the cutoff. A transition
    // between samples cannot certify retention at the deadline.
    private fun confirmLingeringOutcome(
        outcome: CloseOutcome,
        boundaryStates: List<CloseState>,
    ): CloseOutcome = if (outcome == CloseOutcome.BOTH_LINGERING &&
        closeOutcome(boundaryStates) != CloseOutcome.BOTH_LINGERING) {
        CloseOutcome.REJECTED
    } else {
        outcome
    }

    private fun verifyCloseOutcomeControls() {
        val stopped = CloseState.STOPPED
        val blocked = CloseState.ORIGINAL_BLOCKED
        val invalid = CloseState.INVALID
        assertEquals(stopped, closeState(17, emptyMap()))
        assertEquals(blocked, closeState(17, mapOf(17 to true)))
        assertEquals(invalid, closeState(17, mapOf(17 to false)))
        assertEquals(invalid, closeState(17, mapOf(18 to true)))
        assertEquals(invalid, closeState(17, mapOf(17 to true, 18 to true)))
        // Exhaustive finite decision table: only three of 81 combinations
        // satisfy the checked-termination and default nonregression contract.
        val admitted = mapOf(
            listOf(stopped, stopped, stopped, stopped) to CloseOutcome.BOTH_STOPPED,
            listOf(stopped, stopped, blocked, stopped) to CloseOutcome.PLUGIN_STOPPED,
            listOf(blocked, stopped, blocked, stopped) to CloseOutcome.BOTH_LINGERING,
        )
        for (a in CloseState.entries) for (b in CloseState.entries) {
            for (c in CloseState.entries) for (d in CloseState.entries) {
                val states = listOf(a, b, c, d)
                assertEquals(admitted[states] ?: CloseOutcome.REJECTED, closeOutcome(states))
                assertEquals(
                    if (admitted[states] == CloseOutcome.BOTH_LINGERING) CloseOutcome.BOTH_LINGERING
                    else CloseOutcome.REJECTED,
                    confirmLingeringOutcome(CloseOutcome.BOTH_LINGERING, states),
                )
            }
        }
        println("ZMYBATIS_592_STOCK_CLOSE decision_controls=verified combinations=81 admitted=3")
    }

    private fun observeCloseComparison(
        default: CloseArm,
        checked: CloseArm,
        stockDefault: CloseArm,
        stockChecked: CloseArm,
        switch: () -> Unit,
    ) {
        verifyCloseOutcomeControls()
        val arms = listOf(default, checked, stockDefault, stockChecked)
        assertEquals(4, arms.map { it.pid }.toSet().size)
        arms.forEach { arm ->
            assertEquals(mapOf(arm.pid to true), arm.barrier.activeBackendStates())
            arm.probe.assertNotExecuted()
        }
        println("ZMYBATIS_592_PROJECT_CLOSE paired_native_queries=blocked checked_interval_ms=1000 server_sentinels=unchanged")
        println("ZMYBATIS_592_STOCK_CLOSE four_native_queries=blocked intervals=0,1000 server_sentinels=unchanged")
        // Retain the same normal close and 30-second observation window.
        // No explicit cancellation until the observed outcome is frozen.
        switch()
        val started = System.nanoTime()
        val deadlineNanos = 30.seconds.inWholeNanoseconds
        var observed: List<Map<Int, Boolean>>? = null
        val stoppedSeen = BooleanArray(arms.size)
        var invalidObservation = false
        try {
            waitFor("matched old native queries while independent locks remain held", timeout = 30.seconds) {
                val sampled = arms.map { it.barrier.activeBackendStates() }
                val states = sampled.mapIndexed { index, active -> closeState(arms[index].pid, active) }
                // Do not admit a new/restarted backend or an unblocked query.
                states.forEachIndexed { index, state ->
                    if (state == CloseState.INVALID || (stoppedSeen[index] && state != CloseState.STOPPED)) {
                        invalidObservation = true
                    }
                    if (state == CloseState.STOPPED) stoppedSeen[index] = true
                }
                if (System.nanoTime() - started <= deadlineNanos) observed = sampled
                invalidObservation || states.all { it == CloseState.STOPPED }
            }
        } catch (_: WaitForException) {
            // A still-blocked default control is an observation, not success
            // or failure until the matched decision table evaluates it.
        }
        val snapshot = checkNotNull(observed) { "no complete observation within the close deadline" }
        val states = snapshot.mapIndexed { index, active -> closeState(arms[index].pid, active) }
        val initialOutcome = if (invalidObservation) CloseOutcome.REJECTED else closeOutcome(states)
        val outcome = if (initialOutcome == CloseOutcome.BOTH_LINGERING) {
            // The last in-window sample can precede the cutoff. Confirm both
            // original default waiters still exist after it, before any cancel.
            check(System.nanoTime() - started >= deadlineNanos) { "close boundary not reached" }
            val boundaryStates = arms.map { arm -> closeState(arm.pid, arm.barrier.activeBackendStates()) }
            println("ZMYBATIS_592_STOCK_CLOSE cutoff_confirmation=$boundaryStates")
            confirmLingeringOutcome(initialOutcome, boundaryStates)
        } else {
            initialOutcome
        }
        fun flags(index: Int, name: String): String {
            val active = snapshot[index]
            return "${name}_original_active=${arms[index].pid in active} " +
                "${name}_original_blocked=${active[arms[index].pid] == true} " +
                "${name}_active_count=${active.size}"
        }
        println("ZMYBATIS_592_PROJECT_CLOSE paired_observation=true " +
            flags(0, "default") + " " + flags(1, "checked") + " sdk_editor_disposal=unverified")
        println("ZMYBATIS_592_STOCK_CLOSE matched_observation=true " +
            flags(2, "stock_default") + " " + flags(3, "stock_checked") +
            " sdk_editor_disposal=unverified")
        arms.forEach { it.probe.assertNotExecuted() }
        println("ZMYBATIS_592_STOCK_CLOSE automatic_outcome=$outcome invalid_observation=$invalidObservation")

        // This is strictly fixture cleanup, never a product cancellation
        // path or an input to the automatic-outcome decision. The plugin
        // default arm is eligible only for the admitted both-lingering case.
        var failure: Throwable? = if (outcome == CloseOutcome.REJECTED) {
            IllegalStateException("project-close native nonregression failed: $states invalid=$invalidObservation")
        } else {
            null
        }
        val cleanupIndices = if (outcome == CloseOutcome.BOTH_LINGERING) listOf(0, 2, 3) else listOf(2, 3)
        for (index in cleanupIndices) {
            val arm = arms[index]
            try {
                val live = arm.barrier.activeBackendStates()
                if (live.isNotEmpty()) {
                    check(states[index] == CloseState.ORIGINAL_BLOCKED &&
                        closeState(arm.pid, live) == CloseState.ORIGINAL_BLOCKED) {
                        "cleanup requires the observed original backend blocked by its exact fixture holder"
                    }
                    arm.probe.assertNotExecuted()
                    val control = if (index == 0) "matched_plugin_default" else "stock_native"
                    arm.barrier.cancelControlIfStillBlocked(arm.pid, control)
                    waitFor("observed native fixture query stops after diagnostic cleanup", timeout = 10.seconds) {
                        arm.active().isEmpty()
                    }
                }
                arm.probe.assertNotExecuted()
            } catch (cleanup: Throwable) {
                val primary = failure
                if (primary == null) {
                    failure = cleanup
                } else if (primary !== cleanup) {
                    primary.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
        arms.forEach { arm ->
            assertTrue(arm.active().isEmpty(), "no fixture query may survive lock release")
            arm.probe.assertNotExecuted()
        }
        println("ZMYBATIS_592_PROJECT_CLOSE old_project_closed=true native_nonregression=verified " +
            "automatic_outcome=$outcome fixture_cleanup_complete=true native_queries_active=false " +
            "server_sentinels=unchanged sdk_editor_disposal=unverified")
    }

    /**
     * The stock control goes through Database Tools' own query console and
     * Execute shortcut, not zMyBatis or a second raw JDBC dispatch. The pinned
     * Linux host uses F4 and Ctrl+Enter as documented for IDEA 2026.3.
     */
    @Suppress("OPT_IN_USAGE")
    private fun Driver.startBlockedStockQuery(
        probe: PostgreSqlExecutionProbe,
        barrier: PostgreSqlExecutionProbe.ExecutionBarrier,
        dataSource: String,
        intervalMs: Int,
    ): Int {
        probe.assertNotExecuted()
        check(barrier.activeBackendPids().isEmpty())
        val project = singleProject()
        val manager = service(FileEditorManager::class, project)
        val previouslyOpen = manager.getOpenFiles().map { it.getPath() }.toSet()
        val tree = selectUniqueFixtureDataSource(dataSource)
        tree.keyboard { key(KeyEvent.VK_F4) }
        val selectedPath = waitFor(
            message = "stock query console opens a distinct blank editor",
            timeout = 30.seconds,
            getter = { manager.getSelectedTextEditor() },
            checker = {
                it != null && it.getVirtualFile().getPath() !in previouslyOpen &&
                    it.getDocument().getText().isBlank()
            },
        )!!.getVirtualFile().getPath()
        val editor = waitFor(
            message = "unique UI editor for selected stock query console",
            timeout = 30.seconds,
            getter = {
                ui.xx("//div[@class='EditorTabs']//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
                    .list().filter { it.editor.getVirtualFile().getPath() == selectedPath }
            },
            checker = { it.size == 1 },
        ).single()
        val sql = probe.blockedExecutionSqlForInterval(intervalMs)
        editor.text = sql
        editor.click()
        editor.setSelection(0, sql.length)
        assertEquals(sql, editor.text)
        assertEquals(sql, editor.getSelection())
        assertEquals(selectedPath, manager.getSelectedTextEditor()?.getVirtualFile()?.getPath())
        editor.keyboard { hotKeyWithDefaultModifierKey(KeyEvent.VK_ENTER) }
        val pid = waitFor(
            message = "stock native backend waits on exact independent lock with requested interval",
            timeout = 2.minutes,
            getter = { barrier.blockedBackendPids() },
            checker = { it.size == 1 },
        ).single()
        assertEquals(listOf(pid), barrier.activeBackendPids())
        probe.assertNotExecuted()
        println("ZMYBATIS_592_STOCK_CLOSE stock_execute=verified interval_ms=$intervalMs")
        return pid
    }

    private fun Driver.startBlockedNativeQuery(
        probe: PostgreSqlExecutionProbe,
        barrier: PostgreSqlExecutionProbe.ExecutionBarrier,
        mapper: String,
        dataSource: String,
        expectedSql: String,
    ): Int {
        probe.assertNotExecuted()
        check(barrier.activeBackendPids().isEmpty()) { "fixture query must not already be active" }
        openFile(mapper)
        ui.codeEditorForFile(mapper).clickOnPosition(3, 20)
        ideFrame { invokeAction("zMyBatis.Execute", now = false) }

        waitFor("in-flight close datasource chooser or refusal", timeout = 30.seconds) {
            ui.popups().list().any { it.hasText(dataSource) } ||
                openZMyBatisExecutionFailureTitle() != null
        }
        assertNoZMyBatisExecutionFailure("in-flight close target selection")
        val dataSourceList = ui.popup().list()
        // With four sources the actual popup renderer may truncate labels.
        // Resolve only a unique, one-to-one correspondence with live source
        // names. Never choose the first substring match or a fixed row index.
        val liveNames = utility(FixtureDbPsiFacadeUtility::class).getInstance(singleProject())
            .getDataSources().map { it.getName() }
        val labels = dataSourceList.items
        check(liveNames.size == 4 && liveNames.toSet().size == 4 && labels.size == liveNames.size)
        val resolved = labels.map { label ->
            val prefix = when {
                label.endsWith("...") -> label.removeSuffix("...")
                label.endsWith("…") -> label.removeSuffix("…")
                else -> null
            }
            liveNames.single { name ->
                name == label || (!prefix.isNullOrBlank() && name.startsWith(prefix))
            }
        }
        check(resolved.toSet() == liveNames.toSet()) { "datasource chooser labels must identify all live sources uniquely" }
        val selectedIndex = resolved.indexOf(dataSource)
        check(selectedIndex >= 0)
        dataSourceList.clickItemAtIndex(selectedIndex)
        assertTrue(dataSourceList.isSelectedIndex(selectedIndex), "exact datasource chooser row must be selected")
        dataSourceList.setFocus()
        dataSourceList.keyboard { right() }
        waitFor("in-flight close explicit public schema submenu", timeout = 3.minutes) {
            ui.popups().list().last().hasText("public")
        }
        ui.popups().list().last().waitOneText("public").click()
        ui.dialog(title = "zMyBatis — SQL Preview") {
            assertEquals(expectedSql, textArea().text.trim())
            probe.assertNotExecuted()
            button("Execute").click()
        }
        val blocked = waitFor(
            message = "native backend is blocked by this exact independent advisory-lock holder",
            timeout = 2.minutes,
            getter = { barrier.blockedBackendPids() },
            checker = { it.size == 1 },
        ).single()
        assertEquals(listOf(blocked), barrier.activeBackendPids(), "exactly one fixture backend must be active")
        probe.assertNotExecuted()
        return blocked
    }

    @Test
    @Order(13)
    fun registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject() {
        println("ZMYBATIS_E2E_REAL_PROJECT_SCALE generated_mapper_xml_count=$generatedMapperCount noise_mapper_count=256 cross_document_include=true")
        fixture.claim("large_project", preview = false, switchTo = largeProjectDir,
            requiredProbes = listOf(largeZeroProbe, largeBoundProbe, projectCloseProbe, checkedCloseProbe,
                stockDefaultCloseProbe, stockCheckedCloseProbe), afterClose = {
                largeZeroProbe.assertExecutedOnce()
                largeBoundProbe.assertExecutedOnce()
                assertTrue(coldCustomerExecuted, "cold customer execution must complete before shutdown")
                // Detect late or retried execution after the locks are released.
                projectCloseProbe.assertNotExecuted()
                checkedCloseProbe.assertNotExecuted()
                stockDefaultCloseProbe.assertNotExecuted()
                stockCheckedCloseProbe.assertNotExecuted()
                projectCloseProbe.proveJdbcPositiveControl(projectCloseProbe.blockedExecutionSqlForInterval(0), 1L, intervalMs = 0)
                checkedCloseProbe.proveJdbcPositiveControl(checkedCloseProbe.blockedExecutionSqlForInterval(1000), 1L, intervalMs = 1000)
                stockDefaultCloseProbe.proveJdbcPositiveControl(stockDefaultCloseProbe.blockedExecutionSqlForInterval(0), 1L, intervalMs = 0)
                stockCheckedCloseProbe.proveJdbcPositiveControl(stockCheckedCloseProbe.blockedExecutionSqlForInterval(1000), 1L, intervalMs = 1000)
            }, aroundSwitch = { switch -> switchWithNativeQueryInFlight(switch) }) {
            largeZeroProbe.assertNotExecuted()
            largeBoundProbe.assertNotExecuted()
            assertNoNativeGrid("large project must begin without native results from the previous project")
            val coldCustomers = fixture.requireCustomerData()
            coldCustomers.advanceNames()
            executeColdCustomerJourney(largeProjectDir, coldCustomers)
            coldCustomerExecuted = true
            executeNestedXmlInputJourney(largeProjectDir)
            rejectStaleResult("7007")
            rejectStaleResult("42")
            openFile("LargeProjectMapper.xml")
            ui.codeEditorForFile("LargeProjectMapper.xml").clickOnPosition(3, 40)
            val zeroStartedAt = System.nanoTime()
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

            waitFor("large-project zero-binding datasource chooser", timeout = 30.seconds) {
                ui.popups().list().isNotEmpty()
            }
            val dataSourceList = ui.popup().list()
            dataSourceList.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
            dataSourceList.setFocus()
            dataSourceList.keyboard { right() }
            waitFor("large-project explicit public schema submenu", timeout = 3.minutes) {
                ui.popups().list().last().hasText("public")
            }
            ui.popups().list().last().waitOneText("public").click()

            waitFor(
                message = "large-project zero-binding native result becomes visible",
                timeout = 2.minutes,
            ) {
                freshNativeResult("7007")
            }
            println(
                "ZMYBATIS_E2E_REAL_PROJECT_SCALE phase=zero-binding-native-result " +
                    "elapsed_ms=${(System.nanoTime() - zeroStartedAt) / 1_000_000}",
            )
            ui.waitForNoOpenedDialogs()

            largeZeroProbe.assertExecutedOnce()
            largeBoundProbe.assertNotExecuted()
            rejectStaleResult("42")
            // Same source file: the first invocation persisted the exact datasource + public
            // schema. The second invocation must not ask for the target again. It also carries
            // a cross-document include, forcing the registered action through the real
            // project-expansion/source-selection path before the parameter dialog can appear.
            ui.codeEditorForFile("LargeProjectMapper.xml").clickOnPosition(4, 40)
            val boundStartedAt = System.nanoTime()
            ideFrame {
                invokeAction("zMyBatis.Execute", now = false)
            }

            waitFor(
                message = "large-project bound parameter dialog or unexpected target chooser",
                timeout = 90.seconds,
            ) {
                ui.isDialogOpened("//div[@title='Enter MyBatis Parameters']") ||
                    ui.popups().list().isNotEmpty()
            }
            assertTrue(
                ui.isDialogOpened("//div[@title='Enter MyBatis Parameters']"),
                "persisted target plus large mapper expansion must reach the parameter dialog",
            )
            assertTrue(
                ui.popups().list().isEmpty(),
                "persisted target must bypass datasource/schema chooser on the second invocation",
            )
            println(
                "ZMYBATIS_E2E_REAL_PROJECT_SCALE phase=bound-parameter-dialog " +
                    "elapsed_ms=${(System.nanoTime() - boundStartedAt) / 1_000_000}",
            )

            submitSingleParameterDialogValue("41")

            waitFor(
                message = "large-project bound native result becomes visible",
                timeout = 2.minutes,
            ) {
                freshNativeResult("42")
            }
            assertFalse(
                ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                "large-project bound execution must remain on the native Database Tools result path",
            )
            ui.waitForNoOpenedDialogs()
            assertColdCustomerInNativeQueryHistory()
        }
    }

    /**
     * After all normal result/editor checks, consult Database Tools' history
     * dialog for the only datasource in this fresh project. The warm journey
     * used a different datasource UUID. Merely opening a blank query console
     * here does not execute or paste SQL, so it cannot create the asserted row.
     */
    @Suppress("OPT_IN_USAGE")
    private fun Driver.assertColdCustomerInNativeQueryHistory() {
        val project = singleProject()
        val source = utility(FixtureDbPsiFacadeUtility::class).getInstance(project).getDataSources().single()
        assertEquals(POSTGRES_E2E_DATA_SOURCE_NAME, source.getName())
        val delegate = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
        assertEquals(readPostgreSqlDataSourceId(largeProjectDir), delegate.getUniqueId())
        val manager = service(FileEditorManager::class, project)
        val previouslyOpen = manager.getOpenFiles().map { it.getPath() }.toSet()
        val tree = selectUniqueFixtureDataSource(POSTGRES_E2E_DATA_SOURCE_NAME)
        invokeAction("Jdbc.OpenConsole.New", now = false, component = tree.component)
        val selectedPath = waitFor(
            message = "Database Tools opens a new blank console solely for reading history",
            timeout = 30.seconds,
            getter = { manager.getSelectedTextEditor() },
            checker = {
                it != null && it.getVirtualFile().getPath() !in previouslyOpen &&
                    it.getDocument().getText().isBlank()
            },
        )!!.getVirtualFile().getPath()
        val editor = waitFor(
            message = "unique UI editor for the selected blank history console",
            timeout = 30.seconds,
            getter = {
                ui.xx("//div[@class='EditorTabs']//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
                    .list().filter { it.editor.getVirtualFile().getPath() == selectedPath }
            },
            checker = { it.size == 1 },
        ).single()
        editor.click()
        invokeAction("Console.Jdbc.BrowseHistory", now = false, component = editor.component)
        val historyTitle = "$POSTGRES_E2E_DATA_SOURCE_NAME Query History"
        waitFor("native history opens for the exact datasource", timeout = 15.seconds) {
            ui.isDialogOpened("//div[@title='$historyTitle']")
        }
        ui.dialog(title = historyTitle) {
            val history = list()
            val count = history.items.size
            // The chooser wraps the SQL in a private JList item and may
            // truncate its rendered label. Only its read-only editor preview
            // exposes the complete selected native entry. Bound the scan and give
            // each selection time to update asynchronously on a busy IDE.
            assertTrue(count in 1..12, "unexpected history size for the fresh fixture datasource")
            val sql = "SELECT * FROM customers"
            val found = (0 until count).any { index ->
                history.selectItemAtIndex(index)
                try {
                    waitFor("whole SQL in the native history preview", timeout = 3.seconds) {
                        val entry = xx("//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
                            .list().singleOrNull()?.text ?: return@waitFor false
                        val lines = entry.trim().lines()
                        val header = lines.first()
                        val body = if (lines.size == 2 && header.startsWith(";-- ") && header.endsWith("--")) {
                            lines.last()
                        } else {
                            entry
                        }
                        body.trim().removeSuffix(";").trimEnd() == sql
                    }
                    true
                } catch (_: WaitForException) {
                    false
                }
            }
            assertTrue(found, "the exact cold statement must appear in Database Tools Query History")
            button("Close").click()
        }
        ui.waitForNoOpenedDialogs()
        val selectedConsole = waitFor(
            message = "closing native history returns focus to the original console",
            timeout = 15.seconds,
            getter = { manager.getSelectedTextEditor() },
            checker = { it?.getVirtualFile()?.getPath() == selectedPath },
        )
        assertTrue(checkNotNull(selectedConsole).getDocument().getText().isBlank(),
            "reading history must not paste the selected statement into the console")
        println("ZMYBATIS_573_COLD_CUSTOMER native_query_history_ui_verified=true")
    }

    private fun Driver.selectUniqueFixtureDataSource(dataSource: String): JTreeUiComponent {
        ideFrame { invokeAction("ActivateDatabaseToolWindow", now = false) }
        fun isFixtureRoot(path: List<String>): Boolean {
            val label = path.singleOrNull() ?: return false
            return label == dataSource || label.substringBefore("  ") == dataSource
        }
        val (tree, target) = waitFor(
            message = "unique fixture datasource tree row for $dataSource",
            timeout = 30.seconds,
            getter = {
                // Services also renders a datasource node for an open console.
                // Only Database Tools' own explorer can open the fixture's query console here.
                ui.xx(JTreeUiComponent::class.java) {
                    byType("com.intellij.database.view.DatabaseViewTreeComponent")
                }.list().filter { it.component.isShowing() }.flatMap { tree ->
                    tree.collectExpandedPaths().filter { isFixtureRoot(it.path) }.map { tree to it }
                }
            },
            checker = { it.size == 1 },
        ).single()
        tree.clickRow(target.row)
        val swingTree = cast(tree.component, FixtureSwingTree::class)
        // Driver renders expanded and selected paths with different root conventions.
        // Instead, reconcile the sole Swing selection with the current row for the exact path.
        waitFor("fixture datasource tree selects the exact path for $dataSource", timeout = 15.seconds) {
            val currentTarget = tree.collectExpandedPaths()
                .filter { isFixtureRoot(it.path) }
                .singleOrNull()
            currentTarget != null &&
                withContext(OnDispatcher.EDT) {
                    swingTree.getSelectionCount() == 1 && swingTree.getLeadSelectionRow() == currentTarget.row
                }
        }
        return tree
    }

    @AfterAll
    fun stopSharedFixture() = fixture.close()
}

private fun writeDirectJavaProviderMapper(projectDir: Path) {
    val annotationDir = Files.createDirectories(
        projectDir.resolve("org/apache/ibatis/annotations"),
    )
    Files.writeString(
        annotationDir.resolve("SelectProvider.java"),
        """
        package org.apache.ibatis.annotations;

        public @interface SelectProvider {
            Class<?> type();
            String method();
        }
        """.trimIndent(),
    )

    Files.writeString(
        projectDir.resolve("SqlProvider.java"),
        """
        package fixture;

        public final class SqlProvider {
            public static String sql() {
                return "SELECT 1";
            }
        }
        """.trimIndent(),
    )
    Files.writeString(
        projectDir.resolve("JavaProviderMapper.java"),
        """
        package fixture;

        import org.apache.ibatis.annotations.SelectProvider;

        public interface JavaProviderMapper {
            @SelectProvider(type = SqlProvider.class, method = "sql")
            Object ping();
        }
        """.trimIndent(),
    )
}

private fun writeEditorPopupContextMapperProject(
    projectDir: Path,
    zeroResult: Long,
    boundDelta: Long,
    zeroProbe: PostgreSqlExecutionProbe,
    boundProbe: PostgreSqlExecutionProbe,
) {
    Files.writeString(
        projectDir.resolve("EditorPopupMapper.xml"),
        """
        <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
        <mapper namespace="fixture.EditorPopupMapper">
        <select id="zeroBinding">SELECT $zeroResult AS RESULT_VALUE WHERE ${zeroProbe.firstExecutionPredicate()}</select>
        <select id="boundValue">SELECT #{value,jdbcType=BIGINT}::BIGINT + $boundDelta AS RESULT_VALUE WHERE ${boundProbe.firstExecutionPredicate()}</select>
        </mapper>
        """.trimIndent(),
    )

    val packageDir = Files.createDirectories(projectDir.resolve("fixture"))
    Files.writeString(
        packageDir.resolve("EditorPopupMapper.java"),
        """
        package fixture;

        public interface EditorPopupMapper {
            Object zeroBinding();
            Object boundValue(long value);
        }
        """.trimIndent(),
    )
}

private fun writeLargeCrossDocumentMapperProject(
    projectDir: Path,
    zeroProbe: PostgreSqlExecutionProbe,
    boundProbe: PostgreSqlExecutionProbe,
): Int {
    Files.writeString(
        projectDir.resolve("LargeProjectMapper.xml"),
        """
        <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
        <mapper namespace="fixture.LargeProjectMapper">
        <select id="zeroBinding">SELECT <include refid="fixture.SharedFragments.zeroValue"/> AS RESULT_VALUE WHERE ${zeroProbe.firstExecutionPredicate()}</select>
        <select id="boundValue">SELECT #{value,jdbcType=BIGINT}::BIGINT + <include refid="fixture.SharedFragments.boundDelta"/> AS RESULT_VALUE WHERE ${boundProbe.firstExecutionPredicate()}</select>
        </mapper>
        """.trimIndent(),
    )
    Files.writeString(
        projectDir.resolve("SharedFragments.xml"),
        """
        <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
        <mapper namespace="fixture.SharedFragments">
        <sql id="zeroValue">7007</sql>
        <sql id="boundDelta">1</sql>
        </mapper>
        """.trimIndent(),
    )

    val packageDir = Files.createDirectories(projectDir.resolve("fixture"))
    Files.writeString(
        packageDir.resolve("LargeProjectMapper.java"),
        """
        package fixture;

        public interface LargeProjectMapper {
            Object zeroBinding();
            Object boundValue(long value);
        }
        """.trimIndent(),
    )

    val inertPayload = "x".repeat(4 * 1024)
    var mapperCount = 2
    repeat(8) { moduleIndex ->
        val mapperDir = Files.createDirectories(
            projectDir.resolve("module-$moduleIndex/src/main/resources/mappers"),
        )
        repeat(32) { mapperIndex ->
            val mapperName = "NoiseMapper%02d_%02d".format(moduleIndex, mapperIndex)
            Files.writeString(
                mapperDir.resolve("$mapperName.xml"),
                """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.noise.module$moduleIndex.$mapperName">
                <!-- $inertPayload -->
                <sql id="fragment">$mapperIndex</sql>
                </mapper>
                """.trimIndent(),
            )
            mapperCount += 1
        }
    }
    return mapperCount
}
