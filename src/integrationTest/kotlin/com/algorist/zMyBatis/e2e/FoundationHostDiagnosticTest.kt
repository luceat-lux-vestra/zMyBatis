package com.algorist.zMyBatis.e2e

import com.algorist.zMyBatis.e2e.foundation.Candidate
import com.algorist.zMyBatis.e2e.foundation.Claims
import com.algorist.zMyBatis.e2e.foundation.Host
import com.algorist.zMyBatis.e2e.foundation.HostSession
import com.algorist.zMyBatis.e2e.foundation.HostSessionPlan
import com.algorist.zMyBatis.e2e.foundation.HostState
import com.algorist.zMyBatis.e2e.foundation.RunMode
import com.algorist.zMyBatis.e2e.foundation.Scenario
import com.algorist.zMyBatis.e2e.foundation.SessionResources
import com.algorist.zMyBatis.e2e.foundation.TargetIdentity
import com.algorist.zMyBatis.e2e.foundation.ConnectionBinding
import com.algorist.zMyBatis.e2e.foundation.observedExecutionTarget
import com.algorist.zMyBatis.e2e.foundation.hostFromProductCode
import com.algorist.zMyBatis.e2e.foundation.verifyFreshResult
import com.algorist.zMyBatis.e2e.foundation.FOUNDATION_CUSTOMER_SQL
import com.algorist.zMyBatis.e2e.foundation.canonicalCustomerRows
import com.algorist.zMyBatis.e2e.foundation.verifyBoundPreview
import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.arePluginsInitialized
import com.intellij.driver.sdk.getModules
import com.intellij.driver.sdk.getOrderEntries
import com.intellij.driver.sdk.indicatorsRunningOrDumbMode
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.plugins.maven.importMavenProject
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.AccessibleNameCellRendererReader
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.elements.JTableUiComponent
import com.intellij.driver.sdk.ui.components.elements.button
import com.intellij.driver.sdk.ui.components.elements.dialog
import com.intellij.driver.sdk.ui.components.elements.isDialogOpened
import com.intellij.driver.sdk.ui.components.elements.list
import com.intellij.driver.sdk.ui.components.elements.popup
import com.intellij.driver.sdk.ui.components.elements.popups
import com.intellij.driver.sdk.ui.components.elements.waitForNoOpenedDialogs
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.ci.CIServer
import com.intellij.ide.starter.di.di
import com.intellij.ide.starter.driver.engine.BackgroundRun
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.ide.IDETestContext
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.tools.ide.starter.product.datagrip.DataGrip
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import org.postgresql.Driver as PostgreSqlDriver
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Remote("javax.swing.JTable")
interface FoundationResultTable {
    fun getRowCount(): Int
    fun getColumnCount(): Int
}

@Remote("com.intellij.openapi.application.ApplicationInfo")
interface FoundationApplicationInfo {
    fun getInstance(): FoundationApplicationInfo
    fun getBuild(): FoundationBuildNumber
}

@Remote("com.intellij.openapi.util.BuildNumber")
interface FoundationBuildNumber {
    fun getProductCode(): String
    fun asString(): String
}

@Remote("com.intellij.psi.JavaPsiFacade", plugin = "com.intellij.java")
interface FoundationJavaPsiFacade {
    fun getInstance(project: Project): FoundationJavaPsiFacade
    fun findClass(qualifiedName: String, scope: FoundationSearchScope): FoundationPsiClass?
}

@Remote("com.intellij.psi.search.GlobalSearchScope")
interface FoundationSearchScope {
    fun allScope(project: Project): FoundationSearchScope
}

@Remote("com.intellij.psi.PsiClass", plugin = "com.intellij.java")
interface FoundationPsiClass {
    fun getContainingFile(): FoundationPsiFile?
}

@Remote("com.intellij.psi.PsiFile")
interface FoundationPsiFile {
    fun getVirtualFile(): VirtualFile?
}

private data class DiagnosticInput(val archive: Path, val candidate: Candidate, val selected: Set<String>) {
    companion object {
        private fun required(name: String): String =
            requireNotNull(System.getenv(name)?.takeIf(String::isNotBlank)) { "Missing explicit diagnostic input: $name" }

        fun read(): DiagnosticInput {
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                check(System.getenv("GITHUB_EVENT_NAME") == "workflow_dispatch" &&
                    System.getenv("GITHUB_WORKFLOW_REF").orEmpty().substringBefore('@').endsWith("/.github/workflows/e2e-main.yml") &&
                    System.getenv("ZMYBATIS_FOUNDATION_DIAGNOSTIC") == "manual" &&
                    System.getenv("ZMYBATIS_FOUNDATION_EXPECTED_SHA")?.let { it.matches(Regex("[0-9a-f]{40}")) && it == System.getenv("GITHUB_SHA") } == true
                ) { "Targeted diagnostic requires exact manual E2E dispatch" }
            }
            val archive = Path.of(required("ZMYBATIS_E2E_PLUGIN_ARCHIVE"))
            require(archive.isAbsolute && Files.isRegularFile(archive))
            val candidate = Candidate(required("ZMYBATIS_E2E_CANDIDATE_VERSION"), required("ZMYBATIS_E2E_CANDIDATE_SHA256"))
            val ids = required("ZMYBATIS_FOUNDATION_SCENARIOS").split(',').map(String::trim)
            require(ids.none(String::isBlank) && ids.distinct().size == ids.size)
            check(archiveDigest(archive) == candidate.archiveSha256) { "Archive digest mismatch before launch" }
            return DiagnosticInput(archive, candidate, ids.toSet())
        }
    }
}

private fun archiveDigest(archive: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(archive).use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

/** The diagnostic owns one complete ordered plan in a single JUnit method; no scope override. */
@Isolated
class FoundationHostDiagnosticTest {
    @Test
    fun selectedHostScenarios(@TempDir tempDir: Path) {
        val host = Host.valueOf(requireNotNull(System.getProperty("zmybatis.foundation.host")))
        val input = DiagnosticInput.read()
        val registry = buildList {
            add(Scenario<StarterHostSession>("cold-refusal", host, HostState.NO_TARGET, setOf("typed-refusal", "no-execution")) { session, claims ->
                session.coldRefusal(claims)
            })
            if (host == Host.IDEA) {
                add(Scenario<StarterHostSession>("customer-mapper-repeat", host, HostState.CONFIGURED,
                    setOf("first-execution", "second-execution", "native-console-reuse", "editor-preservation"),
                    setOf("post-close-executions")) { session, claims ->
                    session.customerMapperRepeat(claims)
                })
                add(Scenario<StarterHostSession>("bound-xml-journeys", host, HostState.CONFIGURED,
                    setOf("qualified-include", "empty-result", "conditional-positive", "conditional-negative",
                        "foreach-order", "nested-fields", "nested-json", "native-console-reuse", "editor-preservation"),
                    setOf("post-close-bound-executions")) { session, claims ->
                    session.boundXmlJourneys(claims)
                })
            } else {
                add(Scenario<StarterHostSession>("native-select-repeat", host, HostState.CONFIGURED,
                    setOf("first-execution", "persisted-target-repeat", "second-execution", "native-console-reuse"),
                    setOf("post-close-executions")) { session, claims ->
                    session.nativeSelectRepeat(claims)
                })
            }
        }
        // Explicit dependency: selecting bound XML alone must fail before any fixture or IDE opens.
        require("bound-xml-journeys" !in input.selected || "customer-mapper-repeat" in input.selected) {
            "bound-xml-journeys requires explicitly selected customer-mapper-repeat"
        }
        val phases = FoundationPhases(host)
        val report = HostSessionPlan(host, input.candidate, registry).run(RunMode.TARGETED, input.selected) { resources ->
            StarterHostSession.open(host, input, tempDir, resources, phases)
        }
        phases.mark("complete")
        // Only the selected diagnostic scope; never emit the legacy routine/merge-gate success markers.
        println("ZMYBATIS_FOUNDATION_DIAGNOSTIC host=${report.host} mode=${report.mode} " +
            "candidate=${report.candidate.version} archive_sha256=${report.candidate.archiveSha256} " +
            "scenarios=${report.scenarios.joinToString(",")} result=PASS")
    }
}

private class FoundationPhases(private val host: Host) {
    private val started = System.nanoTime()
    fun mark(phase: String) {
        println("ZMYBATIS_FOUNDATION_PHASE host=$host phase=$phase elapsed_ms=${(System.nanoTime() - started) / 1_000_000}")
    }
}

/** Test-only Starter adapter; scenarios never acquire their own process or recreate the datasource. */
private class StarterHostSession private constructor(
    override val host: Host,
    override val candidate: Candidate,
    private val run: BackgroundRun,
    private val projectDir: Path,
    private val mapper: String,
    private val sql: String,
    private val probe: PostgreSqlExecutionProbe,
    private val repeatSql: String,
    private val repeatProbe: PostgreSqlExecutionProbe,
    private val database: FoundationPostgreSqlTargetFixture,
    private val customer: FoundationCustomerData?,
    private val bound: FoundationBoundData?,
    private val phases: FoundationPhases,
) : HostSession {
    private val processId = run.process.id
    private var target: TargetIdentity? = null
    private var bindings: List<ConnectionBinding> = emptyList()

    private fun <T> inHost(action: Driver.() -> T): T {
        check(run.process.isAlive && run.process.id == processId) { "Host process changed or terminated" }
        return run.driver.withContext {
            check(isConnected)
            val project = singleProject()
            check(Path.of(project.getBasePath()).toAbsolutePath().normalize() == projectDir.toAbsolutePath().normalize())
            action(this)
        }
    }

    private fun Driver.configuredBindings(): List<ConnectionBinding> {
        val expectedUsers = mapOf(
            POSTGRES_E2E_DATA_SOURCE_NAME to database.targetUser,
            FOUNDATION_DECOY_SOURCE_NAME to database.decoyUser,
        )
        val sources = utility(FixtureDbPsiFacadeUtility::class).getInstance(singleProject()).getDataSources()
        check(sources.size == expectedUsers.size && sources.map { it.getName() }.toSet() == expectedUsers.keys) {
            "Expected exactly the selected and decoy Database Tools sources"
        }
        return sources.map { source ->
            val delegate = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
            val id = checkNotNull(delegate.getUniqueId())
            val user = checkNotNull(delegate.getUsername())
            check(user == expectedUsers.getValue(source.getName())) { "Datasource login mapping changed" }
            check(delegate.getDatabaseDriver().getId() == POSTGRES_E2E_DRIVER_ID)
            check(readPostgreSqlDataSourceId(projectDir, dataSourceName = source.getName()) == id)
            val schemas = utility(FixtureDasUtil::class).getSchemas(source).toList().map { it.getName() }
            check(schemas.count { it == database.schema } == 1) { "Explicit nondefault schema unavailable" }
            ConnectionBinding(id, user)
        }.sortedBy { it.datasourceId }.also { observed ->
            check(observed.map { it.datasourceId }.distinct().size == expectedUsers.size)
        }
    }

    override fun observeState(): HostState = inHost {
        val project = singleProject()
        waitFor("foundation project idle", timeout = 2.minutes) { !indicatorsRunningOrDumbMode(project) }
        ui.waitForNoOpenedDialogs()
        check(ui.popups().list().isEmpty()) { "Unexpected popup at session boundary" }
        val sources = utility(FixtureDbPsiFacadeUtility::class).getInstance(project).getDataSources()
        if (target == null) {
            check(sources.isEmpty()) { "Cold session already has a datasource" }
            HostState.NO_TARGET
        } else {
            check(configuredBindings() == bindings) { "Configured datasource identity changed" }
            val settings = service(ZMyBatisSettingsRemote::class)
            check(!settings.getAutoFormatSql() && settings.getSqlPreview())
            HostState.CONFIGURED
        }
    }

    override fun configureTarget() {
        check(target == null && observeState() == HostState.NO_TARGET)
        phases.mark("target_begin")
        inHost {
            service(ZMyBatisSettingsRemote::class).apply {
                setAutoFormatSql(false)
                setSqlPreview(true)
            }
            val id = preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir,
                username = database.targetUser, requiredSchema = database.schema)
            val decoyId = preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir,
                dataSourceName = FOUNDATION_DECOY_SOURCE_NAME, username = database.decoyUser,
                requiredSchema = database.schema)
            check(id != decoyId) { "Independent datasource identities required" }
            bindings = configuredBindings()
            check(bindings.contains(ConnectionBinding(id, database.targetUser)))
            check(bindings.contains(ConnectionBinding(decoyId, database.decoyUser)))
            target = TargetIdentity(id, database.schema)
            println("ZMYBATIS_FOUNDATION_TARGET expected_id=$id decoy_id=$decoyId schema=${database.schema}")
        }
        phases.mark("target_ready")
    }

    private fun Driver.invokeMapper(sqlLine: Int = 3) {
        openFile(mapper)
        ui.codeEditorForFile(Path.of(mapper).fileName.toString()).clickOnPosition(sqlLine, 20)
        ideFrame { invokeAction("zMyBatis.Execute", now = false) }
    }

    fun coldRefusal(claims: Claims) {
        phases.mark("cold_refusal_begin")
        inHost {
            probe.assertNotExecuted()
            repeatProbe.assertNotExecuted()
            customer?.assertCompleted(0)
            bound?.assertCompleted(emptyList())
            invokeMapper()
            claims.observe("typed-refusal") {
                ui.dialog(title = "zMyBatis: Execution Target Unavailable") { button("OK").click() }
                ui.waitForNoOpenedDialogs()
                check(ui.popups().list().isEmpty())
            }
            claims.observe("no-execution") {
                check(visibleResults().isEmpty())
                probe.assertNotExecuted()
                repeatProbe.assertNotExecuted()
                customer?.assertCompleted(0)
                bound?.assertCompleted(emptyList())
            }
        }
        phases.mark("cold_refusal_end")
    }

    /** Self-contained two-invocation journey; targeted selection never runs a hidden scenario. */
    fun nativeSelectRepeat(claims: Claims) {
        phases.mark("native_select_begin")
        claims.afterClose("post-close-executions") {
            probe.assertExecutedOnce()
            repeatProbe.assertExecutedOnce()
        }
        inHost {
            val expectedTarget = checkNotNull(target)
            check(nativeConsoleObservations().isEmpty()) { "Fresh project already has a native console" }
            claims.observe("first-execution") {
                val before = visibleResults()
                invokeMapper()
                chooseTarget()
                verifySelect(expectedTarget, sql, probe, "731", before)
                repeatProbe.assertNotExecuted()
            }
            val first = requireSoleNativeConsole(expectedTarget.datasourceId)
            val identity = rememberNativeConsole(first)
            phases.mark("native_select_end")
            phases.mark("native_repeat_begin")
            val before = visibleResults()
            // A different statement from the same saved mapper, not an edit or SaveAll.
            // The remembered target should lead directly to the exact second preview.
            invokeMapper(sqlLine = 6)
            claims.observe("persisted-target-repeat") {
                waitFor("second preview, unexpected chooser or refusal", timeout = 30.seconds) {
                    executionFailure() != null || ui.popups().list().isNotEmpty() ||
                        ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']")
                }
                check(executionFailure() == null) { "Product refused repeated invocation" }
                check(ui.popups().list().isEmpty()) { "Repeated invocation unexpectedly requested target/console selection" }
                check(ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']")) { "Second preview not reached" }
            }
            claims.observe("second-execution") {
                verifySelect(expectedTarget, repeatSql, repeatProbe, "732", before)
                probe.assertExecutedOnce()
            }
            claims.observe("native-console-reuse") {
                val second = requireSoleNativeConsole(expectedTarget.datasourceId)
                requireSameNativeConsole(identity, second)
                println("ZMYBATIS_FOUNDATION_NATIVE_CONSOLE_REUSE datasource_id=${expectedTarget.datasourceId} result=PASS")
            }
            phases.mark("native_repeat_end")
        }
    }

    fun customerMapperRepeat(claims: Claims) {
        val data = checkNotNull(customer) { "Customer fixture was not selected" }
        val expectedTarget = checkNotNull(target)
        phases.mark("customer_begin")
        claims.afterClose("post-close-executions") { data.assertCompleted(2) }
        inHost {
            check(nativeConsoleObservations().isEmpty()) { "Ordinary journey must begin without an eligible console" }
            var preserved = 0
            fun execute(expected: List<List<String>>, prior: Long, selectTarget: Boolean) {
                data.assertCompleted(prior)
                val before = visibleResults().map(::canonicalCustomerRows)
                check(expected !in before) { "Stale customer result already visible" }
                val editor = invokeMapperContextMenu(projectDir, CUSTOMER_MAPPER, FOUNDATION_CUSTOMER_SQL)
                if (selectTarget) chooseTarget()
                waitFor("customer preview or refusal", timeout = 30.seconds) {
                    executionFailure() != null || ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']") ||
                        ui.popups().list().isNotEmpty()
                }
                check(executionFailure() == null) { "Product refused customer execution" }
                check(ui.popups().list().isEmpty()) { "Unexpected target or console chooser" }
                ui.dialog(title = "zMyBatis — SQL Preview") {
                    check(textArea().text.trim() == FOUNDATION_CUSTOMER_SQL) { "Ordinary SELECT preview changed" }
                    data.assertCompleted(prior)
                    button("Execute").click()
                }
                waitFor("fresh exact customer rows or refusal", timeout = 2.minutes) {
                    executionFailure() != null || try {
                        visibleResults().map(::canonicalCustomerRows).count { it == expected } == 1
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                check(executionFailure() == null) { "Product refused customer execution" }
                check(visibleResults().map(::canonicalCustomerRows).count { it == expected } == 1)
                // Independent completed-call counters identify both the login and
                // parsed relation identity, not a selected UI label or grid alone.
                data.assertCompleted(prior + 1)
                check(configuredBindings() == bindings)
                ui.waitForNoOpenedDialogs()
                check(mapperEditorSnapshot(projectDir, CUSTOMER_MAPPER) == editor) {
                    "Execution changed saved mapper Document, caret, selection, editor or disk state"
                }
                preserved++
                println("ZMYBATIS_FOUNDATION_CUSTOMER_EXECUTION datasource_id=${expectedTarget.datasourceId} schema=${expectedTarget.schema} completed=${prior + 1}")
            }
            claims.observe("first-execution") {
                val expected = data.rows()
                check(expected == listOf(listOf("1", "alice"), listOf("2", "bob")))
                execute(expected, 0, true)
            }
            val first = requireSoleNativeConsole(expectedTarget.datasourceId)
            val identity = rememberNativeConsole(first)
            phases.mark("customer_first_end")
            data.advanceNames()
            claims.observe("second-execution") {
                val expected = data.rows()
                check(expected == listOf(listOf("1", "alice_next"), listOf("2", "bob_next")))
                execute(expected, 1, false)
            }
            claims.observe("native-console-reuse") {
                requireSameNativeConsole(identity, requireSoleNativeConsole(expectedTarget.datasourceId))
            }
            claims.observe("editor-preservation") { check(preserved == 2) }
        }
        phases.mark("customer_end")
    }

    fun boundXmlJourneys(claims: Claims) {
        val data = checkNotNull(bound)
        val expectedTarget = checkNotNull(target)
        val completed = mutableListOf<String>()
        val firstSources = mutableSetOf<String>()
        claims.afterClose("post-close-bound-executions") {
            check(completed == FOUNDATION_BOUND_CASES.map { it.id })
            data.assertCompleted(completed)
        }
        phases.mark("bound_begin")
        inHost {
            // The explicit preceding customer journey established one eligible console.
            val identity = rememberNativeConsole(requireSoleNativeConsole(expectedTarget.datasourceId))
            var preserved = 0
            for (case in FOUNDATION_BOUND_CASES) {
                claims.observe(case.id) {
                    data.assertCompleted(completed)
                    checkNotNull(customer).assertCompleted(2)
                    val before = visibleResults().map(::canonicalCustomerRows)
                    check(case.rows !in before) { "Stale or empty native grid already matches ${case.id}" }
                    println("ZMYBATIS_FOUNDATION_BOUND_CASE_START case=${case.id}")
                    val editor = invokeMapperContextMenu(projectDir, case.mapper, case.anchor)
                    if (firstSources.add(case.mapper)) chooseTarget()
                    phases.mark("bound_${case.id.replace('-', '_')}_target_ready")
                    waitFor("parameter dialog or refusal (${case.id})", timeout = 30.seconds) {
                        executionFailure() != null || ui.popups().list().isNotEmpty() ||
                            ui.isDialogOpened("//div[@title='Enter MyBatis Parameters']")
                    }
                    check(executionFailure() == null && ui.popups().list().isEmpty())
                    phases.mark("bound_${case.id.replace('-', '_')}_input_ready")
                    submitBoundInput(case.input)
                    waitFor("bound preview or refusal (${case.id})", timeout = 30.seconds) {
                        executionFailure() != null || ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']")
                    }
                    check(executionFailure() == null && ui.popups().list().isEmpty())
                    ui.dialog(title = "zMyBatis — SQL Preview") {
                        verifyBoundPreview(textArea().text, case.sql, case.properties)
                        data.assertCompleted(completed)
                        button("Execute").click()
                    }
                    waitFor("fresh native bound result or refusal (${case.id})", timeout = 2.minutes) {
                        executionFailure() != null || try {
                            visibleResults().map(::canonicalCustomerRows).count { it == case.rows } == 1
                        } catch (_: com.intellij.driver.sdk.WaitForException) { false }
                    }
                    check(executionFailure() == null) { "Product refused ${case.id}" }
                    check(visibleResults().map(::canonicalCustomerRows).count { it == case.rows } == 1)
                    if (case.rows.isEmpty()) {
                        check(visibleEmptyResultColumns() == listOf(case.columns)) {
                            "Expected an actual visible zero-row native grid with ${case.columns} columns"
                        }
                    }
                    completed.add(case.id)
                    data.assertCompleted(completed)
                    checkNotNull(customer).assertCompleted(2)
                    check(configuredBindings() == bindings)
                    ui.waitForNoOpenedDialogs()
                    check(mapperEditorSnapshot(projectDir, case.mapper) == editor)
                    preserved++
                    requireSameNativeConsole(identity, requireSoleNativeConsole(expectedTarget.datasourceId))
                    println("ZMYBATIS_FOUNDATION_BOUND_EXECUTION case=${case.id} completed=${completed.size}")
                    phases.mark("bound_${case.id.replace('-', '_')}_end")
                }
            }
            claims.observe("native-console-reuse") {
                requireSameNativeConsole(identity, requireSoleNativeConsole(expectedTarget.datasourceId))
            }
            claims.observe("editor-preservation") { check(preserved == FOUNDATION_BOUND_CASES.size) }
        }
        phases.mark("bound_end")
    }

    private fun Driver.chooseTarget() {
        waitFor("fixture datasource chooser or terminal/next-stage dialog", timeout = 30.seconds) {
            executionFailure() != null || ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) } ||
                ui.isDialogOpened("//div[@title='Enter MyBatis Parameters']") ||
                ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']")
        }
        check(executionFailure() == null) { "Product refused explicit target selection: ${executionFailure()}" }
        check(!ui.isDialogOpened("//div[@title='Enter MyBatis Parameters']") &&
            !ui.isDialogOpened("//div[@title='zMyBatis — SQL Preview']")) {
            "New mapper skipped required explicit target selection"
        }
        val list = ui.popup().list()
        list.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = true)
        list.setFocus()
        list.keyboard { right() }
        waitFor("explicit nondefault schema or refusal", timeout = 30.seconds) {
            executionFailure() != null || ui.popups().list().any { it.hasText(database.schema) }
        }
        check(executionFailure() == null) { "Product refused explicit target selection" }
        val schemaPopup = ui.popups().list().filter { it.hasText(database.schema) }.single()
        schemaPopup.waitOneText(database.schema).click()
        phases.mark("schema_selected")
    }

    private fun Driver.verifySelect(expectedTarget: TargetIdentity, approvedSql: String,
                                    executionProbe: PostgreSqlExecutionProbe, resultValue: String,
                                    before: List<List<List<String>>>) {
        val expected = listOf(listOf(resultValue, database.targetUser, database.schema))
        val executionsBefore = executionProbe.executionCount()
        check(executionsBefore == 0L && expected !in before)
        ui.dialog(title = "zMyBatis — SQL Preview") {
            check(textArea().text.trim() == approvedSql) { "Preview does not match independently constructed SQL" }
            executionProbe.assertNotExecuted()
            button("Execute").click()
        }
        waitFor("native result or explicit refusal ($resultValue)", timeout = 2.minutes) {
            executionFailure() != null || try {
                visibleResults().any { matrix -> matrix.any { it.firstOrNull() == resultValue } }
            } catch (_: com.intellij.driver.sdk.WaitForException) {
                false
            }
        }
        check(executionFailure() == null) { "Product refused native execution" }
        val after = visibleResults()
        val row = after.filter { matrix -> matrix.any { it.firstOrNull() == resultValue } }.single().single()
        check(row.size == 3 && row[0] == resultValue) { "Expected one three-column execution witness" }
        val actualTarget = observedExecutionTarget(configuredBindings(), row[1], row[2])
        verifyFreshResult(expectedTarget, actualTarget, expected, before, after,
            executionsBefore, executionProbe.executionCount())
        executionProbe.assertExecutedOnce()
        ui.waitForNoOpenedDialogs()
        println("ZMYBATIS_FOUNDATION_EXECUTION_TARGET datasource_id=${actualTarget.datasourceId} schema=${actualTarget.schema} result_value=$resultValue")
    }

    private fun Driver.visibleResults(): List<List<List<String>>> =
        ui.xx(JTableUiComponent::class.java) { byType("com.intellij.database.run.ui.table.TableResultView") }
            .list().filter { it.component.isShowing() }.map { table ->
                if (cast(table.component, FoundationResultTable::class).getRowCount() == 0) {
                    return@map emptyList()
                }
                table.replaceCellRendererReader {
                    new(AccessibleNameCellRendererReader::class, rdTarget = (it as RefWrapper).getRef().rdTarget)
                }
                table.content().toSortedMap().values.map { row -> row.toSortedMap().values.map(String::trim) }
            }

    private fun Driver.visibleEmptyResultColumns(): List<Int> =
        ui.xx(JTableUiComponent::class.java) { byType("com.intellij.database.run.ui.table.TableResultView") }
            .list().filter { it.component.isShowing() }
            .map { cast(it.component, FoundationResultTable::class) }
            .filter { it.getRowCount() == 0 }.map { it.getColumnCount() }

    private fun Driver.executionFailure(): String? = listOf(
        "zMyBatis: Execution Context Unavailable",
        "zMyBatis: Mapper Source Resolution Interrupted",
        "zMyBatis: Mapper Source Not Executable",
        "zMyBatis: Execution Target Unavailable",
        "zMyBatis: Database Console Unavailable",
        "zMyBatis: Database Console Selection Unavailable",
        "zMyBatis: Execution Refused",
        "zMyBatis: Query Result",
    ).firstOrNull { ui.isDialogOpened("//div[@title='$it']") }

    companion object {
        fun open(host: Host, input: DiagnosticInput, tempDir: Path, resources: SessionResources,
                 phases: FoundationPhases): StarterHostSession {
            phases.mark("fixture_begin")
            val projectDir = Files.createDirectory(tempDir.resolve("project"))
            if (host == Host.IDEA) copyMavenFixture(projectDir)
            val database = FoundationPostgreSqlTargetFixture.create()
            resources.ownFixture { database.close(); phases.mark("fixture_closed") }
            val customer = if (host == Host.IDEA && "customer-mapper-repeat" in input.selected) {
                FoundationCustomerData.create(database, Path.of("samples/manual-release-validation/db/customer-journey.sql"))
                    .also { data ->
                        resources.ownFixture { data.close() }
                        data.calibrate()
                    }
            } else null
            val bound = if (host == Host.IDEA && "bound-xml-journeys" in input.selected) {
                FoundationBoundData.create(database, Path.of("samples/manual-release-validation/db/init.sql"))
                    .also { data ->
                        resources.ownFixture { data.close() }
                        data.calibrate()
                    }
            } else null
            val probe = PostgreSqlExecutionProbe.create()
            resources.ownFixture { probe.close() }
            probe.grantExecutionTo(listOf(database.targetUser, database.decoyUser))
            val repeatProbe = PostgreSqlExecutionProbe.create()
            resources.ownFixture { repeatProbe.close() }
            repeatProbe.grantExecutionTo(listOf(database.targetUser, database.decoyUser))
            fun witnessSql(value: Int, executionProbe: PostgreSqlExecutionProbe) =
                "SELECT $value AS RESULT_VALUE, CAST(session_user AS text) AS LOGIN_ID, " +
                    "CAST(current_schema() AS text) AS SCHEMA_ID WHERE ${executionProbe.firstExecutionPredicate()}"
            val sql = witnessSql(731, probe)
            val repeatSql = witnessSql(732, repeatProbe)
            database.verifyIndependentControls()
            val mapper = if (host == Host.IDEA) "src/main/resources/mappers/FoundationProbeMapper.xml" else "FoundationProbeMapper.xml"
            Files.writeString(projectDir.resolve(mapper), """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.FoundationProbeMapper">
                  <select id="ping">
                    $sql
                  </select>
                  <select id="repeatPing">
                    $repeatSql
                  </select>
                </mapper>
            """.trimIndent())
            phases.mark("fixture_ready")
            phases.mark("starter_context_begin")
            val context = when (host) {
                Host.IDEA -> IdeaStarterFixture.starterContext("foundation-idea-diagnostic", projectDir)
                Host.DATAGRIP -> dataGripContext(input.archive, projectDir)
            }
            val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
            writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)
            check(archiveDigest(input.archive) == input.candidate.archiveSha256)
            phases.mark("launch_begin")
            val started = context.runIdeWithDriver()
            resources.ownProcess {
                phases.mark("close_begin")
                try {
                    started.closeIdeAndWait()
                    check(!started.process.isAlive) { "Host must shut down normally" }
                } finally {
                    if (started.process.isAlive) started.forceKill()
                }
                phases.mark("closed")
            }
            val observed = started.driver.withContext {
                phases.mark("driver_connected")
                waitFor("host plugins initialized", timeout = 2.minutes) { arePluginsInitialized() }
                if (host == Host.DATAGRIP) {
                    check(service(TrialStateServiceRemote::class).getTrialAvailable().getValue() != true)
                }
                waitForIndicators(5.minutes)
                val build = utility(FoundationApplicationInfo::class).getInstance().getBuild()
                val productCode = build.getProductCode()
                println("ZMYBATIS_FOUNDATION_HOST_OBSERVED expected=$host product_code=$productCode build=${build.asString()}")
                val actualHost = hostFromProductCode(productCode)
                check(actualHost == host) { "Expected host $host but observed $actualHost ($productCode)" }
                println("ZMYBATIS_FOUNDATION_HOST host=$actualHost build=${build.asString()} process=${started.process.id}")
                val plugin = utility(PluginIdRemote::class).getId("com.algorist.zMyBatis")
                val details = service(PluginDetailsServiceRemote::class)
                check(details.isLoaded(plugin))
                val version = checkNotNull(details.findDetails(plugin)?.getVersion())
                val actual = Candidate(version, archiveDigest(input.archive))
                check(actual == input.candidate)
                check(service(ZMyBatisSettingsRemote::class).getAutoFormatSql()) { "Fresh product settings unavailable" }
                phases.mark("host_ready")
                if (host == Host.IDEA) {
                    phases.mark("maven_begin")
                    requireMavenFixture(projectDir)
                    phases.mark("maven_ready")
                }
                actual
            }
            return StarterHostSession(host, observed, started, projectDir, mapper, sql, probe, repeatSql, repeatProbe, database, customer, bound, phases)
        }

        private fun dataGripContext(archive: Path, projectDir: Path): IDETestContext {
            // Reuse the existing strict reporting authority, not the IDEA activation flow.
            val strict = IdeaStarterFixture.strictCIServer()
            di = DI {
                extend(di)
                bindSingleton<CIServer>(overrides = true) { strict }
            }
            val release = requireNotNull(System.getProperty("zmybatis.ide.release"))
            return Starter.newContext("foundation-datagrip-diagnostic",
                TestCase(IdeInfo.DataGrip, LocalProjectInfo(projectDir)).useRelease(release)).apply {
                System.getenv("LICENSE_KEY")?.takeIf(String::isNotBlank)?.let { setLicense(it) }
                PluginConfigurator(this).installPluginFromPath(archive)
            }
        }

        private fun copyMavenFixture(projectDir: Path) {
            val sample = Path.of("samples/manual-release-validation").toAbsolutePath()
            Files.copy(sample.resolve("pom.xml"), projectDir.resolve("pom.xml"))
            val source = sample.resolve("src")
            Files.walk(source).use { paths ->
                paths.forEach { path ->
                    val dest = projectDir.resolve("src").resolve(source.relativize(path))
                    if (Files.isDirectory(path)) Files.createDirectories(dest) else Files.copy(path, dest)
                }
            }
        }

        private fun Driver.requireMavenFixture(projectDir: Path) {
            val pom = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder().parse(projectDir.resolve("pom.xml").toFile())
            val nodes = pom.getElementsByTagName("dependency")
            val dependency = (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }.single {
                it.getElementsByTagName("groupId").item(0).textContent == "org.mybatis" &&
                    it.getElementsByTagName("artifactId").item(0).textContent == "mybatis"
            }
            val version = dependency.getElementsByTagName("version").item(0).textContent.trim()
            fun attached() = getModules().any { module ->
                getOrderEntries(module).any { it.getPresentableName().contains("org.mybatis:mybatis:$version") }
            }
            val project = singleProject()
            fun resolved(): Boolean = withReadAction {
                val scope = utility(FoundationSearchScope::class).allScope(project)
                val facade = utility(FoundationJavaPsiFacade::class).getInstance(project)
                val annotation = facade.findClass("org.apache.ibatis.annotations.Select", scope)
                    ?.getContainingFile()?.getVirtualFile()?.getPath()
                val mapper = facade.findClass("fixture.ProductMapper", scope)
                    ?.getContainingFile()?.getVirtualFile()?.getPath()
                val customerMapper = facade.findClass("fixture.CustomerMapper", scope)
                    ?.getContainingFile()?.getVirtualFile()?.getPath()
                annotation?.contains("/mybatis-$version.jar!/") == true &&
                    mapper != null && Path.of(mapper).toAbsolutePath().normalize() ==
                    projectDir.resolve("src/main/java/fixture/ProductMapper.java").toAbsolutePath().normalize() &&
                    customerMapper != null && Path.of(customerMapper).toAbsolutePath().normalize() ==
                    projectDir.resolve("src/main/java/fixture/CustomerMapper.java").toAbsolutePath().normalize()
            }
            if (!attached() || !resolved()) importMavenProject()
            waitFor("actual Maven library and Java PSI ready", timeout = 5.minutes) { attached() && resolved() }
        }
    }
}
