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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal const val POSTGRES_E2E_DRIVER_ID = "zmybatis-postgresql-fixture"
internal const val POSTGRES_E2E_DRIVER_NAME = "zMyBatis PostgreSQL fixture"
internal const val POSTGRES_E2E_DATA_SOURCE_NAME = POSTGRES_E2E_DRIVER_NAME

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

internal fun Driver.preparePostgreSqlFixtureThroughDatabaseToolsApi(
    projectDir: Path,
    driverId: String = POSTGRES_E2E_DRIVER_ID,
    dataSourceName: String = POSTGRES_E2E_DATA_SOURCE_NAME,
) = withContext {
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
            setUrlSmart("jdbc:postgresql://127.0.0.1:5432/zmybatis?user=zmybatis")
            setUsername("zmybatis")
            // The disposable CI PostgreSQL listener is trust-authenticated.
            // The restart/password-safe scenario deliberately retains its credential path.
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
    waitFor(
        message = "fixture: Database Tools persisted the exact datasource and pinned driver reference",
        timeout = 30.seconds,
    ) {
        val file = projectDir.resolve(".idea/dataSources.xml")
        Files.isRegularFile(file) && readPostgreSqlDataSourceId(projectDir, driverId, dataSourceName) == fixtureId
    }
    println("ZMYBATIS_E2E_FIXTURE phase=identity_persisted")
}

internal fun readPostgreSqlDataSourceId(
    projectDir: Path,
    driverId: String = POSTGRES_E2E_DRIVER_ID,
    dataSourceName: String = POSTGRES_E2E_DATA_SOURCE_NAME,
): String {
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
            return uuid
        }
    }
    error("Database Tools-created PostgreSQL datasource '$dataSourceName' was not persisted")
}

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
                id="$driverId"
                name="$driverName"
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
