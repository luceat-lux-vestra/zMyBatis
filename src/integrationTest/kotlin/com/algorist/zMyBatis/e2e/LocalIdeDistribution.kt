package com.algorist.zMyBatis.e2e

import com.intellij.ide.starter.ide.DefaultIdeDistributionFactory
import com.intellij.ide.starter.ide.IdeInstaller
import com.intellij.ide.starter.ide.InstalledIde
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.project.LocalProjectInfo
import java.nio.file.Files
import java.nio.file.Path

/** CI-only read-only distribution reuse. Starter still owns every mutable scenario context. */
internal object LocalIdeDistribution {
    fun releaseCase(
        release: TestCase<LocalProjectInfo>,
        product: String,
        version: String,
    ): TestCase<LocalProjectInfo> {
        val raw = System.getenv("ZMYBATIS_E2E_LOCAL_IDE") ?: return release
        val isolated = Path.of(requireNotNull(System.getenv("RUNNER_TEMP")))
            .toRealPath().resolve("native-ide-distribution")
        val app = Path.of(raw).toRealPath()
        check(app == isolated.resolve("ide") && app.parent == isolated)
        val expectedBuild = requireNotNull(System.getenv("ZMYBATIS_E2E_LOCAL_IDE_BUILD"))
        check(expectedBuild.matches(Regex("[0-9]+(?:\\.[0-9]+)+")))
        check(System.getenv("ZMYBATIS_E2E_LOCAL_IDE_RELEASE") == version)
        check(System.getenv("ZMYBATIS_E2E_LOCAL_IDE_PRODUCT") == product)
        return release.copy(ideInfo = release.ideInfo.copy(getInstaller = {
            object : IdeInstaller {
                override fun install(ideInfo: IdeInfo): Pair<String, InstalledIde> {
                    val started = System.nanoTime()
                    check(ideInfo.productCode == product && ideInfo.version == version)
                    check(Files.readString(app.resolve("build.txt")).trim() == "$product-$expectedBuild")
                    val ide = DefaultIdeDistributionFactory.installIDE(isolated, ideInfo.executableFileName)
                    check(ide.installationPath.toRealPath() == app)
                    check(ide.productCode == product && ide.build == expectedBuild && !ide.isFromSources)
                    println("ZMYBATIS_E2E_LOCAL_DISTRIBUTION product=$product build=$expectedBuild elapsed_ms=${(System.nanoTime() - started) / 1_000_000}")
                    return expectedBuild to ide
                }
            }
        }))
    }
}
