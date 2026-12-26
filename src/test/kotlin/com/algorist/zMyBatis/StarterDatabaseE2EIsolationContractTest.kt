package com.algorist.zMyBatis

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StarterDatabaseE2EIsolationContractTest {

    @Test
    fun `PostgreSQL process fixture remains integration-test-only and production artifact stays unchanged`() {
        val build = source("build.gradle.kts")
        val catalog = source("gradle/libs.versions.toml")
        val declarations = build.lineSequence().map(String::trim).toList()
        val moduleBuilds = listOf(
            source("core/build.gradle.kts"),
            source("mybatis-sandbox-agent/build.gradle.kts"),
            source("mybatis-engine/build.gradle.kts"),
        )

        assertTrue(
            "pgJDBC must retain its canonical module identity and a catalog-owned version",
            catalog.lineSequence().count { line ->
                line.trim() == "postgresDriver = { group = \"org.postgresql\", name = \"postgresql\", version.ref = \"postgresql\" }"
            } == 1,
        )
        assertTrue(
            "pgJDBC must have a single catalog alias, not a second declaration that can drift",
            catalog.lineSequence().count { line ->
                line.contains("group = \"org.postgresql\"") && line.contains("name = \"postgresql\"")
            } == 1,
        )
        assertFalse(
            "retired H2 process harness must not remain on the integration-test graph",
            build.contains("com.h2database:h2") || catalog.contains("com.h2database"),
        )
        assertTrue(
            "pgJDBC may only be declared on the two maintained fixture configurations; its third reference is verification metadata",
            declarations.filter { it.contains("libs.postgresDriver") }.sorted() == listOf(
                "add(postgresMaterializationDriverClasspath.name, libs.postgresDriver)",
                "integrationTestImplementation(libs.postgresDriver)",
                "val expectedPostgresDriver = libs.postgresDriver.get()",
            ).sorted(),
        )
        assertFalse(
            "pgJDBC must never be separately declared in the plugin or its production modules",
            (listOf(build) + moduleBuilds).any { it.contains("org.postgresql:postgresql") } ||
                moduleBuilds.any { it.contains("libs.postgresDriver") },
        )
        assertTrue(
            "native materialization must select the exact resolved catalog module and version",
            build.contains("component is ModuleComponentIdentifier") &&
                build.contains("component.group == expectedPostgresDriver.module.group") &&
                build.contains("component.module == expectedPostgresDriver.module.name") &&
                build.contains("component.version == expectedPostgresDriver.versionConstraint.requiredVersion") &&
                build.contains(".file.absolutePath"),
        )
        assertTrue(
            "the real Starter runtime graph must also verify the catalog driver",
            build.contains("val starterSecurityModules = starterSecurityConstraints.map { it.first } + listOf(\n    expectedPostgresDriver,"),
        )
    }

    @Test
    fun `IDEA process artifact identity must derive the configured host release`() {
        val workflow = source(".github/workflows/e2e.yml")

        assertTrue(
            "IDEA E2E identity must record the configured host release",
            workflow.contains("echo \"ide_release=\$ide_release\""),
        )
        assertFalse(
            "IDEA E2E identity must not regress to the retired 2026.2.3 release label",
            workflow.contains("echo \"ide_release=2026.2.3\""),
        )
        assertTrue(workflow.contains("echo \"idea_lane=\$IDEA_LANE\""))
        assertTrue(workflow.contains("name: e2e-artifact-identity-\${{ matrix.lane }}"))
    }

    @Test
    fun `IDEA parameter input stays on the user visible Robot surface`() {
        val e2e = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisStarterDriverE2ETest.kt",
        ) + "\n" + source("src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisSharedPostgreSqlE2ETest.kt")
        val helperStart = e2e.indexOf(
            "internal fun Driver.submitSingleParameterDialogValue",
        )
        val helperEnd = e2e.indexOf("internal fun writeDirectJavaRawMapper", helperStart)
        assertTrue("Robot parameter submission helper must exist", helperStart >= 0 && helperEnd > helperStart)

        val helper = e2e.substring(helperStart, helperEnd)
        assertTrue(
            "parameter input helper must retain explicit Driver receiver authority",
            helper.contains("internal fun Driver.submitSingleParameterDialogValue"),
        )
        assertTrue(helper.contains("ui.dialog(title = PARAMETER_DIALOG_TITLE)"))
        assertTrue(helper.contains("val field = textField()"))
        assertTrue(helper.contains("field.click()"))
        assertTrue(helper.contains("field.keyboard"))
        assertTrue(helper.contains("typeText(value)"))
        assertTrue(helper.contains("button(\"OK\").click()"))
        assertFalse(
            "parameter acceptance must not use unbounded Remote Driver text mutation/read-back",
            helper.contains("field.text") ||
                helper.contains("while (true)"),
        )
        assertFalse(
            "the retired JMX/EOF recovery policy must stay absent from IDEA E2E source",
            e2e.contains("setSingleParameterDialogTextWithTransportRecovery") ||
                e2e.contains("REMOTE_DRIVER_HIERARCHY_EOF_MAX_ATTEMPTS") ||
                e2e.contains("ZMYBATIS_E2E_REMOTE_DRIVER_RECOVERY") ||
                e2e.contains("isRemoteDriverHierarchyEof"),
        )
        assertFalse(
            "parameter helper must never invoke the registered product action",
            helper.contains("invokeAction("),
        )
        assertFalse(
            "parameter helper must never own SQL or Database Tools execution",
            helper.contains("doRunQueryInConsole") ||
                helper.contains("TableResultView") ||
                helper.contains("SQL Preview"),
        )

        val scenarioStart = e2e.indexOf(
            "fun registeredActionExecutesBuiltInParameterTypeThroughNativeResult",
        )
        val scenarioEnd = e2e.indexOf("private fun executeReadOnlyClaim", scenarioStart + 1)
        assertTrue("parameterType scenario must remain present", scenarioStart >= 0 && scenarioEnd > scenarioStart)
        val scenario = e2e.substring(scenarioStart, scenarioEnd)
        assertTrue(scenario.contains("submitSingleParameterDialogValue(\"41\")"))
    }

    @Test
    fun `IDEA editor popup reproducer uses the real context menu action surface`() {
        val e2e = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisStarterDriverE2ETest.kt",
        ) + "\n" + source("src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisSharedPostgreSqlE2ETest.kt")

        val scenarioStart = e2e.indexOf(
            "fun editorPopupMenuPreservesMapperContextForZeroAndBoundExecution",
        )
        val scenarioEnd = e2e.indexOf("@Test", scenarioStart + 1)
        assertTrue("editor-popup reproducer must exist", scenarioStart >= 0 && scenarioEnd > scenarioStart)
        val scenario = e2e.substring(scenarioStart, scenarioEnd)

        assertTrue(scenario.contains("statementMarker = \"zeroBinding\""))
        assertTrue(scenario.contains("statementMarker = \"boundValue\""))
        assertTrue(scenario.contains("real EditorPopupMenu invocation must preserve mapper context through actionPerformed"))
        assertTrue(scenario.contains("persisted editor-popup target must bypass datasource/schema chooser"))
        assertTrue(scenario.contains("freshNativeResult(zeroResult.toString())"))
        assertTrue(scenario.contains("freshNativeResult(expectedBoundResult)"))
        assertFalse(
            "editor-popup reproducer must not bypass the UI by invoking the action id directly",
            scenario.contains("invokeAction(\"zMyBatis.Execute\""),
        )

        val helperStart = e2e.indexOf("internal fun Driver.invokeZMyBatisFromEditorPopup")
        val helperEnd = e2e.indexOf(
            "internal fun Driver.openZMyBatisExecutionFailureTitle",
            helperStart,
        )
        assertTrue("editor-popup invocation helper must exist", helperStart >= 0 && helperEnd > helperStart)
        val helper = e2e.substring(helperStart, helperEnd)

        assertTrue(helper.contains("editor.clickOn(statementMarker, RemoteMouseButton.RIGHT)"))
        assertTrue(helper.contains("ui.popupMenu()"))
        assertTrue(helper.contains("findMenuItemByText(EXECUTE_ACTION_TEXT)"))
        assertTrue(helper.contains("actionItem.click()"))
        assertFalse(
            "real editor-popup helper must never fall back to direct action-id invocation",
            helper.contains("invokeAction("),
        )
    }

    @Test
    fun `IDEA restart reproducer must reuse one config and verify the loaded candidate before persisted execution`() {
        val e2e = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisStarterDriverE2ETest.kt",
        )
        val scenarioStart = e2e.indexOf(
            "fun restartedIdeReusesSameStarterConfigAndExactCandidateForPersistedExecution",
        )
        val scenarioEnd = e2e.indexOf("private fun openTestCaseProjectWithPersistentPasswordSafe", scenarioStart + 1)
        assertTrue("restart lifecycle scenario must remain present", scenarioStart >= 0 && scenarioEnd > scenarioStart)
        val scenario = e2e.substring(scenarioStart, scenarioEnd)

        assertTrue(
            "restart proof must create one Starter context and launch that same context twice with persistent credentials",
            scenario.split("starterContext(").size - 1 == 1 &&
                scenario.split(
                    ".runIdeWithDriver(commandLine = ::openTestCaseProjectWithPersistentPasswordSafe)",
                ).size - 1 == 2,
        )
        assertTrue(
            "restart proof must read back the persistent credential store before reopening",
            scenario.contains("assertRestartCredentialStorePersisted(configDir)"),
        )
        assertTrue(
            "both IDE processes must assert the exact loaded zMyBatis candidate",
            scenario.split("assertLoadedZMyBatisCandidate()").size - 1 == 2,
        )
        assertTrue(
            "restart proof must require target reuse instead of silently reselecting it",
            scenario.contains("persisted target must survive close/reopen without asking for datasource/schema again") &&
                scenario.contains("reopened bound execution must not silently switch or reselect the persisted target"),
        )
        assertTrue(
            "restart proof must exercise fresh zero-binding and bound results after reopen",
            scenario.contains("statementMarker = \"afterRestart\"") &&
                scenario.contains("statementMarker = \"boundValue\"") &&
                scenario.contains("submitSingleParameterDialogValue"),
        )
        assertTrue(
            "restart proof must classify Database Tools credential drift explicitly instead of timing out as a false product no-op",
            scenario.contains("databaseCredentialsPromptOpened()") &&
                scenario.contains("reopened execution must not depend on session-only Database Tools credentials") &&
                scenario.contains("reopened bound execution must not require interactive Database Tools credentials"),
        )

        assertTrue(
            "restart must use the common API fixture with an explicitly password-authenticated disposable role",
            scenario.contains("RestartPostgreSqlCredential.create().use") &&
                scenario.contains("preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir, credential = credential)") &&
                scenario.contains("assertRestartCredentialReopened(projectDir, exactPersistedSourceId, credential)") &&
                !e2e.contains("createRestartCredentialDataSourceThroughDatabaseTools"),
        )
        val fixture = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/PostgreSqlStarterFixture.kt",
        )
        assertTrue(
            "restart fixture must use persistent credentials and real authentication negative controls",
            fixture.contains("setPasswordStorage") &&
                fixture.contains("valueOf(\"PERSIST\")") &&
                fixture.contains("store.setPassword(dataSource") &&
                fixture.contains("getPasswordAsString() == credential.password") &&
                fixture.contains("setOf(\"28P01\")") &&
                fixture.contains("reject(null,") &&
                fixture.contains("DROP ROLE") &&
                e2e.contains("WHERE current_user = '\$POSTGRES_RESTART_USER'"),
        )

        val credentialPolicyStart = e2e.indexOf(
            "private fun openTestCaseProjectWithPersistentPasswordSafe",
        )
        val credentialPolicyEnd = e2e.indexOf("private fun Driver.databaseCredentialsPromptOpened", credentialPolicyStart)
        assertTrue(
            "restart credential policy helper must remain present",
            credentialPolicyStart >= 0 && credentialPolicyEnd > credentialPolicyStart,
        )
        val credentialPolicy = e2e.substring(credentialPolicyStart, credentialPolicyEnd)
        assertTrue(
            "Linux restart proof must override Starter MEMORY_ONLY at the later command-line boundary",
            credentialPolicy.contains("SystemInfo.isLinux") &&
                credentialPolicy.contains("options/security.xml") &&
                credentialPolicy.contains("value=\"KEEPASS\"") &&
                credentialPolicy.contains("openTestCaseProject(runContext)"),
        )
        assertTrue(
            "restart proof must require durable KeePass artifacts after the first clean shutdown",
            credentialPolicy.contains("configDir.resolve(\"c.kdbx\")") &&
                credentialPolicy.contains("configDir.resolve(\"c.pwd\")"),
        )
        assertFalse(
            "the two failed Authentication-combo locator strategies must stay retired",
            e2e.contains("private fun Finder.databaseAuthenticationCombo") ||
                e2e.contains("following::div[@class='ComboBoxButton'][1]") ||
                e2e.contains("contains(byAccessibleName(\"User & Password\"))"),
        )

        val promptHelperStart = e2e.indexOf("private fun Driver.databaseCredentialsPromptOpened")
        val promptHelperEnd = e2e.indexOf("private fun Driver.nativeResultContains", promptHelperStart)
        assertTrue(
            "credential prompt classifier must remain explicit and bounded",
            promptHelperStart >= 0 && promptHelperEnd > promptHelperStart,
        )
        val promptHelper = e2e.substring(promptHelperStart, promptHelperEnd)
        assertTrue(promptHelper.contains("Please provide database credentials."))

        val identityHelper = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/IdeaStarterFixture.kt",
        ).substringAfter("fun Driver.assertLoadedZMyBatisCandidate").substringBefore("fun copySampleProject")
        assertTrue("runtime candidate identity helper must remain present", identityHelper.contains("PluginDetailsServiceRemote"))
        assertTrue(identityHelper.contains("PluginDetailsServiceRemote"))
        assertTrue(identityHelper.contains("expectedCandidateVersion"))
        assertFalse(
            "runtime identity proof must use the maintained PluginDetailsService instead of internal PluginManagerCore",
            identityHelper.contains("PluginManagerCore"),
        )

        val workflow = source(".github/workflows/e2e.yml")
        val hostWorkflows = workflow.split("\n  dataGripStarterDriver:")
        assertTrue("both IDEA and DataGrip workflow sections must exist", hostWorkflows.size == 2)
        val marker = "      - name: Resolve exact validation candidate"
        val requiredExports = setOf(
            "echo \"ZMYBATIS_E2E_PLUGIN_ARCHIVE=\$artifact\"",
            "echo \"ZMYBATIS_E2E_CANDIDATE_SHA256=\$actual_sha256\"",
            "echo \"ZMYBATIS_E2E_CANDIDATE_VERSION=\$candidate_version\"",
        )
        hostWorkflows.forEach { host ->
            assertTrue("candidate resolution step must exist", host.contains(marker))
            val candidateResolution = host.substringAfter(marker)
                .substringBefore("\n      - name: ")
            assertTrue(
                "each host must export the resolved archive, digest and candidate version together",
                candidateResolution.lines().windowed(5).any { block ->
                    block.first() == "          {" &&
                        block.last() == "          } >> \"\$GITHUB_ENV\"" &&
                        block.subList(1, 4).map { it.trim() }.toSet() == requiredExports
                },
            )
        }
    }

    @Test
    fun `process golden path must reuse one maintained PostgreSQL Database Tools stack`() {
        val e2e = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisStarterDriverE2ETest.kt",
        ) + "\n" + source("src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisSharedPostgreSqlE2ETest.kt")

        assertTrue(e2e.contains("invokeAction(\"zMyBatis.Execute\", now = false)"))
        assertTrue(e2e.contains("zMyBatis — SQL Preview"))
        assertTrue(e2e.contains("com.intellij.database.run.ui.table.TableResultView"))
        assertFalse(
            "retired H2 datasource/driver/introspection harness must stay out of #448 process evidence",
            e2e.contains("H2Driver") ||
                e2e.contains("h2.unified") ||
                e2e.contains("jdbc:h2:") ||
                e2e.contains("connectAndPrimeH2DatabaseToolsSchemaMetadata"),
        )
        val fixture = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/PostgreSqlStarterFixture.kt",
        )
        // The shared fixture provisions real Database Tools objects. Product
        // assertions remain in each host's scenario; source checks are not runtime proof.
        assertTrue(
            "one reusable class-scoped lifecycle must own ordinary datasource setup",
            e2e.split("preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir)").size - 1 == 1 &&
                !e2e.contains("createPostgreSqlDataSourceThroughDatabaseTools("),
        )
        assertTrue(
            "fixture must use the local pgJDBC profile and persisted exact driver identity",
            fixture.contains("LocalDatabaseDriverManager") &&
                fixture.contains("driver-class=\"org.postgresql.Driver\"") &&
                fixture.contains("jdbc:postgresql://127.0.0.1:5432/zmybatis") &&
                fixture.contains("getElementsByTagName(\"driver-ref\")") &&
                fixture.contains("driverRefs.item(0).textContent.trim() == driverId"),
        )
        val shared = source(
            "src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/ZMyBatisSharedPostgreSqlE2ETest.kt",
        )
        val build = source("build.gradle.kts")
        assertTrue(
            "one ordinary cohort retains thirteen independent JUnit claims over one lifecycle",
            shared.contains("@TestInstance(TestInstance.Lifecycle.PER_CLASS)") &&
                shared.contains("@BeforeAll") && shared.contains("@AfterAll") &&
                countTestAnnotations(shared) == 13 &&
                !shared.contains("class ZMyBatisSharedApprovalE2ETest") &&
                shared.split("fixture.start(tempDir, largeProjectDir)").size - 1 == 1 &&
                shared.split("fun stopSharedFixture() = fixture.close()").size - 1 == 1 &&
                shared.contains("incomplete deferred proof:") &&
                shared.contains("throw TestAbortedException") &&
                shared.contains("result=BLOCKED failed_claim=") &&
                shared.indexOf("failedClaim?.let { previous ->") in 0 until shared.indexOf("val obligation = Obligation(claim, afterClose)") &&
                shared.contains("failedClaim = claim") &&
                shared.contains("obligation.completed = true") &&
                shared.contains("val verify = obligation.verify") &&
                shared.contains("verify()") &&
                shared.contains("deferred_proof=VERIFIED") &&
                shared.contains("result=BODY_AND_NORMAL_CLOSE deferred_proof=NONE") &&
                shared.contains("probe.proveJdbcPositiveControl(probe.mutationSql, 1L)") &&
                shared.contains("probe.proveJdbcPositiveControl(probe.rawSql(\"7\"), 7L)") &&
                shared.contains("assertNativePostgreSqlHistoryContainsAndExcludes(fixture.configDir, executedSql, cancelledSql)") &&
                shared.split(".runIdeWithDriver(commandLine = ::openTrustedFixtureProject)").size - 1 == 1 &&
                shared.split("preparePostgreSqlFixtureThroughDatabaseToolsApi(projectDir)").size - 1 == 1 &&
                shared.contains("CommonScope.scopeForProcesses === CommonScope.perClassSupervisorScope") &&
                shared.contains("started.closeIdeAndWait()") &&
                build.contains("includeTestsMatching(\"com.algorist.zMyBatis.e2e.ZMyBatisSharedPostgreSqlE2ETest\")") &&
                !build.contains("includeTestsMatching(\"com.algorist.zMyBatis.e2e.ZMyBatisSharedApprovalE2ETest\")") &&
                shared.contains("fixture.claim(\"multi_binding\", preview = true, requiredProbes = listOf(probe), afterClose = { probe.assertExecutedOnce() })") &&
                shared.contains("if (closed) return") &&
                shared.contains("fun registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools(") &&
                shared.contains("fun registeredActionSelectsTargetDatabaseIdVariant("),
        )
        assertTrue(
            "ordinary project starts without datasource or setting writes; refusal precedes DB claims and large project is last",
            shared.substringAfter("fun start(tempDir:").substringBefore("fun claim(").contains("assertFreshProject()") &&
                !shared.substringAfter("fun start(tempDir:").substringBefore("fun claim(").contains("preparePostgreSqlFixtureThroughDatabaseToolsApi(") &&
                shared.contains("@Order(1)\n    fun registeredActionReachesProductionFailClosedPath()") &&
                shared.contains("@Order(2)\n    fun registeredMutationDeclarationForcesPreviewWhenSettingDisabled()") &&
                shared.contains("@Order(3)\n    fun registeredRawInterpolationForcesPreviewWhenSettingDisabled()") &&
                shared.contains("@Order(4)\n    fun registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql()") &&
                shared.contains("@Order(9)\n    fun editorPopupMenuPreservesMapperContextForZeroAndBoundExecution()") &&
                shared.contains("@Order(10)\n    fun savedCustomerMapperExecutesRepeatedlyWithoutChangingEditor()") &&
                shared.contains("@Order(11)\n    fun registeredActionSwitchesSchemasOnSameBackendConnection()") &&
                shared.contains("@Order(12)\n    fun registeredActionExecutesFullMultiStatementScript()") &&
                shared.contains("@Order(13)\n    fun registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject()") &&
                shared.contains("check(dataSourceId == null)") &&
                shared.contains("no-datasource claim must observe the real default setting") &&
                shared.contains("fresh project must not inherit any datasource") &&
                shared.contains("fresh project must not inherit native result grids") &&
                shared.contains("manager.getOpenProjects().map") &&
                shared.contains("checker = { it == listOf(target) }") &&
                shared.contains("new project must own a distinct datasource UUID") &&
                shared.contains("rejectStaleResult(\"7007\")") &&
                shared.contains("rejectStaleResult(\"42\")"),
        )
        assertTrue(
            "the two generated sibling projects alone are trusted at the final launch boundary",
            shared.contains("projectDir.parent == fixtureRoot && large.parent == fixtureRoot && projectDir != large") &&
                shared.contains("trustedProjects = setOf(projectDir, large)") &&
                shared.contains("val command = openTestCaseProject(runContext)") &&
                shared.contains("options/trusted-paths.xml") &&
                shared.contains("writer.writeAttribute(\"name\", \"TRUSTED_PROJECT_PATHS\")") &&
                shared.contains("actual.size == expected.size && actual.toSet() == expected") &&
                shared.contains("target in trustedProjects") &&
                !shared.contains("idea.trust.all.projects"),
        )
        val switch = shared.substringAfter("private fun Driver.switchProject(").substringBefore("private fun Driver.finishProjectSwitch(")
        val claim = shared.substringAfter("fun claim(").substringBefore("private fun Driver.assertFreshProject")
        assertTrue(
            "post-close observation must precede replacement-project readiness and datasource provisioning",
            switch.contains("phase(\"old_project_close_confirmed\")") &&
                !switch.contains("waitForIndicators(") && !switch.contains("ensureDataSource(") &&
                !switch.contains("assertFreshProject()") &&
                readinessFollowsSwitchCallback(claim),
        )
        assertTrue(
            "the synchronous open RPC must be inside a separately scheduled deadline before the readiness wait",
            switch.indexOf("assertTrustedFixturePaths()") in 0 until switch.indexOf("openProjectWithDeadline {") &&
                switch.indexOf("openProjectWithDeadline {") in 0 until switch.indexOf(".openOrImport(") &&
                switch.indexOf(".openOrImport(") in 0 until switch.indexOf("phase(\"project_open_returned\")") &&
                switch.indexOf("phase(\"project_open_returned\")") in 0 until switch.indexOf("waitFor(") &&
                shared.contains("pending.compareAndSet(true, false)") &&
                shared.contains("System.nanoTime() - startedAtNanos < timeoutNanos") &&
                shared.contains("|| !returnedBeforeDeadline") &&
                shared.contains("}, 90, TimeUnit.SECONDS)") &&
                shared.contains("runCatching { started.forceKill() }") &&
                shared.contains("check(!projectOpenTimedOut) { \"timed-out project open cannot establish normal shutdown\" }"),
        )
        val probeFixture = source("src/integrationTest/kotlin/com/algorist/zMyBatis/e2e/PostgreSqlStarterFixture.kt")
        val reserveStart = probeFixture.indexOf("fun reserve(")
        val reserveEnd = probeFixture.indexOf("\n    }\n}", reserveStart)
        assertTrue("reserve must retain its companion boundary", reserveStart >= 0 && reserveEnd > reserveStart)
        val reserve = probeFixture.substring(reserveStart, reserveEnd)
        assertTrue(
            "refusal-only selection reserves names but never contacts PostgreSQL; only selected DB claims provision probes",
            shared.contains("PostgreSqlExecutionProbe.reserve(withMutationTable = mutation)") &&
                !reserve.contains("connect()") &&
                !reserve.contains("provision()") &&
                !probeFixture.contains("fun create(withMutationTable:") &&
                shared.contains("requiredProbes: List<PostgreSqlExecutionProbe> = emptyList()") &&
                shared.contains("check(preview != null || requiredProbes.isEmpty())") &&
                shared.contains("requiredProbes.forEach { it.provision() }") &&
                shared.indexOf("failedClaim?.let { previous ->") in 0 until shared.indexOf("requiredProbes.forEach { it.provision() }") &&
                probeFixture.contains("if (!provisioned) return") &&
                !shared.substringAfter("fun startSharedFixture(").substringBefore("@Test").contains("createSchemaData()") &&
                schemaProvisioningIsGuarded(shared.substringAfter("fun registeredActionSwitchesSchemasOnSameBackendConnection()")
                    .substringBefore("@Test")),
        )
        assertTrue(
            "shared popup and large project require separate actual DB witnesses for both positive executions",
            shared.contains("requiredProbes = listOf(popupZeroProbe, popupBoundProbe), afterClose = {") &&
                shared.contains("requiredProbes = listOf(largeZeroProbe, largeBoundProbe, projectCloseProbe, checkedCloseProbe,\n" +
                    "                stockDefaultCloseProbe, stockCheckedCloseProbe), afterClose = {") &&
                shared.contains("checkedCloseProbe.proveJdbcPositiveControl(checkedCloseProbe.blockedExecutionSqlForInterval(1000), 1L, intervalMs = 1000)") &&
                shared.contains("aroundSwitch = { switch -> switchWithNativeQueryInFlight(switch) }") &&
                shared.contains("projectCloseProbe.proveJdbcPositiveControl(projectCloseProbe.blockedExecutionSqlForInterval(0), 1L, intervalMs = 0)") &&
                shared.contains("stockDefaultCloseProbe.proveJdbcPositiveControl(stockDefaultCloseProbe.blockedExecutionSqlForInterval(0), 1L, intervalMs = 0)") &&
                shared.contains("stockCheckedCloseProbe.proveJdbcPositiveControl(stockCheckedCloseProbe.blockedExecutionSqlForInterval(1000), 1L, intervalMs = 1000)") &&
                listOf("popupZeroProbe", "popupBoundProbe", "largeZeroProbe", "largeBoundProbe").all { probe ->
                    shared.contains("$probe.assertNotExecuted()") && shared.contains("$probe.assertExecutedOnce()")
                },
        )
        val comparison = shared.substringAfter("private fun observeCloseComparison(")
            .substringBefore("private fun Driver.startBlockedStockQuery(")
        val stock = shared.substringAfter("private fun Driver.startBlockedStockQuery(")
            .substringBefore("private fun Driver.startBlockedNativeQuery(")
        assertTrue(
            "stock native UI control and bounded nonregression must preserve observation and cleanup separation",
            stock.contains("key(KeyEvent.VK_F4)") &&
                stock.contains("hotKeyWithDefaultModifierKey(KeyEvent.VK_ENTER)") &&
                !stock.contains("zMyBatis.Execute") &&
                stock.contains("probe.blockedExecutionSqlForInterval(intervalMs)") &&
                stock.contains("barrier.blockedBackendPids()") &&
                comparison.contains("val arms = listOf(default, checked, stockDefault, stockChecked)") &&
                comparison.contains("assertEquals(4, arms.map { it.pid }.toSet().size)") &&
                comparison.contains("assertEquals(mapOf(arm.pid to true), arm.barrier.activeBackendStates())") &&
                comparison.indexOf("switch()") in 0 until comparison.indexOf("timeout = 30.seconds") &&
                comparison.contains("System.nanoTime() - started <= deadlineNanos") &&
                comparison.contains("invalidObservation = true") &&
                comparison.indexOf("matched_observation=true") in 0 until comparison.indexOf("cancelControlIfStillBlocked(") &&
                comparison.indexOf("automatic_outcome=") in 0 until comparison.indexOf("cancelControlIfStillBlocked(") &&
                comparison.contains("if (outcome == CloseOutcome.BOTH_LINGERING) listOf(0, 2, 3) else listOf(2, 3)") &&
                comparison.contains("if (index == 0) \"matched_plugin_default\" else \"stock_native\"") &&
                comparison.contains("states[index] == CloseState.ORIGINAL_BLOCKED") &&
                comparison.contains("closeState(arm.pid, live) == CloseState.ORIGINAL_BLOCKED") &&
                comparison.contains("primary.addSuppressed(cleanup)") &&
                comparison.contains("failure?.let { throw it }") &&
                comparison.contains("no fixture query may survive lock release") &&
                comparison.contains("verifyCloseOutcomeControls()") &&
                shared.contains("combinations=81 admitted=3") &&
                shared.contains("checked != CloseState.STOPPED || stockChecked != CloseState.STOPPED") &&
                shared.contains("active == mapOf(pid to true)") &&
                probeFixture.contains("pg_cancel_backend(pid) FROM pg_stat_activity WHERE pid = ? AND state = 'active'") &&
                probeFixture.contains("pg_backend_pid() = ANY(pg_blocking_pids(pid))"),
        )
        assertFalse("readiness inside the callback must fail even if text order is preserved",
            readinessFollowsSwitchCallback(claim.replace("aroundSwitch.invoke(this) { switchProject(switchTo) }",
                "aroundSwitch.invoke(this) { switchProject(switchTo); finishProjectSwitch(previousId) }")
                .replace("\n                    finishProjectSwitch(previousId)", "")))
        assertFalse("provisioning between callback and readiness must fail",
            readinessFollowsSwitchCallback(claim.replace("finishProjectSwitch(previousId)",
                "ensureDataSource()\n                    finishProjectSwitch(previousId)")))
        assertFalse("readiness after the preview branch begins must fail",
            readinessFollowsSwitchCallback(claim.replace("finishProjectSwitch(previousId)", "")
                .replace("if (preview == null) {", "if (preview == null) {\n                    finishProjectSwitch(previousId)")))
        val schemaMethod = shared.substringAfter("fun registeredActionSwitchesSchemasOnSameBackendConnection()")
            .substringBefore("@Test")
        assertFalse("schema provisioning before quarantine guard must not pass",
            schemaProvisioningIsGuarded(schemaMethod.replace("fixture.claim(", "fixture.createSchemaData()\n        fixture.claim(")))
        assertFalse("schema provisioning after guarded callback must not pass",
            schemaProvisioningIsGuarded(schemaMethod.replace("executeSchemaJourney(fixture.createSchemaData())", "Unit")
                .replace("\n        }\n    }", "\n        }\n        fixture.createSchemaData()\n    }")))
        assertFalse("eager schema provisioning inside a claim argument must fail",
            schemaProvisioningIsGuarded(schemaMethod.replace("preview = true",
                "preview = with(run { Unit }) { fixture.createSchemaData(); true }")
                .replace("executeSchemaJourney(fixture.createSchemaData())", "Unit")))
        assertTrue("local-variable schema provisioning inside guarded callback is equivalent",
            schemaProvisioningIsGuarded(schemaMethod.replace("executeSchemaJourney(fixture.createSchemaData())",
                "val data = fixture.createSchemaData()\n            executeSchemaJourney(data)")))
        val expectedMethods = setOf(
            "editorPopupMenuPreservesMapperContextForZeroAndBoundExecution",
            "known262ThemeFailureIsStrictlyReportedOn263",
            "registeredActionExecutesBuiltInParameterTypeThroughNativeResult",
            "registeredActionExecutesMultiBindingPlanThroughNativeResult",
            "registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools",
            "registeredActionReachesProductionFailClosedPath",
            "registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject",
            "registeredActionSelectsTargetDatabaseIdVariant",
            "registeredActionSwitchesSchemasOnSameBackendConnection",
            "registeredActionExecutesFullMultiStatementScript",
            "registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql",
            "registeredMutationDeclarationForcesPreviewWhenSettingDisabled",
            "registeredRawInterpolationForcesPreviewWhenSettingDisabled",
            "restartedIdeReusesSameStarterConfigAndExactCandidateForPersistedExecution",
            "savedCustomerMapperExecutesRepeatedlyWithoutChangingEditor",
        )
        assertTrue("exact maintained IDEA method inventory; no untracked or omitted journeys",
            hasExactTestInventory(e2e, expectedMethods))
        assertFalse("a fully qualified JUnit test must not escape the inventory",
            hasExactTestInventory(e2e + "\n@org.junit.jupiter.api.Test\nfun anotherJourney() {}", expectedMethods))
        assertTrue("qualified JUnit annotations are counted when expected",
            hasExactTestInventory("@org.junit.jupiter.api.Test\nfun anotherJourney() {}", setOf("anotherJourney")))
        assertFalse("a backtick-named test must not escape the inventory",
            hasExactTestInventory(e2e + "\n@Test\nfun `another IDEA journey`() {}", expectedMethods))
        assertFalse("an unsupported test declaration must fail closed",
            hasExactTestInventory(e2e + "\n@Test\n@Deprecated(\"fixture\")\nfun unexpected() {}", expectedMethods))
        assertFalse("a duplicate test declaration must not escape the inventory",
            hasExactTestInventory(e2e + "\n@Test\nfun registeredActionSelectsTargetDatabaseIdVariant() {}", expectedMethods))
        assertFalse("a missing test must fail the inventory",
            hasExactTestInventory(e2e, expectedMethods + "missingJourney"))
        assertTrue("backtick names are valid declarations when they are expected",
            hasExactTestInventory("@Test\nfun `another IDEA journey`() {}", setOf("another IDEA journey")))
        // Match the entire thin method body, not a file-wide presence of helper strings.
        // A deleted call, swapped probe, or different mapper must fail the structural guard.
        val expectedCalls = mapOf(
            "registeredActionExecutesZeroBindingQueryThroughRealDatabaseTools" to listOf(
                "claim = \"zero_binding\",",
                "mapper = \"PostgreSqlZeroQuery.xml\",",
                "statementLine = 2,",
                "expectedSql = zeroSql,",
                "expectedValue = \"7\",",
                "probe = checkNotNull(zeroProbe),",
            ),
            "registeredActionSelectsTargetDatabaseIdVariant" to listOf(
                "claim = \"database_id\",",
                "mapper = \"PostgreSqlDatabaseIdQuery.xml\",",
                "statementLine = 3,",
                "expectedSql = variantSql,",
                "expectedValue = \"2620\",",
                "probe = checkNotNull(variantProbe),",
            ),
        )
        expectedCalls.forEach { (method, arguments) ->
            val signature = "fun $method() {"
            val body = shared.substringAfter(signature, "").substringBefore("\n    }")
                .lineSequence().map(String::trim).filter(String::isNotBlank).toList()
            assertTrue(
                "$method must execute its own complete claim",
                body == listOf("executeReadOnlyClaim(") + arguments + ")",
            )
        }
        assertTrue(
            "both claims must use the real registered action, explicit schema, exact preview, fresh native result and server-side execution proof",
                shared.contains("invokeAction(\"zMyBatis.Execute\"") &&
                shared.contains("waitOneText(\"public\")") &&
                shared.contains("assertEquals(expectedSql, textArea().text.trim()") &&
                shared.contains("TableResultView") &&
                shared.contains("it.component.isShowing()") &&
                shared.contains("nativeMatrices().singleOrNull { it.containsNativeValue(value) } == mapOf(0 to mapOf(0 to value))") &&
                shared.contains("nativeMatrices().any { it.containsNativeValue(value) }") &&
                shared.contains("getAllTexts { it.text == \"RESULT_VALUE:integer\" }") &&
                shared.contains("canSelectResultTab(resultTabAttempts, System.nanoTime() - lastResultTabClick,") &&
                shared.contains("attempts < 3") &&
                shared.contains("noGrid && matches == 1") &&
                shared.substringAfter("var resultTabAttempts = 0")
                    .substringBefore("ZMYBATIS_592_JAVA_RAW native_grid_verified=true")
                    .let { polling ->
                        polling.contains("catch (_: WaitForException)") &&
                            polling.indexOf("resultTabAttempts++") in 0 until polling.indexOf("tabs.single().click()") &&
                            polling.contains("finally {") &&
                            polling.contains("lastResultTabClick = System.nanoTime()")
                    } &&
                shared.contains("freshNativeResult(\"45002\")") &&
                shared.contains("native_grid_verified=true ") &&
                shared.contains("result_tab_click_attempts=\$resultTabAttempts") &&
                shared.contains("stale visible native result must not satisfy a new claim") &&
                shared.contains("probe.assertNotExecuted()") &&
                shared.contains("probe.assertExecutedOnce()") &&
                shared.contains("assertEquals(dataSourceId, delegate.getUniqueId())"),
        )
        assertFalse(
            "shared fixture must not use host-specific datasource creation UI or fabricate a datasource model",
            fixture.contains("dataSourcesAndDriversDialog") ||
                fixture.contains("DatabaseView.Refresh") ||
                fixture.contains("DatabaseView.ForceRefresh") ||
                fixture.contains("dataSources.local.xml"),
        )
        assertTrue(
            "XML raw confirmation must retain real Java mapper caller authority",
            e2e.contains("registeredRawInterpolationForcesPreviewWhenSettingDisabled") &&
                e2e.contains("writeMapperInterface(projectDir, \"java.lang.String\", \"RawQueryMapper\")") &&
                shared.contains("fixture.claim(\"xml_raw_cancel\", preview = false, requiredProbes = listOf(probe), afterClose ="),
        )
        assertTrue(
            "direct Java annotation raw proof must exercise the registered action, non-retention, exact approval, native result, and native history",
            e2e.contains("registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql") &&
                e2e.contains("writeDirectJavaRawMapper(projectDir, javaProbe)") &&
                e2e.contains("public interface JavaRawQueryMapper") &&
                e2e.contains("@Select(value =") &&
                e2e.contains("@Param(value = \"value\")") &&
                e2e.contains("raw Java input must never be retained across registered-action invocations") &&
                e2e.contains("assertNativePostgreSqlHistoryContainsAndExcludes"),
        )

        assertTrue(
            "native raw history evidence must not silently omit unreadable files",
            e2e.contains("historyFiles.map { file -> Files.readString(file, Charsets.ISO_8859_1) }") &&
                !e2e.contains("historyFiles.mapNotNull"),
        )

        val javaRawScenarioStart = e2e.indexOf(
            "fun registeredJavaAnnotationRawInterpolationExecutesExactApprovedSql",
        )
        val javaRawScenarioEnd = e2e.indexOf("@Test", javaRawScenarioStart + 1)
        assertTrue(
            "direct Java raw scenario must remain present",
            javaRawScenarioStart >= 0 && javaRawScenarioEnd > javaRawScenarioStart,
        )
        val javaRawScenario = e2e.substring(javaRawScenarioStart, javaRawScenarioEnd)
        assertTrue(
            "Java mapper execution context must be anchored to the method marker instead of a layout-dependent line and column",
            javaRawScenario.split("clickOn(\"ping\")").size - 1 == 2,
        )
        assertFalse(
            "Java mapper acceptance must not depend on the old @Param-area line/column coordinate",
            javaRawScenario.contains("clickOnPosition(8, 20)"),
        )
        assertTrue(
            "both direct Java raw invocations must use the Robot-backed raw parameter helper",
            javaRawScenario.contains("submitRawParameterDialogValue(\"45001\")") &&
                javaRawScenario.contains("submitRawParameterDialogValue(\"45002\")"),
        )
        assertFalse(
            "direct Java raw acceptance must not mutate modal text through JTextComponentRemote",
            javaRawScenario.contains("textField().text =") ||
                javaRawScenario.contains("textField().text.isBlank()"),
        )

        val rawParameterHelperStart = e2e.indexOf(
            "internal fun Driver.submitRawParameterDialogValue",
        )
        val rawParameterHelperEnd = e2e.indexOf(
            "internal fun writeDirectJavaRawMapper",
            rawParameterHelperStart,
        )
        assertTrue(
            "Robot raw parameter helper must remain present",
            rawParameterHelperStart >= 0 && rawParameterHelperEnd > rawParameterHelperStart,
        )
        val rawParameterHelper = e2e.substring(rawParameterHelperStart, rawParameterHelperEnd)
        assertTrue(rawParameterHelper.contains("field.click()"))
        assertTrue(rawParameterHelper.contains("field.keyboard"))
        assertTrue(rawParameterHelper.contains("typeText(value)"))
        assertTrue(rawParameterHelper.contains("rawConfirmation().click()"))
        assertTrue(rawParameterHelper.contains("button(\"OK\").click()"))
        assertFalse(
            "raw parameter helper must stay off low-level text mutation",
            rawParameterHelper.contains("field.text"),
        )
        assertTrue(
            "P5 packaged acceptance must prove mutation declaration forces approval even when ordinary preview is disabled",
            e2e.contains("registeredMutationDeclarationForcesPreviewWhenSettingDisabled") &&
                e2e.contains("mutation declaration must force final-plan approval when sqlPreview=false") &&
                e2e.contains("assertNoNativeGrid(\"cancelling mandatory mutation approval must not execute the declared mutation\")"),
        )
        assertTrue(
            "P5 packaged acceptance must prove target-derived databaseId selects the PostgreSQL variant",
            shared.contains("registeredActionSelectsTargetDatabaseIdVariant") &&
                shared.contains("databaseId=\"PostgreSQL\"") &&
                shared.contains("fixture.DatabaseIdQueryMapper") &&
                shared.contains("SELECT 2620 AS RESULT_VALUE") &&
                shared.contains("SELECT 2600 AS RESULT_VALUE") &&
                shared.contains("expectedValue = \"2620\""),
        )
        val refusalStart = e2e.indexOf("fun registeredActionReachesProductionFailClosedPath(")
        val refusalEnd = e2e.indexOf("private fun Driver.assertNoDatabaseRefusalState()", refusalStart)
        assertTrue("combined no-database scenario must remain present", refusalStart >= 0 && refusalEnd > refusalStart)
        val refusal = e2e.substring(refusalStart, refusalEnd)
        assertTrue(
            "one managed process must prove service, XML refusal and Java Provider refusal in order",
            refusal.contains("fixture.claim(\"no_datasource_refusal\", preview = null)") &&
                refusal.split("assertNoDatabaseRefusalState()").size - 1 == 3 &&
                refusal.contains("claim=production_service result=PASS") &&
                refusal.contains("claim=no_datasource result=PASS") &&
                refusal.contains("claim=unsupported_provider result=PASS") &&
                refusal.indexOf("zMyBatis: Execution Target Unavailable") in
                0 until refusal.indexOf("zMyBatis: Provider Not Supported"),
        )
        assertTrue(
            "P5 packaged acceptance must keep Provider annotations explicitly fail-closed at the action edge",
            e2e.contains("registeredActionReachesProductionFailClosedPath") &&
                e2e.contains("writeDirectJavaProviderMapper(projectDir)") &&
                e2e.contains("@SelectProvider(type = SqlProvider.class, method = \"sql\")") &&
                e2e.contains("zMyBatis: Provider Not Supported"),
        )
        assertTrue(
            "real-project regression must cover large cross-document mapper expansion plus persisted-target bound and zero-binding UX",
            e2e.contains("registeredActionReusesPersistedTargetAcrossLargeCrossDocumentMapperProject") &&
                e2e.contains("writeLargeCrossDocumentMapperProject(largeProjectDir, largeZeroProbe, largeBoundProbe)") &&
                e2e.contains("generated_mapper_xml_count=") &&
                e2e.contains("noise_mapper_count=256") &&
                e2e.contains("fixture.SharedFragments.zeroValue") &&
                e2e.contains("fixture.SharedFragments.boundDelta") &&
                e2e.contains("fixture.claim(\"large_project\", preview = false, switchTo = largeProjectDir,") &&
                e2e.contains("persisted target must bypass datasource/schema chooser on the second invocation") &&
                e2e.contains("persisted target plus large mapper expansion must reach the parameter dialog") &&
                e2e.contains("large-project zero-binding native result becomes visible") &&
                e2e.contains("large-project bound native result becomes visible"),
        )

        assertTrue(
            "bound PostgreSQL proof must materialize multiple bindings and land in the native Database Tools grid",
            e2e.contains("registeredActionExecutesMultiBindingPlanThroughNativeResult") &&
                e2e.contains("executableSql.count { it == '?' }") &&
                e2e.contains("materialized preview must retain the complete approved SQL") &&
                e2e.contains("metadata.forEachIndexed") &&
                e2e.contains("must retain its ordinal, property, JDBC type and handler") &&
                e2e.contains("com.intellij.database.run.ui.table.TableResultView") &&
                e2e.contains("SELECT CAST('7' AS bigint)::BIGINT AS RESULT_VALUE") &&
                e2e.contains("retired zMyBatis result modal"),
        )
        assertTrue(
            "P5 packaged parity must prove built-in parameterType metadata reaches native materialized execution",
            e2e.contains("registeredActionExecutesBuiltInParameterTypeThroughNativeResult") &&
                e2e.contains("parameterType=\"long\"") &&
                e2e.contains("SELECT CAST('41' AS bigint)::BIGINT AS RESULT_VALUE") &&
                e2e.contains("#1 property=value") &&
                e2e.contains("javaType=java.lang.Long") &&
                e2e.contains("handler=org.apache.ibatis.type.LongTypeHandler") &&
                e2e.contains("com.intellij.database.run.ui.table.TableResultView") &&
                e2e.contains("retired zMyBatis result modal"),
        )
        assertFalse(
            "registered-action proof must not resurrect the retired one-off BIGINT materializer helper",
            e2e.contains("stockPostgreSqlBigintArtifact") ||
                e2e.contains("positiveArtifact.executionSql") ||
                e2e.contains("negativeArtifact.executionSql"),
        )
    }

    // Exact bounded source shape for this claim, not a general Kotlin parser.
    // Both inline and local-variable forms are accepted within the guarded body.
    private fun schemaProvisioningIsGuarded(method: String): Boolean {
        val claim = method.indexOf("fixture.claim(\"schema_session_switch\",")
        val header = "fixture.claim(\"schema_session_switch\", preview = true, afterClose = {\n" +
            "            assertSchemaJourneyNativeHistory(fixture.configDir)\n        }) {"
        if (claim < 0 || !method.startsWith(header, claim)) return false
        val callback = claim + header.length - 1
        val provision = method.indexOf("fixture.createSchemaData()")
        val callbackEnd = method.indexOf("\n        }\n    }", callback)
        return claim >= 0 && callback > claim && callbackEnd > callback &&
            provision in (callback + 1) until callbackEnd &&
            method.indexOf("fixture.createSchemaData()", provision + 1) == -1 &&
            method.substring(0, claim).trim() == "{"
    }

    private fun readinessFollowsSwitchCallback(claim: String): Boolean {
        val callback = "aroundSwitch.invoke(this) { switchProject(switchTo) }"
        val readiness = "finishProjectSwitch(previousId)"
        val start = claim.indexOf(callback)
        val finish = claim.indexOf(readiness)
        if (start < 0 || finish < start + callback.length ||
            claim.indexOf(readiness, finish + readiness.length) != -1) return false
        // Bounded source shape: only the known assertion, callback closure,
        // whitespace and full-line comments may precede readiness.
        val between = claim.substring(start + callback.length, finish)
            .lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }.toList()
        return between == listOf("assertEquals(switchTo.toRealPath(), projectDir)", "}") &&
            claim.substring(finish + readiness.length).trimStart().startsWith("}\n") &&
            finish < claim.indexOf("if (preview == null)")
    }

    private fun countTestAnnotations(source: String): Int =
        Regex("""(?m)^[ \t]*@(?:org\.junit\.jupiter\.api\.)?Test\b""").findAll(source).count()

    private fun hasExactTestInventory(source: String, expected: Set<String>): Boolean {
        val annotations = countTestAnnotations(source)
        val declarations = Regex("""(?m)^[ \t]*@(?:org\.junit\.jupiter\.api\.)?Test\s+(?:@Order\(\d+\)\s+)?fun\s+(\w+|`[^`\r\n]+`)\s*\(""")
            .findAll(source).map { it.groupValues[1].removeSurrounding("`") }.toList()
        // Unsupported declaration shapes cannot silently disappear from the count.
        return annotations == declarations.size &&
            declarations.size == expected.size && declarations.toSet() == expected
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
