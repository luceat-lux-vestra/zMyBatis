package com.algorist.zMyBatis.e2e.foundation

/** Test-only execution contract. No Starter dependency, no product or CI authority. */
internal enum class Host { IDEA, DATAGRIP }

/** Exact ApplicationInfo build product codes, not display-name abbreviations. */
internal fun hostFromProductCode(code: String): Host = when (code) {
    "IU" -> Host.IDEA
    "DB" -> Host.DATAGRIP
    else -> error("Unexpected IDE product code: $code")
}
internal enum class HostState { NO_TARGET, CONFIGURED }
internal enum class RunMode { ROUTINE, TARGETED }

internal data class Candidate(val version: String, val archiveSha256: String) {
    init {
        require(version.isNotBlank())
        require(archiveSha256.matches(Regex("[0-9a-f]{64}")))
    }
}

internal interface HostSession {
    val host: Host
    val candidate: Candidate // Adapter must read the loaded version and independently hash the installed archive.
    fun observeState(): HostState
    fun configureTarget() // Real provisioning, never a reset of production state.
}

internal data class Scenario<S : HostSession>(
    val id: String,
    val host: Host,
    val prerequisite: HostState,
    val observations: Set<String>,
    val deferred: Set<String> = emptySet(),
    val execute: (S, Claims) -> Unit,
) {
    init {
        require(id.isNotBlank() && observations.isNotEmpty())
        require((observations + deferred).none { it.isBlank() })
        require(observations.intersect(deferred).isEmpty())
    }
}

internal class Claims(private val required: Set<String>, private val requiredDeferred: Set<String>) {
    private val observed = mutableSetOf<String>()
    private val pending = linkedMapOf<String, () -> Unit>()
    fun observe(id: String, verify: () -> Unit) {
        check(id in required && id !in observed) { "Unknown or duplicate observation: $id" }
        verify()
        observed.add(id)
    }
    fun afterClose(id: String, verify: () -> Unit) {
        check(id in requiredDeferred && id !in pending) { "Unknown or duplicate deferred observation: $id" }
        pending[id] = verify
    }
    internal fun finishBody(): List<() -> Unit> {
        check(observed == required) { "Missing observations: ${required - observed}" }
        check(pending.keys == requiredDeferred) { "Missing deferred observations: ${requiredDeferred - pending.keys}" }
        return pending.values.toList()
    }
}

/** Register resources immediately on acquisition, including during incomplete setup. */
internal class SessionResources {
    private val processes = mutableListOf<() -> Unit>()
    private val fixtures = mutableListOf<() -> Unit>()
    internal val processCount get() = processes.size
    fun ownProcess(close: () -> Unit) { processes.add(close) }
    fun ownFixture(close: () -> Unit) { fixtures.add(close) }
    internal fun closeProcess() = closeAll(processes)
    internal fun closeFixtures() = closeAll(fixtures)

    private fun closeAll(resources: MutableList<() -> Unit>) {
        val callbacks = resources.asReversed().toList()
        resources.clear()
        var failure: Throwable? = null
        for (callback in callbacks) {
            try { callback() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}

/** A successful report is scoped evidence, not a Merge Gate or release decision. */
internal data class SessionReport(val host: Host, val mode: RunMode, val candidate: Candidate, val scenarios: List<String>)

internal class HostSessionPlan<S : HostSession>(
    private val host: Host,
    private val candidate: Candidate,
    private val registry: List<Scenario<S>>,
) {
    fun run(mode: RunMode, selectedIds: Set<String> = emptySet(), open: (SessionResources) -> S): SessionReport {
        val available = registry.filter { it.host == host }
        require(available.isNotEmpty() && available.map { it.id }.distinct().size == available.size)
        val selected = when (mode) {
            RunMode.ROUTINE -> { require(selectedIds.isEmpty()); available }
            RunMode.TARGETED -> {
                require(selectedIds.isNotEmpty() && available.map { it.id }.containsAll(selectedIds))
                available.filter { it.id in selectedIds }
            }
        }
        require(selected.zipWithNext().none { (first, second) ->
            first.prerequisite == HostState.CONFIGURED && second.prerequisite == HostState.NO_TARGET
        }) { "A cold-only scenario cannot follow target provisioning" }

        val resources = SessionResources()
        val deferred = mutableListOf<() -> Unit>()
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
            }
        }
        attempt {
            val session = open(resources)
            check(resources.processCount == 1) { "Exactly one ordinary host process must be owned" }
            check(session.host == host && session.candidate == candidate) { "Wrong host or candidate" }
            check(session.observeState() == HostState.NO_TARGET) { "Session must start cold" }
            for (scenario in selected) {
                if (scenario.prerequisite == HostState.CONFIGURED && session.observeState() == HostState.NO_TARGET) {
                    session.configureTarget()
                }
                check(session.observeState() == scenario.prerequisite) { "Missing prerequisite: ${scenario.id}" }
                val claims = Claims(scenario.observations, scenario.deferred)
                scenario.execute(session, claims)
                check(resources.processCount == 1 && session.observeState() == scenario.prerequisite) {
                    "Session boundary changed: ${scenario.id}"
                }
                deferred.addAll(claims.finishBody())
            }
        }
        attempt { resources.closeProcess() }
        if (failure == null) deferred.forEach { attempt(it) }
        attempt { resources.closeFixtures() }
        failure?.let { throw it }
        return SessionReport(host, mode, candidate, selected.map { it.id })
    }
}

internal data class TargetIdentity(val datasourceId: String, val schema: String) {
    init { require(datasourceId.isNotBlank() && schema.isNotBlank()) }
}

/** Inputs must come from independent database, target and visible native UI observations. */
internal fun verifyFreshResult(
    expectedTarget: TargetIdentity,
    actualTarget: TargetIdentity,
    expected: List<List<String>>,
    before: List<List<List<String>>>,
    after: List<List<List<String>>>,
    executionsBefore: Long,
    executionsAfter: Long,
) {
    check(actualTarget == expectedTarget) { "Wrong execution target" }
    require(expected.isNotEmpty() && expected.all { it.isNotEmpty() })
    check(expected !in before) { "Stale result already visible before invocation" }
    check(after.count { it == expected } == 1) { "Missing or ambiguous exact visible result" }
    check(executionsBefore >= 0 && executionsBefore < Long.MAX_VALUE && executionsAfter == executionsBefore + 1) {
        "Invocation must execute exactly once"
    }
}
