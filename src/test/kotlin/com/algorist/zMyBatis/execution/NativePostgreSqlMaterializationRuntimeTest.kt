package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanResult
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanner
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.materialization.NativeExecutionPlanMaterializer
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationResult
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparationSource
import com.algorist.zMyBatis.core.preparation.PreparedExecution
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaStatementId
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MethodSignature
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.mybatis.MyBatisInvocationContractFactory
import com.algorist.zMyBatis.mybatis.MyBatisPreparationEngine
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.console.session.DatabaseSessionViewService
import com.intellij.database.dataSource.DatabaseAuthProviderNames
import com.intellij.database.dataSource.DatabaseDriver
import com.intellij.database.dataSource.DatabaseDriverImpl
import com.intellij.database.dataSource.DatabaseDriverManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.dataSource.url.template.UrlTemplate
import com.intellij.database.datagrid.DataRequest
import com.intellij.database.remote.jdbc.RemoteConnection
import com.intellij.database.remote.jdbc.RemotePreparedStatement
import com.intellij.database.dataSource.DatabaseConnectionCore
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.settings.DatabaseSettings
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.classpath.SimpleClasspathElementFactory
import org.apache.ibatis.mapping.MappedStatement
import org.apache.ibatis.mapping.SqlCommandType
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver
import org.apache.ibatis.session.Configuration
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.sql.PreparedStatement
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real PostgreSQL proof for the shipping bound execution bridge.
 *
 * Stock MyBatis prepares the ordered bindings, NativeExecutionPlanMaterializer produces the exact
 * executable SQL artifact, and Database Tools owns the PostgreSQL connection/session used for the
 * semantic round-trip. No retired prepared/modal backend participates in this proof.
 */
class NativePostgreSqlMaterializationRuntimeTest : BasePlatformTestCase() {

    fun testNativeMaterializedCommonScalarEnvelopeThroughDatabaseToolsOwnedSession() {
        val fixture = registerPostgreSqlDataSource(project)
        try {
            val instant = Instant.parse("2026-11-18T03:00:17Z")
            val captured = prepareCapturedBindingExecution(
                byteValue = 7.toByte(),
                shortValue = 8.toShort(),
                intValue = 9,
                longValue = 42L,
                floatValue = 11.25f,
                doubleValue = 12.5,
                decimalValue = BigDecimal("13.75"),
                flag = true,
                text = "captured-proof",
                binary = byteArrayOf(1, 2, 3),
                date = LocalDate.of(2026, 11, 18),
                time = LocalTime.of(12, 34, 56),
                dateTime = LocalDateTime.of(2026, 11, 18, 12, 34, 56),
                instant = instant,
                items = listOf("left", "right"),
                effectiveDatabaseId = MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
            )

            // Instant/TIMESTAMP remains outside the first materialization envelope because JDBC
            // timestamp timezone conversion needs a separate parity proof. Remove only that one
            // captured mapping while preserving every other common scalar and foreach binding.
            val bindings = captured.orderedBindings
                .filterNot { it.property == "instant" }
                .mapIndexed { index, binding -> binding.copy(index = index) }
            check(bindings.size == 16) {
                "native materialized scalar proof must retain sixteen non-Instant bindings"
            }
            val nullBinding = bindings.single { it.property == "nullableText" }
            check(nullBinding.value == InputValue.NullValue)
            check(nullBinding.metadata.mappingJavaTypeIdentity == "java.lang.Object")
            check(
                nullBinding.metadata.typeHandlerIdentity ==
                    "org.apache.ibatis.type.ObjectTypeHandler",
            )
            check(nullBinding.metadata.effectiveJdbcTypeIdentity == "VARCHAR")

            val sql = """
                SELECT
                  (?::smallint)::text,
                  (?::smallint)::text,
                  (?::integer)::text,
                  (?::bigint)::text,
                  (?::real)::text,
                  (?::double precision)::text,
                  (?::numeric)::text,
                  (?::boolean)::text,
                  ?::varchar,
                  encode(?::bytea, 'hex'),
                  (?::date)::text,
                  (?::time)::text,
                  (?::timestamp)::text,
                  pg_typeof(?)::text,
                  array_to_string(ARRAY[?, ?]::text[], '|')
            """.trimIndent()
            val execution = PreparedExecution(
                statementId = captured.statementId,
                statementKind = captured.statementKind,
                sourceRevisions = captured.sourceRevisions,
                sqlWithPlaceholders = sql,
                orderedBindings = bindings,
                rawInterpolations = captured.rawInterpolations,
                preparationMetadata = captured.preparationMetadata,
                bindMarkerOffsets = sql.indices.filter { sql[it] == '?' },
            )
            val dbDataSource = resolveDbDataSource(project, fixture.dataSource)
            val target = materializationTarget(dbDataSource)
            val plan = when (val frozen = PreparedExecutionPlanner.freeze(execution, target)) {
                is PreparedExecutionPlanResult.Ready -> frozen.plan
                is PreparedExecutionPlanResult.Failed ->
                    error("native PostgreSQL materialized plan creation failed: ${frozen.failure.code}")
            }
            val artifact = when (
                val materialized = NativeExecutionPlanMaterializer.materialize(
                    plan,
                    DatabaseToolsSqlLexicalContextValidator(project),
                )
            ) {
                is PreparedPlanSqlMaterializationResult.Ready -> materialized.artifact
                is PreparedPlanSqlMaterializationResult.Failed ->
                    error(
                        "native PostgreSQL materialization failed: " +
                            "${materialized.failure.kind} / ${materialized.failure.code}",
                    )
            }

            val actual = executeRaw(
                fixture.dataSource,
                "native-materialized-common-scalars",
            ) { connection ->
                withPrepared(connection, artifact.executionSql) { statement ->
                    statement.execute()
                    withResultSet(statement) { resultSet ->
                        check(resultSet.next())
                        (1..15).map { column -> resultSet.getString(column) }
                    }
                }
            }
            val expected = listOf(
                "7",
                "8",
                "9",
                "42",
                "11.25",
                "12.5",
                "13.75",
                "true",
                "captured-proof",
                "010203",
                "2026-11-18",
                "12:34:56",
                "2026-11-18 12:34:56",
                "character varying",
                "left|right",
            )
            check(actual == expected) {
                "native PostgreSQL materialized PostgreSQL scalar round-trip mismatch: $actual"
            }

            println(
                "ZMYBATIS_NATIVE_MATERIALIZATION_POSTGRES " +
                    "bindingCount=${plan.orderedBindings.size} " +
                    "resultColumns=${actual.size} " +
                    "integer=true decimal=true boolean=true varchar=true binary=true " +
                    "date=true time=true timestamp=true typedNullType=true foreach=true",
            )
        } finally {
            fixture.dispose()
        }
    }


    // A cast-heavy SELECT can hide a lost parameter type. Compare the same uncast
    // mapper statement and input through stock MyBatis/JDBC and the exact approved
    // SQL-text artifact. No product execution backend is introduced by this test.
    fun testUncastBigintBindingMatchesStockMyBatisJdbcType() {
        val fixture = registerPostgreSqlDataSource(project)
        try {
            val input = 42L
            val script = "<script>SELECT pg_typeof(#{id,javaType=java.lang.Long,jdbcType=BIGINT})::text</script>"
            val databaseId = MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL)
            val captured = prepareBindingExecution(
                script = script,
                parameterDefinitions = listOf(
                    Triple("java.lang.Long", "id", InputValue.IntegerValue(BigInteger.valueOf(input))),
                ),
                effectiveDatabaseId = databaseId,
            )
            val target = materializationTarget(resolveDbDataSource(project, fixture.dataSource))
            val plan = when (val frozen = PreparedExecutionPlanner.freeze(captured, target)) {
                is PreparedExecutionPlanResult.Ready -> frozen.plan
                is PreparedExecutionPlanResult.Failed -> error("differential plan failed: ${frozen.failure.code}")
            }
            val artifact = when (val materialized = NativeExecutionPlanMaterializer.materialize(plan, DatabaseToolsSqlLexicalContextValidator(project))) {
                is PreparedPlanSqlMaterializationResult.Ready -> materialized.artifact
                is PreparedPlanSqlMaterializationResult.Failed ->
                    error("differential materialization failed: ${materialized.failure.code}")
            }

            // Independent stock MyBatis parameter resolution: neither the SQL nor the
            // mapping/value evidence comes from the zMyBatis prepared execution.
            val configuration = Configuration().apply { this.databaseId = databaseId.value }
            val stockStatement = MappedStatement.Builder(
                configuration,
                "fixture.StockMaterializationOracle.query",
                XMLLanguageDriver().createSqlSource(configuration, script, Map::class.java),
                SqlCommandType.SELECT,
            ).build()
            val stockParameters = mapOf("id" to input)
            val boundSql = stockStatement.getBoundSql(stockParameters)
            assertEquals(1, boundSql.parameterMappings.size)
            assertEquals("org.apache.ibatis.type.LongTypeHandler", boundSql.parameterMappings.single().typeHandler.javaClass.name)
            val parameterHandler = configuration.newParameterHandler(stockStatement, stockParameters, boundSql)

            withOracleConnection(checkNotNull(fixture.dataSource.url)) { connection ->
                val reference = connection.prepareStatement(boundSql.sql).use { statement ->
                    parameterHandler.setParameters(statement)
                    singleTextResult(statement)
                }
                val negative = connection.prepareStatement("SELECT pg_typeof(42)::text").use(::singleTextResult)
                assertEquals("Stock Long binding must reach PostgreSQL as bigint", "bigint", reference)
                assertEquals("Negative control must distinguish an untyped literal", "integer", negative)
                val candidate = connection.prepareStatement(artifact.executionSql).use(::singleTextResult)
                assertEquals("Materialized uncast BIGINT must preserve stock JDBC type", reference, candidate)
            }
        } finally {
            fixture.dispose()
        }
    }


    private data class ScalarDifferentialCase(
        val name: String,
        val javaType: String,
        val jdbcType: String?,
        val stockValue: Any?,
        val callerValue: InputValue,
        val expectedPostgreSqlType: String,
    )

    private data class ScalarObservation(val serverType: String, val textValue: String?)

    // Observe uncast server types and values using independent stock parameter
    // resolution. Keep the existing native/session and BIGINT regression tests.
    fun testUncastScalarBindingsMatchStockMyBatisJdbcSemantics() {
        val doublePrecision = "double precision"
        val cases = listOf(
            ScalarDifferentialCase("byte-min", "java.lang.Byte", "TINYINT", Byte.MIN_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Byte.MIN_VALUE.toLong())), "smallint"),
            ScalarDifferentialCase("short-small", "java.lang.Short", "SMALLINT", 8.toShort(),
                InputValue.IntegerValue(BigInteger.valueOf(8)), "smallint"),
            ScalarDifferentialCase("short-max", "java.lang.Short", "SMALLINT", Short.MAX_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Short.MAX_VALUE.toLong())), "smallint"),
            ScalarDifferentialCase("integer-min", "java.lang.Integer", "INTEGER", Int.MIN_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Int.MIN_VALUE.toLong())), "integer"),
            ScalarDifferentialCase("integer-max", "java.lang.Integer", "INTEGER", Int.MAX_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Int.MAX_VALUE.toLong())), "integer"),
            ScalarDifferentialCase("long-untyped", Long::class.javaObjectType.name, null, 42L,
                InputValue.IntegerValue(BigInteger.valueOf(42)), "bigint"),
            ScalarDifferentialCase("long-min", "java.lang.Long", "BIGINT", Long.MIN_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Long.MIN_VALUE)), "bigint"),
            ScalarDifferentialCase("long-max", "java.lang.Long", "BIGINT", Long.MAX_VALUE,
                InputValue.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE)), "bigint"),
            ScalarDifferentialCase("real-fraction", "java.lang.Float", "REAL", 11.25f,
                InputValue.DecimalValue(BigDecimal("11.25")), "real"),
            ScalarDifferentialCase("real-rounding", "java.lang.Float", "REAL", 0.1f,
                InputValue.DecimalValue(BigDecimal("0.1")), "real"),
            ScalarDifferentialCase("double-fraction", "java.lang.Double", "DOUBLE", 12.5,
                InputValue.DecimalValue(BigDecimal("12.5")), doublePrecision),
            ScalarDifferentialCase("double-rounding", "java.lang.Double", "DOUBLE", 0.1,
                InputValue.DecimalValue(BigDecimal("0.1")), doublePrecision),
            ScalarDifferentialCase("decimal-integral", "java.math.BigDecimal", "DECIMAL", BigDecimal("42"),
                InputValue.DecimalValue(BigDecimal("42")), "numeric"),
            ScalarDifferentialCase("decimal-scale", "java.math.BigDecimal", "DECIMAL", BigDecimal("13.7500"),
                InputValue.DecimalValue(BigDecimal("13.7500")), "numeric"),
            ScalarDifferentialCase("boolean", "java.lang.Boolean", "BOOLEAN", true,
                InputValue.BooleanValue(true), "boolean"),
            ScalarDifferentialCase("varchar-escaped", "java.lang.String", "VARCHAR", "oracle's \\ text",
                InputValue.Text("oracle's \\ text"), "character varying"),
            ScalarDifferentialCase("short-null", "java.lang.Short", "SMALLINT", null,
                InputValue.NullValue, "smallint"),
            ScalarDifferentialCase("real-null", "java.lang.Float", "REAL", null,
                InputValue.NullValue, "real"),
            ScalarDifferentialCase("double-null", "java.lang.Double", "DOUBLE", null,
                InputValue.NullValue, doublePrecision),
            ScalarDifferentialCase("decimal-null", "java.math.BigDecimal", "DECIMAL", null,
                InputValue.NullValue, "numeric"),
            ScalarDifferentialCase("char-null", String::class.java.name, "CHAR", null,
                InputValue.NullValue, "character"),
            ScalarDifferentialCase("blob-null", ByteArray::class.java.name, "BLOB", null,
                InputValue.NullValue, "oid"),
            ScalarDifferentialCase("varbinary-null", ByteArray::class.java.name, "VARBINARY", null,
                InputValue.NullValue, "bytea"),
            ScalarDifferentialCase("varchar-null", "java.lang.String", "VARCHAR", null,
                InputValue.NullValue, "character varying"),
        )
        val fixture = registerPostgreSqlDataSource(project)
        try {
            val databaseId = MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL)
            val target = materializationTarget(resolveDbDataSource(project, fixture.dataSource))
            val divergences = mutableListOf<String>()
            withOracleConnection(checkNotNull(fixture.dataSource.url) + "&binaryTransfer=false") { connection ->
                connection.prepareStatement("SELECT pg_typeof(?)::text").use { statement ->
                    statement.setFloat(1, 0.1f)
                    assertEquals(doublePrecision, singleTextResult(statement))
                }
            }
            withOracleConnection(checkNotNull(fixture.dataSource.url)) { connection ->
                assertUnspecifiedIntegerNull(connection, target, databaseId)
                // Independent controls prove that pg_typeof observes literal inference,
                // not the type of an outer cast added for result presentation.
                val negativeControls = mapOf("42" to "integer", "11.25" to "numeric", "'text'" to "unknown")
                negativeControls.forEach { (literal, expectedType) ->
                    val actual = connection.prepareStatement("SELECT pg_typeof($literal)::text").use(::singleTextResult)
                    assertEquals("Untyped literal negative control", expectedType, actual)
                }

                cases.forEach { case ->
                    val binding = case.jdbcType?.let { "#{value,javaType=${case.javaType},jdbcType=$it}" } ?: "#{value}"
                    val script = "<script>SELECT pg_typeof($binding)::text, ($binding)::text</script>"
                    var reference: ScalarObservation? = null
                    var candidate: ScalarObservation? = null
                    try {
                        // Stock input is supplied directly by the independent case,
                        // never by the candidate parameter object or captured bindings.
                        val configuration = Configuration().apply { this.databaseId = databaseId.value }
                        val statement = MappedStatement.Builder(
                            configuration,
                            "fixture.StockScalarOracle.query",
                            XMLLanguageDriver().createSqlSource(configuration, script, Map::class.java),
                            SqlCommandType.SELECT,
                        ).build()
                        val parameters = mapOf("value" to case.stockValue)
                        val boundSql = statement.getBoundSql(parameters)
                        check(boundSql.parameterMappings.size == 2)
                        val handler = configuration.newParameterHandler(statement, parameters, boundSql)
                        val stock = connection.prepareStatement(boundSql.sql).use {
                            handler.setParameters(it)
                            scalarObservation(it)
                        }
                        reference = stock
                        check(stock.serverType == case.expectedPostgreSqlType) {
                            "stock oracle type differs from the declared control: ${stock.serverType}"
                        }
                        check((stock.textValue == null) == (case.stockValue == null)) {
                            "stock oracle null control failed"
                        }

                        val captured = prepareBindingExecution(
                            script,
                            listOf(Triple(case.javaType, "value", case.callerValue)),
                            databaseId,
                        )
                        val plan = when (val frozen = PreparedExecutionPlanner.freeze(captured, target)) {
                            is PreparedExecutionPlanResult.Ready -> frozen.plan
                            is PreparedExecutionPlanResult.Failed -> error("plan: ${frozen.failure.code}")
                        }
                        val artifact = when (val materialized = NativeExecutionPlanMaterializer.materialize(plan, DatabaseToolsSqlLexicalContextValidator(project))) {
                            is PreparedPlanSqlMaterializationResult.Ready -> materialized.artifact
                            is PreparedPlanSqlMaterializationResult.Failed -> error("materialization: ${materialized.failure.code}")
                        }
                        candidate = connection.prepareStatement(artifact.executionSql).use(::scalarObservation)
                        if (candidate != stock) {
                            divergences += "${case.name}: stock=$stock candidate=$candidate"
                        }
                    } catch (failure: Exception) {
                        divergences += "${case.name}: ${failure.javaClass.simpleName}: ${failure.message}"
                    }
                    println(
                        "ZMYBATIS_POSTGRES_SCALAR_DIFFERENTIAL case=${case.name} " +
                            "stockType=${reference?.serverType} candidateType=${candidate?.serverType} " +
                            "match=${reference != null && reference == candidate}",
                    )
                }
            }
            check(divergences.isEmpty()) {
                "PostgreSQL scalar differential mismatches:\n" + divergences.joinToString("\n")
            }
        } finally {
            fixture.dispose()
        }
    }

    private fun assertUnspecifiedIntegerNull(
        connection: Connection,
        target: ResolvedExecutionTarget,
        databaseId: MyBatisDatabaseId,
    ) {
        val script = "<script>SELECT COALESCE(#{v,javaType=java.lang.Integer}, 'fallback')</script>"
        val configuration = Configuration().apply { this.databaseId = databaseId.value }
        val statement = MappedStatement.Builder(
            configuration,
            "fixture.StockScalarOracle.nullableInteger",
            XMLLanguageDriver().createSqlSource(configuration, script, Map::class.java),
            SqlCommandType.SELECT,
        ).build()
        val parameters = mapOf<String, Int?>("v" to null)
        val boundSql = statement.getBoundSql(parameters)
        val stock = connection.prepareStatement(boundSql.sql).use {
            configuration.newParameterHandler(statement, parameters, boundSql).setParameters(it)
            singleTextResult(it)
        }
        assertEquals("fallback", stock)
        val captured = prepareBindingExecution(
            script,
            listOf(Triple(Int::class.javaObjectType.name, "v", InputValue.NullValue)),
            databaseId,
        )
        val plan = PreparedExecutionPlanner.freeze(captured, target) as PreparedExecutionPlanResult.Ready
        val result = NativeExecutionPlanMaterializer.materialize(
            plan.plan,
            DatabaseToolsSqlLexicalContextValidator(project),
        ) as PreparedPlanSqlMaterializationResult.Ready
        assertEquals(stock, connection.prepareStatement(result.artifact.executionSql).use(::singleTextResult))
    }

    private fun scalarObservation(statement: PreparedStatement): ScalarObservation =
        statement.executeQuery().use { result ->
            check(result.next()) { "scalar differential SELECT returned no row" }
            val observation = ScalarObservation(checkNotNull(result.getString(1)), result.getString(2))
            check(!result.next()) { "scalar differential SELECT returned multiple rows" }
            observation
        }

    private fun singleTextResult(statement: PreparedStatement): String =
        statement.executeQuery().use { result ->
            check(result.next()) { "differential SELECT returned no row" }
            val value = checkNotNull(result.getString(1)) { "differential SELECT returned null" }
            check(!result.next()) { "differential SELECT returned multiple rows" }
            value
        }

    private fun prepareCapturedBindingExecution(
        byteValue: Byte,
        shortValue: Short,
        intValue: Int,
        longValue: Long,
        floatValue: Float,
        doubleValue: Double,
        decimalValue: BigDecimal,
        flag: Boolean,
        text: String,
        binary: ByteArray,
        date: LocalDate,
        time: LocalTime,
        dateTime: LocalDateTime,
        instant: Instant,
        items: List<String>,
        effectiveDatabaseId: MyBatisDatabaseId? = null,
    ): PreparedExecution {
        val parameterDefinitions = listOf(
            Triple("java.lang.Byte", "byteValue", InputValue.IntegerValue(BigInteger.valueOf(byteValue.toLong()))),
            Triple("java.lang.Short", "shortValue", InputValue.IntegerValue(BigInteger.valueOf(shortValue.toLong()))),
            Triple("java.lang.Integer", "intValue", InputValue.IntegerValue(BigInteger.valueOf(intValue.toLong()))),
            Triple("java.lang.Long", "longValue", InputValue.IntegerValue(BigInteger.valueOf(longValue))),
            Triple("java.lang.Float", "floatValue", InputValue.DecimalValue(BigDecimal(floatValue.toString()))),
            Triple("java.lang.Double", "doubleValue", InputValue.DecimalValue(BigDecimal(doubleValue.toString()))),
            Triple("java.math.BigDecimal", "decimalValue", InputValue.DecimalValue(decimalValue)),
            Triple("java.lang.Boolean", "flag", InputValue.BooleanValue(flag)),
            Triple("java.lang.String", "text", InputValue.Text(text)),
            Triple(
                "byte[]",
                "binary",
                InputValue.ArrayValue(
                    binary.map { item -> InputValue.IntegerValue(BigInteger.valueOf(item.toLong())) },
                ),
            ),
            Triple("java.time.LocalDate", "date", InputValue.DateValue(date)),
            Triple("java.time.LocalTime", "time", InputValue.TimeValue(time)),
            Triple("java.time.LocalDateTime", "dateTime", InputValue.DateTimeValue(dateTime)),
            Triple("java.time.Instant", "instant", InputValue.InstantValue(instant)),
            Triple("java.lang.String", "nullableText", InputValue.NullValue),
            Triple(
                "java.util.List<java.lang.String>",
                "items",
                InputValue.ListValue(items.map { InputValue.Text(it) }),
            ),
        )
        val script = """
            <script>
              SELECT
                (#{byteValue,jdbcType=TINYINT}::smallint)::text,
                (#{shortValue,jdbcType=SMALLINT}::smallint)::text,
                (#{intValue,jdbcType=INTEGER}::integer)::text,
                (#{longValue,jdbcType=BIGINT}::bigint)::text,
                (#{floatValue,jdbcType=REAL}::real)::text,
                (#{doubleValue,jdbcType=DOUBLE}::double precision)::text,
                (#{decimalValue,jdbcType=DECIMAL}::numeric)::text,
                (#{flag,jdbcType=BOOLEAN}::boolean)::text,
                #{text,jdbcType=VARCHAR}::varchar,
                encode(#{binary,jdbcType=VARBINARY}::bytea, 'hex'),
                (#{date,jdbcType=DATE}::date)::text,
                (#{time,jdbcType=TIME}::time)::text,
                (#{dateTime,jdbcType=TIMESTAMP}::timestamp)::text,
                (#{instant,jdbcType=TIMESTAMP}::timestamp)::text,
                CASE WHEN #{nullableText,jdbcType=VARCHAR}::varchar IS NULL
                  THEN 'NULL' ELSE 'NON_NULL' END,
                array_to_string(
                  ARRAY[
                    <foreach collection="items" item="item" separator=",">
                      #{item,jdbcType=VARCHAR}
                    </foreach>
                  ]::text[],
                  '|'
                )
            </script>
        """.trimIndent()
        return prepareBindingExecution(script, parameterDefinitions, effectiveDatabaseId)
    }

    private fun prepareBindingExecution(
        script: String,
        parameterDefinitions: List<Triple<String, String, InputValue>>,
        effectiveDatabaseId: MyBatisDatabaseId?,
    ): PreparedExecution {
        val fileId = SourceFileId("fixture/NativeMaterializationRuntimeMapper.java")
        val revision = SourceRevision("native-materialization-runtime-r1")
        val sourceSnapshot = SourceSnapshot(
            fileId,
            revision,
            "authoritative-native-materialization-runtime-source",
        )
        val parameterTypes = parameterDefinitions.map { JavaTypeIdentity(it.first) }
        val statementId = JavaStatementId(
            fileId,
            "fixture.NativeMaterializationRuntimeMapper",
            MethodSignature("query", parameterTypes),
        )
        val source = PreparationSource.JavaAnnotation(
            JavaAnnotationStatementCapture(
                sourceGraph = StatementSourceGraph(
                    rootStatement = CapturedStatement(
                        statementId,
                        StatementKind.SELECT,
                        SourceRange(0, sourceSnapshot.content.length),
                    ),
                    sourceSnapshots = listOf(sourceSnapshot),
                    dependencies = emptyList(),
                ),
                sqlSegments = listOf(script),
                parameters = parameterDefinitions.mapIndexed { index, parameter ->
                    JavaMethodParameterMetadata(
                        index = index,
                        sourceName = parameter.second,
                        typeIdentity = JavaTypeIdentity(parameter.first),
                        myBatisParamAlias = parameter.second,
                    )
                },
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        check(!contract.isPreparationBlocked) {
            "native materialization captured-binding invocation contract must be executable: " +
                contract.blockingProblems
        }

        val provided = parameterDefinitions.map { parameter ->
            val alias = contract.aliases.single { it.name == parameter.second }
            ProvidedInput(
                requirementId = alias.requirementId,
                value = parameter.third,
                origin = ExecutionInputOrigin.USER_ENTERED,
            )
        }
        val environment = InputEnvironment.validate(contract, provided)
        check(environment is InputEnvironmentResult.Success) {
            "native materialization captured-binding input environment must validate: $environment"
        }
        val request = MyBatisPreparationRequest.create(
            source = source,
            parameterContract = contract,
            inputEnvironment = environment.environment,
            effectiveDatabaseId = effectiveDatabaseId,
        )
        check(request is PreparationRequestResult.Ready) {
            "native materialization captured-binding preparation request must be ready: $request"
        }
        return when (val prepared = MyBatisPreparationEngine.prepare(request.request)) {
            is PreparationResult.Success -> prepared.execution
            is PreparationResult.Failed -> error(
                "native materialization captured-binding preparation failed: " +
                    "${prepared.failure.kind} / ${prepared.failure.code}",
            )
        }
    }


    private fun <T> executeRaw(
        dataSource: LocalDataSource,
        name: String,
        block: (RemoteConnection) -> T,
    ): T {
        val console = JdbcConsole.newConsole(project)
            .fromDataSource(dataSource)
            .forFile(
                LightVirtualFile(
                    "native-materialization-$name.sql",
                    FileTypeManager.getInstance().getFileTypeByExtension("sql"),
                    "",
                ),
            )
            .build()
        try {
            val outcome = AtomicReference<T?>()
            val failure = AtomicReference<Throwable?>()
            val completed = CountDownLatch(1)

            val request = object : DataRequest.RawRequest(console) {
                override fun processRaw(
                    context: DataRequest.Context,
                    connection: DatabaseConnectionCore,
                ) {
                    try {
                        outcome.set(block(connection.remoteConnection))
                    } catch (throwable: Throwable) {
                        failure.set(throwable)
                    } finally {
                        completed.countDown()
                    }
                }
            }

            console.messageBus.dataProducer.processRequest(request)
            assertTrue(
                "Database Tools RawRequest must complete against the registered PostgreSQL datasource",
                completed.await(30, TimeUnit.SECONDS),
            )
            failure.get()?.let { throw AssertionError("PostgreSQL materialization RawRequest failed", it) }
            return checkNotNull(outcome.get()) { "PostgreSQL materialization RawRequest completed without an outcome" }
        } finally {
            Disposer.dispose(console)
        }
    }


    private fun materializationTarget(dataSource: DbDataSource): ResolvedExecutionTarget =
        ResolvedExecutionTarget(
            descriptor = ExecutionTargetDescriptor(
                targetId = ExecutionTargetId(
                    dataSourceId = StableDataSourceId(
                        checkNotNull(databaseToolsStableDataSourceId(dataSource)) {
                            "native materialization DbDataSource must expose stable identity"
                        },
                    ),
                    schema = ExplicitSchemaIdentity("public"),
                ),
                dataSourceDisplayName = "native materialization runtime fixture",
            ),
            // Both fixture connections use pinned pgjdbc with default binary transfer.
            bindingModes = JdbcBindingModes(postgresBinaryFloat4 = true, postgresVarchar = true),
            effectiveDatabaseId = MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
        )


    private inline fun <T> withPrepared(
        connection: RemoteConnection,
        sql: String,
        block: (RemotePreparedStatement) -> T,
    ): T {
        val statement = connection.prepareStatement(sql)
        try {
            return block(statement)
        } finally {
            runCatching { statement.close() }
        }
    }


    private inline fun <T> withResultSet(
        statement: RemotePreparedStatement,
        block: (com.intellij.database.remote.jdbc.RemoteResultSet) -> T,
    ): T {
        val result = checkNotNull(statement.resultSet) {
            "prepared SELECT must expose a result set"
        }
        try {
            return block(result)
        } finally {
            runCatching { result.close() }
        }
    }



}

/**
 * Bounded native preflight regression. The SDK-owned view has an explicit
 * destroyView lifecycle distinct from console disposal (see #592 binary
 * inventory). Close only the test-created view through its SDK owner before
 * disposing the fixture console; never release SDK editors directly.
 * Actual packaged project shutdown remains a separate unresolved proof.
 */
class NativePostgreSqlPreflightRuntimeTest : BasePlatformTestCase() {
    /**
     * Exercise the actual SDK preflight with a real registered PostgreSQL
     * console. The existing delivery-authority callback invalidates the
     * invocation at its fourth (post-preflight) check; no production hook,
     * fake preflight or dispatch replacement.
     */
    fun testNativePreflightInvalidationRestoresConsoleWithoutDispatch() {
        val fixture = registerPostgreSqlDataSource(project)
        withFixtureCleanup(cleanup = { fixture.dispose() }) {
            val source = resolveDbDataSource(project, fixture.dataSource)
            val sequence = "zmb592_preflight_" + UUID.randomUUID().toString().replace("-", "")
            withOracleConnection(checkNotNull(fixture.dataSource.url)) { oracle ->
                oracle.createStatement().use { it.execute("CREATE SEQUENCE public.$sequence") }
                withFixtureCleanup(cleanup = {
                    oracle.createStatement().use { it.execute("DROP SEQUENCE public.$sequence") }
                }) {
                    fun assertNotExecuted() {
                        oracle.createStatement().use { statement ->
                            statement.executeQuery("SELECT last_value, is_called FROM public.$sequence").use { result ->
                                assertTrue(result.next())
                                assertEquals(1L, result.getLong(1))
                                assertFalse("native SQL must not advance the independent server probe", result.getBoolean(2))
                                assertFalse(result.next())
                            }
                        }
                    }

                    assertNotExecuted()
                    val adapter = DatabaseToolsConsoleAdapter.getInstance(project)
                    val key = "vfs:file:///tmp/zmybatis/NativePreflight.xml"
                    val cache = com.algorist.zMyBatis.services.ConsoleCacheService.getInstance(project)
                    val sql = "SELECT nextval('public.$sequence')"
                    val factory = EditorFactory.getInstance()
                    val baseline = projectEditors()
                    val console = JdbcConsole.newConsole(project)
                        .fromDataSource(source)
                        .forFile(LightVirtualFile("NativePreflight.sql",
                            FileTypeManager.getInstance().getFileTypeByExtension("sql"), "SELECT 0"))
                        .build()
                    val (document, preflightEditors, retainedBeforeClose) = withFixtureCleanup(
                        cleanup = { closeFixtureConsole(console) },
                    ) {
                        val document = console.document
                        val editorFactory = EditorFactory.getInstance()
                        var invocationEditor: Editor? = null
                        var preflightEditors = emptyList<Editor>()
                        var allPreflightEditors = emptyList<Editor>()
                        val original = document.text
                        assertTrue("cold console must have no existing document editors",
                            editorFactory.getEditors(document, project).isEmpty())
                        var acquisitionFailure: DatabaseToolsConsoleAcquisitionFailure? = null
                        var failure: DatabaseToolsSqlExecutionFailure? = null
                        var checks = 0
                        var finished = 0
                        var dispatched = false
                        adapter.acquireAndDeliverConsole(
                            dataSource = source,
                            schema = null,
                            resourceKey = key,
                            protectedSourceIds = emptySet(),
                            onConsoleReady = { acquired, targetCheck, release ->
                                withFixtureCleanup(cleanup = { release() }) {
                                    assertSame(console, acquired)
                                    adapter.executeSql(
                                        console = acquired,
                                        sql = sql,
                                        protectedSourceIds = emptySet(),
                                        preExecutionCheck = {
                                            assertTrue("the real console target must remain valid", targetCheck())
                                            ++checks
                                            // Check 2 follows executeSql's editor acquisition, before
                                            // model preparation. Check 4 follows actual SDK preflight,
                                            // which may lazily construct its own client view editor.
                                            if (checks == 2) {
                                                invocationEditor = editorFactory.getEditors(document, project).single()
                                                assertFalse(requireNotNull(invocationEditor).isDisposed)
                                            }
                                            if (checks == 4) {
                                                val owned = requireNotNull(invocationEditor)
                                                val live = editorFactory.getEditors(document, project)
                                                assertTrue(live.any { it === owned })
                                                preflightEditors = live.filter { it !== owned }
                                                allPreflightEditors = projectEditors().filter { editor ->
                                                    editor !== owned && baseline.none { it === editor }
                                                }
                                            }
                                            checks < 4
                                        },
                                        onExecuted = { dispatched = true },
                                        onFailure = { failure = it },
                                        onFinished = { finished += 1; release() },
                                    )
                                    assertEquals(1, finished)
                                    assertTrue("terminal callback must release the source lease before fallback cleanup",
                                        cache.beginReuseLease(key))
                                    cache.endReuseLease(key)
                                    var reacquired = false
                                    var reacquisitionFailure: DatabaseToolsConsoleAcquisitionFailure? = null
                                    adapter.acquireAndDeliverConsole(
                                        dataSource = source, schema = null, resourceKey = key,
                                        protectedSourceIds = emptySet(),
                                        onConsoleReady = { same, check, done ->
                                            try {
                                                assertSame(console, same)
                                                assertTrue(check())
                                                reacquired = true
                                            } finally {
                                                done()
                                            }
                                        },
                                        onFailure = { reacquisitionFailure = it },
                                    )
                                    assertNull(reacquisitionFailure)
                                    assertTrue("terminal callback must release the same console lease", reacquired)
                                }
                            },
                            onFailure = { acquisitionFailure = it },
                        )
                        assertNull(acquisitionFailure)
                        assertEquals("fourth check is reached only after successful SDK preflight", 4, checks)
                        assertEquals(DatabaseToolsSqlExecutionFailure.InvocationInvalidated, failure)
                        assertFalse(dispatched)
                        assertEquals(1, finished)
                        assertEquals(original, document.text)
                        val owned = requireNotNull(invocationEditor)
                        assertTrue("zMyBatis must dispose its own transient editor", owned.isDisposed)
                        val remaining = editorFactory.getEditors(document, project)
                        assertFalse(remaining.any { it === owned })
                        assertTrue("no additional editor may appear after preflight",
                            remaining.all { editor -> preflightEditors.any { it === editor } })
                        assertTrue("SDK client-view editors must remain live or already be disposed by the SDK",
                            preflightEditors.all { editor -> editor.isDisposed || remaining.any { it === editor } })
                        assertTrue("invocation must release its source lease", cache.beginReuseLease(key))
                        cache.endReuseLease(key)
                        assertNotExecuted()
                        val newEditors = projectEditors().filter { editor -> baseline.none { it === editor } }
                        assertTrue(newEditors.all { current -> allPreflightEditors.any { it === current } })
                        assertTrue("candidate must create a console-document SDK view", preflightEditors.isNotEmpty())
                        Triple(document, allPreflightEditors, newEditors.size)
                    }
                    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                    assertNotExecuted()
                    assertTrue("explicit SDK view closure must release document editors",
                        factory.getEditors(document, project).isEmpty())
                    assertTrue("explicit SDK view closure must release exact document/history editors",
                        preflightEditors.all { it.isDisposed })
                    assertSameEditorSet(baseline, projectEditors())
                    val control = observeSdkPreflightViewLifetime(source, sql)
                    assertNotExecuted()
                    assertTrue("candidate must exercise SDK view editor creation", preflightEditors.isNotEmpty())
                    assertTrue("SDK-only control must exercise view editor creation", control.first > 0)
                    assertEquals("adapter must not create extra SDK editors", control.first, preflightEditors.size)
                    assertEquals("adapter must not retain extra SDK editors before explicit fixture close",
                        control.second, retainedBeforeClose)
                    println("ZMYBATIS_592_PREFLIGHT_VIEW candidate_created=${preflightEditors.size} " +
                        "candidate_before_explicit_close=$retainedBeforeClose sdk_control_created=${control.first} " +
                        "sdk_control_before_explicit_close=${control.second} " +
                        "explicit_sdk_view_close=verified project_close=unverified")
                    println("ZMYBATIS_592_PREFLIGHT native_preflight=passed post_preflight_invalidation=verified " +
                        "native_dispatch=false document_restored=true editor_released=true " +
                        "sdk_view_lifetime=matches_preflight_only_control server_probe_unchanged=true")
                    val originalPositionPreserved = observeBorrowedEditorRefusal(source, sql,
                        foreignChange = false, assertNotExecuted = ::assertNotExecuted)
                    val independentPositionPreserved = observeBorrowedEditorRefusal(source, sql,
                        foreignChange = true, assertNotExecuted = ::assertNotExecuted)
                    val changedTextPositionPreserved = observeBorrowedEditorRefusal(source, sql,
                        foreignChange = false, assertNotExecuted = ::assertNotExecuted, originalSql = "SELECT 123456789")
                    assertTrue("refusal must restore original borrowed editor position", originalPositionPreserved)
                    assertTrue("refusal must preserve independent borrowed editor position", independentPositionPreserved)
                    assertTrue("refusal after SQL replacement must restore original borrowed editor position",
                        changedTextPositionPreserved)
                }
            }
        }
    }

    /**
     * Native SDK preflight only, with the same SQL/model preparation and
     * rollback, on an independent cold console. No plugin dispatch or SQL
     * execution. Not a legacy wrapper or project-shutdown proof.
     */
    private fun observeSdkPreflightViewLifetime(source: DbDataSource, sql: String): Pair<Int, Int> {
        val factory = EditorFactory.getInstance()
        val baseline = projectEditors()
        val control = JdbcConsole.newConsole(project)
            .fromDataSource(source)
            .forFile(LightVirtualFile("NativePreflightControl.sql",
                FileTypeManager.getInstance().getFileTypeByExtension("sql"), "SELECT 0"))
            .build()
        val (document, sdkEditors, retainedBeforeClose) = withFixtureCleanup(
            cleanup = { closeFixtureConsole(control) },
        ) {
            val document = control.document
            assertTrue(factory.getEditors(document, project).isEmpty())
            val original = document.text
            val editor = factory.createEditor(document, project)
            val created = withFixtureCleanup(cleanup = { factory.releaseEditor(editor) }) {
                val nativeEditor = editor as EditorEx
                WriteCommandAction.runWriteCommandAction(project) {
                    document.setText(sql)
                    nativeEditor.selectionModel.setSelection(0, sql.length)
                    nativeEditor.caretModel.moveToOffset(0)
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
                val info = requireNotNull(JdbcConsoleProvider.findScriptModelNoInject(
                    project, control.file, nativeEditor, TextRange(0, sql.length), DatabaseSettings.getDefaultExecOption(),
                ))
                assertTrue(isApprovedNativeScript(info, nativeEditor, info.model, sql))
                assertTrue("SDK-only control must pass real native preflight", control.beforeExecuteQueries(info.model))
                val live = factory.getEditors(document, project)
                assertTrue(live.any { it === editor })
                val viewEditors = projectEditors().filter { current ->
                    current !== editor && baseline.none { it === current }
                }
                WriteCommandAction.runWriteCommandAction(project) {
                    document.setText(original)
                    PsiDocumentManager.getInstance(project).commitDocument(document)
                }
                viewEditors
            }
            assertTrue(editor.isDisposed)
            assertEquals(original, document.text)
            assertTrue(factory.getEditors(document, project).all { current -> created.any { it === current } })
            val retained = projectEditors().filter { current -> baseline.none { it === current } }
            assertTrue(retained.all { current -> created.any { it === current } })
            Triple(document, created, retained.size)
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(factory.getEditors(document, project).isEmpty())
        assertTrue(sdkEditors.all { it.isDisposed })
        assertSameEditorSet(baseline, projectEditors())
        return sdkEditors.size to retainedBeforeClose
    }

    private data class BorrowedEditorState(
        val caret: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
        val hasSelection: Boolean,
        val leadSelectionOffset: Int,
    )

    private fun captureBorrowedEditor(editor: Editor): BorrowedEditorState =
        BorrowedEditorState(editor.caretModel.offset, editor.selectionModel.selectionStart,
            editor.selectionModel.selectionEnd, editor.selectionModel.hasSelection(),
            editor.caretModel.primaryCaret.leadSelectionOffset)

    /**
     * Same-text arms isolate caret and selection ownership from replacement.
     * A distinct original SQL arm checks the combined text/position rollback.
     * Independent position changes are tested only for identical SQL: offset
     * mapping across a replacement requires a separate explicit contract.
     * Exercise actual native preflight then invalidate before dispatch.
     */
    private fun observeBorrowedEditorRefusal(
        source: DbDataSource,
        sql: String,
        foreignChange: Boolean,
        assertNotExecuted: () -> Unit,
        originalSql: String = sql,
    ): Boolean {
        check(!foreignChange || originalSql == sql)
        val factory = EditorFactory.getInstance()
        val baseline = projectEditors()
        val console = JdbcConsole.newConsole(project)
            .fromDataSource(source)
            .forFile(LightVirtualFile("NativeBorrowedEditor.sql",
                FileTypeManager.getInstance().getFileTypeByExtension("sql"), originalSql))
            .build()
        val observed = withFixtureCleanup(cleanup = { closeFixtureConsole(console) }) {
            val document = console.document
            assertEquals(originalSql, document.text)
            assertTrue(factory.getEditors(document, project).isEmpty())
            val borrowed = factory.createEditor(document, project)
            withFixtureCleanup(cleanup = { factory.releaseEditor(borrowed) }) {
                assertTrue(borrowed is EditorEx)
                borrowed.caretModel.moveToOffset(5)
                borrowed.selectionModel.setSelection(2, 6)
                val original = captureBorrowedEditor(borrowed)
                assertTrue(original.hasSelection)
                var afterPreparation: BorrowedEditorState? = null
                var afterPreflight: BorrowedEditorState? = null
                var independent: BorrowedEditorState? = null
                var checks = 0
                var finished = 0
                var dispatched = false
                var refusal: DatabaseToolsSqlExecutionFailure? = null
                DatabaseToolsConsoleAdapter.getInstance(project).executeSql(
                    console = console,
                    sql = sql,
                    protectedSourceIds = emptySet(),
                    preExecutionCheck = {
                        ++checks
                        if (checks == 3) {
                            // Adapter injection and model preparation have completed;
                            // SDK preflight has not been invoked yet.
                            assertTrue(factory.getEditors(document, project).any { it === borrowed })
                            assertEquals(sql, document.text)
                            afterPreparation = captureBorrowedEditor(borrowed)
                            assertTrue("adapter preparation must change the initial borrowed position",
                                afterPreparation != original)
                        }
                        if (checks == 4) {
                            assertTrue(factory.getEditors(document, project).any { it === borrowed })
                            assertEquals(sql, document.text)
                            afterPreflight = captureBorrowedEditor(borrowed)
                            if (foreignChange) {
                                // Test-only independent change AFTER successful SDK
                                // preflight, before the adapter's final dispatch check.
                                borrowed.caretModel.moveToOffset(8)
                                borrowed.selectionModel.setSelection(7, 9)
                                independent = captureBorrowedEditor(borrowed)
                                assertTrue(independent != afterPreflight && independent != original)
                            }
                        }
                        checks < 4
                    },
                    onExecuted = { dispatched = true },
                    onFailure = { refusal = it },
                    onFinished = { finished++ },
                )
                assertEquals(4, checks)
                assertEquals(DatabaseToolsSqlExecutionFailure.InvocationInvalidated, refusal)
                assertFalse(dispatched)
                assertEquals(1, finished)
                assertFalse("adapter must not dispose a borrowed editor", borrowed.isDisposed)
                assertEquals(originalSql, document.text)
                assertTrue("adapter preparation must exercise an actual borrowed editor state change",
                    requireNotNull(afterPreparation) != original)
                val preflightPosition = requireNotNull(afterPreflight)
                println("ZMYBATIS_592_BORROWED_EDITOR_PHASE prepared_changed=true " +
                    "preflight_changed_position=${preflightPosition != afterPreparation} " +
                    "preflight_restored_initial_position=${preflightPosition == original}")
                assertNotExecuted()
                val expected = if (foreignChange) requireNotNull(independent) else original
                val actual = captureBorrowedEditor(borrowed)
                // Record each case before enforcing the combined invariant
                // in the caller. Never hide a refusal or dispatch.
                val preserved = actual == expected
                println("ZMYBATIS_592_BORROWED_EDITOR foreign_change=$foreignChange " +
                    "text_replaced=${originalSql != sql} position_preserved=$preserved " +
                    "document_preserved=true native_dispatch=false")
                preserved
            }
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertSameEditorSet(baseline, projectEditors())
        assertNotExecuted()
        return observed
    }

    private fun projectEditors(): List<Editor> =
        EditorFactory.getInstance().allEditors.filter { it.project === project }

    private fun assertSameEditorSet(expected: List<Editor>, actual: List<Editor>) {
        assertEquals("fixture must preserve the original project editor count", expected.size, actual.size)
        assertTrue("fixture must preserve exact original editor identities",
            expected.all { editor -> actual.any { it === editor } })
    }

    private inline fun <T> withFixtureCleanup(cleanup: () -> Unit, body: () -> T): T {
        var primary: Throwable? = null
        try {
            return body()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                cleanup()
            } catch (failure: Throwable) {
                val original = primary
                if (original == null) throw failure
                if (original !== failure) original.addSuppressed(failure)
            }
        }
    }

    // The exact pinned SDK's JdbcConsole.detached SESSION_SWITCH path calls
    // this owner API. Test fixture cleanup only, while the console is still
    // valid, not a shipping workaround or a project-close observation.
    private fun closeFixtureConsole(console: JdbcConsole) {
        withFixtureCleanup(cleanup = { Disposer.dispose(console) }) {
            val views = DatabaseSessionViewService.getInstance()
            if (views.getClientViewIfAny(console) != null) views.destroyView(console)
        }
    }
}

private fun withOracleConnection(url: String, block: (Connection) -> Unit) {
    val jar = Path.of(checkNotNull(System.getProperty("zmybatis.postgresql.materialization.driverJar")))
    check(Files.isRegularFile(jar)) { "pinned PostgreSQL driver artifact is missing" }
    URLClassLoader(arrayOf(jar.toUri().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
        val driverType = loader.loadClass("org.postgresql.Driver")
        check(driverType.classLoader === loader) { "oracle must use the pinned local driver" }
        val driver = driverType.getDeclaredConstructor().newInstance() as Driver
        checkNotNull(driver.connect(url, Properties())) { "oracle JDBC connection unavailable" }.use(block)
    }
}

private fun registerPostgreSqlDataSource(project: Project): Fixture {
    val postgresJar = Path.of(
        checkNotNull(System.getProperty("zmybatis.postgresql.materialization.driverJar")) {
            "PostgreSQL materialization driver JAR path must be supplied by the dedicated Gradle task"
        },
    )
    check(postgresJar.toFile().isFile) {
        "PostgreSQL materialization driver JAR path must resolve to a local file"
    }

    val driverManager = DatabaseDriverManager.getInstance()
    val driver = driverManager.createDriver(
        "zmybatis-postgres-materialization-${UUID.randomUUID()}",
        "zMyBatis PostgreSQL materialization runtime proof",
        UrlTemplate("default", "jdbc:postgresql://{host::127.0.0.1}:{port::5432}/{database::zmybatis}"),
    ) as DatabaseDriverImpl
    driver.apply {
        setDriverClass("org.postgresql.Driver")
        setSqlDialect("PostgreSQL")
        setAdditionalClasspathElements(
            SimpleClasspathElementFactory.createElements("jar://$postgresJar!/"),
        )
        setOption(DatabaseDriver.OPTION_AUTO_COMMIT, true)
    }
    driverManager.updateDriver(driver)

    val dataSource = LocalDataSource().apply {
        name = "zMyBatis PostgreSQL materialization runtime proof"
        databaseDriver = driver
        driverClass = "org.postgresql.Driver"
        // Match the packaged PostgreSQL E2E fixture: the user connection property is
        // part of the configured datasource authority, while Database Tools owns the
        // connection/session lifecycle. The CI PostgreSQL service uses trust auth.
        url = "jdbc:postgresql://127.0.0.1:5432/zmybatis?user=zmybatis"
        username = "zmybatis"
        authProviderId = DatabaseAuthProviderNames.CREDENTIALS_ID
        isAutoSynchronize = false
        // BasePlatformTestCase replaces and deletes its per-test project directory between
        // methods, while Database Tools may launch/relaunch the JDBC remote process after that
        // teardown. Keep the process working directory outside that disposable fixture root.
        workingDir = Files.createDirectories(
            Path.of("build", "postgres-materialization-remote-working-dir"),
        ).toAbsolutePath().toString()
    }

    val manager = LocalDataSourceManager.getInstance(project)
    manager.addDataSource(dataSource)
    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

    return Fixture(
        dataSource = dataSource,
        dispose = {
            manager.removeDataSource(dataSource)
            driverManager.removeDriver(driver)
        },
    )
}

private fun resolveDbDataSource(project: Project, dataSource: LocalDataSource): DbDataSource =
    checkNotNull(DbPsiFacade.getInstance(project).findDataSource(dataSource.uniqueId)) {
        "native materialization runtime fixture must resolve to DbDataSource after datasource registration events"
    }

private data class Fixture(
    val dataSource: LocalDataSource,
    val dispose: () -> Unit,
)
