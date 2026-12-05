package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.RemoteMouseButton
import com.intellij.driver.model.transport.Ref
import com.intellij.driver.sdk.arePluginsInitialized
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.isPluginLoaded
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.ui.Finder
import com.intellij.driver.sdk.ui.components.ComponentData
import com.intellij.driver.sdk.ui.components.UiComponent
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.databaseToolWindow
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.ultimate.dataSourcesAndDriversDialog
import com.intellij.driver.sdk.ui.components.elements.JListUiComponent
import com.intellij.driver.sdk.ui.components.elements.accessibleTable
import com.intellij.driver.sdk.ui.components.elements.actionButton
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
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.ci.CIServer
import com.intellij.ide.starter.ci.NoCIServer
import com.intellij.ide.starter.di.di
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.IDECommandLine
import com.intellij.ide.starter.runner.IDERunContext
import com.intellij.ide.starter.runner.Starter
import com.intellij.ide.starter.runner.openTestCaseProject
import com.intellij.ide.starter.runner.startIdeWithoutProject
import com.intellij.ide.starter.ide.IDETestContext
import com.intellij.platform.testFramework.teamCity.TeamCityReporter.SyntheticTestKind
import com.intellij.platform.testFramework.teamCity.TeamCityReporter.TestMetadata
import com.intellij.openapi.util.SystemInfo
import com.intellij.tools.ide.starter.product.idea.ultimate.IdeaUltimate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import org.postgresql.Driver as PostgreSqlDriver
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path as pathOf
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Remote("com.algorist.zMyBatis.settings.ZMyBatisSettings", plugin = "com.algorist.zMyBatis")
interface ZMyBatisSettingsRemote {
    fun getAutoFormatSql(): Boolean
    fun setAutoFormatSql(value: Boolean)
    fun setSqlPreview(value: Boolean)
}

// Test-only Driver proxies for the live datasource/schema model the shipping resolver reads.
// Module ownership verified in actual IU-263.7307.353, CI 47512337981 / job 145650730783.
// JVM signatures verified in CI 47509977198 / job 145643450992.
@Remote("com.intellij.database.psi.DbPsiFacade", plugin = "com.intellij.database/intellij.database")
interface FixtureDbPsiFacadeUtility {
    fun getInstance(project: Project): FixtureDbPsiFacade
}

@Remote("com.intellij.database.psi.DbPsiFacade", plugin = "com.intellij.database/intellij.database")
interface FixtureDbPsiFacade {
    fun getDataSources(): List<FixtureDbDataSource>
}

@Remote("com.intellij.database.psi.DbDataSource", plugin = "com.intellij.database/intellij.database")
interface FixtureDbDataSource {
    fun getName(): String
    fun getDelegateDataSource(): FixtureLocalDataSource?
}

@Remote("com.intellij.database.dataSource.LocalDataSource", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureLocalDataSource {
    fun getUniqueId(): String?
    fun setName(name: String)
    fun setDatabaseDriver(driver: FixtureDatabaseDriver)
    fun getDatabaseDriver(): FixtureDatabaseDriver
    fun setDriverClass(driverClass: String)
    fun setUrlSmart(url: String)
    fun setUsername(username: String)
    fun setAuthProviderId(authProviderId: String)
    fun setAutoSynchronize(enabled: Boolean)
    fun setWorkingDir(path: String)
}

// Test setup only. These are Database Tools' own objects, not mock datasources or
// methods added to the shipping plugin. The standard Driver API supports suspend
// calls (Invoker.runBlocking) from a non-EDT, no-lock context.
@Remote("com.intellij.database.dataSource.DatabaseDriverManager", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureDatabaseDriverManagerUtility {
    fun getInstance(): FixtureDatabaseDriverManager
}

@Remote("com.intellij.database.dataSource.DatabaseDriverManager", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureDatabaseDriverManager {
    fun getDriver(id: String): FixtureDatabaseDriver?
}

@Remote("com.intellij.database.dataSource.DatabaseDriver", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureDatabaseDriver {
    fun getId(): String
    fun getDriverClass(): String
}

@Remote("com.intellij.database.dataSource.LocalDataSourceManager", plugin = "com.intellij.database/intellij.database.connectivity.impl")
interface FixtureLocalDataSourceManagerUtility {
    fun getInstance(project: Project): FixtureLocalDataSourceManager
}

@Remote("com.intellij.database.dataSource.LocalDataSourceManager", plugin = "com.intellij.database/intellij.database.connectivity.impl")
interface FixtureLocalDataSourceManager {
    fun createEmpty(): FixtureLocalDataSource
    fun addDataSource(dataSource: FixtureLocalDataSource)
    fun fireDataSourceUpdated(dataSource: FixtureLocalDataSource)
}

@Remote("com.intellij.database.util.LoaderContext", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureLoaderContext

@Remote("com.intellij.database.util.LoaderContext", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixtureLoaderContextUtility {
    fun selectGeneralTask(project: Project, dataSource: FixtureLocalDataSource): FixtureLoaderContext
}

@Remote("com.intellij.database.util.DataSourceUtilKt", plugin = "com.intellij.database/intellij.database.connectivity")
interface FixtureDataSourceIntrospection {
    // The coroutine's result is not a product assertion; the live Das schema
    // and the downstream native query independently determine readiness.
    fun performAutoIntrospection(context: FixtureLoaderContext, force: Boolean): Ref?
}

@Remote("com.intellij.database.util.DasUtil", plugin = "com.intellij.database/intellij.database")
interface FixtureDasUtil {
    fun getSchemas(dataSource: FixtureDbDataSource): FixtureSchemaIterable
}

@Remote("com.intellij.util.containers.JBIterable")
interface FixtureSchemaIterable {
    fun toList(): List<FixtureDasNamespace>
}

@Remote("com.intellij.database.model.DasNamespace", plugin = "com.intellij.database/intellij.database")
interface FixtureDasNamespace {
    fun getName(): String
}

@Remote("javax.swing.text.JTextComponent")
interface JTextComponentRemote {
    fun getText(): String
    fun setText(value: String)
}

@Remote(
    "com.intellij.platform.trialPromotion.common.TrialStateService",
    plugin = "com.intellij/intellij.platform.trialPromotion.common",
)
interface TrialStateServiceRemote {
    fun getTrialAvailable(): TrialAvailabilityRemote
}

@Remote("kotlinx.coroutines.flow.StateFlow")
interface TrialAvailabilityRemote {
    fun getValue(): Boolean?
}

@Remote("com.intellij.openapi.extensions.PluginId")
interface PluginIdRemote {
    fun getId(idString: String): PluginIdRemote
}

@Remote("com.intellij.ide.plugins.PluginDetailsService")
interface PluginDetailsServiceRemote {
    fun isLoaded(pluginId: PluginIdRemote): Boolean
    fun findDetails(pluginId: PluginIdRemote): PluginDetailsRemote?
}

@Remote($$"com.intellij.ide.plugins.PluginDetailsService$PluginDetails")
interface PluginDetailsRemote {
    fun getVersion(): String?
}

private class JTextAreaUi(data: ComponentData) : UiComponent(data) {
    var text: String
        get() = driver.cast(component, JTextComponentRemote::class).getText()
        set(value) {
            driver.cast(component, JTextComponentRemote::class).setText(value)
        }
}

private fun Finder.textArea(): JTextAreaUi =
    x("//div[@class='JBTextArea']", JTextAreaUi::class.java)

private fun Finder.rawConfirmation(): UiComponent =
    x(
        "//div[@visible_text='I understand this value is inserted as raw SQL text']",
        UiComponent::class.java,
    )

class ZMyBatisStarterDriverE2ETest {

    private var testStartedAtNanos: Long = 0
    private var timingScenario = ""
    private var timingLaunch = 0

    // Relative monotonic boundary markers, not overlapping duration estimates.
    // IDs are checked-in method names and fixed phase literals, never UI/fixture data.
    private fun phaseBoundary(phase: String) {
        val elapsedMs = (System.nanoTime() - testStartedAtNanos) / 1_000_000
        println("ZMYBATIS_E2E_PHASE scenario=$timingScenario launch=$timingLaunch phase=$phase elapsed_ms=$elapsedMs")
    }

    private fun beginIdeLaunch() {
        timingLaunch++
        phaseBoundary("launch_begin")
    }

    @BeforeEach
    fun recordScenarioStart(testInfo: TestInfo) {
        testStartedAtNanos = System.nanoTime()
        timingScenario = testInfo.testMethod.orElseThrow().name
        timingLaunch = 0
        phaseBoundary("scenario_begin")
        println("ZMYBATIS_E2E_TEST_START name=${testInfo.displayName}")
    }

    @AfterEach
    fun recordScenarioEnd(testInfo: TestInfo) {
        phaseBoundary("scenario_end")
        val durationMs = (System.nanoTime() - testStartedAtNanos) / 1_000_000
        println("ZMYBATIS_E2E_TEST_END name=${testInfo.displayName} duration_ms=$durationMs")
    }

    companion object {
        private val IDE_RELEASE = requireNotNull(System.getProperty("zmybatis.ide.release")) { "Gradle must select the exact IDEA release" }
        private const val POSTGRES_E2E_DRIVER_ID = "zmybatis-postgresql-fixture"
        private const val POSTGRES_E2E_DRIVER_NAME = "zMyBatis PostgreSQL fixture"
        private const val POSTGRES_E2E_DATA_SOURCE_NAME = POSTGRES_E2E_DRIVER_NAME
        private const val EXECUTE_ACTION_TEXT = "Execute (zMyBatis)"
        private const val PARAMETER_DIALOG_TITLE = "Enter MyBatis Parameters"
        private val pluginArchive: Path = pathOf(
            System.getenv("ZMYBATIS_E2E_PLUGIN_ARCHIVE")
                ?.takeIf { it.isNotBlank() }
                ?: System.getProperty("path.to.build.plugin"),
        ).toAbsolutePath()
        private val expectedCandidateVersion: String =
            System.getenv("ZMYBATIS_E2E_CANDIDATE_VERSION")
                ?.takeIf { it.isNotBlank() }
                ?: pluginArchive.fileName.toString()
                    .takeIf { it.startsWith("zMyBatis-") && it.endsWith(".zip") }
                    ?.removePrefix("zMyBatis-")
                    ?.removeSuffix(".zip")
                ?: error("Unable to derive the zMyBatis E2E candidate version")
        private const val ZMYBATIS_PLUGIN_ID = "com.algorist.zMyBatis"
        private val sampleProject: Path = pathOf("src/integrationTest/testProject").toAbsolutePath()
        private val activationSeedLock = Any()

        @Volatile
        private var sharedActivationSeedConfigDir: Path? = null

        init {
            // Starter and the IDE run in separate processes. Make IDE-side exceptions/freezes fail
            // the JUnit process instead of allowing a false green.
            di = DI {
                extend(di)
                bindSingleton<CIServer>(overrides = true) { strictCIServer() }
            }
        }

        // Starter 263 adds TeamCity TestMetadata to the mandatory CIServer failure callback
        // alongside SyntheticTestKind. Keep this unstable API scoped to the test adapter;
        // production code and the rest of the E2E harness do not depend on that internal type.
        @Suppress("UnstableApiUsage")
        private fun strictCIServer(): CIServer =
            object : CIServer by NoCIServer {
                override fun reportTestFailure(
                    testName: String,
                    message: String,
                    details: String,
                    linkToLogs: String?,
                    kind: SyntheticTestKind,
                    generifyTestName: Boolean,
                    additionalMetadata: List<TestMetadata>,
                ) {
                    fail { "$testName fails: $message\n$details" }
                }
            }

    }

    @Test
    fun known262ThemeFailureIsStrictlyReportedOn263() {
        // The 262 platform-specific Islands Dark exemption is deliberately
        // removed with the 263 minimum. No IDE Logger.error may be ignored.
        val message = "Theme Islands Dark refers to unknown color scheme Islands Dark"
        val details = "java.lang.Throwable: platform theme initialization"
        val failure = org.junit.jupiter.api.Assertions.assertThrows(
            org.opentest4j.AssertionFailedError::class.java,
        ) {
            strictCIServer().reportTestFailure(
                testName = "legacy-platform-theme",
                message = message,
                details = details,
                linkToLogs = null,
                kind = SyntheticTestKind.IDE_EXCEPTION,
                generifyTestName = true,
                additionalMetadata = emptyList(),
            )
        }
        assertTrue(failure.message?.contains("legacy-platform-theme fails: $message") == true)
    }

    @Test
    fun packagedPluginLoadsAndProductionServiceIsCallable(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("service-project"))

        val context = starterContext("production-service", projectDir)
        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                // This is the shipping application service, reached over Driver JMX/RMI. No
                // test-only production hook participates in the assertion.
                assertTrue(service(ZMyBatisSettingsRemote::class).getAutoFormatSql())
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-zero-binding-postgresql-project"))
        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-zero-binding-postgresql", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(true)
                }

                phaseBoundary("datasource_begin")
                preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir)
                phaseBoundary("datasource_ready")

                openFile("Query.xml")
                ui.codeEditorForFile("Query.xml").clickOnPosition(2, 20)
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
                        "SELECT 7 AS RESULT_VALUE",
                        textArea().text.trim(),
                        "zero-binding preview must equal the exact SQL submitted to Database Tools",
                    )
                    button("Execute").click()
                }

                waitFor(
                    message = "PostgreSQL Database Tools result grid contains the zero-binding value",
                    timeout = 2.minutes,
                ) {
                    try {
                        ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.any { row ->
                            row.values.any { cell -> cell.trim() == "7" }
                        }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-postgresql-large-mapper-project"))
        val generatedMapperCount = writeLargeCrossDocumentMapperProject(projectDir)
        assertEquals(
            258,
            generatedMapperCount,
            "large-project regression fixture must keep its bounded mapper scale stable",
        )
        println(
            "ZMYBATIS_E2E_REAL_PROJECT_SCALE generated_mapper_xml_count=$generatedMapperCount " +
                "noise_mapper_count=256 cross_document_include=true",
        )

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-postgresql-large-mapper-persisted-target", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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
                    try {
                        ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.any { row ->
                            row.values.any { cell -> cell.trim() == "7007" }
                        }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                println(
                    "ZMYBATIS_E2E_REAL_PROJECT_SCALE phase=zero-binding-native-result " +
                        "elapsed_ms=${(System.nanoTime() - zeroStartedAt) / 1_000_000}",
                )
                ui.waitForNoOpenedDialogs()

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
                    try {
                        ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.any { row ->
                            row.values.any { cell -> cell.trim() == "42" }
                        }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                assertFalse(
                    ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                    "large-project bound execution must remain on the native Database Tools result path",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun editorPopupMenuPreservesMapperContextForZeroAndBoundExecution(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-editor-popup-context-project"))
        val zeroResult = 7301L
        val boundInput = 41L
        val boundDelta = 1L
        writeEditorPopupContextMapperProject(
            projectDir = projectDir,
            zeroResult = zeroResult,
            boundDelta = boundDelta,
        )

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-editor-popup-context", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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
                    nativeResultContains(zeroResult.toString()) ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("editor-popup zero-binding delivery")
                assertTrue(
                    nativeResultContains(zeroResult.toString()),
                    "editor popup zero-binding execution must land in the native Database Tools result",
                )
                ui.waitForNoOpenedDialogs()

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

                val expectedBoundResult = (boundInput + boundDelta).toString()
                waitFor(
                    message = "editor-popup bound native result or explicit zMyBatis refusal",
                    timeout = 2.minutes,
                ) {
                    nativeResultContains(expectedBoundResult) ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("editor-popup bound delivery")
                assertTrue(
                    nativeResultContains(expectedBoundResult),
                    "editor popup bound execution must land in the native Database Tools result",
                )
                assertFalse(
                    ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                    "editor popup bound execution must remain on the native Database Tools result path",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun restartedIdeReusesSameStarterConfigAndExactCandidateForPersistedExecution(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-restart-persisted-target-project"))
        val firstZeroResult = 7401L
        val reopenedZeroResult = 7402L
        val boundInput = 41L
        val boundDelta = 1L
        writeRestartLifecycleMapperProject(
            projectDir = projectDir,
            firstZeroResult = firstZeroResult,
            reopenedZeroResult = reopenedZeroResult,
            boundDelta = boundDelta,
        )

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-restart-persisted-target", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)
        val configDir = context.paths.configDir

        beginIdeLaunch()
        context
            .runIdeWithDriver(commandLine = ::openTestCaseProjectWithPersistentPasswordSafe)
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")
                assertLoadedZMyBatisCandidate()

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

                openFile("RestartLifecycleMapper.xml")
                invokeZMyBatisFromEditorPopup(
                    fileName = "RestartLifecycleMapper.xml",
                    statementMarker = "beforeRestart",
                )

                waitFor(
                    message = "restart lifecycle first-launch target chooser or explicit zMyBatis refusal",
                    timeout = 30.seconds,
                ) {
                    openZMyBatisExecutionFailureTitle() != null ||
                        ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) }
                }
                assertNoZMyBatisExecutionFailure("restart lifecycle first-launch invocation")
                assertTrue(
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) },
                    "first launch must select the exact datasource/schema target",
                )

                val dataSourceList = ui.popup().list()
                dataSourceList.clickItem(POSTGRES_E2E_DATA_SOURCE_NAME, fullMatch = false)
                dataSourceList.setFocus()
                dataSourceList.keyboard { right() }
                waitFor("restart lifecycle explicit public schema submenu", timeout = 3.minutes) {
                    ui.popups().list().last().hasText("public")
                }
                ui.popups().list().last().waitOneText("public").click()

                waitFor(
                    message = "restart lifecycle first-launch native result or explicit zMyBatis refusal",
                    timeout = 2.minutes,
                ) {
                    nativeResultContains(firstZeroResult.toString()) ||
                        databaseCredentialsPromptOpened() ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("restart lifecycle first-launch delivery")
                assertFalse(
                    databaseCredentialsPromptOpened(),
                    "trust-backed PostgreSQL fixture must not require interactive Database Tools credentials",
                )
                assertTrue(
                    nativeResultContains(firstZeroResult.toString()),
                    "first launch must complete through the native Database Tools result path",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")

        assertTrue(
            Files.isDirectory(configDir),
            "Starter config must survive the first clean IDE shutdown for the reopen proof",
        )
        assertEquals(
            configDir,
            context.paths.configDir,
            "the second launch must reuse the exact same Starter config directory",
        )
        assertRestartCredentialStorePersisted(configDir)

        beginIdeLaunch()
        context
            .runIdeWithDriver(commandLine = ::openTestCaseProjectWithPersistentPasswordSafe)
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")
                assertLoadedZMyBatisCandidate()

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                openFile("RestartLifecycleMapper.xml")
                invokeZMyBatisFromEditorPopup(
                    fileName = "RestartLifecycleMapper.xml",
                    statementMarker = "afterRestart",
                )

                waitFor(
                    message = "restart lifecycle reopened zero-binding result, unexpected chooser, or explicit refusal",
                    timeout = 2.minutes,
                ) {
                    nativeResultContains(reopenedZeroResult.toString()) ||
                        ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) } ||
                        databaseCredentialsPromptOpened() ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("restart lifecycle reopened zero-binding invocation")
                assertFalse(
                    databaseCredentialsPromptOpened(),
                    "reopened execution must not depend on session-only Database Tools credentials",
                )
                assertFalse(
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) },
                    "persisted target must survive close/reopen without asking for datasource/schema again",
                )
                assertTrue(
                    nativeResultContains(reopenedZeroResult.toString()),
                    "reopened zero-binding execution must produce a fresh native result",
                )
                ui.waitForNoOpenedDialogs()

                invokeZMyBatisFromEditorPopup(
                    fileName = "RestartLifecycleMapper.xml",
                    statementMarker = "boundValue",
                )

                waitFor(
                    message = "restart lifecycle reopened bound parameter dialog, unexpected chooser, or explicit refusal",
                    timeout = 90.seconds,
                ) {
                    ui.isDialogOpened("//div[@title='$PARAMETER_DIALOG_TITLE']") ||
                        ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) } ||
                        databaseCredentialsPromptOpened() ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("restart lifecycle reopened bound invocation")
                assertFalse(
                    databaseCredentialsPromptOpened(),
                    "reopened bound execution must not require interactive Database Tools credentials",
                )
                assertTrue(
                    ui.isDialogOpened("//div[@title='$PARAMETER_DIALOG_TITLE']"),
                    "reopened bound execution must reach parameter input on the persisted target",
                )
                assertFalse(
                    ui.popups().list().any { it.hasText(POSTGRES_E2E_DATA_SOURCE_NAME) },
                    "reopened bound execution must not silently switch or reselect the persisted target",
                )

                submitSingleParameterDialogValue(boundInput.toString())

                val expectedBoundResult = (boundInput + boundDelta).toString()
                waitFor(
                    message = "restart lifecycle reopened bound native result or explicit zMyBatis refusal",
                    timeout = 2.minutes,
                ) {
                    nativeResultContains(expectedBoundResult) ||
                        openZMyBatisExecutionFailureTitle() != null
                }
                assertNoZMyBatisExecutionFailure("restart lifecycle reopened bound delivery")
                assertTrue(
                    nativeResultContains(expectedBoundResult),
                    "reopened bound execution must land in the native Database Tools result path",
                )
                assertFalse(
                    ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                    "reopened bound execution must not regress to a zMyBatis-owned result modal",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredActionExecutesMultiBindingPlanThroughNativeResult(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-postgresql-prepared-project"))
        val mapper = """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.QueryMapper">
            <select id="ping">SELECT #{value,jdbcType=BIGINT}::BIGINT AS RESULT_VALUE, #{value,jdbcType=BIGINT}::BIGINT + 1 AS SECOND_VALUE</select>
            </mapper>
        """.trimIndent()
        Files.writeString(projectDir.resolve("PostgreSqlQuery.xml"), mapper)
        writeMapperInterface(projectDir, "long")

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-postgresql-prepared-multi-binding", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(true)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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
                    assertTrue(executableSql.contains("SELECT CAST('7' AS bigint)::BIGINT AS RESULT_VALUE"))
                    assertTrue(executableSql.contains("CAST('7' AS bigint)::BIGINT + 1 AS SECOND_VALUE"))
                    assertEquals(
                        2,
                        Regex("""#\d+ property=value""").findAll(preview).count(),
                        "materialized preview must retain both ordered binding metadata entries",
                    )
                    assertTrue(preview.contains("jdbcType=BIGINT"))
                    assertTrue(preview.contains("handler=org.apache.ibatis.type.LongTypeHandler"))
                    button("Execute").click()
                }

                waitFor(
                    message = "Database Tools native result grid contains both materialized multi-binding values",
                    timeout = 2.minutes,
                ) {
                    try {
                        val values = ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.flatMap { row -> row.values }.map { it.trim() }.toSet()
                        setOf("7", "8").all { it in values }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                assertFalse(
                    ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                    "bound registered execution must not open the retired zMyBatis result modal",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredActionExecutesBuiltInParameterTypeThroughNativeResult(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-postgresql-parameter-type-project"))
        val mapper = """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.QueryMapper">
            <select id="ping" parameterType="long">SELECT #{value,jdbcType=BIGINT}::BIGINT AS RESULT_VALUE</select>
            </mapper>
        """.trimIndent()
        Files.writeString(projectDir.resolve("PostgreSqlParameterTypeQuery.xml"), mapper)
        writeMapperInterface(projectDir, "long")

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-postgresql-parameter-type", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(true)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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
                        "SELECT CAST('41' AS bigint)::BIGINT AS RESULT_VALUE",
                        executableSql,
                        "built-in parameterType metadata must materialize the exact native SQL artifact",
                    )
                    assertTrue(preview.contains("#1 property=value"))
                    assertTrue(preview.contains("javaType=java.lang.Long"))
                    assertTrue(preview.contains("jdbcType=BIGINT"))
                    assertTrue(preview.contains("handler=org.apache.ibatis.type.LongTypeHandler"))
                    button("Execute").click()
                }

                waitFor(
                    message = "Database Tools native result grid contains parameterType-backed value",
                    timeout = 2.minutes,
                ) {
                    try {
                        ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.any { row ->
                            row.values.any { cell -> cell.trim() == "41" }
                        }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                assertFalse(
                    ui.isDialogOpened("//div[@title='zMyBatis: Query Result']"),
                    "parameterType-backed bound execution must not open the retired zMyBatis result modal",
                )
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredActionSelectsTargetDatabaseIdVariant(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-postgresql-database-id-project"))
        val mapper = """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.QueryMapper">
            <select id="ping" databaseId="PostgreSQL">SELECT 2620 AS RESULT_VALUE</select>
            <select id="ping">SELECT 2600 AS RESULT_VALUE</select>
            </mapper>
        """.trimIndent()
        Files.writeString(projectDir.resolve("PostgreSqlDatabaseIdQuery.xml"), mapper)

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-postgresql-database-id", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(true)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

                openFile("PostgreSqlDatabaseIdQuery.xml")
                ui.codeEditorForFile("PostgreSqlDatabaseIdQuery.xml").clickOnPosition(3, 20)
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
                        "SELECT 2620 AS RESULT_VALUE",
                        textArea().text.trim(),
                        "target-derived PostgreSQL databaseId variant must win over the default variant",
                    )
                    button("Execute").click()
                }

                waitFor(
                    message = "PostgreSQL Database Tools result grid contains databaseId-selected value",
                    timeout = 2.minutes,
                ) {
                    try {
                        val values = ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.flatMap { row -> row.values }.map { it.trim() }.toSet()
                        "2620" in values && "2600" !in values
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredMutationDeclarationForcesPreviewWhenSettingDisabled(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-postgresql-mutation-approval-project"))
        val mapper = """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.QueryMapper">
            <update id="ping">SELECT 0 AS RESULT_VALUE</update>
            </mapper>
        """.trimIndent()
        Files.writeString(projectDir.resolve("PostgreSqlMutationQuery.xml"), mapper)

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-postgresql-mutation-approval", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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
                        "SELECT 0 AS RESULT_VALUE",
                        textArea().text.trim(),
                        "mutation declaration must force final-plan approval when sqlPreview=false",
                    )
                    button("Cancel").click()
                }
                ui.waitForNoOpenedDialogs()

                val resultGridOpened = try {
                    ui.accessibleTable {
                        byType("com.intellij.database.run.ui.table.TableResultView")
                    }.content()
                    true
                } catch (_: com.intellij.driver.sdk.WaitForException) {
                    false
                }
                assertFalse(
                    resultGridOpened,
                    "cancelling mandatory mutation approval must not execute the declared mutation",
                )
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredProviderAnnotationFailsClosedWithExplicitNotice(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-provider-unsupported-project"))
        writeDirectJavaProviderMapper(projectDir)

        val context = starterContext("action-provider-unsupported", projectDir)
        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")

                openFile("JavaProviderMapper.java")
                ui.codeEditorForFile("JavaProviderMapper.java").clickOnPosition(7, 12)
                ideFrame {
                    invokeAction("zMyBatis.Execute", now = false)
                }

                ui.dialog(title = "zMyBatis: Provider Not Supported") {
                    button("OK").click()
                }
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    private fun assertNativePostgreSqlHistoryContainsAndExcludes(
        configDir: Path,
        requiredSql: String,
        forbiddenSql: String,
    ) {
        val historyRoot = configDir.resolve("consoles/.history")
        assertTrue(
            Files.isDirectory(historyRoot),
            "Database Tools native history root must exist after IDE close: $historyRoot",
        )
        val historyFiles = Files.walk(historyRoot).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList()
        }
        val historyContents = historyFiles.mapNotNull { file ->
            runCatching { Files.readString(file) }.getOrNull()
        }
        assertTrue(
            historyContents.any { requiredSql in it },
            "Database Tools native query history must persist the exact approved direct-Java raw SQL; " +
                "historyFiles=$historyFiles",
        )
        assertFalse(
            historyContents.any { forbiddenSql in it },
            "cancelled direct-Java raw SQL must not enter native Database Tools history; " +
                "historyFiles=$historyFiles",
        )
    }

    /**
     * #582: a configured datasource is a test precondition, not a UI workflow.
     * Reuse the existing locally pinned JDBC driver fixture (also used by the
     * working DataGrip E2E) and bind it through Database Tools' own manager.
     *
     * Reference: DDEV's automatic datasource configuration and introspection
     * (ddev/ddev-intellij-plugin b1badb9dc45f6710aa47605efa902bc9ee6950fb).
     * LocalDataSourceManager.addDataSource and the native driver/session path
     * are already exercised by NativePostgreSqlMaterializationRuntimeTest.
     * The Driver transport can invoke suspend methods; keep introspection
     * off the EDT and outside all locks. Do not write synthetic model XML.
     */
    private fun Driver.preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir: Path) = withContext {
        val project = singleProject()
        val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(project)
        val manager = utility(FixtureLocalDataSourceManagerUtility::class).getInstance(project)
        val configuredDriver = checkNotNull(
            utility(FixtureDatabaseDriverManagerUtility::class).getInstance().getDriver(POSTGRES_E2E_DRIVER_ID),
        ) {
            "Fixture JDBC profile must be loaded by Database Tools from the existing pinned local configuration"
        }
        check(configuredDriver.getId() == POSTGRES_E2E_DRIVER_ID)
        check(configuredDriver.getDriverClass() == "org.postgresql.Driver")
        println("ZMYBATIS_E2E_FIXTURE phase=driver_loaded")
        check(facade.getDataSources().none { it.getName() == POSTGRES_E2E_DATA_SOURCE_NAME }) {
            "Fresh isolated fixture must not already contain the named datasource"
        }

        val dataSource = withContext(OnDispatcher.EDT) {
            // DriverImpl carries the caller plugin ID into returned proxies.
            // Rebind the returned LocalDataSource from connectivity.impl to its
            // actual core.impl module before calling its methods.
            cast(manager.createEmpty(), FixtureLocalDataSource::class).apply {
                setName(POSTGRES_E2E_DATA_SOURCE_NAME)
                setDatabaseDriver(configuredDriver)
                check(getDatabaseDriver().getId() == POSTGRES_E2E_DRIVER_ID)
                setDriverClass("org.postgresql.Driver")
                setUrlSmart("jdbc:postgresql://127.0.0.1:5432/zmybatis?user=zmybatis")
                setUsername("zmybatis")
                // The disposable CI PostgreSQL listener is trust-authenticated.
                // Restart/password-safe scenarios stay on their separate credential path.
                setAuthProviderId("no-auth")
                setWorkingDir(projectDir.toAbsolutePath().toString())
                setAutoSynchronize(true)
                manager.addDataSource(this)
                manager.fireDataSourceUpdated(this)
            }
        }
        val fixtureId = checkNotNull(dataSource.getUniqueId()) { "Fixture datasource must have a stable UUID" }
        check(fixtureId.isNotBlank()) { "Fixture datasource UUID must not be blank" }

        fun matchingDataSources(): List<FixtureDbDataSource> = facade.getDataSources().filter {
            it.getName() == POSTGRES_E2E_DATA_SOURCE_NAME &&
                it.getDelegateDataSource()?.let { delegate ->
                    cast(delegate, FixtureLocalDataSource::class).getUniqueId() == fixtureId
                } == true
        }

        waitFor(
            message = "fixture: Database Tools registered the exact datasource",
            timeout = 30.seconds,
            getter = { matchingDataSources() },
            checker = { it.size == 1 },
        )
        println("ZMYBATIS_E2E_FIXTURE phase=datasource_loaded")

        // This is Database Tools' real initial-introspection lifecycle, not a
        // menu action whose completion only proves dispatch. Driver's default
        // dispatcher is not EDT; the outer session retains the remote references.
        val loader = utility(FixtureLoaderContextUtility::class).selectGeneralTask(project, dataSource)
        val syncResult = checkNotNull(
            utility(FixtureDataSourceIntrospection::class).performAutoIntrospection(loader, true),
        ) { "Database Tools introspection must return its SyncResult" }
        println("ZMYBATIS_E2E_FIXTURE phase=introspection_completed result=${syncResult.asString}")

        val schemas = waitFor(
            message = "fixture: live Database Tools model exposes one explicit public schema",
            timeout = 3.minutes,
            getter = {
                val sources = matchingDataSources()
                check(sources.size == 1) { "Fixture datasource identity changed during introspection" }
                utility(FixtureDasUtil::class).getSchemas(sources.single()).toList().map { it.getName() }
            },
            checker = { names -> names.count { it == "public" } == 1 },
        )
        assertEquals(1, schemas.count { it == "public" })
        println("ZMYBATIS_E2E_FIXTURE phase=explicit_schema_ready schema=public")

        // Verify real persisted driver binding and UUID as an independent readback,
        // not as a substitute for the live model and native execution assertions.
        invokeAction("SaveAll")
        waitFor(
            message = "fixture: Database Tools persisted the exact datasource and pinned driver reference",
            timeout = 30.seconds,
        ) {
            val file = projectDir.resolve(".idea/dataSources.xml")
            Files.isRegularFile(file) && readPostgreSqlDataSourceId(projectDir) == fixtureId
        }
        println("ZMYBATIS_E2E_FIXTURE phase=identity_persisted")
    }

    private fun Driver.createPostgreSqlDataSourceThroughDatabaseTools(projectDir: Path): String {
        ideFrame {
            invokeAction("ActivateDatabaseToolWindow", now = false)
            databaseToolWindow {
                actionButton {
                    and(byClass("ActionButton"), byAccessibleName("New"))
                }.performAction()
            }

            val addList = ui.popup().list()
            addList.waitOneText(
                "Data Source",
                message = "Database Tools New menu must expose Data Source",
                timeout = 30.seconds,
            ).click()
            // The pinned user driver is already visible in the datasource submenu.
            // The list model can expose offscreen/stale rows, so select a rendered
            // text point on exactly one showing, enabled list, without scrolling.
            val driverSelection = waitFor(
                message = "unique visible pinned PostgreSQL datasource driver",
                timeout = 30.seconds,
                getter = {
                    ui.xx(
                        "//div[@class='HeavyWeightWindow']//div[" +
                            "@javaclass='javax.swing.JList' or " +
                            "contains(@classhierarchy, 'javax.swing.JList ') or " +
                            "contains(@classhierarchy, ' javax.swing.JList ')]",
                        JListUiComponent::class.java,
                    ).list()
                        .filter { list -> list.component.isShowing() && list.isEnabled() }
                        .flatMap { list ->
                            list.getAllTexts()
                                .filter { it.text == POSTGRES_E2E_DRIVER_NAME }
                                .map { text -> list to text }
                        }
                },
                checker = { it.size == 1 },
            ).single()
            check(driverSelection.first.component.isShowing() && driverSelection.first.isEnabled()) {
                "Pinned PostgreSQL driver list must still be actionable before selection"
            }
            driverSelection.second.click()

            dataSourcesAndDriversDialog {
                textField(
                    "//div[contains(@visible_text, 'jdbc:postgresql:')]",
                ).text = "jdbc:postgresql://127.0.0.1:5432/zmybatis?user=zmybatis"

                textField(
                    "//div[@accessiblename='User:' and @class='JBTextField']",
                ).text = "zmybatis"
                textField(
                    "//div[@accessiblename='Password:' and @class='JBPasswordField']",
                ).text = "zmybatis"

                // Persist the configured datasource directly. Connectivity is proven by the
                // downstream packaged zMyBatis execution against native Database Tools results
                // and history, which is stronger product evidence than Database Tools' separate
                // asynchronous Test Connection UI lifecycle.
                okButton.click()
            }
        }
        waitFor("Data Sources and Drivers dialog is closed", timeout = 30.seconds) {
            !ui.isDialogOpened("//div[@title='Data Sources and Drivers']")
        }

        waitFor("Database Tools-created PostgreSQL datasource persisted", timeout = 30.seconds) {
            runCatching { readPostgreSqlDataSourceId(projectDir) }.isSuccess
        }
        val dataSourceId = readPostgreSqlDataSourceId(projectDir)

        ideFrame {
            invokeAction("ActivateDatabaseToolWindow", now = false)
            databaseToolWindow {
                waitFor("DatabaseView.Refresh is accepted", timeout = 30.seconds) {
                    runCatching {
                        driver.invokeAction(
                            "DatabaseView.Refresh",
                            now = false,
                            component = component,
                        )
                        true
                    }.getOrDefault(false)
                }
            }
        }
        return dataSourceId
    }

    private fun readPostgreSqlDataSourceId(projectDir: Path): String {
        val dataSourcesFile = projectDir.resolve(".idea/dataSources.xml")
        check(Files.isRegularFile(dataSourcesFile)) {
            "Database Tools must persist .idea/dataSources.xml before target binding"
        }

        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = Files.newInputStream(dataSourcesFile).use { input ->
            factory.newDocumentBuilder().parse(input)
        }
        val dataSources = document.getElementsByTagName("data-source")
        for (index in 0 until dataSources.length) {
            val attributes = dataSources.item(index).attributes
            if (attributes.getNamedItem("name")?.nodeValue == POSTGRES_E2E_DATA_SOURCE_NAME) {
                val dataSource = dataSources.item(index) as org.w3c.dom.Element
                val driverRefs = dataSource.getElementsByTagName("driver-ref")
                check(driverRefs.length == 1 &&
                    driverRefs.item(0).textContent.trim() == POSTGRES_E2E_DRIVER_ID
                ) {
                    "Database Tools-created PostgreSQL datasource must use the pinned fixture driver"
                }
                val uuid = attributes.getNamedItem("uuid")?.nodeValue
                check(!uuid.isNullOrBlank()) {
                    "Database Tools-created PostgreSQL datasource must have a stable UUID"
                }
                return uuid
            }
        }
        error("Database Tools-created PostgreSQL datasource '$POSTGRES_E2E_DATA_SOURCE_NAME' was not persisted")
    }

    @Test
    fun registeredRawInterpolationForcesPreviewWhenSettingDisabled(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-raw-confirmation-postgresql-project"))
        val rawToken = buildString {
            append(36.toChar())
            append("{value}")
        }
        Files.writeString(
            projectDir.resolve("Query.xml"),
            """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd"><mapper namespace="fixture.QueryMapper">
            <select id="ping">SELECT $rawToken AS RESULT_VALUE</select>
            </mapper>
            """.trimIndent(),
        )
        writeMapperInterface(projectDir, "java.lang.String")

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-raw-confirmation-postgresql", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")
                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

                openFile("Query.xml")
                ui.codeEditorForFile("Query.xml").clickOnPosition(2, 20)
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

                ui.dialog(title = "Enter MyBatis Parameters") {
                    textField().text = "7"
                    rawConfirmation().click()
                    button("OK").click()
                }

                ui.dialog(title = "zMyBatis — SQL Preview") {
                    val previewSql = textArea().text
                    assertTrue(
                        previewSql.contains("SELECT 7 AS RESULT_VALUE"),
                        "raw interpolation must force final-SQL preview even when sqlPreview=false, got: <$previewSql>",
                    )
                    button("Cancel").click()
                }
                ui.waitForNoOpenedDialogs()

                val resultGridOpened = try {
                    ui.accessibleTable {
                        byType("com.intellij.database.run.ui.table.TableResultView")
                    }.content()
                    true
                } catch (_: com.intellij.driver.sdk.WaitForException) {
                    false
                }
                assertFalse(
                    resultGridOpened,
                    "cancelling the mandatory raw-interpolation preview must not execute the query",
                )
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    @Test
    fun registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-java-raw-postgresql-project"))
        writeDirectJavaRawMapper(projectDir)

        val postgresJar = Path.of(PostgreSqlDriver::class.java.protectionDomain.codeSource.location.toURI())
        val context = starterContext("action-java-raw-postgresql", projectDir)
        writePostgreSqlDatabaseToolsDriverFixture(context.paths.configDir, postgresJar)

        val cancelledSql = "SELECT 45001 AS RESULT_VALUE"
        val executedSql = "SELECT 45002 AS RESULT_VALUE"

        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")
                service(ZMyBatisSettingsRemote::class).apply {
                    setAutoFormatSql(false)
                    setSqlPreview(false)
                }

                phaseBoundary("datasource_begin")
                createPostgreSqlDataSourceThroughDatabaseTools(projectDir)
                phaseBoundary("datasource_ready")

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

                val resultGridOpened = try {
                    ui.accessibleTable {
                        byType("com.intellij.database.run.ui.table.TableResultView")
                    }.content()
                    true
                } catch (_: com.intellij.driver.sdk.WaitForException) {
                    false
                }
                assertFalse(
                    resultGridOpened,
                    "cancelling direct Java raw approval must not execute the query",
                )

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

                waitFor(
                    message = "PostgreSQL Database Tools result grid contains the direct Java raw value",
                    timeout = 2.minutes,
                ) {
                    try {
                        ui.accessibleTable {
                            byType("com.intellij.database.run.ui.table.TableResultView")
                        }.content().values.any { row ->
                            row.values.any { cell -> cell.trim() == "45002" }
                        }
                    } catch (_: com.intellij.driver.sdk.WaitForException) {
                        false
                    }
                }
                ui.waitForNoOpenedDialogs()
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")

        assertNativePostgreSqlHistoryContainsAndExcludes(
            configDir = context.paths.configDir,
            requiredSql = executedSql,
            forbiddenSql = cancelledSql,
        )
    }

    @Test
    fun registeredActionReachesProductionFailClosedPath(@TempDir tempDir: Path) {
        val projectDir = copySampleProject(tempDir.resolve("action-project"))

        val context = starterContext("action-no-datasource", projectDir)
        beginIdeLaunch()
        context
            .runIdeWithDriver()
            .useDriverAndCloseIde {
                phaseBoundary("driver_connected")
                waitForIndicators(5.minutes)
                phaseBoundary("indicators_ready")
                openFile("Query.xml")

                ideFrame {
                    // openFile starts at the document origin. Move through the real editor action
                    // to the canonical mapper statement before invoking the context-gated plugin
                    // action, then prove the production no-datasource refusal is still reached.
                    invokeAction("EditorDown")
                    invokeAction("zMyBatis.Execute", now = false)
                    dialog(title = "zMyBatis: Execution Target Unavailable") {
                        button("OK").click()
                    }
                    waitForNoOpenedDialogs()
                }
                phaseBoundary("body_complete")
            }
        phaseBoundary("ide_closed")
    }

    private fun openTestCaseProjectWithPersistentPasswordSafe(
        runContext: IDERunContext,
    ): IDECommandLine {
        if (SystemInfo.isLinux) {
            // IntelliJ Starter's LocalIDEProcess intentionally rewrites security.xml to
            // MEMORY_ONLY immediately before every Linux launch. That policy is correct for
            // isolated one-process tests, but it makes a clean-process restart incapable of
            // distinguishing zMyBatis target persistence from a deliberately discarded
            // Database Tools credential. Override it at the later command-line boundary only
            // for the restart acceptance scenario.
            val securityFile = runContext.testContext.paths.configDir.resolve("options/security.xml")
            Files.createDirectories(securityFile.parent)
            Files.writeString(
                securityFile,
                """
                <application>
                  <component name="PasswordSafe">
                    <option name="PROVIDER" value="KEEPASS" />
                  </component>
                </application>
                """.trimIndent(),
            )
        }
        return openTestCaseProject(runContext)
    }

    private fun assertRestartCredentialStorePersisted(configDir: Path) {
        if (!SystemInfo.isLinux) return

        assertTrue(
            Files.isRegularFile(configDir.resolve("c.kdbx")),
            "restart acceptance must persist Database Tools credentials in the Starter config KeePass store",
        )
        assertTrue(
            Files.isRegularFile(configDir.resolve("c.pwd")),
            "restart acceptance must persist the KeePass main-key file beside the credential database",
        )
    }

    private fun starterContext(
        testName: String,
        projectDir: Path,
    ): IDETestContext {
        val context =
            Starter.newContext(
                testName,
                TestCase(IdeInfo.IdeaUltimate, LocalProjectInfo(projectDir)).useRelease(IDE_RELEASE),
            ).apply {
                System.getenv("LICENSE_KEY")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { setLicense(it) }
                PluginConfigurator(this).installPluginFromPath(pluginArchive)
            }

        val restoreStartedAtNanos = System.nanoTime()
        val seedKey = activationSeedConfigDir().resolve("idea.key")
        Files.createDirectories(context.paths.configDir)
        Files.copy(
            seedKey,
            context.paths.configDir.resolve("idea.key"),
            StandardCopyOption.REPLACE_EXISTING,
        )
        assertTrue(
            Files.isRegularFile(context.paths.configDir.resolve("idea.key")),
            "activation seed must materialize an independent licensed scenario config",
        )
        val restoreDurationMs = (System.nanoTime() - restoreStartedAtNanos) / 1_000_000
        println(
            "ZMYBATIS_E2E_ACTIVATION_RESTORE test=$testName duration_ms=$restoreDurationMs",
        )
        return context
    }

    private fun activationSeedConfigDir(): Path {
        sharedActivationSeedConfigDir?.let { return it }
        return synchronized(activationSeedLock) {
            sharedActivationSeedConfigDir
                ?: createActivationSeedConfig().also { sharedActivationSeedConfigDir = it }
        }
    }

    private fun createActivationSeedConfig(): Path {
        val seedContext =
            Starter.newContext(
                "activation-seed",
                TestCase(IdeInfo.IdeaUltimate, LocalProjectInfo(sampleProject)).useRelease(IDE_RELEASE),
            ).apply {
                System.getenv("LICENSE_KEY")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { setLicense(it) }
                PluginConfigurator(this).installPluginFromPath(pluginArchive)
            }

        val seedStartedAtNanos = System.nanoTime()
        activateBeforeOpeningProject(seedContext)
        val regularFiles =
            Files.walk(seedContext.paths.configDir).use { paths ->
                paths.filter { Files.isRegularFile(it) }.count()
            }
        val seedDurationMs = (System.nanoTime() - seedStartedAtNanos) / 1_000_000
        println(
            "ZMYBATIS_E2E_ACTIVATION_SEED_READY duration_ms=$seedDurationMs files=$regularFiles",
        )
        return seedContext.paths.configDir
    }

    private fun activateBeforeOpeningProject(context: IDETestContext) {
        val activationStartedAtNanos = System.nanoTime()
        // Keep the normal license/trial flow, but complete it before project-tree reads begin.
        // On 2026.2.3 activation dynamically reloads schemes; overlapping project startup races them.
        context.runIdeWithDriver(commandLine = ::startIdeWithoutProject, launchName = "activation")
            .useDriverAndCloseIde {
                waitFor("application plugins initialized", timeout = 2.minutes) { arePluginsInitialized() }
                if (!isPluginLoaded("com.intellij.modules.ultimate")) {
                    waitFor("native trial action available", timeout = 2.minutes) {
                        service(TrialStateServiceRemote::class).getTrialAvailable().getValue() == true
                    }
                    // The release's native action starts its normal trial without a project.
                    // Register opens subscription management, which has no trial tab in 2026.2.3.
                    invokeAction("StartTrial", now = false)
                }
                waitFor("Ultimate activation complete before project startup", timeout = 2.minutes) {
                    isPluginLoaded("com.intellij.modules.ultimate") && arePluginsInitialized()
                }
            }
        assertTrue(
            Files.isRegularFile(context.paths.configDir.resolve("idea.key")),
            "activation must persist its state before the project run",
        )
        val durationMs = (System.nanoTime() - activationStartedAtNanos) / 1_000_000
        println(
            "ZMYBATIS_E2E_ACTIVATION config=${context.paths.configDir.fileName} duration_ms=$durationMs",
        )
    }

    private fun Driver.assertLoadedZMyBatisCandidate() {
        val pluginId = utility(PluginIdRemote::class).getId(ZMYBATIS_PLUGIN_ID)
        val detailsService = service(PluginDetailsServiceRemote::class)
        assertTrue(
            detailsService.isLoaded(pluginId),
            "zMyBatis candidate must be loaded in the current IDE process",
        )
        val details = detailsService.findDetails(pluginId)
        assertTrue(
            details != null,
            "PluginDetailsService must resolve the loaded zMyBatis candidate",
        )
        assertEquals(
            expectedCandidateVersion,
            details?.getVersion(),
            "the current IDE process must load the exact validation candidate version",
        )
    }

    private fun Driver.databaseCredentialsPromptOpened(): Boolean =
        ui.isDialogOpened(
            "//div[contains(@title, 'Connecting to') and .//div[@visible_text='Please provide database credentials.']]",
        )

    private fun Driver.invokeZMyBatisFromEditorPopup(
        fileName: String,
        statementMarker: String,
    ) {
        val editor = ui.codeEditorForFile(fileName)
        editor.clickOn(statementMarker)
        editor.clickOn(statementMarker, RemoteMouseButton.RIGHT)

        val menu = ui.popupMenu()
        val actionItem = menu.findMenuItemByText(EXECUTE_ACTION_TEXT)
        assertEquals(
            EXECUTE_ACTION_TEXT,
            actionItem.getText(),
            "real editor context menu must expose the registered zMyBatis action",
        )
        actionItem.click()

        waitFor("real editor context menu closes after zMyBatis action click", timeout = 10.seconds) {
            ui.popups().list().none { it.hasText(EXECUTE_ACTION_TEXT) }
        }
    }

    private fun Driver.nativeResultContains(expectedValue: String): Boolean =
        try {
            ui.accessibleTable {
                byType("com.intellij.database.run.ui.table.TableResultView")
            }.content().values.any { row ->
                row.values.any { cell -> cell.trim() == expectedValue }
            }
        } catch (_: com.intellij.driver.sdk.WaitForException) {
            false
        }

    private fun Driver.openZMyBatisExecutionFailureTitle(): String? =
        listOf(
            "zMyBatis: Execution Context Unavailable",
            "zMyBatis: Mapper Source Resolution Interrupted",
            "zMyBatis: Mapper Source Not Executable",
            "zMyBatis: Execution Target Unavailable",
            "zMyBatis: Database Console Unavailable",
            "zMyBatis: Database Console Selection Unavailable",
            "zMyBatis: Execution Refused",
        ).firstOrNull { title ->
            ui.isDialogOpened("//div[@title='$title']")
        }

    private fun Driver.assertNoZMyBatisExecutionFailure(stage: String) {
        val failureTitle = openZMyBatisExecutionFailureTitle()
        assertTrue(
            failureTitle == null,
            "$stage must not stop at an explicit zMyBatis refusal; got: $failureTitle",
        )
    }

    /**
     * Submit the single required parameter through the visible dialog exactly as a user would.
     *
     * Do not mutate JTextComponent state through Remote Driver JMX here. Build #2027 proved that
     * a modal text set/get call can remain blocked until Starter's whole-IDE timeout even while
     * the dialog itself stays healthy and responsive. Robot keyboard input keeps this acceptance
     * path on the user-visible UI surface and lets missing/invalid dialogs fail at the normal
     * component lookup boundary instead of hanging the IDE process.
     */
    private fun Driver.submitSingleParameterDialogValue(value: String) {
        ui.dialog(title = PARAMETER_DIALOG_TITLE) {
            val field = textField()
            field.click()
            field.keyboard {
                typeText(value)
            }
            button("OK").click()
        }
    }

    private fun Driver.submitRawParameterDialogValue(value: String) {
        ui.dialog(title = PARAMETER_DIALOG_TITLE) {
            val field = textField()
            field.click()
            field.keyboard {
                typeText(value)
            }
            rawConfirmation().click()
            button("OK").click()
        }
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

    private fun writeDirectJavaRawMapper(projectDir: Path) {
        // The Starter sample is intentionally build-tool-free. Minimal source stubs give Java PSI
        // resolvable MyBatis annotation FQNs; real MyBatis 3.6.0 annotation resolution is already
        // covered by JavaAnnotationSourceCaptureAdapterProjectFixtureTest.
        val annotationDir = Files.createDirectories(
            projectDir.resolve("org/apache/ibatis/annotations"),
        )
        Files.writeString(
            annotationDir.resolve("Select.java"),
            """
            package org.apache.ibatis.annotations;

            public @interface Select {
                String[] value();
                String databaseId() default "";
                boolean affectData() default false;
            }
            """.trimIndent(),
        )
        Files.writeString(
            annotationDir.resolve("Param.java"),
            """
            package org.apache.ibatis.annotations;

            public @interface Param {
                String value();
            }
            """.trimIndent(),
        )

        val rawToken = buildString {
            append(36.toChar())
            append("{value}")
        }
        Files.writeString(
            projectDir.resolve("JavaRawQueryMapper.java"),
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;
            import org.apache.ibatis.annotations.Select;

            public interface JavaRawQueryMapper {
                @Select(value = "SELECT $rawToken AS RESULT_VALUE")
                Object ping(@Param(value = "value") String value);
            }
            """.trimIndent(),
        )
    }

    private fun writeRestartLifecycleMapperProject(
        projectDir: Path,
        firstZeroResult: Long,
        reopenedZeroResult: Long,
        boundDelta: Long,
    ) {
        Files.writeString(
            projectDir.resolve("RestartLifecycleMapper.xml"),
            """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.RestartLifecycleMapper">
            <select id="beforeRestart">SELECT $firstZeroResult AS RESULT_VALUE</select>
            <select id="afterRestart">SELECT $reopenedZeroResult AS RESULT_VALUE</select>
            <select id="boundValue">SELECT #{value,jdbcType=BIGINT}::BIGINT + $boundDelta AS RESULT_VALUE</select>
            </mapper>
            """.trimIndent(),
        )

        val packageDir = Files.createDirectories(projectDir.resolve("fixture"))
        Files.writeString(
            packageDir.resolve("RestartLifecycleMapper.java"),
            """
            package fixture;

            public interface RestartLifecycleMapper {
                Object beforeRestart();
                Object afterRestart();
                Object boundValue(long value);
            }
            """.trimIndent(),
        )
    }

    private fun writeEditorPopupContextMapperProject(
        projectDir: Path,
        zeroResult: Long,
        boundDelta: Long,
    ) {
        Files.writeString(
            projectDir.resolve("EditorPopupMapper.xml"),
            """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.EditorPopupMapper">
            <select id="zeroBinding">SELECT $zeroResult AS RESULT_VALUE</select>
            <select id="boundValue">SELECT #{value,jdbcType=BIGINT}::BIGINT + $boundDelta AS RESULT_VALUE</select>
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

    private fun writeLargeCrossDocumentMapperProject(projectDir: Path): Int {
        Files.writeString(
            projectDir.resolve("LargeProjectMapper.xml"),
            """
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="fixture.LargeProjectMapper">
            <select id="zeroBinding">SELECT <include refid="fixture.SharedFragments.zeroValue"/> AS RESULT_VALUE</select>
            <select id="boundValue">SELECT #{value,jdbcType=BIGINT}::BIGINT + <include refid="fixture.SharedFragments.boundDelta"/> AS RESULT_VALUE</select>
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

    private fun writeMapperInterface(
        projectDir: Path,
        parameterType: String,
    ) {
        val packageDir = Files.createDirectories(projectDir.resolve("fixture"))
        Files.writeString(
            packageDir.resolve("QueryMapper.java"),
            """
            package fixture;

            public interface QueryMapper {
                Object ping($parameterType value);
            }
            """.trimIndent(),
        )
    }

    private fun writePostgreSqlDatabaseToolsDriverFixture(configDir: Path, postgresJar: Path) {
        val driverDir = Files.createDirectories(configDir.resolve("jdbc-drivers"))
        val driverJar = driverDir.resolve(postgresJar.fileName)
        Files.copy(postgresJar, driverJar, StandardCopyOption.REPLACE_EXISTING)

        val optionsDir = Files.createDirectories(configDir.resolve("options"))
        Files.writeString(
            optionsDir.resolve("databaseDrivers.xml"),
            """
            <application>
              <component name="LocalDatabaseDriverManager" version="201">
                <driver
                    id="$POSTGRES_E2E_DRIVER_ID"
                    name="$POSTGRES_E2E_DRIVER_NAME"
                    dialect="PostgreSQL"
                    driver-class="org.postgresql.Driver"
                    icon="AllIcons.Providers.Postgresql">
                  <artifact use="false" />
                  <option name="auto-sync" value="true" />
                  <option name="schema-control" value="AUTOMATIC" />
                  <library>
                    <url>${driverJar.toUri().toASCIIString()}</url>
                  </library>
                </driver>
              </component>
            </application>
            """.trimIndent(),
        )
    }

    private fun copySampleProject(destination: Path): Path {
        require(Files.isDirectory(sampleProject)) { "Missing versioned E2E sample project: $sampleProject" }

        Files.walk(sampleProject).use { paths ->
            paths.forEach { source ->
                val relative = sampleProject.relativize(source)
                val target = destination.resolve(relative.toString())
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    target.parent?.let(Files::createDirectories)
                    Files.copy(source, target)
                }
            }
        }
        return destination
    }
}
