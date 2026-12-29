package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparationSource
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
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyBatisPreparationEngineTest {
    @Test
    fun staticBoundSqlPreservesMyBatisMappingOrderAndValues() {
        val request = request(
            "select * from users where id = #{id} and name = #{name}",
            listOf(
                Parameter("java.lang.Long", "id", InputValue.IntegerValue(BigInteger.valueOf(7))),
                Parameter("java.lang.String", "name", InputValue.Text("Ada")),
            ),
        )

        val result = MyBatisPreparationEngine.prepare(request)

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        assertEquals("select * from users where id = ? and name = ?", execution.sqlWithPlaceholders)
        assertEquals(listOf("id", "name"), execution.orderedBindings.map { it.property })
        assertEquals(
            listOf(InputValue.IntegerValue(BigInteger.valueOf(7)), InputValue.Text("Ada")),
            execution.orderedBindings.map { it.value },
        )
        assertEquals(listOf(0, 1), execution.orderedBindings.map { it.index })
        assertTrue(execution.orderedBindings.all { !it.additionalParameter })
        assertEquals("org.mybatis:mybatis", execution.preparationMetadata.engineIdentity)
        assertEquals("3.6.0", execution.preparationMetadata.engineVersion)
    }

    @Test
    fun zeroParameterStaticSqlPreparesThroughIsolatedBoundary() {
        val result = MyBatisPreparationEngine.prepare(request("select 1", emptyList()))

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        assertEquals("select 1", execution.sqlWithPlaceholders)
        assertTrue(execution.orderedBindings.isEmpty())
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun dynamicDatabaseIdUsesTargetAuthorityAndFailsClosedWhenAuthorityIsMissing() {
        val script = """
            <script>
              <choose>
                <when test="_databaseId == 'PostgreSQL'">select 'postgres'</when>
                <when test="_databaseId == 'Oracle'">select 'oracle'</when>
                <otherwise>select 'default'</otherwise>
              </choose>
            </script>
        """.trimIndent()

        val postgres = MyBatisPreparationEngine.prepare(
            requestWithProvenZeroInputs(
                script,
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
            ),
        )
        val oracle = MyBatisPreparationEngine.prepare(
            requestWithProvenZeroInputs(
                script,
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.ORACLE),
            ),
        )
        val missing = MyBatisPreparationEngine.prepare(requestWithProvenZeroInputs(script))

        assertEquals("select 'postgres'", (postgres as PreparationResult.Success).execution.sqlWithPlaceholders.trim())
        assertEquals("PostgreSQL", postgres.execution.preparationMetadata.databaseId)
        assertEquals("select 'oracle'", (oracle as PreparationResult.Success).execution.sqlWithPlaceholders.trim())
        assertEquals("Oracle", oracle.execution.preparationMetadata.databaseId)
        val failure = (missing as PreparationResult.Failed).failure
        assertEquals(
            com.algorist.zMyBatis.core.preparation.PreparationFailureKind.UNSUPPORTED_SEMANTIC,
            failure.kind,
        )
        assertEquals("mybatis-database-id-authority-unavailable", failure.code)
    }

    @Test
    fun rawInterpolationIsDelegatedToMyBatisButRemainsSeparateFromBindings() {
        val request = request(
            "select * from ${'$'}{table} where id = #{id}",
            listOf(
                Parameter("java.lang.String", "table", InputValue.Text("users")),
                Parameter("java.lang.Long", "id", InputValue.IntegerValue(BigInteger.valueOf(9))),
            ),
        )

        val result = MyBatisPreparationEngine.prepare(request)

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        assertEquals("select * from users where id = ?", execution.sqlWithPlaceholders)
        assertEquals(listOf("id"), execution.orderedBindings.map { it.property })
        assertEquals(listOf("method-param:0"), execution.rawInterpolations.map { it.requirementId.value })
        assertEquals("method-param:1", execution.orderedBindings.single().requirementId?.value)
        assertFalse(
            execution.rawInterpolations.any { raw ->
                execution.orderedBindings.any { bound -> bound.requirementId == raw.requirementId }
            },
        )
    }

    @Test
    fun rawOnlyStringParameterWithDatabaseIdUsesIsolatedRuntime() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "SELECT ${'$'}{value} AS RESULT_VALUE",
                listOf(
                    Parameter(
                        "java.lang.String",
                        "value",
                        InputValue.Text("45001"),
                    ),
                ),
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        assertEquals("SELECT 45001 AS RESULT_VALUE", execution.sqlWithPlaceholders.trim())
        assertTrue(execution.orderedBindings.isEmpty())
        assertEquals(listOf("method-param:0"), execution.rawInterpolations.map { it.requirementId.value })
        assertEquals("PostgreSQL", execution.preparationMetadata.databaseId)
    }

    @Test
    fun scalarAndTemporalBindingValuesRetainCoreTypeFidelity() {
        val date = LocalDate.of(2026, 9, 15)
        val time = LocalTime.of(7, 42, 3)
        val dateTime = LocalDateTime.of(2026, 9, 15, 7, 42, 3)
        val instant = Instant.parse("2026-09-14T22:42:03Z")
        val values = listOf(
            Parameter("java.lang.String", "text", InputValue.Text("value")),
            Parameter("java.math.BigInteger", "integer", InputValue.IntegerValue(BigInteger("9223372036854775808123"))),
            Parameter("java.math.BigDecimal", "decimal", InputValue.DecimalValue(BigDecimal("1234567890.12345678901234567890"))),
            Parameter("java.lang.Boolean", "flag", InputValue.BooleanValue(true)),
            Parameter("java.time.LocalDate", "date", InputValue.DateValue(date)),
            Parameter("java.time.LocalTime", "time", InputValue.TimeValue(time)),
            Parameter("java.time.LocalDateTime", "dateTime", InputValue.DateTimeValue(dateTime)),
            Parameter("java.time.Instant", "instant", InputValue.InstantValue(instant)),
        )
        val sql = "select " + values.joinToString(", ") { "#{${it.alias}}" }

        val result = MyBatisPreparationEngine.prepare(request(sql, values))

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        assertEquals(values.map { it.value }, execution.orderedBindings.map { it.value })
        assertEquals(values.map { it.alias }, execution.orderedBindings.map { it.property })
    }

    @Test
    fun uuidBindingResolvesObjectTypeHandlerAndPreservesUuidValue() {
        val uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val result = MyBatisPreparationEngine.prepare(
            request("select #{uuid}", listOf(Parameter("java.util.UUID", "uuid", InputValue.UuidValue(uuid)))),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.UuidValue(uuid), binding.value)
        assertEquals("java.util.UUID", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.ObjectTypeHandler", binding.metadata.typeHandlerIdentity)
        assertEquals(listOf(7), execution.bindMarkerOffsets)
    }

    @Test
    fun bigDecimalBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{amount}",
                listOf(
                    Parameter(
                        "java.math.BigDecimal",
                        "amount",
                        InputValue.DecimalValue(BigDecimal("123.4500")),
                    ),
                ),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.DecimalValue(BigDecimal("123.4500")), binding.value)
        assertEquals("java.math.BigDecimal", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.BigDecimalTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun localDateBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val date = LocalDate.of(2026, 10, 2)
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{eventDate}",
                listOf(
                    Parameter(
                        "java.time.LocalDate",
                        "eventDate",
                        InputValue.DateValue(date),
                    ),
                ),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.DateValue(date), binding.value)
        assertEquals("java.time.LocalDate", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.LocalDateTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun byteBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{count}",
                listOf(
                    Parameter(
                        "java.lang.Byte",
                        "count",
                        InputValue.IntegerValue(BigInteger.valueOf(42)),
                    ),
                ),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.IntegerValue(BigInteger.valueOf(42)), binding.value)
        assertEquals("java.lang.Byte", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.ByteTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun smallintBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{count}",
                listOf(
                    Parameter(
                        "java.lang.Short",
                        "count",
                        InputValue.IntegerValue(BigInteger.valueOf(42)),
                    ),
                ),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.IntegerValue(BigInteger.valueOf(42)), binding.value)
        assertEquals("java.lang.Short", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.ShortTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun integerBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{count}",
                listOf(
                    Parameter(
                        "java.lang.Integer",
                        "count",
                        InputValue.IntegerValue(BigInteger.valueOf(42)),
                    ),
                ),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.IntegerValue(BigInteger.valueOf(42)), binding.value)
        assertEquals("java.lang.Integer", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.IntegerTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun booleanBindingPreservesTypeHandlerMetadataForExecutionAdapter() {
        val result = MyBatisPreparationEngine.prepare(
            request(
                "select #{flag}",
                listOf(Parameter("java.lang.Boolean", "flag", InputValue.BooleanValue(true))),
            ),
        )

        assertTrue(result is PreparationResult.Success)
        val execution = (result as PreparationResult.Success).execution
        val binding = execution.orderedBindings.single()
        assertEquals(InputValue.BooleanValue(true), binding.value)
        assertEquals("java.lang.Boolean", binding.metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.BooleanTypeHandler", binding.metadata.typeHandlerIdentity)
        assertTrue(binding.metadata.jdbcTypeIdentity == null)
        assertEquals("IN", binding.metadata.parameterMode)
        assertTrue(binding.metadata.numericScale == null)

    }

    @Test
    fun jvmByteArrayDescriptorKeepsExplicitNullJdbcTypes() {
        val descriptor = ByteArray::class.java.name
        for (jdbc in listOf("BLOB", "VARBINARY")) {
            val prepared = MyBatisPreparationEngine.prepare(
                request(
                    "<script>select #{payload,javaType=$descriptor,jdbcType=$jdbc}</script>",
                    listOf(Parameter(descriptor, "payload", InputValue.NullValue)),
                ),
            ) as PreparationResult.Success
            val binding = prepared.execution.orderedBindings.single()
            assertEquals(InputValue.NullValue, binding.value)
            assertEquals(jdbc, binding.metadata.effectiveJdbcTypeIdentity)
            assertEquals(descriptor, binding.metadata.mappingJavaTypeIdentity)
        }
    }

    @Test
    fun primitiveByteArrayRetainsRuntimeArrayTypeAndStockHandlerAcrossIsolation() {
        val bytes = InputValue.ArrayValue(
            listOf(
                InputValue.IntegerValue(BigInteger.ONE),
                InputValue.IntegerValue(BigInteger.TWO),
                InputValue.IntegerValue(BigInteger.valueOf(3)),
            ),
        )

        for (type in listOf("byte[]", ByteArray::class.java.name)) {
            val result = MyBatisPreparationEngine.prepare(
                request(
                    "select #{payload,jdbcType=VARBINARY}",
                    listOf(Parameter(type, "payload", bytes)),
                ),
            )

            assertTrue(result is PreparationResult.Success)
            val binding = (result as PreparationResult.Success).execution.orderedBindings.single()
            assertEquals(bytes, binding.value)
            assertEquals("[B", binding.metadata.mappingJavaTypeIdentity)
            assertEquals("VARBINARY", binding.metadata.jdbcTypeIdentity)
            assertEquals("org.apache.ibatis.type.ByteArrayTypeHandler", binding.metadata.typeHandlerIdentity)
        }
    }

    @Test
    fun structuredBindingsWithoutRegisteredHandlersFailClosedUnderMyBatis360() {
        val map = InputValue.MapValue(
            linkedMapOf(
                "id" to InputValue.IntegerValue(BigInteger.ONE),
                "name" to InputValue.Text("map"),
            ),
        )
        val list = InputValue.ListValue(listOf(InputValue.Text("a"), InputValue.Text("b")))
        val array = InputValue.ArrayValue(listOf(InputValue.Text("x"), InputValue.Text("y")))
        val parameters = listOf(
            Parameter("java.util.Map<java.lang.String, java.lang.Object>", "mapValue", map),
            Parameter("java.util.List<java.lang.String>", "listValue", list),
            Parameter("java.lang.String[]", "arrayValue", array),
        )

        // MyBatis 3.6.0 no longer supplies the old unknown-type fallback for
        // these values without a registered Java/JDBC handler. No SQL may be admitted.
        for (parameter in parameters) {
            val result = MyBatisPreparationEngine.prepare(
                request("select #{${parameter.alias}}", listOf(parameter)),
            )
            assertTrue("Missing fail-closed result for " + parameter.alias, result is PreparationResult.Failed)
            val failure = (result as PreparationResult.Failed).failure
            assertEquals(PreparationFailureKind.UNSUPPORTED_TYPE_HANDLER, failure.kind)
            assertEquals("mybatis-custom-type-handler-unsupported", failure.code)
            assertEquals(parameter.alias, failure.bindingProperty)
        }
    }

    @Test
    fun oneExplicitAliasDoesNotRequireGeneratedMyBatisAliases() {
        val request = request(
            "select #{id}",
            listOf(Parameter("java.lang.Long", "id", InputValue.IntegerValue(BigInteger.valueOf(11)))),
        )

        val result = MyBatisPreparationEngine.prepare(request)

        assertTrue(result is PreparationResult.Success)
        val binding = (result as PreparationResult.Success).execution.orderedBindings.single()
        assertEquals("id", binding.property)
        assertEquals("method-param:0", binding.requirementId?.value)
    }

    private fun requestWithProvenZeroInputs(
        sql: String,
        databaseId: MyBatisDatabaseId? = null,
    ): MyBatisPreparationRequest {
        val capture = capture(sql, emptyList())
        val source = PreparationSource.JavaAnnotation(capture)
        val contract = MyBatisInvocationContractFactory.build(source)
        val environmentResult = InputEnvironment.validate(contract, emptyList())
        assertTrue(environmentResult is InputEnvironmentResult.Success)
        val environment = (environmentResult as InputEnvironmentResult.Success).environment
        val requestResult = MyBatisPreparationRequest.create(
            source,
            contract,
            environment,
            effectiveDatabaseId = databaseId,
        )
        assertTrue(requestResult is PreparationRequestResult.Ready)
        return (requestResult as PreparationRequestResult.Ready).request
    }

    private fun request(
        sql: String,
        parameters: List<Parameter>,
        databaseId: MyBatisDatabaseId? = null,
    ): MyBatisPreparationRequest {
        val capture = capture(sql, parameters)
        val source = PreparationSource.JavaAnnotation(capture)
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse("test fixture unexpectedly produced a blocked contract", contract.isPreparationBlocked)
        val provided = contract.requirements.map { requirement ->
            val index = requirement.provenance.evidence
                .filterIsInstance<InputEvidence.MapperMethodParameter>()
                .single()
                .index
            ProvidedInput(requirement.id, parameters[index].value, ExecutionInputOrigin.USER_ENTERED)
        }
        val environmentResult = InputEnvironment.validate(contract, provided)
        assertTrue(environmentResult is InputEnvironmentResult.Success)
        val environment = (environmentResult as InputEnvironmentResult.Success).environment
        val requestResult = MyBatisPreparationRequest.create(
            source,
            contract,
            environment,
            effectiveDatabaseId = databaseId,
        )
        assertTrue(requestResult is PreparationRequestResult.Ready)
        return (requestResult as PreparationRequestResult.Ready).request
    }

    private fun capture(sql: String, parameters: List<Parameter>): JavaAnnotationStatementCapture {
        val fileId = SourceFileId("fixture/Mapper.java")
        val typeIdentities = parameters.map { JavaTypeIdentity(it.type) }
        val statementId = JavaStatementId(
            fileId,
            "fixture.Mapper",
            MethodSignature("query", typeIdentities),
        )
        val snapshot = SourceSnapshot(fileId, SourceRevision("revision-1"), "authoritative-java-source")
        val graph = StatementSourceGraph(
            CapturedStatement(statementId, StatementKind.SELECT, SourceRange(0, snapshot.content.length)),
            listOf(snapshot),
            emptyList(),
        )
        return JavaAnnotationStatementCapture(
            graph,
            listOf(sql),
            parameters.mapIndexed { index, parameter ->
                JavaMethodParameterMetadata(
                    index,
                    parameter.alias,
                    typeIdentities[index],
                    parameter.alias,
                )
            },
        )
    }

    private data class Parameter(
        val type: String,
        val alias: String,
        val value: InputValue,
    )
}
