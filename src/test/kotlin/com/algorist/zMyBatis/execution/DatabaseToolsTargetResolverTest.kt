package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.execution.TargetResolutionFailureKind
import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.intellij.database.Dbms
import com.intellij.database.util.Version
import com.intellij.openapi.progress.ProcessCanceledException
import java.util.Properties
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseToolsTargetResolverTest {
    @Test
    fun databaseToolsDbmsProducesSemanticDatabaseIdAndBuiltInFamilySqlDialect() {
        assertEquals(
            ConventionalMyBatisDatabaseIds.POSTGRESQL,
            classifyDatabaseToolsDatabaseId(Dbms.POSTGRES)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.ORACLE,
            classifyDatabaseToolsDatabaseId(Dbms.ORACLE)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.MYSQL,
            classifyDatabaseToolsDatabaseId(Dbms.MYSQL)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.MARIADB,
            classifyDatabaseToolsDatabaseId(Dbms.MARIA)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.MSSQL,
            classifyDatabaseToolsDatabaseId(Dbms.MSSQL)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.H2,
            classifyDatabaseToolsDatabaseId(Dbms.H2)?.value,
        )
        assertEquals(
            ConventionalMyBatisDatabaseIds.SQLITE,
            classifyDatabaseToolsDatabaseId(Dbms.SQLITE)?.value,
        )
        assertEquals(null, classifyDatabaseToolsDatabaseId(Dbms.REDSHIFT))
        assertEquals(null, classifyDatabaseToolsDatabaseId(Dbms.UNKNOWN))
        assertEquals(null, classifyDatabaseToolsDatabaseId(null))

        assertEquals(SqlDialect.POSTGRESQL, classifyDatabaseToolsSqlDialect(Dbms.POSTGRES))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.REDSHIFT))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.GREENPLUM))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.COCKROACH))
        assertEquals(SqlDialect.MYSQL, classifyDatabaseToolsSqlDialect(Dbms.MYSQL))
        assertEquals(SqlDialect.MYSQL, classifyDatabaseToolsSqlDialect(Dbms.MARIA))
        assertEquals(SqlDialect.MYSQL, classifyDatabaseToolsSqlDialect(Dbms.MYSQL_AURORA))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.MEMSQL))
        assertEquals(SqlDialect.ORACLE, classifyDatabaseToolsSqlDialect(Dbms.ORACLE))
        assertEquals(SqlDialect.MSSQL, classifyDatabaseToolsSqlDialect(Dbms.MSSQL))
        assertEquals(SqlDialect.MSSQL, classifyDatabaseToolsSqlDialect(Dbms.AZURE))
        assertEquals(SqlDialect.MSSQL, classifyDatabaseToolsSqlDialect(Dbms.MSSQL_LOCALDB))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.SYNAPSE))
        assertEquals(SqlDialect.H2, classifyDatabaseToolsSqlDialect(Dbms.H2))
        assertEquals(SqlDialect.SQLITE, classifyDatabaseToolsSqlDialect(Dbms.SQLITE))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(Dbms.UNKNOWN))
        assertEquals(SqlDialect.ANSI, classifyDatabaseToolsSqlDialect(null))
    }

    @Test
    fun mysqlFractionsRequireKnownConnectorDefaultsOrExplicitSupport() {
        val url = "jdbc:mysql://localhost:3306/demo"
        val driver = "com.mysql.cj.jdbc.Driver"
        fun supports(
            suffix: String = "",
            options: Properties = Properties(),
            driverClass: String = driver,
            driverVersion: Version = Version.of(9, 4, 0),
            server: Version = Version.of(8, 4, 0),
        ) = mysqlFractionalSecondsSupported(driverClass, driverVersion, server, url + suffix, options)

        assertTrue(supports())
        assertTrue(supports("?sslMode=REQUIRED&sendFractionalSeconds=true"))
        assertFalse(supports("?sendFractionalSeconds=false"))
        assertFalse(supports("?sendFractionalSeconds=true&sendFractionalSeconds=false"))
        assertFalse(supports("?sendFractional%53econds=false"))
        assertFalse(supports("?useConfigs=custom"))
        assertFalse(supports(driverClass = "other.Driver"))
        assertFalse(supports(driverVersion = Version.ZERO))
        assertFalse(supports(server = Version.of(5, 6, 3)))
        for (key in listOf("sendFractionalSeconds", "sendFractionalSecondsForTime", "propertiesTransform")) {
            assertFalse(supports(options = Properties().apply { setProperty(key, "false") }))
        }
        fun mysqlModes(suffix: String = "", options: Properties = Properties(), driverClass: String = driver) =
            driverBindingModes(Dbms.MYSQL, driverClass, Version.of(9, 4, 0), Version.of(8, 4, 0), url + suffix, options)
        val utf8Option = "?characterEncoding=UTF-8"
        assertFalse(mysqlModes().mysqlUtf8)
        assertTrue(mysqlModes(utf8Option).mysqlUtf8)
        assertTrue(mysqlModes("?characterEncoding=utf8").mysqlUtf8)
        assertFalse(mysqlModes("?characterEncoding=windows-1252").mysqlUtf8)
        assertFalse(mysqlModes("$utf8Option&useConfigs=custom").mysqlUtf8)
        assertFalse(mysqlModes(utf8Option, driverClass = "other.Driver").mysqlUtf8)
        val latinProps = Properties().apply { setProperty("characterEncoding", "latin1") }
        assertFalse(mysqlModes(utf8Option, latinProps).mysqlUtf8)
        assertTrue(mysqlModes("$utf8Option&connectionCollation=utf8mb4_0900_ai_ci").mysqlUtf8)
        assertFalse(mysqlModes("$utf8Option&connectionCollation=latin1_swedish_ci").mysqlUtf8)
        assertFalse(mysqlModes("$utf8Option&connectionCollation=utf8_general_ci").mysqlUtf8)
        val latinCollationProps = Properties().apply { setProperty("connectionCollation", "latin1_swedish_ci") }
        assertFalse(mysqlModes(utf8Option, latinCollationProps).mysqlUtf8)
        assertFalse(mysqlModes("?CHARACTERENCODING=UTF-8").mysqlUtf8)
        assertFalse(mysqlModes("$utf8Option&CONNECTIONCOLLATION=utf8mb4_0900_ai_ci").mysqlUtf8)
    }

    @Test
    fun postgresFloatRequiresKnownBinaryTransfer() {
        fun modes(
            options: String = "",
            props: Properties = Properties(),
            driver: String? = "org.postgresql.Driver",
            version: Version = Version.of(42, 7, 15),
        ) = driverBindingModes(
            Dbms.POSTGRES, driver, version, Version.of(18, 7), "jdbc:postgresql://localhost/db$options", props,
        )
        assertTrue(modes().postgresBinaryFloat4)
        assertEquals(JdbcBindingModes(), modes(driver = null))
        assertEquals(JdbcBindingModes(), modes(version = Version.of(42, 6)))
        assertEquals(JdbcBindingModes(), modes(props = Properties().apply { put("binaryTransfer", false) }))
        for (option in listOf("?binaryTransfer=false", "?preferQueryMode=simple", "?binaryTransferDisable=float4", "?service=other", "?binaryTransfer%44isable=700")) {
            assertFalse(modes(option).postgresBinaryFloat4)
        }
        val props = Properties().apply { setProperty("binaryTransferDisable", "700") }
        assertFalse(modes("?binaryTransfer=true", props).postgresBinaryFloat4)
    }

    @Test
    fun postgresVarcharRequiresConsistentExtendedStringBinding() {
        fun modes(options: String = "", props: Properties = Properties()) = driverBindingModes(
            Dbms.POSTGRES, "org.postgresql.Driver", Version.of(42, 7, 15), Version.of(18, 7),
            "jdbc:postgresql://localhost/db$options", props,
        )
        assertTrue(modes().postgresVarchar)
        assertTrue(modes("?stringtype=varchar&binaryTransfer=false").postgresVarchar)
        val unspecified = Properties().apply { setProperty("stringtype", "unspecified") }
        assertFalse(modes("?stringtype=varchar", unspecified).postgresVarchar)
        assertTrue(modes(props = unspecified).postgresBinaryFloat4)
        for (option in listOf("?stringtype=unspecified", "?preferQueryMode=simple", "?service=other", "?stringtype=other")) {
            assertFalse(modes(option).postgresVarchar)
        }
    }

    @Test
    fun sqlServerModesRequireIndependentVerifiedParameterTypes() {
        fun modes(
            options: String = "",
            props: Properties = Properties(),
            version: Version = Version.of(16, 0),
            dbms: Dbms = Dbms.MSSQL,
            driverVersion: Version = Version.of(13, 2),
        ) = driverBindingModes(
            dbms, "com.microsoft.sqlserver.jdbc.SQLServerDriver", driverVersion, version,
            "jdbc:sqlserver://localhost:1433$options", props,
        )
        assertEquals(JdbcBindingModes(mssqlDateTime2 = true, mssqlSendStringParametersAsUnicode = true), modes())
        assertEquals(
            JdbcBindingModes(mssqlDateTime2 = true, mssqlSendStringParametersAsUnicode = true),
            modes(";sendStringParametersAsUnicode=true"),
        )
        assertEquals(
            JdbcBindingModes(mssqlDateTime2 = true, mssqlSendStringParametersAsUnicode = false),
            modes(";sendStringParametersAsUnicode=false"),
        )
        val unicodeFalse = Properties().apply { setProperty("sendStringParametersAsUnicode", "false") }
        assertEquals(
            JdbcBindingModes(mssqlDateTime2 = true, mssqlSendStringParametersAsUnicode = false),
            modes(";sendStringParametersAsUnicode=true", unicodeFalse),
        )
        val both = ";sendTimeAsDatetime=false;datetimeParameterType=datetime2;"
        for (dbms in listOf(Dbms.MSSQL, Dbms.AZURE, Dbms.MSSQL_LOCALDB)) {
            assertEquals(
                JdbcBindingModes(mssqlTime = true, mssqlDateTime2 = true, mssqlSendStringParametersAsUnicode = true),
                modes(both, dbms = dbms),
            )
        }
        assertEquals(JdbcBindingModes(), modes(both, driverVersion = Version.of(13, 1)))
        assertEquals(JdbcBindingModes(), modes(both, version = Version.INFINITY))
        assertEquals(JdbcBindingModes(), modes(both, version = Version.ZERO))
        assertEquals(JdbcBindingModes(mssqlSendStringParametersAsUnicode = true), modes(";datetimeParameterType=datetime"))
        assertEquals(JdbcBindingModes(mssqlSendStringParametersAsUnicode = true), modes(";datetimeParameterType=datetimeoffset"))
        val props = Properties().apply {
            setProperty("sendTimeAsDatetime", "true")
            setProperty("datetimeParameterType", "datetime")
        }
        assertEquals(JdbcBindingModes(mssqlSendStringParametersAsUnicode = true), modes(both, props))
        assertEquals(JdbcBindingModes(), modes(";sendTimeAsDatetime={false}"))
    }

    @Test
    fun fractionalMetadataFailuresPreserveTargetAndControlFlow() {
        val descriptor = descriptor(DATA_SOURCE_ID, SCHEMA)
        assertTrue(resolveDatabaseToolsTarget(descriptor, { JdbcBindingModes(mysqlFractionalSeconds = true) }) { Dbms.MYSQL }.bindingModes.mysqlFractionalSeconds)
        val unknown = resolveDatabaseToolsTarget(descriptor, { error("metadata unavailable") }) { Dbms.MYSQL }
        assertEquals(SqlDialect.MYSQL, unknown.sqlDialect)
        assertFalse(unknown.bindingModes.mysqlFractionalSeconds)
        assertFalse(resolveDatabaseToolsTarget(descriptor, { throw AssertionError() }) { Dbms.MARIA }.bindingModes.mysqlFractionalSeconds)
        assertThrows(AssertionError::class.java) {
            resolveDatabaseToolsTarget(descriptor, { throw AssertionError() }) { Dbms.MYSQL }
        }
        assertThrows(CancellationException::class.java) {
            resolveDatabaseToolsTarget(descriptor, { throw CancellationException() }) { Dbms.MYSQL }
        }
    }

    @Test
    fun targetSemanticsShareOneMetadataReadAndFailClosedOnUnavailableMetadata() {
        val descriptor = descriptor(DATA_SOURCE_ID, SCHEMA)
        var reads = 0
        val target = resolveDatabaseToolsTarget(descriptor) {
            reads++
            Dbms.POSTGRES
        }
        assertEquals(1, reads)
        assertEquals(ConventionalMyBatisDatabaseIds.POSTGRESQL, target.effectiveDatabaseId?.value)
        assertEquals(SqlDialect.POSTGRESQL, target.sqlDialect)

        for (failure in listOf(IllegalStateException(), IllegalArgumentException(), java.io.IOException())) {
            val unknown = resolveDatabaseToolsTarget(descriptor) { throw failure }
            assertSame(descriptor, unknown.descriptor)
            assertEquals(null, unknown.effectiveDatabaseId)
            assertEquals(SqlDialect.ANSI, unknown.sqlDialect)
        }
    }

    @Test
    fun targetLookupPreservesCancellationAndFatalFailures() {
        val descriptor = descriptor(DATA_SOURCE_ID, SCHEMA)
        val cancellation = ProcessCanceledException()
        assertSame(cancellation, assertThrows(ProcessCanceledException::class.java) {
            resolveDatabaseToolsTarget(descriptor) { throw cancellation }
        })
        val cancelled = CancellationException()
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            resolveDatabaseToolsTarget(descriptor) { throw cancelled }
        })
        val fatal = LinkageError()
        assertSame(fatal, assertThrows(LinkageError::class.java) {
            resolveDatabaseToolsTarget(descriptor) { throw fatal }
        })
        assertThrows(InterruptedException::class.java) {
            resolveDatabaseToolsTarget(descriptor) { throw InterruptedException() }
        }
    }

    @Test
    fun uniqueDatasourceAndSchemaResolveExactResourcesWithoutDbmsClassification() {
        val descriptor = descriptor(DATA_SOURCE_ID, SCHEMA, "renamed-display")
        val ds = Resource("datasource-1")
        val schema = Resource("schema-public")

        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor,
            dataSources = listOf(
                DataSourceCandidate(DATA_SOURCE_ID, ds),
                DataSourceCandidate("ds-2", Resource(OTHER_NAME)),
            ),
            schemas = {
                listOf(
                    SchemaCandidate(SCHEMA, schema),
                    SchemaCandidate("audit", Resource("schema-audit")),
                )
            },
        ) as ExactTargetSelectionResult.Success

        assertSame(ds, result.dataSource)
        assertSame(schema, result.schema)
        assertEquals(descriptor, result.resolvedTarget.descriptor)
        assertEquals(descriptor.targetId, result.resolvedTarget.targetId)
    }

    @Test
    fun missingDatasourceFailsBeforeSchemaLookup() {
        var schemaCalls = 0
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor("wanted", SCHEMA),
            dataSources = listOf(
                DataSourceCandidate(OTHER_NAME, Resource(OTHER_NAME)),
                DataSourceCandidate(null, Resource("unproven-id")),
            ),
            schemas = {
                schemaCalls++
                emptyList<SchemaCandidate<Resource>>()
            },
        )

        assertFailure(result, TargetResolutionFailureKind.DATA_SOURCE_MISSING)
        assertEquals(0, schemaCalls)
    }

    @Test
    fun duplicateStableDatasourceIdFailsAmbiguousWithoutNameFallback() {
        var schemaCalls = 0
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor(DATA_SOURCE_ID, SCHEMA, "display-name-is-not-authority"),
            dataSources = listOf(
                DataSourceCandidate(DATA_SOURCE_ID, Resource("first")),
                DataSourceCandidate(DATA_SOURCE_ID, Resource("second")),
            ),
            schemas = {
                schemaCalls++
                listOf(SchemaCandidate(SCHEMA, Resource(SCHEMA_RESOURCE_ID)))
            },
        )

        assertFailure(result, TargetResolutionFailureKind.DATA_SOURCE_AMBIGUOUS)
        assertEquals(0, schemaCalls)
    }

    @Test
    fun missingSchemaFailsClosed() {
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor(DATA_SOURCE_ID, SCHEMA),
            dataSources = listOf(DataSourceCandidate(DATA_SOURCE_ID, Resource(DATA_SOURCE_RESOURCE_ID))),
            schemas = { listOf(SchemaCandidate(OTHER_NAME, Resource("other-schema"))) },
        )

        assertFailure(result, TargetResolutionFailureKind.SCHEMA_MISSING)
    }

    @Test
    fun duplicateExactSchemaFailsAmbiguous() {
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor(DATA_SOURCE_ID, SCHEMA),
            dataSources = listOf(DataSourceCandidate(DATA_SOURCE_ID, Resource(DATA_SOURCE_RESOURCE_ID))),
            schemas = {
                listOf(
                    SchemaCandidate(SCHEMA, Resource("schema-1")),
                    SchemaCandidate(SCHEMA, Resource("schema-2")),
                )
            },
        )

        assertFailure(result, TargetResolutionFailureKind.SCHEMA_AMBIGUOUS)
    }

    @Test
    fun schemaMatchingIsExactAndCaseSensitive() {
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor(DATA_SOURCE_ID, "Public"),
            dataSources = listOf(DataSourceCandidate(DATA_SOURCE_ID, Resource(DATA_SOURCE_RESOURCE_ID))),
            schemas = { listOf(SchemaCandidate(SCHEMA, Resource(SCHEMA_RESOURCE_ID))) },
        )

        assertFailure(result, TargetResolutionFailureKind.SCHEMA_MISSING)
    }

    @Test
    fun displayNameChangesCannotAffectSelection() {
        val dataSources = listOf(DataSourceCandidate(DATA_SOURCE_ID, Resource(DATA_SOURCE_RESOURCE_ID)))
        val schemas: (Resource) -> List<SchemaCandidate<Resource>> = {
            listOf(SchemaCandidate(SCHEMA, Resource(SCHEMA_RESOURCE_ID)))
        }

        val before = ExactTargetSelectionPolicy.resolve(
            descriptor(DATA_SOURCE_ID, SCHEMA, "old-name"),
            dataSources,
            schemas,
        ) as ExactTargetSelectionResult.Success
        val after = ExactTargetSelectionPolicy.resolve(
            descriptor(DATA_SOURCE_ID, SCHEMA, "new-name"),
            dataSources,
            schemas,
        ) as ExactTargetSelectionResult.Success

        assertSame(before.dataSource, after.dataSource)
        assertEquals(before.resolvedTarget.targetId, after.resolvedTarget.targetId)
    }

    @Test
    fun failureDiagnosticsContainNoResourcesOrSql() {
        val secretResource = Resource("jdbc-console-secret")
        val result = ExactTargetSelectionPolicy.resolve(
            descriptor = descriptor("missing", SCHEMA),
            dataSources = listOf(DataSourceCandidate(OTHER_NAME, secretResource)),
            schemas = { emptyList<SchemaCandidate<Resource>>() },
        )

        val failure = (result as ExactTargetSelectionResult.Failed).failure
        assertTrue(failure.code.startsWith("target-resolution-"))
        assertTrue(!failure.toString().contains(secretResource.id))
        assertTrue(!failure.toString().contains("SELECT"))
    }

    private fun descriptor(
        dataSourceId: String,
        schema: String,
        displayName: String? = "display",
    ) = ExecutionTargetDescriptor(
        targetId = ExecutionTargetId(
            dataSourceId = StableDataSourceId(dataSourceId),
            schema = ExplicitSchemaIdentity(schema),
        ),
        dataSourceDisplayName = displayName,
    )

    private fun assertFailure(
        result: ExactTargetSelectionResult<Resource, Resource>,
        expectedKind: TargetResolutionFailureKind,
    ) {
        val failure = (result as ExactTargetSelectionResult.Failed).failure
        assertEquals(expectedKind, failure.kind)
    }

    private data class Resource(val id: String)

    private companion object {
        const val DATA_SOURCE_ID = "ds-1"
        const val SCHEMA = "public"
        const val OTHER_NAME = "other"
        const val DATA_SOURCE_RESOURCE_ID = "ds"
        const val SCHEMA_RESOURCE_ID = "schema"
    }
}
