package com.algorist.zMyBatis

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyBatisActionUpdateBoundaryTest {

    @Test
    fun `update delegates only to local context classifier`() {
        val action = source("src/main/kotlin/com/algorist/zMyBatis/MyBatisExecuteAction.kt")
        val start = action.indexOf("override fun update(e: AnActionEvent)")
        val end = action.indexOf("override fun actionPerformed(e: AnActionEvent)", start)
        assertTrue("update method must exist", start >= 0)
        assertTrue("update method boundary must exist", end > start)

        val update = action.substring(start, end)

        assertTrue(update.contains("MyBatisContextAnalyzer.analyze(e)"))
        assertTrue(update.contains("ContextType.NONE"))
        listOf(
            "extractSqlContent",
            "resolveParameters",
            "DbPsiFacade",
            "DasUtil.getSchemas",
            "ExecutionTargetDescriptorStore",
            "DatabaseToolsConsoleAdapter",
            "ConsoleCacheService",
            "MyBatisEvaluator",
            "LeapActionContextAdmissionCoordinator",
        ).forEach { forbidden ->
            assertFalse("update must remain bounded and side-effect free: $forbidden", update.contains(forbidden))
        }
    }

    @Test
    fun `execution delegates only to Leap admission and has no legacy route`() {
        val action = source("src/main/kotlin/com/algorist/zMyBatis/MyBatisExecuteAction.kt")
        val actionStart = action.indexOf("override fun actionPerformed(e: AnActionEvent)")
        val actionEnd = action.indexOf("private object LeapActionFailurePresenter", actionStart)

        assertTrue(actionStart >= 0 && actionEnd > actionStart)

        val admission = action.substring(actionStart, actionEnd)

        assertTrue(admission.contains("LeapActionContextAdmissionCoordinator(project).execute"))
        assertTrue(admission.contains("onCancelled = { LOG.info(\"zMyBatis: execution cancelled by user\") }"))
        assertFalse(admission.contains("ContextType.NONE -> return"))
        assertTrue(admission.contains("LeapActionFailurePresenter.presentContextUnavailable(project)"))
        listOf(
            "MyBatisExecuteProxyAction",
            "MyBatisEvaluator",
            "ParameterExtractor",
            "StoredExecutionTargetBridge",
            "runMyBatisQuery",
            "DatabaseToolsConsoleAdapter",
        ).forEach { forbidden ->
            assertFalse("shipping action must not route through legacy authority: $forbidden", admission.contains(forbidden))
        }
    }

    @Test
    fun `invocation refusal diagnostic exposes only typed metadata`() {
        val action = source("src/main/kotlin/com/algorist/zMyBatis/MyBatisExecuteAction.kt")
        val diagnosticStart = action.indexOf("fun leapActionFailureDiagnosticCode(")
        val presenterStart = action.indexOf("private object LeapActionFailurePresenter", diagnosticStart)

        assertTrue(diagnosticStart >= 0 && presenterStart > diagnosticStart)

        val diagnostic = action.substring(diagnosticStart, presenterStart)
        listOf(
            "source-selection-cancelled",
            "project-xml-expansion-cancelled",
            "candidate-preparation-cancelled",
            "candidate-preparation-task-failed:",
            "input-contract-blocked:",
            "missing-persisted-target",
            "persisted-target-changed",
            "delivery-failed:",
            "preparation-failed:",
            "plan-failed:",
            "console-acquisition-failed:",
            "native-execution-failed:",
        ).forEach { code ->
            assertTrue("typed diagnostic code must remain observable: $code", diagnostic.contains(code))
        }

        assertTrue(
            "preparation failure diagnostic must expose stable kind metadata",
            diagnostic.contains("failure.failure.kind.name.lowercase().replace('_', '-')"),
        )
        assertTrue(
            "preparation failure diagnostic must expose stable problem code",
            diagnostic.contains("failure.failure.code"),
        )

        listOf(
            "executionSql",
            "inputEnvironment",
            "sourceFileId",
            "dataSourceDisplayName",
            "bindingProperty",
            "diagnosticType",
            ".message",
        ).forEach { forbidden ->
            assertFalse(
                "refusal diagnostic must not expose source/input/target payload: $forbidden",
                diagnostic.contains(forbidden),
            )
        }

        assertTrue(action.contains("\"zMyBatis: execution refused \""))
        assertTrue(action.contains("stage=context-unavailable"))
        assertTrue(action.contains("LeapActionFailurePresenter.present(project, failure)"))
        assertTrue(action.contains("title = \"zMyBatis: Execution Context Unavailable\""))
        assertTrue(action.contains("title = \"zMyBatis: Mapper Source Resolution Interrupted\""))
        assertTrue(action.contains("title = \"zMyBatis: Execution Preparation Interrupted\""))
        assertTrue(action.contains("title = \"zMyBatis: Execution Refused\""))
        assertTrue(action.contains("title = \"zMyBatis: Database Console Unavailable\""))
        assertTrue(action.contains("title = \"zMyBatis: Database Console Selection Unavailable\""))
        assertTrue(action.contains("DatabaseToolsConsoleAcquisitionFailure.ConsoleCreationFailed"))
        assertTrue(action.contains("DatabaseToolsConsoleAcquisitionFailure.ConsoleSelectionUnavailable"))
    }

    @Test
    fun `java update classification is optional and fails closed while indexes are unavailable`() {
        val analyzer = source("src/main/kotlin/com/algorist/zMyBatis/MyBatisContextAnalyzer.kt")
        val javaCapability = source(
            "src/main/kotlin/com/algorist/zMyBatis/host/IntellijJavaPsiCapability.kt",
        )

        assertTrue(analyzer.contains("JavaPsiCapabilities.current()"))
        assertFalse(analyzer.contains("PsiJavaFile"))
        assertFalse(analyzer.contains("PsiMethod"))
        assertTrue(javaCapability.contains("DumbService.isDumb(project)"))
        assertTrue(javaCapability.contains("catch (_: IndexNotReadyException)"))
        assertTrue(analyzer.contains("project.isDisposed"))
        assertTrue(analyzer.contains("!psiFile.isValid"))
    }

    private fun source(relativePath: String): String =
        Files.readString(repositoryRoot().resolve(relativePath))

    private fun repositoryRoot(): Path {
        var current = Path.of("").toAbsolutePath().normalize()
        while (true) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
                return current
            }
            current = current.parent ?: error("Repository root not found")
        }
    }
}
