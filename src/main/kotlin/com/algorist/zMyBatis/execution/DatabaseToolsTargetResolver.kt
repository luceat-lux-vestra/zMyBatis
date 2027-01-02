package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.execution.TargetResolutionFailure
import com.algorist.zMyBatis.core.execution.TargetResolutionFailureKind
import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.intellij.database.Dbms
import com.intellij.database.model.DasNamespace
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.util.DasUtil
import com.intellij.database.util.DbImplUtil
import com.intellij.database.util.Version
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.project.Project
import java.util.Properties
import java.util.concurrent.CancellationException

internal data class DataSourceCandidate<D>(
    val stableId: String?,
    val resource: D,
)

internal data class SchemaCandidate<S>(
    val name: String,
    val resource: S,
)

internal sealed interface ExactTargetSelectionResult<out D, out S> {
    data class Success<D, S>(
        val resolvedTarget: ResolvedExecutionTarget,
        val dataSource: D,
        val schema: S,
    ) : ExactTargetSelectionResult<D, S>

    data class Failed(
        val failure: TargetResolutionFailure,
    ) : ExactTargetSelectionResult<Nothing, Nothing>
}

internal object ExactTargetSelectionPolicy {
    fun <D, S> resolve(
        descriptor: ExecutionTargetDescriptor,
        dataSources: List<DataSourceCandidate<D>>,
        schemas: (D) -> List<SchemaCandidate<S>>,
    ): ExactTargetSelectionResult<D, S> {
        val targetDataSourceId = descriptor.targetId.dataSourceId.value
        val matchingDataSources = dataSources.filter { it.stableId == targetDataSourceId }

        val dataSource = when (matchingDataSources.size) {
            0 -> return failed(
                TargetResolutionFailureKind.DATA_SOURCE_MISSING,
                "target-resolution-data-source-missing",
            )
            1 -> matchingDataSources.single().resource
            else -> return failed(
                TargetResolutionFailureKind.DATA_SOURCE_AMBIGUOUS,
                "target-resolution-data-source-ambiguous",
            )
        }

        val targetSchema = descriptor.targetId.schema.value
        val matchingSchemas = schemas(dataSource).filter { it.name == targetSchema }
        val schema = when (matchingSchemas.size) {
            0 -> return failed(
                TargetResolutionFailureKind.SCHEMA_MISSING,
                "target-resolution-schema-missing",
            )
            1 -> matchingSchemas.single().resource
            else -> return failed(
                TargetResolutionFailureKind.SCHEMA_AMBIGUOUS,
                "target-resolution-schema-ambiguous",
            )
        }

        return ExactTargetSelectionResult.Success(
            resolvedTarget = ResolvedExecutionTarget(descriptor = descriptor),
            dataSource = dataSource,
            schema = schema,
        )
    }

    private fun failed(
        kind: TargetResolutionFailureKind,
        code: String,
    ): ExactTargetSelectionResult.Failed =
        ExactTargetSelectionResult.Failed(TargetResolutionFailure(kind, code))
}

internal fun classifyDatabaseToolsDatabaseId(dbms: Dbms?): MyBatisDatabaseId? = when (dbms) {
    Dbms.POSTGRES -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL)
    Dbms.ORACLE -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.ORACLE)
    Dbms.MYSQL -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.MYSQL)
    Dbms.MARIA -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.MARIADB)
    Dbms.MSSQL, Dbms.AZURE, Dbms.MSSQL_LOCALDB ->
        MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.MSSQL)
    Dbms.H2 -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.H2)
    Dbms.SQLITE -> MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.SQLITE)
    else -> null
}

/**
 * Maps Database Tools [Dbms] to a verified compatible target [SqlDialect].
 *
 * Incompatible or unproven derivative engines (such as Redshift, Greenplum, CockroachDB, Synapse,
 * and SingleStore) map to [SqlDialect.ANSI] so bound literal materialization fails closed with
 * `DIALECT_UNSUPPORTED` rather than emitting target-incompatible casts (for example,
 * `CAST(... AS uuid)` on Redshift).
 */
internal fun classifyDatabaseToolsSqlDialect(dbms: Dbms?): SqlDialect = when (dbms) {
    Dbms.POSTGRES -> SqlDialect.POSTGRESQL
    Dbms.MYSQL, Dbms.MARIA, Dbms.MYSQL_AURORA -> SqlDialect.MYSQL
    Dbms.ORACLE -> SqlDialect.ORACLE
    Dbms.MSSQL, Dbms.AZURE, Dbms.MSSQL_LOCALDB -> SqlDialect.MSSQL
    Dbms.H2 -> SqlDialect.H2
    Dbms.SQLITE -> SqlDialect.SQLITE
    else -> SqlDialect.ANSI
}

/** Derive both semantics from one metadata read, even when the datasource changes during resolution. */
internal fun resolveDatabaseToolsTarget(
    descriptor: ExecutionTargetDescriptor,
    bindingModesLookup: (Dbms) -> JdbcBindingModes = { JdbcBindingModes() },
    dbmsLookup: () -> Dbms?,
): ResolvedExecutionTarget {
    val dbms = readDataSourceMetadata(dbmsLookup)
    return ResolvedExecutionTarget(
        descriptor = descriptor,
        effectiveDatabaseId = classifyDatabaseToolsDatabaseId(dbms),
        sqlDialect = classifyDatabaseToolsSqlDialect(dbms),
        bindingModes = when (dbms) {
            Dbms.MYSQL, Dbms.POSTGRES, Dbms.MSSQL, Dbms.AZURE, Dbms.MSSQL_LOCALDB ->
                readDataSourceMetadata { bindingModesLookup(dbms) } ?: JdbcBindingModes()
            else -> JdbcBindingModes()
        },
    )
}

private fun driverBindingModes(dbms: Dbms, dataSource: DbDataSource): JdbcBindingModes {
    val local = DbImplUtil.getMaybeLocalDataSource(dataSource) ?: return JdbcBindingModes()
    return driverBindingModes(
        dbms, local.driverClass, local.exactDriverVersion, local.version, local.url, local.connectionProperties,
    )
}

private val postgresUrl = Regex("""jdbc:postgresql://[A-Za-z0-9._-]+(?::[0-9]+)?/[A-Za-z0-9._-]+""")
private val sqlServerUrl = Regex("""jdbc:sqlserver://[A-Za-z0-9._-]+(?::[0-9]+)?""")

// Inspect plain single-host settings only. Keep no URLs, property values or credentials
// in the plan. Every occurrence must agree, irrespective of URL/property precedence.
internal fun driverBindingModes(
    dbms: Dbms,
    driverClass: String?,
    driverVersion: Version,
    serverVersion: Version,
    url: String?,
    properties: Properties,
): JdbcBindingModes {
    val unknown = JdbcBindingModes()
    if (url == null || properties.any { it.key !is String || it.value !is String }) return unknown
    return when (dbms) {
        Dbms.MYSQL -> mysqlBindingModes(driverClass, driverVersion, serverVersion, url, properties)
        Dbms.POSTGRES -> postgresBindingModes(driverClass, driverVersion, url, properties)
        Dbms.MSSQL, Dbms.AZURE, Dbms.MSSQL_LOCALDB ->
            sqlServerBindingModes(driverClass, driverVersion, serverVersion, url, properties)
        else -> unknown
    }
}

private fun postgresBindingModes(
    driverClass: String?,
    driverVersion: Version,
    url: String,
    properties: Properties,
): JdbcBindingModes {
    if (driverClass != "org.postgresql.Driver" || driverVersion[0] != 42 || driverVersion[1] != 7 ||
        !postgresUrl.matches(url.substringBefore('?'))
    ) return JdbcBindingModes()
    val settings = driverSettings(url.substringAfter('?', ""), '&', properties) ?: return JdbcBindingModes()
    return JdbcBindingModes(
        postgresBinaryFloat4 = settings.all { (key, value) -> allowsBinaryFloat(key, value) },
        postgresVarchar = settings.all { (key, value) -> allowsVarchar(key, value) },
    )
}

private fun sqlServerBindingModes(
    driverClass: String?,
    driverVersion: Version,
    serverVersion: Version,
    url: String,
    properties: Properties,
): JdbcBindingModes {
    if (driverClass != "com.microsoft.sqlserver.jdbc.SQLServerDriver" ||
        driverVersion[0] != 13 || driverVersion[1] != 2 || serverVersion[0] < 10 || serverVersion == Version.INFINITY ||
        !sqlServerUrl.matches(url.substringBefore(';'))
    ) return JdbcBindingModes()
    val settings = driverSettings(url.substringAfter(';', ""), ';', properties) ?: return JdbcBindingModes()
    return sqlServerModes(settings)
}

private fun driverSettings(options: String, separator: Char, properties: Properties): List<Pair<String, String>>? {
    val entries = options.split(separator).filter(String::isNotEmpty)
    if (entries.any { !plainDriverOption.matches(it) }) return null
    val keys = properties.stringPropertyNames()
    if (keys.any { it != it.trim() }) return null
    return entries.map { it.substringBefore('=') to it.substringAfter('=') } +
        keys.map { it to properties.getProperty(it) }
}

// Both setString and setNull(VARCHAR) depend on stringtype. Simple queries
// use untyped literals and service files may supply options outside this snapshot.
private fun allowsVarchar(key: String, value: String): Boolean = when (key.lowercase()) {
    "stringtype" -> value.equals("varchar", ignoreCase = true)
    "preferquerymode" -> value == "extended"
    "service" -> false
    else -> true
}

private fun allowsBinaryFloat(key: String, value: String): Boolean = when (key.lowercase()) {
    "binarytransfer" -> value.equals(BOOL_TRUE, ignoreCase = true)
    "binarytransferdisable", "service" -> false
    "preferquerymode" -> value == "extended"
    else -> true
}

private fun sqlServerModes(settings: List<Pair<String, String>>): JdbcBindingModes {
    val time = settings.filter { it.first.equals("sendTimeAsDatetime", ignoreCase = true) }
    val timestamp = settings.filter { it.first.equals("datetimeParameterType", ignoreCase = true) }
    val unicode = settings.filter { it.first.equals("sendStringParametersAsUnicode", ignoreCase = true) }
    return JdbcBindingModes(
        mssqlTime = time.isNotEmpty() && time.all { it.second.equals("false", ignoreCase = true) },
        mssqlDateTime2 = timestamp.all { it.second.equals("datetime2", ignoreCase = true) },
        mssqlSendStringParametersAsUnicode = unicode.all { it.second.equals(BOOL_TRUE, ignoreCase = true) },
    )
}

// Connector/J enables fractional seconds by default. Only accept plain single-host
// settings whose URL and driver properties agree. Never retain the URL or properties.
private const val BOOL_TRUE = "true"
private const val MYSQL_CHAR_ENCODING = "characterEncoding"
private const val MYSQL_CONN_COLLATION = "connectionCollation"

internal fun mysqlFractionalSecondsSupported(
    driverClass: String?,
    driverVersion: Version,
    serverVersion: Version,
    url: String?,
    properties: Properties,
): Boolean {
    val settings = verifiedMysqlSettings(driverClass, driverVersion, serverVersion, url, properties) ?: return false
    return settings.all { (key, value) -> mysqlFractionalSettingSupported(key, value) }
}

private fun mysqlBindingModes(
    driverClass: String?,
    driverVersion: Version,
    serverVersion: Version,
    url: String?,
    properties: Properties,
): JdbcBindingModes {
    val settings = verifiedMysqlSettings(driverClass, driverVersion, serverVersion, url, properties)
        ?: return JdbcBindingModes()
    val hasWrongCase = settings.any { (key, _) ->
        (key.equals(MYSQL_CHAR_ENCODING, ignoreCase = true) && key != MYSQL_CHAR_ENCODING) ||
            (key.equals(MYSQL_CONN_COLLATION, ignoreCase = true) && key != MYSQL_CONN_COLLATION)
    }
    val encodings = settings.filter { it.first == MYSQL_CHAR_ENCODING }
    val collations = settings.filter { it.first == MYSQL_CONN_COLLATION }
    return JdbcBindingModes(
        mysqlFractionalSeconds = settings.all { (key, value) -> mysqlFractionalSettingSupported(key, value) },
        mysqlUtf8 = !hasWrongCase &&
            encodings.isNotEmpty() &&
            encodings.all { isUtf8Encoding(it.second) } &&
            collations.all { it.second.startsWith("utf8mb4_", ignoreCase = true) },
    )
}

private fun verifiedMysqlSettings(
    driverClass: String?,
    driverVersion: Version,
    serverVersion: Version,
    url: String?,
    properties: Properties,
): List<Pair<String, String>>? {
    if (driverClass != "com.mysql.cj.jdbc.Driver" || driverVersion[0] !in 8..9 ||
        !serverVersion.isOrGreater(5, 6, 4) || serverVersion == Version.INFINITY
    ) return null
    if (url == null || !plainMysqlUrl.matches(url.substringBefore('?'))) return null
    val settings = driverSettings(url.substringAfter('?', ""), '&', properties) ?: return null
    return settings.takeIf { it.all { (key, _) -> key.lowercase() !in setOf("useconfigs", "propertiestransform") } }
}

private val plainMysqlUrl = Regex("""jdbc:mysql://[A-Za-z0-9._-]+(?::[0-9]+)?(?:/[A-Za-z0-9._-]*)?""")
private val plainDriverOption = Regex("""[A-Za-z0-9._-]+=[A-Za-z0-9._-]*""")

private fun mysqlFractionalSettingSupported(key: String, value: String): Boolean = when (key.lowercase()) {
    "sendfractionalseconds", "sendfractionalsecondsfortime" -> value.equals(BOOL_TRUE, ignoreCase = true)
    else -> true
}

private fun isUtf8Encoding(value: String): Boolean =
    value.equals("utf-8", ignoreCase = true) || value.equals("utf8", ignoreCase = true)

internal fun databaseToolsStableDataSourceId(dataSource: DbDataSource): String? = readDataSourceMetadata {
    DbImplUtil.getMaybeLocalDataSource(dataSource)
        ?.uniqueId
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
}

// Only ordinary metadata failures mean "unknown". Preserve platform control flow and fatal errors.
private inline fun <T> readDataSourceMetadata(lookup: () -> T?): T? =
    runCatching(lookup).getOrElse { failure ->
        if (failure !is Exception || failure is ControlFlowException ||
            failure is CancellationException || failure is InterruptedException
        ) {
            throw failure
        }
        null
    }

/**
 * Database Tools DBMS identity determines MyBatis databaseId and the SQL literal dialect.
 *
 * A missing or unmapped DBMS identity never invalidates the already-resolved datasource/schema.
 */
internal sealed interface DatabaseToolsTargetResolution {
    data class Success(
        val resolvedTarget: ResolvedExecutionTarget,
        val dataSource: DbDataSource,
        val schema: DasNamespace,
    ) : DatabaseToolsTargetResolution

    data class Failed(
        val failure: TargetResolutionFailure,
    ) : DatabaseToolsTargetResolution
}

/**
 * Resolves persisted target identity to exact live Database Tools resources.
 *
 * Datasource DBMS family is deliberately not an admission gate. IntelliJ Database Tools owns the
 * configured driver, connection/session, and vendor execution semantics. A proven DBMS identity is
 * translated into optional MyBatis databaseId and dialect context after exact target resolution.
 */
@Suppress("unused") // #167 establishes the adapter; orchestration wiring is a later #65 slice.
internal class DatabaseToolsTargetResolver(
    private val project: Project,
) {
    fun resolve(descriptor: ExecutionTargetDescriptor): DatabaseToolsTargetResolution {
        val candidates = DbPsiFacade.getInstance(project).dataSources.map { dataSource ->
            DataSourceCandidate(
                stableId = databaseToolsStableDataSourceId(dataSource),
                resource = dataSource,
            )
        }

        return when (
            val selected = ExactTargetSelectionPolicy.resolve(
                descriptor = descriptor,
                dataSources = candidates,
                schemas = { dataSource ->
                    DasUtil.getSchemas(dataSource)
                        .map { schema -> SchemaCandidate(schema.name, schema) }
                        .toList()
                },
            )
        ) {
            is ExactTargetSelectionResult.Success -> DatabaseToolsTargetResolution.Success(
                resolvedTarget = resolveDatabaseToolsTarget(
                    selected.resolvedTarget.descriptor,
                    bindingModesLookup = { driverBindingModes(it, selected.dataSource) },
                    dbmsLookup = { selected.dataSource.dbms },
                ),
                dataSource = selected.dataSource,
                schema = selected.schema,
            )
            is ExactTargetSelectionResult.Failed -> DatabaseToolsTargetResolution.Failed(selected.failure)
        }
    }

}
