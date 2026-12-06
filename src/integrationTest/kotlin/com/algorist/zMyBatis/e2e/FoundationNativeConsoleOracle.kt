package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.singleProject

// Owners are resolved from the actual configured SDK's JARs by the existing
// integration-test generator. No production service or cache is the oracle.
@Remote("com.intellij.database.console.session.DatabaseSessionManager", plugin = FOUNDATION_SESSION_MANAGER_MODULE)
interface FoundationSessionManager {
    fun getSessions(project: Project, source: FixtureLocalDataSource): List<FoundationDatabaseSession>
}

@Remote("com.intellij.database.console.session.DatabaseSession", plugin = FOUNDATION_DATABASE_SESSION_MODULE)
interface FoundationDatabaseSession {
    fun getClients(): List<FoundationNativeClient>
}

@Remote("java.lang.Object")
interface FoundationNativeClient {
    fun getClass(): FoundationNativeClass
}

@Remote("java.lang.Class")
interface FoundationNativeClass {
    fun getName(): String
    fun getSuperclass(): FoundationNativeClass?
    fun getInterfaces(): Array<FoundationNativeClass>
}

@Remote("com.intellij.database.console.JdbcConsole", plugin = FOUNDATION_JDBC_CONSOLE_MODULE)
interface FoundationJdbcConsole {
    fun isValid(): Boolean
}

// A remote identity map compares actual JVM references (== in Java), not
// Driver's per-call ref IDs, a file name, equals(), or identity-hash equality.
// Keep the map and references within the same outer Driver.withContext.
@Remote("java.util.IdentityHashMap")
interface FoundationNativeIdentityMap {
    fun put(key: Any, value: String): String?
    fun get(key: Any): String?
    fun size(): Int
}

internal data class NativeConsoleObservation(
    val datasourceId: String,
    val session: FoundationDatabaseSession,
    val console: FoundationJdbcConsole,
)

private fun FoundationNativeClient.isJdbcConsole(): Boolean {
    val visited = mutableSetOf<String>()
    fun containsConsoleType(type: FoundationNativeClass): Boolean {
        val name = type.getName()
        if (!visited.add(name)) return false
        if (name == "com.intellij.database.console.JdbcConsole") return true
        return type.getInterfaces().any(::containsConsoleType) ||
            type.getSuperclass()?.let(::containsConsoleType) == true
    }
    return containsConsoleType(getClass())
}

/** Enumerate actual live Database Tools session clients on all fixture sources. */
internal fun Driver.nativeConsoleObservations(): List<NativeConsoleObservation> {
    val project = singleProject()
    val sources = utility(FixtureDbPsiFacadeUtility::class).getInstance(project).getDataSources()
    val manager = utility(FoundationSessionManager::class)
    return sources.flatMap { source ->
        val local = cast(checkNotNull(source.getDelegateDataSource()), FixtureLocalDataSource::class)
        val id = checkNotNull(local.getUniqueId())
        manager.getSessions(project, local).flatMap { session ->
            // Rebind to the real module before invoking methods on returned proxies.
            val actualSession = cast(session, FoundationDatabaseSession::class)
            actualSession.getClients().filter { it.isJdbcConsole() }.mapNotNull { client ->
                val console = cast(client, FoundationJdbcConsole::class)
                if (console.isValid()) NativeConsoleObservation(id, actualSession, console) else null
            }
        }
    }.also {
        println("ZMYBATIS_FOUNDATION_NATIVE_CONSOLES count=${it.size} ids=${it.map { observed ->
            observed.datasourceId + ":" + (observed.console as RefWrapper).getRef().identityHashCode
        }}")
    }
}

internal fun Driver.requireSoleNativeConsole(expectedDatasourceId: String): NativeConsoleObservation {
    val observation = nativeConsoleObservations().single()
    check(observation.datasourceId == expectedDatasourceId) { "Native console is registered on the wrong datasource" }
    return observation
}

internal fun Driver.rememberNativeConsole(first: NativeConsoleObservation): FoundationNativeIdentityMap =
    new(FoundationNativeIdentityMap::class).apply {
        check(put(first.session, "session") == null)
        check(put(first.console, "console") == null)
        check(size() == 2)
        // Positive control: actual first references are present.
        requireSameNativeConsole(this, first)
        // Negative control: a new unrelated native object cannot match the map.
        val unrelated = new(FoundationNativeIdentityMap::class)
        check(get(unrelated) == null)
    }

internal fun requireSameNativeConsole(identity: FoundationNativeIdentityMap, current: NativeConsoleObservation) {
    check(identity.size() == 2)
    check(identity.get(current.session) == "session") { "Database Tools Session was replaced" }
    check(identity.get(current.console) == "console") { "Database Tools Console was replaced" }
}
