package com.algorist.zMyBatis.e2e.foundation

import org.junit.Test

class HostSessionPlanTest {
    @Test fun productCodesIdentifyOnlySupportedActualHosts() {
        check(hostFromProductCode("IU") == Host.IDEA)
        check(hostFromProductCode("DB") == Host.DATAGRIP)
        for (unsupported in listOf("DG", "IC", "PY", "")) {
            check(fails { hostFromProductCode(unsupported) } is IllegalStateException)
        }
    }

    private val candidate = Candidate("candidate", "a".repeat(64))
    private class Fake(override val candidate: Candidate, private val events: MutableList<String>) : HostSession {
        override val host = Host.IDEA
        private var state = HostState.NO_TARGET
        override fun observeState() = state
        override fun configureTarget() { events.add("configure"); state = HostState.CONFIGURED }
    }
    private fun scenario(id: String, state: HostState = HostState.CONFIGURED,
                         deferred: Set<String> = emptySet(), body: (Fake, Claims) -> Unit = { _, c -> c.observe("proof") {} }) =
        Scenario(id, Host.IDEA, state, setOf("proof"), deferred, body)
    private fun open(events: MutableList<String>, artifact: Candidate = candidate): (SessionResources) -> Fake = { resources ->
        events.add("open")
        resources.ownFixture { events.add("fixture-close") }
        resources.ownProcess { events.add("process-close") }
        Fake(artifact, events)
    }
    private fun fails(block: () -> Unit): Throwable {
        val error = runCatching(block).exceptionOrNull()
        return checkNotNull(error) { "Expected rejection" }
    }

    @Test fun routineUsesOneSessionAndReportsOnlyAfterDeferredAndCleanup() {
        val events = mutableListOf<String>()
        val plan = HostSessionPlan(Host.IDEA, candidate, listOf(
            scenario("cold", HostState.NO_TARGET),
            scenario("read"),
            scenario("cancel", deferred = setOf("post-close")) { _, c ->
                c.observe("proof") {}
                c.afterClose("post-close") { check(events.last() == "process-close"); events.add("deferred") }
            },
        ))
        val report = plan.run(RunMode.ROUTINE, open = open(events))
        check(report.scenarios == listOf("cold", "read", "cancel"))
        check(report.mode == RunMode.ROUTINE)
        check(events == listOf("open", "configure", "process-close", "deferred", "fixture-close"))
    }

    @Test fun targetedSelectionProvisionsPrerequisitesAndIsExplicitlyScoped() {
        val events = mutableListOf<String>()
        val plan = HostSessionPlan(Host.IDEA, candidate, listOf(scenario("cold", HostState.NO_TARGET), scenario("read")))
        val report = plan.run(RunMode.TARGETED, setOf("read"), open(events))
        check(report.mode == RunMode.TARGETED && report.scenarios == listOf("read"))
        check(events == listOf("open", "configure", "process-close", "fixture-close"))
    }

    @Test fun invalidSelectionOrRegistryFailsBeforeOpening() {
        val events = mutableListOf<String>()
        val plan = HostSessionPlan(Host.IDEA, candidate, listOf(scenario("read")))
        fails { plan.run(RunMode.TARGETED, open = open(events)) }
        fails { plan.run(RunMode.TARGETED, setOf("missing"), open(events)) }
        fails { plan.run(RunMode.ROUTINE, setOf("read"), open(events)) }
        fails { HostSessionPlan(Host.IDEA, candidate, listOf(scenario("read"), scenario("read"))).run(RunMode.ROUTINE, open = open(events)) }
        fails { HostSessionPlan(Host.IDEA, candidate, listOf(scenario("read"), scenario("cold", HostState.NO_TARGET))).run(RunMode.ROUTINE, open = open(events)) }
        check(events.isEmpty())
    }

    @Test fun missingDuplicateAndDeferredProofFailClosed() {
        val cases = listOf(
            scenario("missing") { _, _ -> },
            scenario("duplicate") { _, c -> c.observe("proof") {}; c.observe("proof") {} },
            scenario("deferred-missing", deferred = setOf("late")),
            scenario("deferred-failed", deferred = setOf("late")) { _, c -> c.observe("proof") {}; c.afterClose("late") { error("late failure") } },
        )
        for (case in cases) {
            val events = mutableListOf<String>()
            fails { HostSessionPlan(Host.IDEA, candidate, listOf(case)).run(RunMode.ROUTINE, open = open(events)) }
            check(events.takeLast(2) == listOf("process-close", "fixture-close"))
        }
    }

    @Test fun wrongArtifactAndIncompleteSetupStillCloseResources() {
        val plan = HostSessionPlan(Host.IDEA, candidate, listOf(scenario("read")))
        val events = mutableListOf<String>()
        fails { plan.run(RunMode.ROUTINE, open = open(events, Candidate("wrong", candidate.archiveSha256))) }
        check(events.takeLast(2) == listOf("process-close", "fixture-close"))
        events.clear()
        val failure = fails {
            plan.run(RunMode.ROUTINE) { r ->
                r.ownFixture { events.add("fixture-close"); error("fixture failure") }
                r.ownProcess { events.add("process-close"); error("process failure") }
                error("setup failure")
            }
        }
        check(failure.message == "setup failure" && failure.suppressed.size == 2)
        check(events == listOf("process-close", "fixture-close"))
    }

    @Test fun extraProcessFailsAndBothProcessesClose() {
        val events = mutableListOf<String>()
        fails {
            HostSessionPlan(Host.IDEA, candidate, listOf(scenario("read"))).run(RunMode.ROUTINE) { r ->
                r.ownProcess { events.add("first") }
                r.ownProcess { events.add("second") }
                Fake(candidate, events)
            }
        }
        check(events == listOf("second", "first"))
    }

    @Test fun resultOracleRejectsWrongTargetStaleAmbiguousAndDuplicateExecution() {
        val target = TargetIdentity("fixture", "public")
        val result = listOf(listOf("42", "fresh"))
        verifyFreshResult(target, target, result, emptyList(), listOf(result), 3, 4)
        fails { verifyFreshResult(target, TargetIdentity("other", "public"), result, emptyList(), listOf(result), 3, 4) }
        fails { verifyFreshResult(target, target, result, listOf(result), listOf(result), 3, 4) }
        fails { verifyFreshResult(target, target, result, emptyList(), listOf(result, result), 3, 4) }
        fails { verifyFreshResult(target, target, result, emptyList(), emptyList(), 3, 4) }
        fails { verifyFreshResult(target, target, result, emptyList(), listOf(result), 3, 5) }
    }
}
