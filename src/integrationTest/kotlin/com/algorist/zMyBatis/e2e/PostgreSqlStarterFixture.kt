package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.model.transport.Ref
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Assertions.assertEquals
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.postgresql.Driver as PostgreSqlDriver
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.SAXException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal const val POSTGRES_E2E_DRIVER_ID = "zmybatis-postgresql-fixture"
internal const val POSTGRES_E2E_DRIVER_NAME = "zMyBatis PostgreSQL fixture"
internal const val POSTGRES_E2E_DATA_SOURCE_NAME = POSTGRES_E2E_DRIVER_NAME
internal const val POSTGRES_CHECKED_DATA_SOURCE_NAME = "zMyBatis disconnect-check fixture"
internal const val POSTGRES_STOCK_DEFAULT_DATA_SOURCE_NAME = "Stock default close fixture"
internal const val POSTGRES_STOCK_CHECKED_DATA_SOURCE_NAME = "Stock checked close fixture"
internal const val POSTGRES_LARGE_E2E_DATA_SOURCE_NAME = "zMyBatis large-project fixture"
internal const val POSTGRES_RESTART_USER = "zmybatis_restart"
private const val POSTGRES_E2E_URL = "jdbc:postgresql://127.0.0.1:5432/zmybatis"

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
    fun getAuthProviderId(): String
    fun setPasswordStorage(storage: FixturePasswordStorage)
    fun getPasswordStorage(): FixturePasswordStorage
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

// LocalDataSource.Storage lives with LocalDataSource; the two credential API
// owners are generated from the actual SDK JARs by the integration-test build.
@Remote($$"com.intellij.database.dataSource.LocalDataSource$Storage", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixturePasswordStorage {
    fun name(): String
}

@Remote($$"com.intellij.database.dataSource.LocalDataSource$Storage", plugin = "com.intellij.database/intellij.database.core.impl")
interface FixturePasswordStorageUtility {
    fun valueOf(name: String): FixturePasswordStorage
}

@Remote("com.intellij.credentialStore.OneTimeString")
interface FixtureOneTimeString

@Remote("com.intellij.database.access.DatabaseCredentials", plugin = FIXTURE_DATABASE_CREDENTIALS_MODULE)
interface FixtureDatabaseCredentialsUtility {
    fun getInstance(): FixtureDatabaseCredentials
}

@Remote("com.intellij.database.access.DatabaseCredentials", plugin = FIXTURE_DATABASE_CREDENTIALS_MODULE)
interface FixtureDatabaseCredentials {
    fun setPassword(source: FixtureLocalDataSource, password: FixtureOneTimeString)
}

@Remote("com.intellij.database.dataSource.DatabaseCredentialsAuthProvider", plugin = FIXTURE_DATABASE_AUTH_PROVIDER_MODULE)
interface FixtureDatabaseCredentialsAuthProvider {
    fun getCredentials(source: FixtureLocalDataSource): FixtureCredentials?
}

@Remote("com.intellij.credentialStore.Credentials")
interface FixtureCredentials {
    fun getPasswordAsString(): String?
}

// Only the restart case uses this disposable non-superuser. CI installs a
// first-match SCRAM HBA rule for this role; the ordinary fixtures remain trust.
// A correct and two negative JDBC controls prove actual password dependency.
internal class RestartPostgreSqlCredential private constructor(internal val password: String) : AutoCloseable {
    override fun close() {
        adminConnection().use { connection ->
            connection.createStatement().use { it.execute("DROP ROLE $POSTGRES_RESTART_USER") }
        }
    }

    companion object {
        private fun connect(user: String, password: String?): Connection {
            val properties = Properties().apply {
                setProperty("user", user)
                if (password != null) setProperty("password", password)
            }
            return checkNotNull(PostgreSqlDriver().connect(POSTGRES_E2E_URL, properties))
        }

        private fun adminConnection() = connect("zmybatis", null)

        fun create(): RestartPostgreSqlCredential {
            val password = System.getenv("ZMYBATIS_RESTART_FIXTURE_PASSWORD")
                ?: UUID.randomUUID().toString().replace("-", "")
            check(password.matches(Regex("[0-9a-f]{32}"))) {
                "Restart fixture password must be a disposable synthetic hexadecimal value"
            }
            adminConnection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("SET password_encryption = 'scram-sha-256'")
                    try {
                        statement.execute(
                            "CREATE ROLE $POSTGRES_RESTART_USER LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE " +
                                "NOREPLICATION PASSWORD '$password'",
                        )
                    } catch (failure: SQLException) {
                        // Do not print the password-bearing DDL or attach its exception.
                        error("Cannot create isolated restart fixture role; SQLSTATE=" + failure.sqlState)
                    }
                }
            }
            val credential = RestartPostgreSqlCredential(password)
            try {
                fun reject(candidate: String?, expectedStates: Set<String>) {
                    try {
                        connect(POSTGRES_RESTART_USER, candidate).use {
                            error("Restart fixture accepted an invalid or missing password; check the scoped SCRAM HBA rule")
                        }
                    } catch (failure: SQLException) {
                        check(failure.sqlState in expectedStates) {
                            "Expected authentication failure, got SQLSTATE=" + failure.sqlState
                        }
                    }
                }
                reject(if (password == "0".repeat(32)) "1".repeat(32) else "0".repeat(32), setOf("28P01"))
                reject(null, setOf("28P01", "08004"))
                connect(POSTGRES_RESTART_USER, password).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT current_user").use { rows ->
                            check(rows.next() && rows.getString(1) == POSTGRES_RESTART_USER && !rows.next())
                        }
                    }
                }
                println("ZMYBATIS_E2E_RESTART_AUTH result=correct_password_pass_wrong_and_missing_rejected")
                return credential
            } catch (failure: Throwable) {
                runCatching { credential.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }
}

// Independent server-side observation for existing cancellation scenarios.
/** Disposable real table for the literal, unchanged CustomerMapper SELECT.
 * Only the selected customer claim provisions it; CREATE (without IF NOT EXISTS)
 * refuses a pre-existing table instead of adopting or deleting somebody else's data.
 */
internal class CustomerJourneyData private constructor() : AutoCloseable {
    fun rows(): List<List<String>> = connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id, name FROM public.customers ORDER BY id").use { rows ->
                buildList {
                    while (rows.next()) add(listOf(rows.getString(1), rows.getString(2)))
                }
            }
        }
    }

    fun advanceNames() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(2, statement.executeUpdate("UPDATE public.customers SET name = name || '_next'"))
            }
        }
    }

    override fun close() {
        connect().use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE public.customers") }
        }
    }

    companion object {
        private fun connect(): Connection = checkNotNull(
            PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", "zmybatis") }),
        )

        fun create(): CustomerJourneyData {
            connect().use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.execute("CREATE TABLE public.customers (id bigint PRIMARY KEY, name text NOT NULL)")
                    statement.execute("INSERT INTO public.customers VALUES (1, 'alice'), (2, 'bob')")
                }
                connection.commit()
            }
            return CustomerJourneyData()
        }
    }
}

/**
 * Owned synthetic schemas; CREATE refuses collisions and DROP never cascades.
 * Server setup is JDBC only; the tested queries must use the real native grid.
 */
internal class SchemaJourneyData private constructor(val schemaA: String, val schemaB: String) : AutoCloseable {
    override fun close() {
        var failure: Exception? = null
        // Each owned schema has an independent transaction. A failed drop
        // must not roll back a successful cleanup of the other fixture.
        for (schema in listOf(schemaA, schemaB)) {
            try {
                connect().use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { statement ->
                        statement.execute("DROP TABLE $schema.schema_probe")
                        statement.execute("DROP SCHEMA $schema")
                    }
                    connection.commit()
                }
            } catch (cleanup: Exception) {
                val previous = failure
                if (previous == null) {
                    failure = cleanup
                } else {
                    previous.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
    }

    companion object {
        private fun connect(): Connection = checkNotNull(
            PostgreSqlDriver().connect(POSTGRES_E2E_URL, Properties().apply { setProperty("user", "zmybatis") }),
        )

        fun create(): SchemaJourneyData {
            // Action-group presentation treats underscores as mnemonic markers.
            // Use alphanumeric fixture identifiers so display and server names agree.
            val stem = "zmb592" + UUID.randomUUID().toString().replace("-", "")
            val result = SchemaJourneyData(stem + "a", stem + "b")
            var committed = false
            try {
                connect().use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { statement ->
                        for ((schema, marker) in listOf(result.schemaA to "marker_a", result.schemaB to "marker_b")) {
                            statement.execute("CREATE SCHEMA $schema")
                            statement.execute("CREATE TABLE $schema.schema_probe (marker text NOT NULL)")
                            statement.execute("INSERT INTO $schema.schema_probe VALUES ('$marker')")
                        }
                    }
                    connection.commit()
                    committed = true
                }
            } catch (failure: Throwable) {
                // A successful commit owns both schemas even if connection close
                // fails. Never drop schemas on an unconfirmed commit/collision.
                if (committed) {
                    try {
                        result.close()
                    } catch (cleanup: Throwable) {
                        if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
            return result
        }
    }
}

// A sequence increment survives rollback; unchanged row state alone cannot
// distinguish cancelled approval from executed-and-rolled-back DML.
internal class PostgreSqlExecutionProbe private constructor(
    private val sequence: String,
    private val table: String?,
) : AutoCloseable {
    private val nextValue = "nextval('$sequence')"
    private val barrierKey = UUID.randomUUID().mostSignificantBits
    private var provisioned = false

    // Projection is evaluated only after the advisory-lock function produces
    // its row. The independent server observation also checks the untouched
    // sequence before project close; never infer blocking from elapsed time.
    val blockedExecutionSql: String
        get() = "SELECT $nextValue AS RESULT_VALUE FROM pg_advisory_xact_lock(CAST('$barrierKey' AS BIGINT))"

    // Only the requested session setting can acquire this exact held lock.
    // An incorrect setting either returns without waiting or errors; neither
    // satisfies the actual blocked-backend and untouched-sequence assertions.
    fun blockedExecutionSqlForInterval(intervalMs: Int): String =
        "SELECT $nextValue AS RESULT_VALUE FROM pg_advisory_xact_lock(CASE WHEN " +
            "(SELECT setting::integer FROM pg_settings WHERE name = 'client_connection_check_interval') = $intervalMs " +
            "AND current_schema() = 'public' " +
            "THEN CAST('$barrierKey' AS BIGINT) ELSE NULL END)"

    class ExecutionBarrier internal constructor(
        private val connection: Connection,
        private val sequence: String,
    ) {
        // Read active identities and holder-specific lock state together;
        // separate queries could misclassify a backend stopping between reads.
        fun activeBackendStates(): Map<Int, Boolean> {
            val sql = "SELECT pid, COALESCE(wait_event_type = 'Lock' AND wait_event = 'advisory'" +
                " AND pg_backend_pid() = ANY(pg_blocking_pids(pid)), false)" +
                " FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND state = 'active'" +
                " AND strpos(query, ?) > 0 AND strpos(query, 'pg_advisory_xact_lock') > 0"
            return connection.prepareStatement(sql).use { statement ->
                statement.queryTimeout = 5
                statement.setString(1, sequence)
                statement.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(rows.getInt(1), rows.getBoolean(2)) }
                }
            }
        }

        fun blockedBackendPids(): List<Int> = activeBackendStates().filterValues { it }.keys.toList()
        fun activeBackendPids(): List<Int> = activeBackendStates().keys.toList()

        // Fixture-only diagnostic cancellation after the recorded observation.
        // The plugin default arm is eligible only after matched-stock admission
        // in observeCloseComparison; never evidence of automatic termination.
        internal fun cancelControlIfStillBlocked(pid: Int, control: String = "jdbc") {
            check(control in setOf("jdbc", "stock_native", "matched_plugin_default", "failed_fixture"))
            val sql = "SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE pid = ? AND state = 'active'" +
                " AND strpos(query, ?) > 0 AND strpos(query, 'pg_advisory_xact_lock') > 0" +
                " AND wait_event_type = 'Lock' AND wait_event = 'advisory' AND pg_backend_pid() = ANY(pg_blocking_pids(pid))"
            connection.prepareStatement(sql).use { statement ->
                statement.queryTimeout = 5
                statement.setInt(1, pid)
                statement.setString(2, sequence)
                statement.executeQuery().use { rows ->
                    if (rows.next()) {
                        println("ZMYBATIS_592_DISCONNECT_CONTROL cleanup_cancel_requested=${rows.getBoolean(1)} control=$control")
                        check(!rows.next())
                    }
                }
            }
        }
    }

    fun withExecutionBarrier(block: (ExecutionBarrier) -> Unit) {
        check(provisioned) { "execution barrier requires its own provisioned sequence" }
        val observerProperties = Properties().apply {
            setProperty("user", "zmybatis")
            setProperty("connectTimeout", "5")
            setProperty("socketTimeout", "5")
        }
        connect(observerProperties).use { holder ->
            check(holder.autoCommit)
            holder.prepareStatement("SELECT pg_try_advisory_lock(?)").use { statement ->
                statement.queryTimeout = 5
                statement.setLong(1, barrierKey)
                statement.executeQuery().use { rows ->
                    check(rows.next() && rows.getBoolean(1) && !rows.next()) { "exclusive fixture lock unavailable" }
                }
            }
            // Session-owned lock is held throughout the project switch. The
            // independent connection's close releases it even on test failure.
            val barrier = ExecutionBarrier(holder, sequence)
            try {
                block(barrier)
            } catch (primary: Throwable) {
                // Attempt to stop every observed exact waiter under the held
                // lock before release. If observation/cancellation fails or
                // expires, retain the primary failure with a cleanup failure;
                // connection close still releases the lock. Never claim
                // automatic-close evidence or successful cleanup in that case.
                try {
                    check(pollUntil(5_000) {
                        val live = barrier.activeBackendStates()
                        // A query still reaching the lock is not eligible for
                        // cancellation yet. Reobserve it under the held lock.
                        // The cancellation SQL independently rechecks each PID.
                        live.filterValues { it }.keys.forEach { pid ->
                            barrier.cancelControlIfStillBlocked(pid, "failed_fixture")
                        }
                        live.isEmpty()
                    }) {
                        "failed fixture waiters did not stop before lock release"
                    }
                    assertNotExecuted()
                } catch (cleanup: Throwable) {
                    if (primary !== cleanup) primary.addSuppressed(cleanup)
                }
                throw primary
            }
        }
    }

    /**
     * Calibrate transport loss without any IDE or zMyBatis dispatch. The same
     * actual server and pinned JDBC driver execute a distinct disposable
     * locked query. A bounded poll measures server state, not elapsed time
     * alone. The default arm is an observation, not a forced result.
     */
    private fun observeJdbcDisconnect(intervalMs: Int?): Boolean {
        var stopped = false
        withExecutionBarrier { barrier ->
            val properties = Properties().apply {
                setProperty("user", "zmybatis")
                setProperty("connectTimeout", "5")
                setProperty("socketTimeout", "20")
                if (intervalMs != null) setProperty("options", "-c client_connection_check_interval=$intervalMs")
            }
            connect(properties).use { client ->
                val (pid, observedInterval) = client.createStatement().use { statement ->
                    statement.queryTimeout = 5
                    statement.executeQuery("SELECT pg_backend_pid(), setting::integer FROM pg_settings " +
                        "WHERE name = 'client_connection_check_interval'").use { rows ->
                        check(rows.next()) { "server must expose client_connection_check_interval" }
                        val identity = rows.getInt(1) to rows.getInt(2)
                        check(!rows.next())
                        identity
                    }
                }
                if (intervalMs != null) check(observedInterval == intervalMs)
                val worker = Executors.newSingleThreadExecutor()
                var primary: Throwable? = null
                try {
                    val future = worker.submit<Boolean> {
                        client.createStatement().use { statement ->
                            // The controller owns the deadline; a JDBC query
                            // timeout would send an independent CancelRequest.
                            statement.executeQuery(blockedExecutionSql).use { rows -> rows.next() }
                        }
                    }
                    fun requirePendingWorker() {
                        if (!future.isDone) return
                        try {
                            future.get()
                        } catch (failure: ExecutionException) {
                            throw failure.cause ?: failure
                        }
                        error("JDBC control completed before the transport abort")
                    }
                    val reachedLock = pollUntil(5_000) {
                        requirePendingWorker()
                        barrier.blockedBackendPids() == listOf(pid)
                    }
                    requirePendingWorker()
                    check(reachedLock) { "JDBC disconnect control must reach the independent lock" }
                    assertNotExecuted()
                    requirePendingWorker()
                    // Abort the transport, not Statement.cancel(). The server
                    // may retain the query after the client has gone away.
                    client.abort { task -> task.run() }
                    try {
                        future.get(5, TimeUnit.SECONDS)
                        error("aborted JDBC control must not complete normally")
                    } catch (failure: ExecutionException) {
                        // Only after the independently observed lock and abort
                        // is an unsuccessful JDBC completion expected.
                        if (failure.cause !is SQLException) throw failure.cause ?: failure
                    }
                    stopped = pollUntil(5_000) { pid !in barrier.activeBackendPids() }
                    val stillBlocked = pid in barrier.blockedBackendPids()
                    assertNotExecuted()
                    println("ZMYBATIS_592_DISCONNECT_CONTROL interval_ms=$observedInterval " +
                        "transport_abort=true stopped_before_cleanup=$stopped still_blocked=$stillBlocked")
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    fun cleanup(action: () -> Unit) {
                        try {
                            action()
                        } catch (failure: Throwable) {
                            val original = primary
                            if (original == null) primary = failure
                            else if (original !== failure) original.addSuppressed(failure)
                        }
                    }
                    cleanup { if (!client.isClosed) client.abort { task -> task.run() } }
                    cleanup { barrier.cancelControlIfStillBlocked(pid) }
                    cleanup {
                        check(pollUntil(5_000) { pid !in barrier.activeBackendPids() }) {
                            "isolated JDBC control must not survive its cleanup"
                        }
                    }
                    cleanup {
                        worker.shutdownNow()
                        check(worker.awaitTermination(5, TimeUnit.SECONDS))
                    }
                    primary?.let { throw it }
                }
            }
        }
        assertNotExecuted()
        return stopped
    }

    private fun pollUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val satisfied = condition()
            if (System.nanoTime() > deadline) return false
            if (satisfied) return true
            Thread.sleep(100)
        }
        return false
    }

    val mutationSql: String
        get() = "UPDATE ${checkNotNull(table)} SET observed_value = $nextValue WHERE id = 1 RETURNING observed_value AS RESULT_VALUE"

    fun rawSql(value: String): String = "SELECT $value + $nextValue - 1 AS RESULT_VALUE"

    // A fresh scenario-specific sequence ties the result to this database.
    fun firstExecutionPredicate(): String = "$nextValue = 1"

    // Independent PostgreSQL Describe via the pinned driver, without executing
    // the approved SQL. The sentinel is checked separately before approval.
    fun assertColumnLabels(sql: String, expected: List<String>) {
        connect().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                val metadata = checkNotNull(statement.metaData) { "PostgreSQL must describe the result columns" }
                val labels = (1..metadata.columnCount).map { metadata.getColumnLabel(it) }
                assertEquals(expected, labels, "Approved SQL must describe the expected ordered PostgreSQL column labels")
            }
        }
        assertNotExecuted()
    }

    private data class Observation(val lastValue: Long, val called: Boolean, val rowValue: Long?)

    private fun observe(): Observation {
        check(provisioned) { "execution probe must be provisioned before observation" }
        return connect().use { connection ->
            connection.createStatement().use { statement ->
                val (lastValue, called) = statement.executeQuery("SELECT last_value, is_called FROM $sequence").use { rows ->
                    check(rows.next()) { "Execution probe sequence must exist" }
                    val value = rows.getLong(1) to rows.getBoolean(2)
                    check(!rows.next())
                    value
                }
                val rowValue = table?.let { name ->
                    statement.executeQuery("SELECT observed_value FROM $name WHERE id = 1").use { rows ->
                        check(rows.next()) { "Execution probe row must exist" }
                        val value = rows.getLong(1)
                        check(!rows.next())
                        value
                    }
                }
                Observation(lastValue, called, rowValue)
            }
        }
    }

    fun assertNotExecuted() {
        assertEquals(
            Observation(1L, false, table?.let { 0L }),
            observe(),
            "Cancelled approval must leave the server execution sentinel and any mutation row unchanged",
        )
    }

    fun assertExecutedOnce() {
        assertEquals(
            Observation(1L, true, table?.let { 1L }),
            observe(),
            "Positive control must advance the sentinel once and commit the expected mutation when present",
        )
    }

    // Independent JDBC positive control runs the exact synthetic SQL only after
    // the cancellation assertion at IDE shutdown. Not a product execution claim.
    fun proveJdbcPositiveControl(sql: String, expectedResult: Long, intervalMs: Int? = null) {
        val properties = Properties().apply {
            setProperty("user", "zmybatis")
            if (intervalMs != null) setProperty("options", "-c client_connection_check_interval=$intervalMs")
        }
        connect(properties).use { connection ->
            check(connection.autoCommit) { "JDBC control must commit its disposable mutation" }
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    check(rows.next())
                    assertEquals(expectedResult, rows.getLong(1))
                    check(!rows.next())
                }
            }
        }
        assertExecutedOnce()
    }

    fun provision() {
        check(!provisioned) { "execution probe must not be provisioned twice" }
        connect().use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.execute("CREATE SEQUENCE $sequence START WITH 1 INCREMENT BY 1 CACHE 1")
                if (table != null) {
                    statement.execute("CREATE TABLE $table (id integer PRIMARY KEY, observed_value bigint NOT NULL)")
                    statement.execute("INSERT INTO $table VALUES (1, 0)")
                }
            }
            connection.commit()
            provisioned = true
        }
    }

    override fun close() {
        if (!provisioned) return
        connect().use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                table?.let { statement.execute("DROP TABLE $it") }
                statement.execute("DROP SEQUENCE $sequence")
            }
            connection.commit()
        }
    }

    companion object {
        private fun connect(properties: Properties = Properties().apply { setProperty("user", "zmybatis") }): Connection =
            checkNotNull(PostgreSqlDriver().connect(POSTGRES_E2E_URL, properties))

        fun calibrateClientDisconnect() {
            val defaultStopped = reserve().use { probe ->
                probe.provision()
                probe.observeJdbcDisconnect(intervalMs = null)
            }
            val checkedStopped = reserve().use { probe ->
                probe.provision()
                probe.observeJdbcDisconnect(intervalMs = 1_000)
            }
            println("ZMYBATIS_592_DISCONNECT_CONTROL default_stopped=$defaultStopped " +
                "checked_stopped=$checkedStopped native_equivalence=unverified")
            check(checkedStopped) { "enabled server connection-check control must stop after transport abort" }
        }

        // Reserve SQL identifiers without contacting PostgreSQL. Mapper sources
        // can be written before IDEA indexes them; only the selected DB claim
        // provisions its own real database objects.
        fun reserve(withMutationTable: Boolean = false): PostgreSqlExecutionProbe {
            val suffix = UUID.randomUUID().toString().replace("-", "")
            val sequence = "public.zmybatis_probe_seq_$suffix"
            val table = if (withMutationTable) "public.zmybatis_probe_row_$suffix" else null
            return PostgreSqlExecutionProbe(sequence, table)
        }
    }
}

private fun Driver.assertRestartCredentialReadback(source: FixtureLocalDataSource, credential: RestartPostgreSqlCredential) {
    check(source.getAuthProviderId() == "user-pass") { "Restart fixture must use Database Tools credentials auth" }
    check(source.getPasswordStorage().name() == "PERSIST") { "Restart fixture must use persistent password storage" }
    val stored = utility(FixtureDatabaseCredentialsAuthProvider::class).getCredentials(source)
    check(stored?.getPasswordAsString() == credential.password) {
        "Database Tools credential readback must match the disposable restart credential"
    }
}

internal fun Driver.assertRestartCredentialReopened(
    projectDir: Path,
    expectedId: String,
    credential: RestartPostgreSqlCredential,
) = withContext {
    val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(singleProject())
    val sources = waitFor(
        message = "restart: exact persisted Database Tools datasource is loaded",
        timeout = 30.seconds,
        getter = { facade.getDataSources().filter { it.getName() == POSTGRES_E2E_DATA_SOURCE_NAME } },
        checker = { it.size == 1 },
    )
    val source = cast(checkNotNull(sources.single().getDelegateDataSource()), FixtureLocalDataSource::class)
    check(source.getUniqueId() == expectedId)
    check(readPostgreSqlDataSourceId(projectDir) == expectedId)
    assertRestartCredentialReadback(source, credential)
    println("ZMYBATIS_E2E_RESTART_AUTH phase=reopened_credential_readback_pass")
}

internal fun Driver.preparePostgreSqlFixtureThroughDatabaseToolsApi(
    projectDir: Path,
    driverId: String = POSTGRES_E2E_DRIVER_ID,
    dataSourceName: String = POSTGRES_E2E_DATA_SOURCE_NAME,
    credential: RestartPostgreSqlCredential? = null,
    clientConnectionCheckIntervalMs: Int? = null,
): String = withContext {
    // Only the two isolated test-only checked close controls may override the interval.
    check(clientConnectionCheckIntervalMs == null ||
        (credential == null && dataSourceName in setOf(POSTGRES_CHECKED_DATA_SOURCE_NAME, POSTGRES_STOCK_CHECKED_DATA_SOURCE_NAME) &&
            clientConnectionCheckIntervalMs == 1000))
    val project = singleProject()
    val facade = utility(FixtureDbPsiFacadeUtility::class).getInstance(project)
    val manager = utility(FixtureLocalDataSourceManagerUtility::class).getInstance(project)
    val configuredDriver = checkNotNull(
        utility(FixtureDatabaseDriverManagerUtility::class).getInstance().getDriver(driverId),
    ) {
        "Fixture JDBC profile must be loaded by Database Tools from the existing pinned local configuration"
    }
    check(configuredDriver.getId() == driverId)
    check(configuredDriver.getDriverClass() == "org.postgresql.Driver")
    println("ZMYBATIS_E2E_FIXTURE phase=driver_loaded")
    check(facade.getDataSources().none { it.getName() == dataSourceName }) {
        "Fresh isolated fixture must not already contain the named datasource"
    }

    val dataSource = withContext(OnDispatcher.EDT) {
        // DriverImpl carries the caller plugin ID into returned proxies.
        // Rebind the returned LocalDataSource from connectivity.impl to its
        // actual core.impl module before calling its methods.
        cast(manager.createEmpty(), FixtureLocalDataSource::class).apply {
            setName(dataSourceName)
            setDatabaseDriver(configuredDriver)
            check(getDatabaseDriver().getId() == driverId)
            setDriverClass("org.postgresql.Driver")
            val url = if (credential == null) "$POSTGRES_E2E_URL?user=zmybatis" else POSTGRES_E2E_URL
            val checkedUrl = if (clientConnectionCheckIntervalMs == null) url else
                "$url&options=-c%20client_connection_check_interval%3D$clientConnectionCheckIntervalMs"
            setUrlSmart(checkedUrl)
            setUsername(if (credential == null) "zmybatis" else POSTGRES_RESTART_USER)
            setAuthProviderId(if (credential == null) "no-auth" else "user-pass")
            if (credential != null) {
                setPasswordStorage(utility(FixturePasswordStorageUtility::class).valueOf("PERSIST"))
            }
            setWorkingDir(projectDir.toAbsolutePath().toString())
            // Do not begin automatic introspection before the password is stored.
            setAutoSynchronize(credential == null)
            manager.addDataSource(this)
            if (credential == null) manager.fireDataSourceUpdated(this)
        }
    }
    if (credential != null) {
        val store = utility(FixtureDatabaseCredentialsUtility::class).getInstance()
        store.setPassword(dataSource, new(FixtureOneTimeString::class, credential.password))
        assertRestartCredentialReadback(dataSource, credential)
        withContext(OnDispatcher.EDT) {
            dataSource.setAutoSynchronize(true)
            manager.fireDataSourceUpdated(dataSource)
        }
        println("ZMYBATIS_E2E_RESTART_AUTH phase=registration_readback_pass")
    }
    val fixtureId = checkNotNull(dataSource.getUniqueId()) { "Fixture datasource must have a stable UUID" }
    check(fixtureId.isNotBlank()) { "Fixture datasource UUID must not be blank" }

    fun matchingDataSources(): List<FixtureDbDataSource> = facade.getDataSources().filter {
        it.getName() == dataSourceName &&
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
    var lastReadFailure: Exception? = null
    try {
        waitFor(
            message = "fixture: Database Tools persisted the exact datasource and pinned driver reference",
            timeout = 30.seconds,
        ) {
            // The previous datasource's file may already exist while a new
            // entry is pending, replaced, or temporarily incomplete.
            val persisted = try {
                readPersistedPostgreSqlDataSourceIdOrNull(projectDir, driverId, dataSourceName).also {
                    lastReadFailure = null
                }
            } catch (failure: IOException) {
                lastReadFailure = failure
                null
            } catch (failure: SAXException) {
                lastReadFailure = failure
                null
            }
            persisted == fixtureId
        }
    } catch (failure: Throwable) {
        lastReadFailure?.let { if (it !== failure) failure.addSuppressed(it) }
        throw failure
    }
    // A valid named entry and exact UUID are mandatory; the retry policy
    // applies only to the wait, never the strict independent readback.
    check(readPostgreSqlDataSourceId(projectDir, driverId, dataSourceName) == fixtureId)
    println("ZMYBATIS_E2E_FIXTURE phase=identity_persisted")
    fixtureId
}

internal fun readPostgreSqlDataSourceId(
    projectDir: Path,
    driverId: String = POSTGRES_E2E_DRIVER_ID,
    dataSourceName: String = POSTGRES_E2E_DATA_SOURCE_NAME,
): String = checkNotNull(readPersistedPostgreSqlDataSourceIdOrNull(projectDir, driverId, dataSourceName)) {
    "Database Tools-created PostgreSQL datasource '$dataSourceName' was not persisted"
}

// This reader never hides malformed XML or I/O failures. The bounded
// registration poll may retry them, but a strict readback must still pass.
// Duplicate identity or incorrect driver always fails immediately.
private fun readPersistedPostgreSqlDataSourceIdOrNull(
    projectDir: Path,
    driverId: String,
    dataSourceName: String,
): String? {
    val dataSourcesFile = projectDir.resolve(".idea/dataSources.xml")
    if (!Files.isRegularFile(dataSourcesFile)) return null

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
    var matchedId: String? = null
    for (index in 0 until dataSources.length) {
        val attributes = dataSources.item(index).attributes
        if (attributes.getNamedItem("name")?.nodeValue == dataSourceName) {
            val dataSource = dataSources.item(index) as org.w3c.dom.Element
            val driverRefs = dataSource.getElementsByTagName("driver-ref")
            check(driverRefs.length == 1 &&
                driverRefs.item(0).textContent.trim() == driverId
            ) {
                "Database Tools-created PostgreSQL datasource must use the pinned fixture driver"
            }
            val uuid = attributes.getNamedItem("uuid")?.nodeValue
            check(!uuid.isNullOrBlank()) {
                "Database Tools-created PostgreSQL datasource must have a stable UUID"
            }
            check(matchedId == null) { "Duplicate persisted datasource '$dataSourceName'" }
            matchedId = uuid
        }
    }
    return matchedId
}

private fun xmlFixtureValue(value: String): String =
    value.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

internal fun writePostgreSqlDatabaseToolsDriverFixture(
    configDir: Path,
    postgresJar: Path,
    driverId: String = POSTGRES_E2E_DRIVER_ID,
    driverName: String = POSTGRES_E2E_DRIVER_NAME,
) {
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
                id="${xmlFixtureValue(driverId)}"
                name="${xmlFixtureValue(driverName)}"
                dialect="PostgreSQL"
                driver-class="org.postgresql.Driver"
                icon="AllIcons.Providers.Postgresql">
              <artifact use="false" />
              <option name="auto-sync" value="true" />
              <option name="schema-control" value="AUTOMATIC" />
              <library>
                <url>${xmlFixtureValue(driverJar.toUri().toASCIIString())}</url>
              </library>
            </driver>
          </component>
        </application>
        """.trimIndent(),
    )
}
