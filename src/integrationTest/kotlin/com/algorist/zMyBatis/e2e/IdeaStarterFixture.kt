package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.arePluginsInitialized
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.isPluginLoaded
import com.intellij.driver.sdk.waitFor
import com.intellij.ide.starter.ci.CIServer
import com.intellij.ide.starter.ci.NoCIServer
import com.intellij.ide.starter.di.di
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.ide.starter.runner.startIdeWithoutProject
import com.intellij.ide.starter.ide.IDETestContext
import com.intellij.ide.starter.ide.DefaultIdeDistributionFactory
import com.intellij.ide.starter.ide.IdeInstaller
import com.intellij.ide.starter.ide.InstalledIde
import com.intellij.platform.testFramework.teamCity.TeamCityReporter.SyntheticTestKind
import com.intellij.platform.testFramework.teamCity.TeamCityReporter.TestMetadata
import com.intellij.tools.ide.starter.product.idea.ultimate.IdeaUltimate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.fail
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.Path as pathOf
import kotlin.time.Duration.Companion.minutes

/** One IDEA-only activation seed and strict error authority for both process ownership styles. */
internal object IdeaStarterFixture {
    private val IDE_RELEASE = requireNotNull(System.getProperty("zmybatis.ide.release")) { "Gradle must select the exact IDEA release" }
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
    fun strictCIServer(): CIServer =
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

    // Research-only: one disposable physical installation, fresh InstalledIde
    // and VMOptions per context. Never run against the Gradle cache itself.
    private fun releaseCase(projectDir: Path): TestCase<LocalProjectInfo> {
        val release = TestCase(IdeInfo.IdeaUltimate, LocalProjectInfo(projectDir)).useRelease(IDE_RELEASE)
        val raw = System.getenv("ZMYBATIS_RESEARCH_LOCAL_IDE") ?: return release
        val app = Path.of(raw).toRealPath()
        val isolated = Path.of(requireNotNull(System.getenv("RUNNER_TEMP")))
            .toRealPath().resolve("native-ide-research")
        check(app == isolated.resolve("ide") && app.parent == isolated)
        check(IDE_RELEASE == "2026.3.0.1")
        val expectedBuild = "263.7307.353"
        return release.copy(ideInfo = release.ideInfo.copy(getInstaller = {
            object : IdeInstaller {
                override fun install(ideInfo: IdeInfo): Pair<String, InstalledIde> {
                    val started = System.nanoTime()
                    check(ideInfo.productCode == "IU" && ideInfo.version == IDE_RELEASE)
                    check(Files.readString(app.resolve("build.txt")).trim() == "IU-$expectedBuild")
                    val ide = DefaultIdeDistributionFactory.installIDE(isolated, ideInfo.executableFileName)
                    check(ide.installationPath.toRealPath() == app)
                    check(ide.productCode == "IU" && ide.build == expectedBuild && !ide.isFromSources)
                    println("ZMYBATIS_E2E_LOCAL_DISTRIBUTION product=IU build=$expectedBuild elapsed_ms=${(System.nanoTime() - started) / 1_000_000}")
                    return expectedBuild to ide
                }
            }
        }))
    }

    fun starterContext(
        testName: String,
        projectDir: Path,
    ): IDETestContext {
        val context =
            Starter.newContext(
                testName,
                releaseCase(projectDir),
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
                releaseCase(sampleProject),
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

    fun Driver.assertLoadedZMyBatisCandidate() {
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

    fun copySampleProject(destination: Path): Path {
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
