package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanResult
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanner
import com.algorist.zMyBatis.core.execution.JdbcBindingModes
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputUsageKind
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.InternalBindingKind
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.materialization.NativeExecutionPlanMaterializer
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationFailureKind
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationResult
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.JavaDtoProperties
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.input.ContractInputAdapter
import com.algorist.zMyBatis.input.ContractInputAdapterResult
import com.algorist.zMyBatis.input.ContractInputDraft
import com.algorist.zMyBatis.input.ContractInputPresentationFactory
import com.algorist.zMyBatis.input.ContractInputRetentionPolicy
import com.algorist.zMyBatis.input.ContractInputSubmissionPolicy
import com.algorist.zMyBatis.input.ContractInputTextEntry
import com.algorist.zMyBatis.input.ContractInputTextOrigin
import com.algorist.zMyBatis.mybatis.MyBatisInvocationContractFactory
import com.algorist.zMyBatis.mybatis.XmlMapperPreparationEngine
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * End-to-end PR 2 exit-gate regressions combining `:mybatis-sandbox-agent` slot tracking,
 * `:mybatis-engine` preparation & runtime `${...}` recording, `:core` multi-dialect literal
 * materialization, JetBrains `DatabaseToolsSqlLexicalContextValidator`, and
 * `LeapExecutionApprovalPolicy`.
 */
class Pr2EndToEndRegressionTest : BasePlatformTestCase() {

    fun testParameterlessRawAndNestedRawInBoundPlaceholderForceRawApprovalPolicy() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)

        // 1. Parameterless ${'1'} on a 0-parameter mapper method must emit a RUNTIME_OBSERVED
        //    raw interpolation record and force LeapExecutionApprovalReason.RAW_INTERPOLATION.
        val parameterlessSource = xmlSource(
            body = """<select id="find">SELECT ${raw("'1'")} AS lit</select>""",
            parameters = emptyList(),
        )
        val parameterlessContract = MyBatisInvocationContractFactory.build(parameterlessSource)
        assertTrue(parameterlessContract.requirements.isEmpty())
        val parameterlessEnv = environment(parameterlessContract, emptyList())
        val parameterlessPrepared = prepareXml(parameterlessSource, parameterlessContract, parameterlessEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT 1 AS lit", normalize(parameterlessPrepared.sqlWithPlaceholders))
        assertEquals(1, parameterlessPrepared.rawInterpolations.size)
        assertEquals(ExecutionInputOrigin.RUNTIME_OBSERVED, parameterlessPrepared.rawInterpolations.single().origin)

        val parameterlessPlan = freeze(parameterlessPrepared, pgTarget)
        assertTrue(parameterlessPlan.safetyFlags.containsRawInterpolation)
        val parameterlessDecision = leapExecutionApprovalDecision(
            showSqlPreview = false,
            safetyFlags = parameterlessPlan.safetyFlags,
        )
        assertTrue(parameterlessDecision.requiresPreview)
        assertEquals(setOf(LeapExecutionApprovalReason.RAW_INTERPOLATION), parameterlessDecision.reasons)

        // 2. #{${field}} with caller parameter must record raw interpolation, track exact bind
        //    marker offset, enforce RAW_INTERPOLATION approval, and materialize cleanly.
        val nestedRawSource = xmlSource(
            body = """<select id="find">SELECT #{${raw(PARAM_FIELD)}} FROM dual</select>""",
            parameters = listOf(
                parameter(0, PARAM_FIELD, JAVA_STRING, PARAM_FIELD),
                parameter(1, PARAM_USER_ID, JAVA_LONG, PARAM_USER_ID),
            ),
        )
        val nestedContract = MyBatisInvocationContractFactory.build(nestedRawSource)
        val nestedEnv = environment(
            nestedContract,
            listOf(
                nestedContract.requirements[0].id to InputValue.Text(PARAM_USER_ID),
                nestedContract.requirements[1].id to InputValue.IntegerValue(BigInteger.valueOf(42)),
            ),
        )
        val nestedPrepared = prepareXml(nestedSource = nestedRawSource, contract = nestedContract, env = nestedEnv, databaseId = pgTarget.effectiveDatabaseId)
        assertEquals("SELECT ? FROM dual", normalize(nestedPrepared.sqlWithPlaceholders))
        assertEquals(listOf(7), nestedPrepared.bindMarkerOffsets)
        assertTrue(nestedPrepared.rawInterpolations.isNotEmpty())

        val nestedPlan = freeze(nestedPrepared, pgTarget)
        assertTrue(nestedPlan.safetyFlags.containsRawInterpolation)
        val nestedDecision = leapExecutionApprovalDecision(showSqlPreview = false, safetyFlags = nestedPlan.safetyFlags)
        assertEquals(setOf(LeapExecutionApprovalReason.RAW_INTERPOLATION), nestedDecision.reasons)
        val nestedMaterialized = NativeExecutionPlanMaterializer.materialize(nestedPlan, validator)
        assertTrue("Expected READY materialization, got $nestedMaterialized", nestedMaterialized is PreparedPlanSqlMaterializationResult.Ready)
        assertEquals(
            "SELECT CAST('42' AS bigint) FROM dual",
            normalize((nestedMaterialized as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql),
        )

        // 3. <bind>-backed #{${col}} must also record RUNTIME_OBSERVED raw interpolation and
        //    trigger RAW_INTERPOLATION approval even when the contract has no raw caller param.
        val bindNestedSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="col" value="'userId'"/>
                    SELECT #{${raw("col")}} FROM dual
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_USER_ID, JAVA_LONG, PARAM_USER_ID)),
        )
        val bindNestedContract = MyBatisInvocationContractFactory.build(bindNestedSource)
        val bindNestedEnv = environment(
            bindNestedContract,
            listOf(bindNestedContract.requirements.single().id to InputValue.IntegerValue(BigInteger.valueOf(7))),
        )
        val bindNestedPrepared = prepareXml(bindNestedSource, bindNestedContract, bindNestedEnv, pgTarget.effectiveDatabaseId)
        assertEquals(1, bindNestedPrepared.rawInterpolations.size)
        assertEquals(ExecutionInputOrigin.RUNTIME_OBSERVED, bindNestedPrepared.rawInterpolations.single().origin)
        val bindNestedPlan = freeze(bindNestedPrepared, pgTarget)
        assertEquals(
            setOf(LeapExecutionApprovalReason.RAW_INTERPOLATION),
            leapExecutionApprovalDecision(showSqlPreview = false, safetyFlags = bindNestedPlan.safetyFlags).reasons,
        )
    }

    fun testDtoParameterTypeEndToEndPreparesAndMaterializesAcrossAllSixDialects() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        val ownerId = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        fun orderSource(status: String, ownerType: String) = xmlSource(
            body = """
                <select id="find" parameterType="com.acme.OrderSearchDto">
                    SELECT id FROM orders WHERE status = #{$status} AND balance = balance-#{delta} AND owner_id = #{ownerId}
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, PARAM_QUERY, "com.acme.OrderSearchDto", null).copy(
                    dtoProperties = JavaDtoProperties(
                        mapOf(
                            PARAM_STATUS to JavaTypeIdentity(JAVA_STRING),
                            PROP_DELTA to JavaTypeIdentity(BigInteger::class.java.name),
                            PROP_OWNER_ID to JavaTypeIdentity(ownerType),
                        ),
                    ),
                ),
            ),
        )
        val dtoInput = InputValue.ObjectValue(
            mapOf(
                PARAM_STATUS to InputValue.Text("OPEN"),
                PROP_DELTA to InputValue.IntegerValue(BigInteger.valueOf(-5)),
                PROP_OWNER_ID to InputValue.UuidValue(ownerId),
            ),
        )
        val fullPrecision = "-" + "5".repeat(38)
        val expectations = listOf(
            Triple(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL,
                "SELECT id FROM orders WHERE status = CAST(E'OPEN' AS varchar) AND balance = balance-CAST('-5' AS numeric) AND owner_id = CAST('$ownerId' AS uuid)"),
            Triple(ConventionalMyBatisDatabaseIds.MYSQL, SqlDialect.MYSQL,
                "SELECT id FROM orders WHERE status = ('OPEN') AND balance = balance-CAST('-5' AS DECIMAL(1, 0)) AND owner_id = ('$ownerId')"),
            Triple(ConventionalMyBatisDatabaseIds.ORACLE, SqlDialect.ORACLE,
                "SELECT id FROM orders WHERE status = CAST('OPEN' AS VARCHAR2(4000)) AND balance = balance-(-5) AND owner_id = CAST('$ownerId' AS VARCHAR2(4000))"),
            Triple(ConventionalMyBatisDatabaseIds.MSSQL, SqlDialect.MSSQL,
                "SELECT id FROM orders WHERE status = CAST(N'OPEN' AS nvarchar(4000)) AND balance = balance-CAST('$fullPrecision' AS decimal(38, 0)) AND owner_id = CAST('$ownerId' AS uniqueidentifier)"),
            Triple(ConventionalMyBatisDatabaseIds.H2, SqlDialect.H2,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-CAST('-5' AS NUMERIC(1, 0)) AND owner_id = CAST('$ownerId' AS uuid)"),
            Triple(ConventionalMyBatisDatabaseIds.SQLITE, SqlDialect.SQLITE,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-'-5' AND owner_id = '$ownerId'"),
        )

        expectations.forEach { (dbId, dialect, expectedSql) ->
            val target = target(dbId, dialect)
            fun prepare(
                status: String,
                input: InputValue.ObjectValue,
                ownerType: String = UUID::class.java.name,
            ): com.algorist.zMyBatis.core.preparation.PreparedExecution {
                val source = orderSource(status, ownerType)
                val contract = MyBatisInvocationContractFactory.build(source)
                assertFalse(contract.isPreparationBlocked)
                val env = environment(contract, listOf(contract.requirements.single().id to input))
                return prepareXml(source, contract, env, target.effectiveDatabaseId)
            }

            val original = prepare(PARAM_STATUS, dtoInput)
            if (dialect in setOf(SqlDialect.MYSQL, SqlDialect.ORACLE, SqlDialect.MSSQL)) {
                val result = NativeExecutionPlanMaterializer.materialize(freeze(original, target), validator)
                val rejected = result as PreparedPlanSqlMaterializationResult.Failed
                assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED, rejected.failure.kind)
            }
            val prepared = when (dialect) {
                SqlDialect.MYSQL, SqlDialect.ORACLE -> prepare(
                    PARAM_STATUS,
                    InputValue.ObjectValue(dtoInput.entries + (PROP_OWNER_ID to InputValue.Text(ownerId.toString()))),
                    JAVA_STRING,
                )
                SqlDialect.MSSQL -> prepare(
                    "status,javaType=java.lang.String,jdbcType=NVARCHAR",
                    InputValue.ObjectValue(dtoInput.entries + (PROP_DELTA to InputValue.IntegerValue(fullPrecision.toBigInteger()))),
                )
                else -> original
            }
            assertEquals(3, prepared.orderedBindings.size)
            assertEquals(3, prepared.bindMarkerOffsets?.size)

            val plan = freeze(prepared, target)
            val materialized = NativeExecutionPlanMaterializer.materialize(plan, validator)
            assertTrue("Expected READY for $dialect, got $materialized", materialized is PreparedPlanSqlMaterializationResult.Ready)
            assertEquals(
                dialect.name,
                expectedSql,
                normalize((materialized as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql),
            )
        }
    }

    fun testDefaultOtherNullPreservesPostgresCoalesceContext() {
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val source = xmlSource(
            body = """<select id="find">SELECT COALESCE(#{v,javaType=java.lang.Integer}, 'fallback')</select>""",
            parameters = listOf(parameter(0, "v", Int::class.javaObjectType.name, "v")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, listOf(contract.requirements.single().id to InputValue.NullValue))
        val prepared = prepareXml(source, contract, env, pg.effectiveDatabaseId)
        val metadata = prepared.orderedBindings.single().metadata
        assertNull(metadata.jdbcTypeIdentity)
        assertEquals("OTHER", metadata.effectiveJdbcTypeIdentity)
        val result = NativeExecutionPlanMaterializer.materialize(
            freeze(prepared, pg),
            DatabaseToolsSqlLexicalContextValidator(project),
        ) as PreparedPlanSqlMaterializationResult.Ready
        assertEquals("SELECT COALESCE(NULL, 'fallback')", normalize(result.artifact.executionSql))
    }

    fun testPostgreSql630RegressionsAndNonExecutableBindRejectionEndToEnd() {
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)

        // #630 positive: trailing backslash in standard_conforming_strings literal + JSONB '?' + FETCH FIRST ? ROWS ONLY
        val positiveSource = xmlSource(
            body = """
                <select id="find">
                    SELECT 'C:\', #{id}, 'a\', #{id}, 'b?c', E'x\'y', payload ? 'flag'
                    FROM items
                    FETCH FIRST #{limit} ROWS ONLY
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, "id", JAVA_LONG, "id"),
                parameter(1, PARAM_LIMIT, "java.lang.Integer", PARAM_LIMIT),
            ),
        )
        val positiveContract = MyBatisInvocationContractFactory.build(positiveSource)
        val positiveEnv = environment(
            positiveContract,
            listOf(
                positiveContract.requirements[0].id to InputValue.IntegerValue(BigInteger.valueOf(99)),
                positiveContract.requirements[1].id to InputValue.IntegerValue(BigInteger.valueOf(10)),
            ),
        )
        val positivePrepared = prepareXml(positiveSource, positiveContract, positiveEnv, pgTarget.effectiveDatabaseId)
        assertEquals(3, positivePrepared.bindMarkerOffsets?.size)
        val positivePlan = freeze(positivePrepared, pgTarget)
        val positiveMaterialized = NativeExecutionPlanMaterializer.materialize(positivePlan, validator)
        assertTrue("Expected READY, got $positiveMaterialized", positiveMaterialized is PreparedPlanSqlMaterializationResult.Ready)
        assertEquals(
            "SELECT 'C:\\', CAST('99' AS bigint), 'a\\', CAST('99' AS bigint), 'b?c', E'x\\'y', payload ? 'flag' FROM items FETCH FIRST CAST('10' AS integer) ROWS ONLY",
            normalize((positiveMaterialized as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql),
        )

        // Negative: bind placeholder inside string literal or comment must fail closed via JetBrains SQL Lexer
        listOf(
            "SELECT '#{id}'",
            "SELECT 1 /* #{id} */",
        ).forEach { badSql ->
            val badSource = xmlSource(
                body = "<select id=\"find\">$badSql</select>",
                parameters = listOf(parameter(0, "id", JAVA_LONG, "id")),
            )
            val badContract = MyBatisInvocationContractFactory.build(badSource)
            val badEnv = environment(
                badContract,
                listOf(badContract.requirements.single().id to InputValue.IntegerValue(BigInteger.ONE)),
            )
            val badPrepared = prepareXml(badSource, badContract, badEnv, pgTarget.effectiveDatabaseId)
            val badPlan = freeze(badPrepared, pgTarget)
            val rejected = NativeExecutionPlanMaterializer.materialize(badPlan, validator)
            assertTrue("Expected REJECTED for $badSql, got $rejected", rejected is PreparedPlanSqlMaterializationResult.Failed)
            assertEquals(
                PreparedPlanSqlMaterializationFailureKind.PLACEHOLDER_TOPOLOGY_UNSUPPORTED,
                (rejected as PreparedPlanSqlMaterializationResult.Failed).failure.kind,
            )
        }
    }

    fun testTrimMarkerOverrideRefusesOnlyTheExecutedBranch() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT 1
                    <if test="flag"><trim prefixOverrides="? OR ">#{flag} OR id = #{id}</trim></if>
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, "flag", "boolean", "flag"), parameter(1, "id", "int", "id")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        fun prepare(flag: Boolean): PreparationResult {
            val env = environment(
                contract,
                listOf(
                    contract.requirements.first().id to InputValue.BooleanValue(flag),
                    contract.requirements.last().id to InputValue.IntegerValue(BigInteger.ONE),
                ),
            )
            val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
            return XmlMapperPreparationEngine.prepare(request.request)
        }
        val failure = (prepare(true) as PreparationResult.Failed).failure
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals("mybatis-trim-override-unsupported", failure.code)
        val skipped = prepare(false) as PreparationResult.Success
        assertEquals(SQL_SELECT_ONE, normalize(skipped.execution.sqlWithPlaceholders))
    }

    fun testDeclaredDtoDateIsMaterializedAsPostgresDate() {
        val source = xmlSource(
            body = """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT #{day}</select>""",
            parameters = listOf(
                parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
                    dtoProperties = JavaDtoProperties(mapOf("day" to JavaTypeIdentity(java.time.LocalDate::class.java.name))),
                ),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val input = InputValue.ObjectValue(mapOf("day" to InputValue.Text("2026-01-01")))
        val env = environment(contract, listOf(contract.requirements.single().id to input))
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val prepared = prepareXml(source, contract, env, pg.effectiveDatabaseId)
        val result = NativeExecutionPlanMaterializer.materialize(freeze(prepared, pg), DatabaseToolsSqlLexicalContextValidator(project))
        val ready = result as PreparedPlanSqlMaterializationResult.Ready
        assertEquals("SELECT DATE '2026-01-01'", normalize(ready.artifact.executionSql))
    }

    fun testXmlOnlyDtoCannotInferBoundPropertyTypesFromJson() {
        fun prepare(sql: String, mapper: Boolean = false): PreparationResult {
            val source = xmlSource(
                body = """<select id="find" parameterType="$TYPE_QUERY_DTO">$sql</select>""",
                parameters = if (mapper) listOf(parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null)) else null,
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = InputValue.ObjectValue(mapOf("day" to InputValue.Text("2026-01-01")))
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
            return XmlMapperPreparationEngine.prepare(request.request)
        }
        val unprovenCode = "mybatis-dto-property-type-unproven"
        for (sql in listOf("SELECT #{day}", """<bind name="alias" value="day"/>SELECT #{alias}""")) {
            for (mapper in listOf(false, true)) {
                val failure = (prepare(sql, mapper) as PreparationResult.Failed).failure
                assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
                assertEquals(unprovenCode, failure.code)
            }
        }
        val converted = prepare("""<bind name="text" value="'' + _parameter"/>SELECT #{text}""") as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, converted.failure.kind)
        assertEquals(CODE_DTO_STRING_UNSUPPORTED, converted.failure.code)
        val condition = prepare("""SELECT 1 <if test="day == null">WHERE day = #{day}</if>""") as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, condition.failure.kind)
        assertEquals(unprovenCode, condition.failure.code)
        val unselected = prepare("""SELECT 1 <if test="false">WHERE day = #{day}</if>""") as PreparationResult.Success
        assertEquals(SQL_SELECT_ONE, normalize(unselected.execution.sqlWithPlaceholders))
    }

    fun testXmlOnlyTypeNameCannotProveBeanPropertySemantics() {
        fun prepare(expression: String, parameters: List<JavaMethodParameterMetadata>? = null): PreparationResult {
            val type = parameters?.single()?.typeIdentity?.value ?: "example.QueryMap"
            val source = xmlSource(
                body = """<select id="find" parameterType="$type">SELECT 1 <if test="$expression">WHERE active = 1</if></select>""",
                parameters = parameters,
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = InputValue.ObjectValue(mapOf(PROP_SIZE to InputValue.IntegerValue(BigInteger.ZERO)))
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
            return XmlMapperPreparationEngine.prepare(request.request)
        }
        for (expression in listOf("_parameter.size == 1", "_parameter.keys != null", "0 in _parameter")) {
            val result = prepare(expression) as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, result.failure.kind)
        }
        for (expression in listOf("_parameter.missing == null", "missing == null", "_parameter['size'] == 0")) {
            val failure = (prepare(expression) as PreparationResult.Failed).failure
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        }
        val capturedBean = parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
            dtoProperties = JavaDtoProperties(mapOf(PROP_SIZE to JavaTypeIdentity(BigInteger::class.java.name))),
        )
        val bean = prepare("_parameter.size == 1", listOf(capturedBean)) as PreparationResult.Success
        assertEquals(SQL_SELECT_ONE, normalize(bean.execution.sqlWithPlaceholders))
    }

    fun testDtoPreservesFieldSemanticsDistinctFromMapPseudoProperties() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)

        // Top-level DTO with properties named size, isEmpty, keys, keySet, values reads DTO fields
        val dtoSource = xmlSource(
            body = """
                <select id="find" parameterType="$TYPE_QUERY_DTO">
                    SELECT 1
                    <if test="size > 0">WHERE 1 = 0</if>
                    <if test="isEmpty == 'custom-empty'">, 'dto-isEmpty'</if>
                    <if test="keys == 'k1'">, 'dto-keys'</if>
                    <if test="keySet == 'ks1'">, 'dto-keySet'</if>
                    <if test="values == 'v1'">, 'dto-values'</if>
                    <if test="nested.status == 'OPEN'">, 'nested-field'</if>
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
                    dtoProperties = JavaDtoProperties(
                        mapOf(
                            PROP_SIZE to JavaTypeIdentity(BigInteger::class.java.name),
                            PROP_IS_EMPTY to JavaTypeIdentity(String::class.java.name),
                            "keys" to JavaTypeIdentity(String::class.java.name),
                            "keySet" to JavaTypeIdentity(String::class.java.name),
                            "values" to JavaTypeIdentity(String::class.java.name),
                            PROP_NESTED to JavaTypeIdentity(Any::class.java.name),
                        ),
                    ),
                ),
            ),
        )
        val dtoContract = MyBatisInvocationContractFactory.build(dtoSource)
        val dtoInput = InputValue.ObjectValue(
            mapOf(
                PROP_SIZE to InputValue.IntegerValue(BigInteger.ZERO),
                PROP_IS_EMPTY to InputValue.Text("custom-empty"),
                "keys" to InputValue.Text("k1"),
                "keySet" to InputValue.Text("ks1"),
                "values" to InputValue.Text("v1"),
                PROP_NESTED to InputValue.ObjectValue(mapOf(PARAM_STATUS to InputValue.Text("OPEN"))),
            ),
        )
        val dtoEnv = environment(dtoContract, listOf(dtoContract.requirements.single().id to dtoInput))
        val dtoPrepared = prepareXml(dtoSource, dtoContract, dtoEnv, pgTarget.effectiveDatabaseId)
        assertEquals(
            "SELECT 1 , 'dto-isEmpty' , 'dto-keys' , 'dto-keySet' , 'dto-values' , 'nested-field'",
            normalize(dtoPrepared.sqlWithPlaceholders),
        )

        val filtersParameter = parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
            dtoProperties = JavaDtoProperties(
                mapOf(PARAM_FILTERS to JavaTypeIdentity(Any::class.java.name)),
            ),
        )

        // Nested untyped object inside a DTO fails closed on ambiguous Map pseudo-properties (e.g. filters.size)
        val ambiguousNestedSource = xmlSource(
            body = """
                <select id="find" parameterType="$TYPE_QUERY_DTO">
                    SELECT 1
                    <if test="filters.size > 0">WHERE 1 = 1</if>
                </select>
            """.trimIndent(),
            parameters = listOf(filtersParameter),
        )
        val ambiguousContract = MyBatisInvocationContractFactory.build(ambiguousNestedSource)
        val ambiguousInput = InputValue.ObjectValue(
            mapOf(PARAM_FILTERS to InputValue.ObjectValue(mapOf("owner" to InputValue.IntegerValue(BigInteger.valueOf(42))))),
        )
        val ambiguousEnv = environment(ambiguousContract, listOf(ambiguousContract.requirements.single().id to ambiguousInput))
        val ambiguousReq = (
            MyBatisPreparationRequest.create(ambiguousNestedSource, ambiguousContract, ambiguousEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val ambiguousResult = XmlMapperPreparationEngine.prepare(ambiguousReq)
        assertTrue(
            "Expected ambiguous nested DTO/Map pseudo-property access to fail closed, got $ambiguousResult",
            ambiguousResult is PreparationResult.Failed,
        )
        assertEquals(
            PreparationFailureKind.UNSUPPORTED_SEMANTIC,
            (ambiguousResult as PreparationResult.Failed).failure.kind,
        )

        val membership = xmlSource(
            body = """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT 1 <if test="null in filters">WHERE 1 = 1</if></select>""",
            parameters = listOf(filtersParameter),
        )
        val contract = MyBatisInvocationContractFactory.build(membership)
        val env = environment(contract, listOf(contract.requirements.single().id to ambiguousInput))
        val request = MyBatisPreparationRequest.create(membership, contract, env, null) as PreparationRequestResult.Ready
        val refusal = XmlMapperPreparationEngine.prepare(request.request) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, refusal.failure.kind)
        assertEquals("mybatis-dto-enumeration-unsupported", refusal.failure.code)

        // Explicit indexed lookup on nested Map inside a DTO unambiguously reads the stored key
        val indexedNestedSource = xmlSource(
            body = """
                <select id="find" parameterType="$TYPE_QUERY_DTO">
                    SELECT 1
                    <if test="filters['size'] > 0">WHERE 1 = 1</if>
                    <if test="filters['isEmpty'] == 'no'">AND 2 = 2</if>
                </select>
            """.trimIndent(),
            parameters = listOf(filtersParameter),
        )
        val indexedContract = MyBatisInvocationContractFactory.build(indexedNestedSource)
        val indexedInput = InputValue.ObjectValue(
            mapOf(
                PARAM_FILTERS to InputValue.ObjectValue(
                    mapOf(
                        PROP_SIZE to InputValue.IntegerValue(BigInteger.TEN),
                        PROP_IS_EMPTY to InputValue.Text("no"),
                    ),
                ),
            ),
        )
        val indexedEnv = environment(indexedContract, listOf(indexedContract.requirements.single().id to indexedInput))
        val indexedPrepared = prepareXml(indexedNestedSource, indexedContract, indexedEnv, pgTarget.effectiveDatabaseId)
        assertEquals(BOTH_MAP_PREDICATES, normalize(indexedPrepared.sqlWithPlaceholders))

        // Genuine java.util.Map retains standard OGNL MapPropertyAccessor pseudo-properties
        val mapSource = xmlSource(
            body = """
                <select id="find" parameterType="map">
                    SELECT 1
                    <if test="filters.size > 0">WHERE 1 = 1</if>
                    <if test="!filters.isEmpty">AND 2 = 2</if>
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_FILTERS, "java.util.Map<java.lang.String, java.lang.Object>", PARAM_FILTERS)),
        )
        val mapContract = MyBatisInvocationContractFactory.build(mapSource)
        val mapInput = InputValue.MapValue(mapOf("a" to InputValue.IntegerValue(BigInteger.ONE)))
        val mapEnv = environment(mapContract, listOf(mapContract.requirements.single().id to mapInput))
        val mapPrepared = prepareXml(mapSource, mapContract, mapEnv, pgTarget.effectiveDatabaseId)
        assertEquals(BOTH_MAP_PREDICATES, normalize(mapPrepared.sqlWithPlaceholders))
    }

    fun testGrowingRawOriginsFailAsUnsupportedBeforeMaterialization() {
        val pair = """<bind name="x" value="1"/>${raw("1")}"""
        val source = xmlSource(
            body = """<select id="find">SELECT ${pair.repeat(1100)}</select>""",
            parameters = emptyList(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, emptyList())
        val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
        val result = XmlMapperPreparationEngine.prepare(request.request) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, result.failure.kind)
        assertEquals("mybatis-raw-origin-budget-exceeded", result.failure.code)
    }

    fun testRootIndexedMapBindingPreservesDirectCaller() {
        val value = InputValue.IntegerValue(BigInteger.valueOf(42))
        for (property in listOf("id", "[id]")) {
            val source = xmlSource(
                body = """<select id="find">SELECT #{$property,jdbcType=BIGINT}</select>""",
                parameters = listOf(parameter(0, PARAM_FILTERS, "java.util.Map<java.lang.String, java.lang.Long>", null)),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val id = contract.requirements.single().id
            val env = environment(contract, listOf(id to InputValue.MapValue(mapOf("id" to value))))
            val binding = prepareXml(source, contract, env, null).orderedBindings.single()
            assertEquals(property, binding.property)
            assertEquals(value, binding.value)
            assertEquals(id, (binding.origin as PreparedBindingOrigin.CallerInput).requirementId)
        }
    }

    fun testObjectParameterDoesNotProveBeanPropertySemantics() {
        val json = """{"size":0}"""
        fun prepare(expression: String) = prepareJsonInput(
            "java.lang.Object",
            json,
            """SELECT 1 <if test="$expression">WHERE active = 1</if>""",
        )
        val result = prepare("filters.size > 0")
        assertTrue("Ambiguous Object.size must fail closed", result is PreparationResult.Failed)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (result as PreparationResult.Failed).failure.kind)
        val indexed = prepare("filters['size'] == 0") as PreparationResult.Success
        assertEquals("SELECT 1 WHERE active = 1", normalize(indexed.execution.sqlWithPlaceholders))
    }

    fun testRawAndTypedConcreteMapInputsUseJdkMaps() {
        val body = "SELECT #{filters.name,javaType=java.lang.String,jdbcType=VARCHAR}"
        val json = """{"name":"Ada"}"""
        for (type in listOf("java.util.HashMap", "java.util.LinkedHashMap")) {
            for (declaration in listOf(type, "$type<java.lang.String, java.lang.String>")) {
                val result = prepareJsonInput(declaration, json, body)
                assertTrue(declaration, result is PreparationResult.Success)
                val prepared = (result as PreparationResult.Success).execution
                assertEquals("SELECT ?", normalize(prepared.sqlWithPlaceholders))
                assertEquals(InputValue.Text("Ada"), prepared.orderedBindings.single().value)
            }
        }
        val refused = prepareJsonInput("java.util.Map", json, body) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, refused.failure.kind)
    }

    fun testObjectMapValuesRequireUnambiguousPropertyAccess() {
        val json = """{"group":{"size":0}}"""
        val path = "filters.group"
        assertAmbiguousObject("java.util.Map<java.lang.String, java.lang.Object>", json, path)
        assertAmbiguousObject("java.util.LinkedHashMap", json, path)
    }

    fun testStructuredInputCannotStandInForDeclaredScalarElement() {
        for (json in listOf("""[{"size":0}]""", "[[1]]")) {
            val result = prepareJsonInput(
                "java.util.List<java.lang.Integer>",
                json,
                """SELECT 1 <if test="filters[0].size > 0">WHERE active = 1</if>""",
            )
            assertTrue(result is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, (result as PreparationResult.Failed).failure.kind)
        }
    }

    fun testObjectListElementsRequireUnambiguousPropertyAccess() {
        val json = """[{"size":0}]"""
        assertAmbiguousObject("java.util.List<java.lang.Object>", json, FIRST_FILTER)
        assertAmbiguousObject("java.util.Collection<Object>", json, FIRST_FILTER)
        assertAmbiguousObject(
            "java.util.Map<java.lang.String, java.util.List<java.lang.Object>>",
            """{"items":$json}""",
            "filters.items[0]",
        )
    }

    private fun assertAmbiguousObject(type: String, json: String, path: String) {
        fun prepare(expression: String) = prepareJsonInput(
            type,
            json,
            """SELECT 1 <if test="$expression">WHERE 1 = 1</if>""",
        )
        val indexed = prepare("$path['size'] == 0") as PreparationResult.Success
        assertEquals(type, SQL_SELECT_ONE_WHERE_TRUE, normalize(indexed.execution.sqlWithPlaceholders))
        val ambiguous = prepare("$path.size > 0")
        assertTrue(type, ambiguous is PreparationResult.Failed)
        assertEquals(type, PreparationFailureKind.UNSUPPORTED_SEMANTIC, (ambiguous as PreparationResult.Failed).failure.kind)
    }

    fun testExplicitNestedMapKeepsEntryCountAndIndexedSize() {
        val inner = "java.util.Map<java.lang.String, java.lang.Integer>"
        val json = """{"size":0}"""
        val cases = listOf(
            Triple("java.util.Map<java.lang.String, $inner>", """{"group":$json}""", "filters.group"),
            Triple("java.util.List<$inner>", "[$json]", FIRST_FILTER),
        )
        for ((type, input, path) in cases) {
            val body = """SELECT 1 <if test="$path.size == 1 and $path['size'] == 0">WHERE 1 = 1</if>"""
            val result = prepareJsonInput(type, input, body) as PreparationResult.Success
            assertEquals(type, SQL_SELECT_ONE_WHERE_TRUE, normalize(result.execution.sqlWithPlaceholders))
        }
    }

    fun testNestedMapAndListInputsFromJsonUseDeclaredValueTypes() {
        val inner = "java.util.HashMap<java.lang.String, java.lang.Integer>"
        val cases = listOf(
            Triple("java.util.LinkedHashMap<java.lang.String, $inner>", """{"g":{"count":7}}""", "filters.g"),
            Triple("java.util.List<$inner>", """[{"count":7}]""", FIRST_FILTER),
        )
        for ((type, json, path) in cases) {
            val result = prepareJsonMap(type, json, path)
            if (result is PreparationResult.Failed) error("$type failed with ${result.failure.code}")
            check(result is PreparationResult.Success)
            assertEquals("SELECT ? WHERE 1 = 1", normalize(result.execution.sqlWithPlaceholders))
            val binding = result.execution.orderedBindings.single()
            assertTrue(binding.origin is PreparedBindingOrigin.CallerInput)
            assertEquals("$path.count", binding.property)
            assertEquals(InputValue.IntegerValue(BigInteger.valueOf(7)), binding.value)
        }
    }

    fun testJsonNestedMapRefusesWrongKeyShapeAndOutOfRangeInteger() {
        val map = "java.util.HashMap"
        val outer = "$map<java.lang.String, "
        val inner = "$map<java.lang.String, java.lang.Integer>"
        val invalid = listOf(
            "$outer$inner>" to """{"g":[7]}""",
            "$outer$inner>" to """{"g":{"count":2147483648}}""",
            "$outer$map<java.lang.Integer, java.lang.Integer>>" to """{"g":{"count":7}}""",
        )
        for ((type, json) in invalid) {
            val result = prepareJsonMap(type, json, "filters.g") as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, result.failure.kind)
        }
    }

    fun testIndexedForeachMapKeepsLocalBindingOrigin() {
        val type = "java.util.List<java.util.List<java.util.Map<java.lang.String, java.lang.Integer>>>"
        val body = """SELECT <foreach collection="filters" item="row">#{row[0].count}</foreach>"""
        val result = prepareJsonInput(type, """[[{"count":7}]]""", body) as PreparationResult.Success
        val binding = result.execution.orderedBindings.single()
        val local = (binding.origin as PreparedBindingOrigin.MyBatisAdditional).internalBinding
        assertEquals(InternalBindingKind.FOREACH_ITEM, local.kind)
        assertEquals("row", local.name)
        assertEquals(InputValue.IntegerValue(BigInteger.valueOf(7)), binding.value)
    }

    private fun prepareJsonMap(type: String, json: String, path: String): PreparationResult =
        prepareJsonInput(type, json, """SELECT #{$path.count} <if test="$path.size == 1">WHERE 1 = 1</if>""")

    private fun prepareJsonInput(type: String, json: String, body: String): PreparationResult {
        val source = xmlSource(
            body = selectFind(body),
            parameters = listOf(parameter(0, PARAM_FILTERS, type, PARAM_FILTERS)),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val entry = ContractInputTextEntry(contract.requirements.single().id, json, ContractInputTextOrigin.USER_ENTERED)
        val submitted = ContractInputAdapter.prepare(contract, listOf(entry)) as ContractInputAdapterResult.Success
        val request = MyBatisPreparationRequest.create(source, contract, submitted.environment, null)
        return XmlMapperPreparationEngine.prepare((request as PreparationRequestResult.Ready).request)
    }

    fun testSqliteMarkersKeepBothTokenBoundaries() {
        val sqlite = target(ConventionalMyBatisDatabaseIds.SQLITE, SqlDialect.SQLITE)
        val cases = listOf(
            "SELECT#{n}" to "SELECT (42 + 0)",
            "SELECT #{n}UNION SELECT 9" to "SELECT (42 + 0) UNION SELECT 9",
            "SELECT #{n} UNION SELECT 9" to "SELECT (42 + 0) UNION SELECT 9",
            "SELECT (#{n})+1" to "SELECT ((42 + 0))+1",
        )
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        for ((sql, expected) in cases) {
            val source = xmlSource(
                body = selectFind(sql),
                parameters = listOf(parameter(0, "n", Int::class.javaObjectType.name, "n")),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = InputValue.IntegerValue(BigInteger.valueOf(42))
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            val prepared = prepareXml(source, contract, env, sqlite.effectiveDatabaseId)
            val result = NativeExecutionPlanMaterializer.materialize(freeze(prepared, sqlite), validator)
            assertEquals(expected, (result as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql)
        }
    }

    fun testGeneratedForeachIndexesStillRequireRuntimeRawApproval() {
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val ids = InputValue.ListValue(listOf(InputValue.IntegerValue(BigInteger.ONE), InputValue.IntegerValue(BigInteger.TEN)))
        val positions = "SELECT 0 , 1"
        for ((indexName, fragment, expected) in listOf(
            Triple("idx", raw("idx"), positions),
            Triple("ids", raw("ids"), positions),
            Triple("idx", "#{id,jdbcType=BIGINT} AS c${raw("idx")}", "SELECT ? AS c0 , ? AS c1"),
        )) {
            val source = xmlSource(
                body = """<select id="find">SELECT <foreach collection="ids" item="id" index="$indexName" separator=",">$fragment</foreach></select>""",
                parameters = listOf(parameter(0, "ids", "java.util.List<java.lang.Long>", "ids")),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val requirement = contract.requirements.single()
            assertFalse(requirement.usesRawInterpolation)
            val env = environment(contract, listOf(requirement.id to ids))
            val prepared = prepareXml(source, contract, env, pg.effectiveDatabaseId)
            assertEquals(expected, normalize(prepared.sqlWithPlaceholders))
            assertEquals(ExecutionInputOrigin.RUNTIME_OBSERVED, prepared.rawInterpolations.single().origin)
            val plan = freeze(prepared, pg)
            val decision = leapExecutionApprovalDecision(showSqlPreview = false, safetyFlags = plan.safetyFlags)
            assertTrue(decision.requiresPreview)
            assertTrue(LeapExecutionApprovalReason.RAW_INTERPOLATION in decision.reasons)
        }
    }

    fun testBoundItemsAndGeneratedIndexesDoNotRequireCollectionRawApproval() {
        for (fragment in listOf("#{entry}", raw("ordinal"))) {
            val source = xmlSource(
                body = """
                    <select id="find">
                        <bind name="rows" value="ids"/>
                        SELECT <foreach collection="rows" item="entry" index="ordinal">$fragment</foreach>
                    </select>
                """.trimIndent(),
                parameters = listOf(parameter(0, "ids", TYPE_STRING_LIST, "ids")),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            assertFalse(contract.requirements.single().usesRawInterpolation)
        }
    }

    fun testForeachShadowingPreservesCallerApprovalForItems() {
        val input = InputValue.ListValue(listOf(InputValue.Text("firstColumn")))
        val item = raw("col")
        val loops = listOf(
            """<foreach collection="ids" item="col">$item</foreach>""",
            """<foreach collection="ids" item="col"><bind name="alias" value="col"/>${raw("alias")}</foreach>""",
            """<foreach collection="ids" index="ids" item="col">$item</foreach>""",
            """<foreach collection="ids" index="col" item="col">$item</foreach>""",
            """<bind name="items" value="ids"/><foreach collection="items" index="items" item="col">$item</foreach>""",
        )
        for (loop in loops) {
            val source = xmlSource(
                body = """<select id="find">SELECT $loop</select>""",
                parameters = listOf(parameter(0, "ids", TYPE_STRING_LIST, "ids")),
            )
            assertForeachRawApproval(source, input, "firstColumn")
        }
    }

    fun testRawForeachMapKeyCannotBypassCallerApproval() {
        val source = xmlSource(
            body = """<select id="find">SELECT <foreach collection="filters" item="v" index="idx" separator=",">${raw("idx")}</foreach></select>""",
            parameters = listOf(parameter(0, PARAM_FILTERS, "java.util.Map<java.lang.String, java.lang.Long>", PARAM_FILTERS)),
        )
        val values = InputValue.MapValue(mapOf("columnName" to InputValue.IntegerValue(BigInteger.ONE)))
        assertForeachRawApproval(source, values, "columnName")
    }

    private fun assertForeachRawApproval(source: XmlMapperPreparationSource, values: InputValue, expected: String) {
        val approved = MyBatisInvocationContractFactory.build(source)
        val caller = approved.requirements.single()
        assertTrue(caller.usesRawInterpolation)
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val inputs = environment(approved, listOf(caller.id to values))
        val prepared = prepareXml(source, approved, inputs, pg.effectiveDatabaseId)
        assertEquals("SELECT $expected", normalize(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == caller.id })
        val decision = leapExecutionApprovalDecision(showSqlPreview = false, safetyFlags = freeze(prepared, pg).safetyFlags)
        assertTrue(LeapExecutionApprovalReason.RAW_INTERPOLATION in decision.reasons)

        val contract = withoutRawApproval(approved)
        val requirement = contract.requirements.single()
        assertFalse(requirement.usesRawInterpolation)
        val env = environment(contract, listOf(requirement.id to values))
        val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
        val result = XmlMapperPreparationEngine.prepare(request.request) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, result.failure.kind)
        assertEquals(CODE_RAW_INPUT_UNSUPPORTED, result.failure.code)
    }

    fun testMysqlLimitMarkersUseIntegersAndKeepExactArithmeticInTheSameStatement() {
        val cases = listOf(
            "LIMIT #{n}" to "LIMIT 10",
            "LiMiT /* page */ #{n} OFFSET #{n}" to "LiMiT /* page */ 10 OFFSET 10",
            "LIMIT #{n}, #{n}" to "LIMIT 10, 10",
            "LIMIT 0, /* rows */ #{n}" to "LIMIT 0, /* rows */ 10",
            "LIMIT 5 OFFSET #{n}" to "LIMIT 5 OFFSET 10",
            "LIMIT#{n}" to "LIMIT 10",
            "LIMIT#{n},#{n}" to "LIMIT 10,10",
            "LIMIT 5 OFFSET#{n}" to "LIMIT 5 OFFSET 10",
            "LiMiT#{n}oFfSeT#{n} FOR UPDATE" to "LiMiT 10 oFfSeT 10 FOR UPDATE",
            "LIMIT/* page */#{n}/* rows */" to "LIMIT/* page */10/* rows */",
        )
        val inputs = listOf(InputValue.IntegerValue(BigInteger.TEN), InputValue.DecimalValue(BigDecimal("10.00")))
        for (value in inputs) {
            val exact = if (value is InputValue.IntegerValue) {
                "CAST('10' AS DECIMAL(2, 0))"
            } else {
                "CAST('10.00' AS DECIMAL(4, 2))"
            }
            for ((clause, expected) in cases) {
                val result = mysqlPage(value, clause) as PreparedPlanSqlMaterializationResult.Ready
                assertEquals("SELECT 'LIMIT', /* LIMIT */ $exact + 1 FROM t $expected", normalize(result.artifact.executionSql))
            }
        }
    }

    fun testMysqlPaginationRejectsNegativeFractionalAndOversizeValues() {
        for (input in listOf(
            InputValue.IntegerValue(BigInteger.ONE.negate()),
            InputValue.IntegerValue(BigInteger.ONE.shiftLeft(64)),
            InputValue.DecimalValue(BigDecimal("1.25")),
        )) {
            val result = mysqlPage(input, "LIMIT #{n}") as PreparedPlanSqlMaterializationResult.Failed
            assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED, result.failure.kind)
        }
    }

    fun testMysqlRowsWindowFramePreservesUnsignedIntegerBounds() {
        val mysql = target(ConventionalMyBatisDatabaseIds.MYSQL, SqlDialect.MYSQL)
        val cases = listOf(
            "SELECT price, id FROM products ORDER BY #{n}, id LIMIT #{n}" to
                "SELECT price, id FROM products ORDER BY (5 + 0), id LIMIT 5",
            "SELECT a, COUNT(*) FROM t GROUP BY a, #{n}" to
                "SELECT a, COUNT(*) FROM t GROUP BY a, (5 + 0)",
            "SELECT rows, id FROM t ORDER BY rows, #{n}" to
                "SELECT rows, id FROM t ORDER BY rows, (5 + 0)",
            "SELECT price, id FROM products ORDER BY (#{n}), id" to
                "SELECT price, id FROM products ORDER BY ((5 + 0)), id",
            "SELECT price, id FROM products ORDER BY +#{n}, ((+#{n}))" to
                "SELECT price, id FROM products ORDER BY +(5 + 0), ((+(5 + 0)))",
            "SELECT a, COUNT(*) FROM t GROUP BY a, (#{n})" to
                "SELECT a, COUNT(*) FROM t GROUP BY a, ((5 + 0))",
            "SELECT id FROM t ORDER BY a, order, #{n}" to
                "SELECT id FROM t ORDER BY a, order, (5 + 0)",
            "SELECT SUM(amount) OVER (PARTITION BY #{n} ORDER BY id ROWS #{n} PRECEDING) FROM t" to
                "SELECT SUM(amount) OVER (PARTITION BY (5 + 0) ORDER BY id ROWS 5 PRECEDING) FROM t",
            "SELECT SUM(amount) OVER (ORDER BY id ROWS #{n} PRECEDING) FROM t" to
                "SELECT SUM(amount) OVER (ORDER BY id ROWS 5 PRECEDING) FROM t",
            "SELECT SUM(amount) OVER (ORDER BY id RANGE #{n} PRECEDING) FROM t" to
                "SELECT SUM(amount) OVER (ORDER BY id RANGE 5 PRECEDING) FROM t",
            "SELECT SUM(amount) OVER (ORDER BY id RANGE BETWEEN 0.5 PRECEDING AND #{n} FOLLOWING) FROM t" to
                "SELECT SUM(amount) OVER (ORDER BY id RANGE BETWEEN 0.5 PRECEDING AND 5 FOLLOWING) FROM t",
            "SELECT SUM(1) OVER (ORDER BY (SELECT SUM(1) OVER (ROWS #{n} PRECEDING)))" to
                "SELECT SUM(1) OVER (ORDER BY (SELECT SUM(1) OVER (ROWS 5 PRECEDING)))",
            "SELECT SUM(amount) OVER (ORDER BY id ROWS BETWEEN #{n} PRECEDING AND #{n} FOLLOWING) FROM t" to
                "SELECT SUM(amount) OVER (ORDER BY id ROWS BETWEEN 5 PRECEDING AND 5 FOLLOWING) FROM t",
            "SELECT SUM(amount) OVER w2 FROM t WINDOW w1 AS (ORDER BY id), w2 AS (ORDER BY id ROWS #{n} PRECEDING)" to
                "SELECT SUM(amount) OVER w2 FROM t WINDOW w1 AS (ORDER BY id), w2 AS (ORDER BY id ROWS 5 PRECEDING)",
            "SELECT LAG(COALESCE(amount, #{n}), #{n}, #{n}) OVER (ORDER BY id) FROM t" to
                "SELECT LAG(COALESCE(amount, (5 + 0)), 5, (5 + 0)) OVER (ORDER BY id) FROM t",
            "SELECT LEAD(amount, #{n}) OVER (ORDER BY id) FROM t" to
                "SELECT LEAD(amount, 5) OVER (ORDER BY id) FROM t",
            "SELECT NTH_VALUE(amount, #{n}) OVER (ORDER BY id) FROM t" to
                "SELECT NTH_VALUE(amount, 5) OVER (ORDER BY id) FROM t",
            "SELECT NTILE(#{n}) OVER (ORDER BY id) FROM t" to
                "SELECT NTILE(5) OVER (ORDER BY id) FROM t",
            "SELECT id FROM t ORDER BY (LAG(amount, #{n}) OVER (ORDER BY id)), #{n}" to
                "SELECT id FROM t ORDER BY (LAG(amount, 5) OVER (ORDER BY id)), (5 + 0)",
            "SELECT rows #{n} preceding FROM t ORDER BY #{n}" to
                "SELECT rows (5 + 0) preceding FROM t ORDER BY (5 + 0)",
        )
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        for ((sql, expected) in cases) {
            val source = xmlSource(
                body = selectFind(sql),
                parameters = listOf(parameter(0, "n", Int::class.javaObjectType.name, "n")),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to InputValue.IntegerValue(BigInteger.valueOf(5))))
            val prepared = prepareXml(source, contract, env, mysql.effectiveDatabaseId)
            val result = NativeExecutionPlanMaterializer.materialize(freeze(prepared, mysql), validator)
            assertTrue("$sql -> $result", result is PreparedPlanSqlMaterializationResult.Ready)
            assertEquals(expected, normalize((result as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql))
        }
    }

    private fun mysqlPage(value: InputValue, clause: String): PreparedPlanSqlMaterializationResult {
        val mysql = target(ConventionalMyBatisDatabaseIds.MYSQL, SqlDialect.MYSQL)
        val type = if (value is InputValue.IntegerValue) BigInteger::class.java.name else BigDecimal::class.java.name
        val source = xmlSource(
            body = """<select id="find">SELECT 'LIMIT', /* LIMIT */ #{n} + 1 FROM t $clause</select>""",
            parameters = listOf(parameter(0, "n", type, "n")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, listOf(contract.requirements.single().id to value))
        val prepared = prepareXml(source, contract, env, mysql.effectiveDatabaseId)
        return NativeExecutionPlanMaterializer.materialize(
            freeze(prepared, mysql),
            DatabaseToolsSqlLexicalContextValidator(project),
        )
    }

    fun testConcreteMapSizeUsesEntryCountEvenWhenSizeIsAKey() {
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        for (mapType in listOf("HashMap", "LinkedHashMap")) {
            val source = xmlSource(
                body = """
                    <select id="find">
                        SELECT 1
                        <if test="filters.size > 0">WHERE 1 = 1</if>
                        <if test="filters['size'] == 0">AND 2 = 2</if>
                    </select>
                """.trimIndent(),
                parameters = listOf(parameter(0, PARAM_FILTERS, "java.util.$mapType<java.lang.String, java.lang.Object>", PARAM_FILTERS)),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = InputValue.MapValue(mapOf("size" to InputValue.IntegerValue(BigInteger.ZERO)))
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            val result = prepareXml(source, contract, env, pg.effectiveDatabaseId)
            assertEquals(BOTH_MAP_PREDICATES, normalize(result.sqlWithPlaceholders))
        }
    }

    fun testParamMapSizeIsNumericButIndexedSizeStillTracksEnum() {
        val parameter = JavaMethodParameterMetadata(
            index = 0,
            sourceName = "size",
            typeIdentity = JavaTypeIdentity(TYPE_STATUS_ENUM),
            myBatisParamAlias = "size",
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        fun prepare(test: String): PreparationResult {
            val source = xmlSource(
                body = """<select id="find">SELECT 1 <if test="$test">WHERE 1 = 1</if></select>""",
                parameters = listOf(parameter),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to InputValue.Text(ENUM_ALPHA)))
            val request = MyBatisPreparationRequest.create(source, contract, env, null) as PreparationRequestResult.Ready
            return XmlMapperPreparationEngine.prepare(request.request)
        }
        val count = prepare("_parameter.size > 0") as PreparationResult.Success
        assertEquals(SQL_SELECT_ONE_WHERE_TRUE, normalize(count.execution.sqlWithPlaceholders))
        val indexed = prepare("_parameter['size'] > 0") as PreparationResult.Failed
        assertEquals(CODE_ENUM_RELATIONAL, indexed.failure.code)
    }

    fun testDtoRawInterpolationFailsClosedWhileScalarDtoFieldAndGenuineMapRawRemainSupported() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val dtoInput = InputValue.ObjectValue(
            mapOf(
                PARAM_STATUS to InputValue.Text("orders"),
                PROP_NESTED to InputValue.ObjectValue(mapOf("id" to InputValue.IntegerValue(BigInteger.valueOf(42)))),
                PROP_ITEMS to InputValue.ArrayValue(
                    listOf(InputValue.ObjectValue(mapOf("id" to InputValue.IntegerValue(BigInteger.ONE)))),
                ),
            ),
        )

        val dtoParameter = parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
            dtoProperties = JavaDtoProperties(
                mapOf(
                    PARAM_STATUS to JavaTypeIdentity(String::class.java.name),
                    PROP_NESTED to JavaTypeIdentity(Any::class.java.name),
                    PROP_ITEMS to JavaTypeIdentity(Any::class.java.name),
                ),
            ),
        )

        // Direct DTO raw interpolation, array-of-DTOs raw interpolation, and DTO stringification in <if> must fail closed
        listOf(
            """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT ${raw("_parameter")}</select>""",
            """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT ${raw(PROP_NESTED)}</select>""",
            """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT ${raw("'p_' + _parameter")}</select>""",
            """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT ${raw(PROP_ITEMS)}</select>""",
            """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT 1 <if test="('p_' + nested) == 'p_{id=42}'">WHERE 1 = 1</if></select>""",
            """<select id="find" parameterType="$TYPE_QUERY_DTO"><bind name="text" value="'' + _parameter"/>SELECT #{text}</select>""",
        ).forEach { body ->
            val source = xmlSource(
                body = body,
                parameters = listOf(dtoParameter),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to dtoInput))
            val req = (
                MyBatisPreparationRequest.create(source, contract, env, pgTarget.effectiveDatabaseId)
                    as PreparationRequestResult.Ready
                ).request
            val result = XmlMapperPreparationEngine.prepare(req)
            assertTrue("Expected DTO raw interpolation to fail closed for $body, got $result", result is PreparationResult.Failed)
            val failure = (result as PreparationResult.Failed).failure
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
            assertEquals(CODE_DTO_STRING_UNSUPPORTED, failure.code)
        }

        val boundSource = xmlSource(
            body = """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT #{id}</select>""",
            parameters = listOf(
                parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
                    dtoProperties = JavaDtoProperties(mapOf("id" to JavaTypeIdentity(BigInteger::class.java.name))),
                ),
            ),
        )
        val boundContract = MyBatisInvocationContractFactory.build(boundSource)
        val id = InputValue.IntegerValue(BigInteger.ONE)
        val boundEnv = environment(boundContract, listOf(boundContract.requirements.single().id to InputValue.ObjectValue(mapOf("id" to id))))
        val bound = prepareXml(boundSource, boundContract, boundEnv, pgTarget.effectiveDatabaseId)
        assertEquals(id, bound.orderedBindings.single().value)

        // Scalar field on DTO (${status}) remains supported
        val scalarFieldSource = xmlSource(
            body = """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT * FROM ${raw(PARAM_STATUS)}</select>""",
            parameters = listOf(dtoParameter),
        )
        val scalarFieldContract = MyBatisInvocationContractFactory.build(scalarFieldSource)
        val scalarFieldEnv = environment(scalarFieldContract, listOf(scalarFieldContract.requirements.single().id to dtoInput))
        val scalarFieldPrepared = prepareXml(scalarFieldSource, scalarFieldContract, scalarFieldEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT * FROM orders", normalize(scalarFieldPrepared.sqlWithPlaceholders))

        // Repeated raw evaluation of a large scalar object array inside <foreach> reuses cached
        // DTO-free containment results (O(N) amortized, not O(N^2)).
        val scalarArrayInput = InputValue.ObjectValue(
            mapOf(PROP_ITEMS to InputValue.ArrayValue(List(2048) { InputValue.Text("c$it") })),
        )
        val scalarArrayForeachSource = xmlSource(
            body = """
                <select id="find" parameterType="$TYPE_QUERY_DTO">
                    SELECT <foreach collection="items" item="x" separator=",">/*${raw(PROP_ITEMS)}*/ #{x}</foreach>
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null).copy(
                    dtoProperties = JavaDtoProperties(mapOf(PROP_ITEMS to JavaTypeIdentity(TYPE_STRING_LIST))),
                ),
            ),
        )
        val scalarArrayContract = MyBatisInvocationContractFactory.build(scalarArrayForeachSource)
        val scalarArrayEnv = environment(
            scalarArrayContract,
            listOf(scalarArrayContract.requirements.single().id to scalarArrayInput),
        )
        val scalarArrayPrepared = prepareXml(
            scalarArrayForeachSource,
            scalarArrayContract,
            scalarArrayEnv,
            pgTarget.effectiveDatabaseId,
        )
        assertEquals(2048, scalarArrayPrepared.orderedBindings.size)
        assertTrue(scalarArrayPrepared.rawInterpolations.isNotEmpty())
    }

    private fun withoutRawApproval(contract: ParameterContract) = ParameterContract(
        contract.statementId,
        contract.requirements.map { it.copy(usageKinds = setOf(InputUsageKind.BOUND_PLACEHOLDER)) },
        contract.aliases,
        contract.internalBindings,
        contract.blockingProblems,
        contract.sourceRevisions,
    )

    fun testBindProvenanceFollowsTheAssignmentAndSurvivesBranchScopes() {
        val scenarios = listOf(
            """<bind name="x" value="column"/><bind name="alias" value="x"/><bind name="x" value="other"/>""" to false,
            """<bind name="alias" value="column"/><trim><bind name="alias" value="other"/></trim>""" to false,
            """<bind name="alias" value="column"/><if test="id != null"><bind name="alias" value="other"/></if>""" to true,
            """<choose><when test="id != null"><bind name="alias" value="column"/></when>
                <otherwise><bind name="alias" value="other"/></otherwise></choose>""" to true,
            """<bind name="alias" value="column + other"/>""" to true,
        )
        for ((bindings, usesOther) in scenarios) {
            val source = xmlSource(
                body = """<select id="find">$bindings SELECT ${raw("alias")}</select>""",
                parameters = listOf(
                    parameter(0, PARAM_COLUMN, JAVA_STRING, PARAM_COLUMN),
                    parameter(1, PARAM_OTHER, JAVA_STRING, PARAM_OTHER),
                    parameter(2, "id", JAVA_LONG, "id"),
                ),
            )
            val (column, other, id) = MyBatisInvocationContractFactory.build(source).requirements
            assertTrue(bindings, column.usesRawInterpolation)
            assertEquals(bindings, usesOther, other.usesRawInterpolation)
            assertFalse(bindings, id.usesRawInterpolation)
        }
    }

    fun testConditionalBindIncludesTheCallerOnTheUnassignedPath() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <if test="id != null"><bind name="column" value="other"/></if>
                    SELECT ${raw(PARAM_COLUMN)}
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, PARAM_COLUMN, JAVA_STRING, PARAM_COLUMN),
                parameter(1, PARAM_OTHER, JAVA_STRING, PARAM_OTHER),
                parameter(2, "id", JAVA_LONG, "id"),
            ),
        )
        val (column, other, id) = MyBatisInvocationContractFactory.build(source).requirements
        assertTrue(column.usesRawInterpolation)
        assertTrue(other.usesRawInterpolation)
        assertFalse(id.usesRawInterpolation)
    }

    fun testBindOnlyRawCallerIsIdentifiedAndRequiresPreview() {
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="local" value="column"/>
                    SELECT ${raw("local")} FROM t WHERE id = #{id}
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_COLUMN, JAVA_STRING, PARAM_COLUMN), parameter(1, "id", JAVA_LONG, "id")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val (column, id) = contract.requirements
        assertTrue(column.usesRawInterpolation)
        assertFalse(id.usesRawInterpolation)
        val evidence = column.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().single()
        assertEquals(InputKind.RAW_INTERPOLATION, evidence.kind)
        assertEquals(PARAM_COLUMN, evidence.expression)
        val env = environment(contract, listOf(column.id to InputValue.Text("name"), id.id to InputValue.IntegerValue(BigInteger.ONE)))
        val prepared = prepareXml(source, contract, env, pg.effectiveDatabaseId)
        assertEquals("SELECT name FROM t WHERE id = ?", normalize(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == column.id })
        assertTrue(prepared.rawInterpolations.any { it.origin == ExecutionInputOrigin.RUNTIME_OBSERVED })
        val decision = leapExecutionApprovalDecision(showSqlPreview = false, safetyFlags = freeze(prepared, pg).safetyFlags)
        assertEquals(setOf(LeapExecutionApprovalReason.RAW_INTERPOLATION), decision.reasons)
    }

    fun testForeachParameterShadowPreservesCallerApprovalForValue() {
        val source = xmlSource(
            body = """
                <select id="find">
                  <bind name="saved" value="_parameter"/>
                  <foreach collection="{{1}}" item="_parameter">
                    <bind name="value" value="saved"/>
                    SELECT ${raw(PARAM_VALUE)}
                  </foreach>
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_COLUMN, JAVA_STRING, null)),
        )
        val field = ContractInputPresentationFactory.create(MyBatisInvocationContractFactory.build(source)).fields.single()
        assertTrue(field.requiresExplicitRawConfirmation)
        val column = "caller_col"
        assertForeachRawApproval(source, InputValue.Text(column), column)
    }

    fun testScalarValueOverwriteRequiresConfirmationBeforePreparation() {
        val source = xmlSource(
            body = """<select id="find"><bind name="value" value="'safe'"/>SELECT ${raw(PARAM_VALUE)}</select>""",
            parameters = listOf(parameter(0, PARAM_COLUMN, JAVA_STRING, null)),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val field = ContractInputPresentationFactory.create(contract).fields.single()
        assertTrue(field.requiresExplicitRawConfirmation)
        assertEquals(ContractInputRetentionPolicy.NEVER_RETAIN, field.retentionPolicy)
        val draft = ContractInputDraft(
            field.requirementId, "caller_col", supplied = true, edited = true, retained = false, rawConfirmed = false,
        )
        val refused = ContractInputSubmissionPolicy.prepare(contract, listOf(draft), acceptRetained = false)
        assertTrue(refused is ContractInputAdapterResult.Failure)

        val accepted = ContractInputSubmissionPolicy.prepare(contract, listOf(draft.copy(rawConfirmed = true)), acceptRetained = false)
            as ContractInputAdapterResult.Success
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val prepared = prepareXml(source, contract, accepted.environment, pg.effectiveDatabaseId)
        assertEquals("SELECT caller_col", normalize(prepared.sqlWithPlaceholders))
        assertEquals(field.requirementId, prepared.rawInterpolations.single().requirementId)
        assertTrue(freeze(prepared, pg).safetyFlags.containsRawInterpolation)

        // Runtime tracking must still reject caller input if the contract missed the overwrite.
        val unapproved = withoutRawApproval(contract)
        val inputs = environment(unapproved, listOf(field.requirementId to InputValue.Text(draft.text)))
        val request = MyBatisPreparationRequest.create(source, unapproved, inputs, pg.effectiveDatabaseId) as PreparationRequestResult.Ready
        val failure = (XmlMapperPreparationEngine.prepare(request.request) as PreparationResult.Failed).failure
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals(CODE_RAW_INPUT_UNSUPPORTED, failure.code)
    }

    fun testDirectDtoValueResetMatchesNullAndPresentArguments() {
        val source = xmlSource(
            body = """<select id="find"><bind name="value" value="'safe'"/>SELECT '${raw(PARAM_VALUE)}'</select>""",
            parameters = listOf(parameter(0, PARAM_COLUMN, TYPE_QUERY_DTO, null)),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val caller = contract.requirements.single()
        val cases = listOf(InputValue.NullValue to "SELECT ''", InputValue.ObjectValue(emptyMap()) to "SELECT 'safe'")
        for ((argument, expected) in cases) {
            val env = environment(contract, listOf(caller.id to argument))
            val prepared = prepareXml(source, contract, env, null)
            assertEquals(expected, normalize(prepared.sqlWithPlaceholders))
            assertEquals(caller.id, prepared.rawInterpolations.single().requirementId)
        }
    }

    fun testScalarValueAssignmentRespectsAliasAndBindTiming() {
        fun usesCaller(fragment: String, type: String = JAVA_STRING, alias: String? = null): Boolean {
            val source = xmlSource(
                body = """<select id="find"><bind name="value" value="'safe'"/>$fragment</select>""",
                parameters = listOf(parameter(0, PARAM_COLUMN, type, alias)),
            )
            return MyBatisInvocationContractFactory.build(source).requirements.single().usesRawInterpolation
        }
        val direct = "SELECT " + raw(PARAM_VALUE)
        assertTrue(usesCaller(direct, "int"))
        assertTrue(usesCaller(direct, JAVA_LONG))
        assertFalse(usesCaller(direct, alias = PARAM_COLUMN))
        // An aliased DTO is always wrapped in ParamMap. The direct argument can
        // instead be null, which makes TextSqlNode reset the constant binding.
        assertFalse(usesCaller(direct, TYPE_QUERY_DTO, PARAM_COLUMN))
        assertTrue(usesCaller(direct, TYPE_QUERY_DTO))
        val copy = """<bind name="copy" value="value"/>"""
        val fixed = """<bind name="fixed" value="'fixed'"/>"""
        val token = raw("fixed")
        val copied = raw("copy")
        assertFalse(usesCaller("$copy SELECT $copied"))
        assertFalse(usesCaller("SELECT $fixed$token"))
        assertFalse(usesCaller("$fixed<!-- $token -->$copy SELECT $copied"))
        assertTrue(usesCaller("SELECT $fixed$token $copy, $copied"))
    }

    fun testValueParamAliasAndBindShadowingAndCallerDerivedBindRawApproval() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)

        // 1. Explicit @Param("value") + bound-only @Param("id") must NOT require raw approval on id
        val valueAliasSource = xmlSource(
            body = """<select id="find">SELECT * FROM ${raw(PARAM_VALUE)} WHERE id = #{id}</select>""",
            parameters = listOf(
                parameter(0, PARAM_VALUE, JAVA_STRING, PARAM_VALUE),
                parameter(1, "id", JAVA_LONG, "id"),
            ),
        )
        val valueAliasContract = MyBatisInvocationContractFactory.build(valueAliasSource)
        val valueAliasEnv = environment(
            valueAliasContract,
            listOf(
                valueAliasContract.requirements[0].id to InputValue.Text("orders"),
                valueAliasContract.requirements[1].id to InputValue.IntegerValue(BigInteger.TEN),
            ),
        )
        val valueAliasPrepared = prepareXml(valueAliasSource, valueAliasContract, valueAliasEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT * FROM orders WHERE id = ?", normalize(valueAliasPrepared.sqlWithPlaceholders))
        assertEquals(1, valueAliasPrepared.rawInterpolations.size)

        // 2. Constant <bind name="userId" value="'1'"/> shadowing @Param("userId") succeeds with RUNTIME_OBSERVED raw record
        val constantShadowSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="$PARAM_USER_ID" value="'1'"/>
                    SELECT ${raw(PARAM_USER_ID)}
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_USER_ID, JAVA_LONG, PARAM_USER_ID)),
        )
        val constantShadowContract = MyBatisInvocationContractFactory.build(constantShadowSource)
        val constantShadowEnv = environment(
            constantShadowContract,
            listOf(constantShadowContract.requirements.single().id to InputValue.IntegerValue(BigInteger.ONE)),
        )
        val constantShadowPrepared = prepareXml(constantShadowSource, constantShadowContract, constantShadowEnv, pgTarget.effectiveDatabaseId)
        assertEquals(SQL_SELECT_ONE, normalize(constantShadowPrepared.sqlWithPlaceholders))
        assertEquals(1, constantShadowPrepared.rawInterpolations.size)
        assertEquals(ExecutionInputOrigin.RUNTIME_OBSERVED, constantShadowPrepared.rawInterpolations.single().origin)

        // 3. Caller-derived <bind name="col" value="userId"/> used in ${col} without raw approval on userId MUST fail closed
        val derivedBindSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="col" value="$PARAM_USER_ID"/>
                    SELECT ${raw("col")}
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_USER_ID, JAVA_LONG, PARAM_USER_ID)),
        )
        val derivedBindContract = withoutRawApproval(MyBatisInvocationContractFactory.build(derivedBindSource))
        val derivedBindEnv = environment(
            derivedBindContract,
            listOf(derivedBindContract.requirements.single().id to InputValue.IntegerValue(BigInteger.ONE)),
        )
        val derivedReq = (
            MyBatisPreparationRequest.create(derivedBindSource, derivedBindContract, derivedBindEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val derivedResult = XmlMapperPreparationEngine.prepare(derivedReq)
        assertTrue("Expected caller-derived bind raw interpolation without approval to fail, got $derivedResult", derivedResult is PreparationResult.Failed)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (derivedResult as PreparationResult.Failed).failure.kind)

        // 4. Conditional constant <bind> in foreach iteration 0 must NOT mask caller-derived item raw interpolation in iteration 1
        val foreachShadowSource = xmlSource(
            body = """
                <select id="find">
                    SELECT
                    <foreach collection="rows" item="col" index="i" separator=",">
                        <if test="i == 0"><bind name="col" value="'1'"/></if>
                        ${raw("col")}
                    </foreach>
                </select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, "rows", TYPE_STRING_LIST, "rows"),
                parameter(1, "col", JAVA_STRING, "col"),
            ),
        )
        val shadowContract = MyBatisInvocationContractFactory.build(foreachShadowSource)
        assertTrue(shadowContract.requirements.first().usesRawInterpolation)
        assertFalse(shadowContract.requirements.last().usesRawInterpolation)
        val foreachShadowContract = withoutRawApproval(shadowContract)
        val foreachShadowEnv = environment(
            foreachShadowContract,
            listOf(
                foreachShadowContract.requirements[0].id to InputValue.ListValue(
                    listOf(InputValue.Text("a"), InputValue.Text("b")),
                ),
                foreachShadowContract.requirements[1].id to InputValue.Text("ignored"),
            ),
        )
        val foreachShadowReq = (
            MyBatisPreparationRequest.create(
                foreachShadowSource,
                foreachShadowContract,
                foreachShadowEnv,
                pgTarget.effectiveDatabaseId,
            ) as PreparationRequestResult.Ready
            ).request
        val foreachShadowResult = XmlMapperPreparationEngine.prepare(foreachShadowReq)
        assertTrue(
            "Expected iteration 1 raw interpolation of unapproved 'rows' to fail closed, got $foreachShadowResult",
            foreachShadowResult is PreparationResult.Failed,
        )
        assertEquals(
            PreparationFailureKind.UNSUPPORTED_SEMANTIC,
            (foreachShadowResult as PreparationResult.Failed).failure.kind,
        )
    }

    fun testH2DistinguishesJdbcTemporalSettersFromJavaTimeBindings() {
        val h2 = target(ConventionalMyBatisDatabaseIds.H2, SqlDialect.H2)
        val validator = DatabaseToolsSqlLexicalContextValidator(project)
        val date = LocalDate.of(2026, 1, 1)
        val time = LocalTime.of(12, 34, 56)
        val values = listOf(
            InputValue.DateValue(date),
            InputValue.TimeValue(time),
            InputValue.DateTimeValue(date.atTime(time)),
        )
        fun materialize(types: List<String>): PreparedPlanSqlMaterializationResult {
            val source = xmlSource(
                body = """<select id="find">SELECT #{d}, #{t}, #{ts}</select>""",
                parameters = listOf("d", "t", "ts").mapIndexed { index, name -> parameter(index, name, types[index], name) },
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val inputs = contract.requirements.mapIndexed { index, requirement -> requirement.id to values[index] }
            val prepared = prepareXml(source, contract, environment(contract, inputs), h2.effectiveDatabaseId)
            return NativeExecutionPlanMaterializer.materialize(freeze(prepared, h2), validator)
        }
        val local = listOf("java.time.LocalDate", "java.time.LocalTime", "java.time.LocalDateTime")
        val result = materialize(local) as PreparedPlanSqlMaterializationResult.Ready
        assertEquals("SELECT DATE '2026-01-01', TIME '12:34:56', TIMESTAMP '2026-01-01 12:34:56'", normalize(result.artifact.executionSql))
        listOf("java.sql.Date", "java.sql.Time", "java.sql.Timestamp").forEachIndexed { index, jdbc ->
            val types = local.toMutableList().also { it[index] = jdbc }
            val refused = materialize(types) as PreparedPlanSqlMaterializationResult.Failed
            assertEquals(jdbc, PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED, refused.failure.kind)
        }
    }

    fun testSqlDateAndUtilDateRangeValidationAndInstantPreservation() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val validator = DatabaseToolsSqlLexicalContextValidator(project)

        // Negative year java.sql.Date (-0001-01-01) fails closed with typed out-of-range failure
        val sqlDateSource = xmlSource(
            body = """<select id="find">SELECT #{d}</select>""",
            parameters = listOf(parameter(0, "d", "java.sql.Date", "d")),
        )
        val sqlDateContract = MyBatisInvocationContractFactory.build(sqlDateSource)
        val badSqlDateEnv = environment(
            sqlDateContract,
            listOf(sqlDateContract.requirements.single().id to InputValue.DateValue(LocalDate.of(-1, 1, 1))),
        )
        val badSqlDateReq = (
            MyBatisPreparationRequest.create(sqlDateSource, sqlDateContract, badSqlDateEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val badSqlDateRes = XmlMapperPreparationEngine.prepare(badSqlDateReq)
        assertTrue(badSqlDateRes is PreparationResult.Failed)
        assertEquals("java-parameter-value-out-of-range", (badSqlDateRes as PreparationResult.Failed).failure.code)

        // Extreme java.util.Date instant fails closed with typed out-of-range failure (no thrown exception)
        val utilDateSource = xmlSource(
            body = """<select id="find">SELECT #{createdAt}</select>""",
            parameters = listOf(parameter(0, "createdAt", "java.util.Date", "createdAt")),
        )
        val utilDateContract = MyBatisInvocationContractFactory.build(utilDateSource)
        val overflowDateEnv = environment(
            utilDateContract,
            listOf(utilDateContract.requirements.single().id to InputValue.InstantValue(Instant.parse("+999999999-12-31T23:59:59Z"))),
        )
        val overflowDateReq = (
            MyBatisPreparationRequest.create(utilDateSource, utilDateContract, overflowDateEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val overflowDateRes = XmlMapperPreparationEngine.prepare(overflowDateReq)
        assertTrue(overflowDateRes is PreparationResult.Failed)
        assertEquals("java-parameter-value-out-of-range", (overflowDateRes as PreparationResult.Failed).failure.code)

        // Preserve the instant through preparation. A zoned literal would change a timestamp cast.
        val instant = Instant.parse("2026-11-18T03:00:17Z")
        val validDateEnv = environment(
            utilDateContract,
            listOf(utilDateContract.requirements.single().id to InputValue.InstantValue(instant)),
        )
        val validDatePrepared = prepareXml(utilDateSource, utilDateContract, validDateEnv, pgTarget.effectiveDatabaseId)
        assertEquals(InputValue.InstantValue(instant), validDatePrepared.orderedBindings.single().value)
        val pgDate = NativeExecutionPlanMaterializer.materialize(freeze(validDatePrepared, pgTarget), validator)
            as PreparedPlanSqlMaterializationResult.Failed
        assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED, pgDate.failure.kind)

        val h2 = target(ConventionalMyBatisDatabaseIds.H2, SqlDialect.H2)
        val h2Date = prepareXml(utilDateSource, utilDateContract, validDateEnv, h2.effectiveDatabaseId)
        val rejected = NativeExecutionPlanMaterializer.materialize(freeze(h2Date, h2), validator)
            as PreparedPlanSqlMaterializationResult.Failed
        assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_VALUE_UNSUPPORTED, rejected.failure.kind)
    }

    fun testEnumNameWithExplicitVarcharMatchesImplicitBinding() {
        val status = JavaMethodParameterMetadata(
            0, PARAM_STATUS, JavaTypeIdentity(TYPE_CUSTOM_STATUS_ENUM), PARAM_STATUS,
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = true),
        )
        val pg = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val source = xmlSource(
            body = """<select id="find"><bind name="x" value="status"/>SELECT #{x}, #{x,jdbcType=VARCHAR}</select>""",
            parameters = listOf(status),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, listOf(contract.requirements.single().id to InputValue.Text(ENUM_ZEBRA)))
        val bound = prepareXml(source, contract, env, pg.effectiveDatabaseId)
        val (implicit, explicit) = bound.orderedBindings
        assertEquals(InputValue.Text(ENUM_ZEBRA), explicit.value)
        assertEquals(implicit.metadata.mappingJavaTypeIdentity, explicit.metadata.mappingJavaTypeIdentity)
        assertEquals(implicit.metadata.typeHandlerIdentity, explicit.metadata.typeHandlerIdentity)
        assertEquals(java.sql.JDBCType.VARCHAR.name, explicit.metadata.jdbcTypeIdentity)
        val result = NativeExecutionPlanMaterializer.materialize(freeze(bound, pg), DatabaseToolsSqlLexicalContextValidator(project))
        val artifact = (result as PreparedPlanSqlMaterializationResult.Ready).artifact
        val literal = "CAST(E'$ENUM_ZEBRA' AS varchar)"
        assertEquals("SELECT $literal, $literal", normalize(artifact.executionSql))

        // Stock EnumTypeHandler calls setObject(..., Types.CHAR) for jdbcType=CHAR (BPCHAR on PostgreSQL),
        // so both CHAR bind aliases and direct enum CHAR bindings must fail closed rather than emitting varchar.
        val charAliasSource = xmlSource(
            body = """<select id="find"><bind name="x" value="status"/>SELECT #{x,jdbcType=CHAR}</select>""",
            parameters = listOf(status),
        )
        val charAliasContract = MyBatisInvocationContractFactory.build(charAliasSource)
        val charAliasEnv = environment(charAliasContract, listOf(charAliasContract.requirements.single().id to InputValue.Text(ENUM_ZEBRA)))
        val charAliasBound = prepareXml(charAliasSource, charAliasContract, charAliasEnv, pg.effectiveDatabaseId)
        val charAliasResult = NativeExecutionPlanMaterializer.materialize(
            freeze(charAliasBound, pg),
            DatabaseToolsSqlLexicalContextValidator(project),
        ) as PreparedPlanSqlMaterializationResult.Failed
        assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED, charAliasResult.failure.kind)

        val directCharSource = xmlSource(
            body = """<select id="find">SELECT #{status,jdbcType=CHAR}</select>""",
            parameters = listOf(status),
        )
        val directCharContract = MyBatisInvocationContractFactory.build(directCharSource)
        val directCharEnv = environment(directCharContract, listOf(directCharContract.requirements.single().id to InputValue.Text(ENUM_ZEBRA)))
        val directCharBound = prepareXml(directCharSource, directCharContract, directCharEnv, pg.effectiveDatabaseId)
        val directCharResult = NativeExecutionPlanMaterializer.materialize(
            freeze(directCharBound, pg),
            DatabaseToolsSqlLexicalContextValidator(project),
        ) as PreparedPlanSqlMaterializationResult.Failed
        assertEquals(PreparedPlanSqlMaterializationFailureKind.BINDING_METADATA_UNSUPPORTED, directCharResult.failure.kind)

        val stringCharParam = JavaMethodParameterMetadata(0, "label", JavaTypeIdentity(String::class.java.name), "label")
        val stringCharSource = xmlSource(
            body = """<select id="find">SELECT #{label,jdbcType=CHAR}</select>""",
            parameters = listOf(stringCharParam),
        )
        val stringCharContract = MyBatisInvocationContractFactory.build(stringCharSource)
        val stringCharEnv = environment(stringCharContract, listOf(stringCharContract.requirements.single().id to InputValue.Text(ENUM_ZEBRA)))
        val stringCharBound = prepareXml(stringCharSource, stringCharContract, stringCharEnv, pg.effectiveDatabaseId)
        val stringCharResult = NativeExecutionPlanMaterializer.materialize(
            freeze(stringCharBound, pg),
            DatabaseToolsSqlLexicalContextValidator(project),
        ) as PreparedPlanSqlMaterializationResult.Ready
        assertEquals("SELECT $literal", normalize(stringCharResult.artifact.executionSql))
    }

    fun testEnumWithCustomToStringIsRefusedInRawInterpolationButAllowedInBoundPlaceholder() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val customEnumParam = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity(TYPE_CUSTOM_STATUS_ENUM),
            myBatisParamAlias = PARAM_STATUS,
            enumMetadata = JavaEnumMetadata(listOf("OPEN", ENUM_CLOSED), overridesToString = true),
        )

        // Bound #{status} remains supported (MyBatis EnumTypeHandler uses Enum.name())
        val boundSource = xmlSource(
            body = """<select id="find">SELECT #{status}</select>""",
            parameters = listOf(customEnumParam),
        )
        val boundContract = MyBatisInvocationContractFactory.build(boundSource)
        val boundEnv = environment(boundContract, listOf(boundContract.requirements.single().id to InputValue.Text("OPEN")))
        val boundPrepared = prepareXml(boundSource, boundContract, boundEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT ?", normalize(boundPrepared.sqlWithPlaceholders))
        val materialized = NativeExecutionPlanMaterializer.materialize(
            freeze(boundPrepared, pgTarget),
            DatabaseToolsSqlLexicalContextValidator(project),
        )
        assertTrue("Expected bound enum materialization, got $materialized", materialized is PreparedPlanSqlMaterializationResult.Ready)
        val sql = (materialized as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql
        assertEquals("SELECT CAST(E'OPEN' AS varchar)", normalize(sql))

        // Raw ${status} must fail closed because custom toString() cannot be preserved without loading app enum
        val rawSource = xmlSource(
            body = """<select id="find">SELECT ${raw(PARAM_STATUS)}</select>""",
            parameters = listOf(customEnumParam),
        )
        val rawContract = MyBatisInvocationContractFactory.build(rawSource)
        val rawEnv = environment(rawContract, listOf(rawContract.requirements.single().id to InputValue.Text("OPEN")))
        val rawReq = (
            MyBatisPreparationRequest.create(rawSource, rawContract, rawEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val rawRes = XmlMapperPreparationEngine.prepare(rawReq)
        assertTrue(rawRes is PreparationResult.Failed)
        assertEquals(CODE_ENUM_RAW_TO_STRING, (rawRes as PreparationResult.Failed).failure.code)

        // Boolean raw expression referencing a single unannotated custom-toString() enum does NOT stringify
        // the enum and must remain supported (still requiring explicit raw interpolation approval)
        val unannotatedCustomEnum = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity(TYPE_CUSTOM_STATUS_ENUM),
            myBatisParamAlias = null,
            enumMetadata = JavaEnumMetadata(listOf("OPEN", ENUM_CLOSED), overridesToString = true),
        )
        val boolRawSource = xmlSource(
            body = """<select id="find">SELECT ${raw("_parameter != null")}</select>""",
            parameters = listOf(unannotatedCustomEnum),
        )
        val boolRawContract = MyBatisInvocationContractFactory.build(boolRawSource)
        val boolRawEnv = environment(
            boolRawContract,
            listOf(boolRawContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val boolRawPrepared = prepareXml(boolRawSource, boolRawContract, boolRawEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT true", normalize(boolRawPrepared.sqlWithPlaceholders))
        assertTrue(boolRawPrepared.rawInterpolations.isNotEmpty())

        // Direct ${_parameter} on the same unannotated custom-toString() enum still fails closed
        val directRawSource = xmlSource(
            body = """<select id="find">SELECT ${raw("_parameter")}</select>""",
            parameters = listOf(unannotatedCustomEnum),
        )
        val directRawContract = MyBatisInvocationContractFactory.build(directRawSource)
        val directRawEnv = environment(
            directRawContract,
            listOf(directRawContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val directRawReq = (
            MyBatisPreparationRequest.create(directRawSource, directRawContract, directRawEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val directRawRes = XmlMapperPreparationEngine.prepare(directRawReq)
        assertTrue(directRawRes is PreparationResult.Failed)
        assertEquals(CODE_ENUM_RAW_TO_STRING, (directRawRes as PreparationResult.Failed).failure.code)

        // Enum-to-String equality in raw interpolation (${_parameter == 'OPEN'}) fails closed in
        // stock MyBatis 3.6.0 OGNL (IllegalArgumentException: invalid comparison) and must fail
        // closed identically inside the sandbox rather than comparing two strings.
        val enumStringEqRawSource = xmlSource(
            body = """<select id="find">SELECT ${raw("_parameter == 'OPEN'")}</select>""",
            parameters = listOf(unannotatedCustomEnum),
        )
        val enumStringEqRawContract = MyBatisInvocationContractFactory.build(enumStringEqRawSource)
        val enumStringEqRawEnv = environment(
            enumStringEqRawContract,
            listOf(enumStringEqRawContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val enumStringEqRawReq = (
            MyBatisPreparationRequest.create(
                enumStringEqRawSource,
                enumStringEqRawContract,
                enumStringEqRawEnv,
                pgTarget.effectiveDatabaseId,
            ) as PreparationRequestResult.Ready
            ).request
        val enumStringEqRawRes = XmlMapperPreparationEngine.prepare(enumStringEqRawReq)
        assertTrue("Expected enum-to-string raw equality to fail closed, got $enumStringEqRawRes", enumStringEqRawRes is PreparationResult.Failed)
        assertEquals(PreparationFailureKind.OGNL, (enumStringEqRawRes as PreparationResult.Failed).failure.kind)

        // Non-raw OGNL string coercion ('prefix_' + status / collection / map / _parameter) on a
        // custom-toString() enum must fail closed because enum-name transport diverges from toString()
        listOf(
            """<select id="find"><bind name="label" value="'prefix_' + status"/>SELECT 1 <if test="label == 'prefix_orders_open'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="s" value="$PARAM_STATUS"/><bind name="label" value="'prefix_' + s"/>SELECT 1 <if test="label == 'prefix_orders_open'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="m" value="#{'k': status}"/><bind name="label" value="'prefix_' + m.k"/>SELECT 1 <if test="label == 'prefix_orders_open'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="statuses" value="{status}"/><bind name="label" value="'prefix_' + statuses"/>SELECT 1 <if test="label == 'prefix_[orders_open]'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="m" value="#{'k': status}"/><bind name="label" value="'prefix_' + m"/>SELECT 1 <if test="label == 'prefix_{k=orders_open}'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="label" value="'prefix_' + _parameter"/>SELECT 1 <if test="label == 'prefix_{status=orders_open}'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <foreach collection="{status}" item="s"><bind name="label" value="'prefix_' + s"/><if test="label == 'prefix_orders_open'">WHERE 1 = 1</if></foreach></select>""",
        ).forEach { body ->
            val src = xmlSource(body = body, parameters = listOf(customEnumParam))
            val contract = MyBatisInvocationContractFactory.build(src)
            val env = environment(contract, listOf(contract.requirements.single().id to InputValue.Text("OPEN")))
            val req = (
                MyBatisPreparationRequest.create(src, contract, env, pgTarget.effectiveDatabaseId)
                    as PreparationRequestResult.Ready
                ).request
            val res = XmlMapperPreparationEngine.prepare(req)
            assertTrue("Expected custom-toString enum coercion to fail closed for $body, got $res", res is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (res as PreparationResult.Failed).failure.kind)
            assertEquals("mybatis-enum-string-coercion-unsupported", res.failure.code)
        }

        // Default-toString() enum string concatenation (direct and inside collections) remains supported
        val defaultEnumParam = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity("com.acme.DefaultStatus"),
            myBatisParamAlias = PARAM_STATUS,
            enumMetadata = JavaEnumMetadata(listOf("OPEN", ENUM_CLOSED), overridesToString = false),
        )
        val defaultConcatSrc = xmlSource(
            body = """<select id="find"><bind name="label" value="'prefix_' + status"/><bind name="statuses" value="{status}"/><bind name="listLabel" value="'prefix_' + statuses"/>SELECT 1 <if test="label == 'prefix_OPEN' and listLabel == 'prefix_[OPEN]'">WHERE status = #{status}</if></select>""",
            parameters = listOf(defaultEnumParam),
        )
        val defaultConcatContract = MyBatisInvocationContractFactory.build(defaultConcatSrc)
        val defaultConcatEnv = environment(
            defaultConcatContract,
            listOf(defaultConcatContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val defaultConcatPrepared = prepareXml(defaultConcatSrc, defaultConcatContract, defaultConcatEnv, pgTarget.effectiveDatabaseId)
        assertEquals(SQL_SELECT_STATUS_WHERE, normalize(defaultConcatPrepared.sqlWithPlaceholders))
    }

    fun testEnumRelationalComparisonsFailClosedWhileEqualityAndUnrelatedComparisonsSucceed() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)
        val leftEnum = JavaMethodParameterMetadata(
            index = 0,
            sourceName = "left",
            typeIdentity = JavaTypeIdentity(TYPE_STATUS_ENUM),
            myBatisParamAlias = "left",
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        val rightEnum = JavaMethodParameterMetadata(
            index = 1,
            sourceName = PARAM_RIGHT,
            typeIdentity = JavaTypeIdentity(TYPE_STATUS_ENUM),
            myBatisParamAlias = PARAM_RIGHT,
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        val limitParam = parameter(2, PARAM_LIMIT, "java.lang.Integer", PARAM_LIMIT)

        // Relational comparisons involving enum operands (direct, keyword, _parameter, param-map alias,
        // included SQL fragment, foreach over param-map, or before/conditional/trim-scoped shadowing) must fail closed
        listOf(
            """<select id="find">SELECT 1 <if test="left > right">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left &lt;= 'ZEBRA'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left gt right">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="_parameter.left >= _parameter.right">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="s" value="left"/>SELECT 1 <if test="s > right">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="args" value="_parameter"/>SELECT 1 <if test="args.left > args.right">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="args" value="_parameter"/>SELECT 1 <if test="args['left'] > args['right']">WHERE 1 = 1</if></select>""",
            """<sql id="cmp"><if test="a > b">WHERE 1 = 1</if></sql>
               <select id="find"><bind name="a" value="left"/><bind name="b" value="$PARAM_RIGHT"/>SELECT 1 <include refid="cmp"/></select>""",
            """<sql id="bindA"><bind name="a" value="left"/></sql>
               <select id="find"><include refid="bindA"/>SELECT 1 <if test="a > right">WHERE 1 = 1</if></select>""",
            """<sql id="bindProp"><bind name="${raw("a")}" value="left"/><bind name="${raw("b")}" value="$PARAM_RIGHT"/></sql>
               <select id="find"><include refid="bindProp"><property name="a" value="x"/><property name="b" value="y"/></include>SELECT 1 <if test="x &gt; y">WHERE 1 = 1</if></select>""",
            """<sql id="foreachProp"><foreach collection="{left}" item="${raw("itemVar")}"><if test="x &gt; right">AND 1 = 1</if></foreach></sql>
               <select id="find">SELECT 1 <include refid="foreachProp"><property name="itemVar" value="x"/></include></select>""",
            """<select id="find">SELECT 1 <if test="left > 'ALPHA'">WHERE 1 = 1</if><bind name="left" value="'ZEBRA'"/></select>""",
            """<select id="find"><if test="limit > 5"><bind name="left" value="'ZEBRA'"/></if>SELECT 1 <if test="left > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find"><trim><bind name="left" value="'ZEBRA'"/></trim>SELECT 1 <if test="left > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <foreach collection="_parameter" item="entry"><if test="entry > right">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="args" value="_parameter"/>SELECT 1 <foreach collection="args" item="entry"><if test="entry > right">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="statuses" value="{left, right}"/>SELECT 1 <foreach collection="statuses" item="a"><foreach collection="statuses" item="b"><if test="a > b">AND 1 = 1</if></foreach></foreach></select>""",
            """<select id="find"><bind name="statuses" value="{left, right}"/><bind name="aliasStatuses" value="statuses"/>SELECT 1 <foreach collection="aliasStatuses" item="a"><if test="a > 'ALPHA'">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="statuses" value="{left, right}"/>SELECT 1 <if test="statuses[0] > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="statuses" value="{left, right}"/>SELECT 1 <if test="statuses[0] > statuses[1]">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="statuses" value="{left, right}"/>SELECT 1 <if test="statuses[0] > right">WHERE 1 = 1</if></select>""",
            """<select id="find"><if test="limit > 5"><bind name="statuses" value="{left, right}"/></if>SELECT 1 <foreach collection="statuses" item="a"><if test="a > 'ALPHA'">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="statuses" value="#{'first': left, 'second': right}"/>SELECT 1 <if test="statuses.first > statuses.second">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="m" value="#{'length': left}"/><bind name="n" value="#{'length': right}"/>SELECT 1 <if test="m.length &lt; n.length">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="statuses" value="#{'size': left}"/>SELECT 1 <if test="statuses['size'] > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="nested" value="#{'inner': #{'x': left}}"/>SELECT 1 <if test="nested.inner.x > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="statuses" value="#{'first': left, 'second': right}"/>SELECT 1 <foreach collection="statuses.values" item="v"><if test="v > 'ALPHA'">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="matrix" value="{{left, right}}"/>SELECT 1 <foreach collection="matrix" item="row"><foreach collection="row" item="cell"><if test="cell > 'ALPHA'">AND 1 = 1</if></foreach></foreach></select>""",
            """<select id="find">SELECT 1 <if test="(left || right) > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="['left'] > ['right']">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="['_parameter'].left > 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="args" value="_parameter"/>SELECT 1 <if test="['args']['left'] > 'ALPHA'">WHERE 1 = 1</if></select>""",
        ).forEach { body ->
            val src = xmlSource(body = body, parameters = listOf(leftEnum, rightEnum, limitParam))
            val contract = MyBatisInvocationContractFactory.build(src)
            val env = environment(
                contract,
                listOf(
                    contract.requirements[0].id to InputValue.Text(ENUM_ALPHA),
                    contract.requirements[1].id to InputValue.Text(ENUM_ZEBRA),
                    contract.requirements[2].id to InputValue.IntegerValue(BigInteger.TEN),
                ),
            )
            val req = (MyBatisPreparationRequest.create(src, contract, env, pgTarget.effectiveDatabaseId) as PreparationRequestResult.Ready).request
            val res = XmlMapperPreparationEngine.prepare(req)
            assertTrue("Expected enum relational comparison to fail closed for $body, got $res", res is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (res as PreparationResult.Failed).failure.kind)
            assertEquals(CODE_ENUM_RELATIONAL, res.failure.code)
        }

        // Maps with enum-tainted keys must fail closed at ASTMap construction because enum-to-string
        // transport alters key equality (e.g. byStatus['ZEBRA'] lookup, key collision, foreach index ordering)
        listOf(
            """<select id="find">SELECT 1 <foreach collection="#{left: 1}" index="a" item="v1"><foreach collection="#{right: 1}" index="b" item="v2"><if test="a > b">AND 1 = 1</if></foreach></foreach></select>""",
            """<select id="find"><bind name="byStatus" value="#{left: 1}"/>SELECT 1 <foreach collection="byStatus" index="a" item="v"><if test="a > 'ALPHA'">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="byStatus" value="#{left: 1}"/>SELECT 1 <foreach collection="byStatus.keySet" item="k"><if test="k > 'ALPHA'">AND 1 = 1</if></foreach></select>""",
            """<select id="find"><bind name="nestedMaps" value="{#{left: 1}}"/>SELECT 1 <foreach collection="nestedMaps" index="i" item="m"><foreach collection="m" index="k" item="v"><if test="k > 'ALPHA'">AND 1 = 1</if></foreach></foreach></select>""",
            """<select id="find"><bind name="byStatus" value="#{right: 2}"/>SELECT 1 <if test="byStatus['ZEBRA'] > 1">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="byStatus" value="#{['right']: 2}"/>SELECT 1 <if test="byStatus['ZEBRA'] > 1">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="args" value="_parameter"/><bind name="byStatus" value="#{['args']['right']: 2}"/>SELECT 1 <if test="byStatus['ZEBRA'] > 1">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="byStatus" value="#{left: 1, 'ALPHA': 2}"/>SELECT 1 <if test="byStatus.size == 2">WHERE 1 = 1</if></select>""",
        ).forEach { body ->
            val src = xmlSource(body = body, parameters = listOf(leftEnum, rightEnum, limitParam))
            val contract = MyBatisInvocationContractFactory.build(src)
            val env = environment(
                contract,
                listOf(
                    contract.requirements[0].id to InputValue.Text(ENUM_ALPHA),
                    contract.requirements[1].id to InputValue.Text(ENUM_ZEBRA),
                    contract.requirements[2].id to InputValue.IntegerValue(BigInteger.TEN),
                ),
            )
            val req = (MyBatisPreparationRequest.create(src, contract, env, pgTarget.effectiveDatabaseId) as PreparationRequestResult.Ready).request
            val res = XmlMapperPreparationEngine.prepare(req)
            assertTrue("Expected enum-keyed map to fail closed for $body, got $res", res is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (res as PreparationResult.Failed).failure.kind)
            assertEquals("mybatis-enum-map-key-unsupported", res.failure.code)
        }

        // Unconditional non-enum <bind> shadowing (scalar and collection), non-enum param-map property
        // lookups, collection metadata (.size), list integer indexes, and string-keyed maps remain allowed
        val shadowedSrc = xmlSource(
            body = """
                <select id="find">
                    <bind name="left" value="'ZEBRA'"/>
                    <bind name="args" value="_parameter"/>
                    <bind name="enumMap" value="#{'first': right}"/>
                    <bind name="scoreByName" value="#{'ZEBRA': 2}"/>
                    <bind name="enumList" value="{right}"/>
                    <bind name="statuses" value="{right}"/>
                    <bind name="statuses" value="{'ZEBRA', 'ALPHA'}"/>
                    SELECT 1
                    <if test="left > 'ALPHA' and ['left'] > 'ALPHA' and ['args']['limit'] > 5 and ['enumMap'].size > 0 and scoreByName['ZEBRA'] > 1">
                        <foreach collection="enumList" index="idx" item="unused">
                            <if test="idx >= 0">
                                <foreach collection="scoreByName" index="label" item="cnt">
                                    <if test="label > 'ALPHA' and cnt > 1">
                                        <foreach collection="statuses" item="s">
                                            <if test="s > 'BETA'">WHERE status = #{right}</if>
                                        </foreach>
                                    </if>
                                </foreach>
                            </if>
                        </foreach>
                    </if>
                </select>
            """.trimIndent(),
            parameters = listOf(leftEnum, rightEnum, limitParam),
        )
        val shadowedContract = MyBatisInvocationContractFactory.build(shadowedSrc)
        val shadowedEnv = environment(
            shadowedContract,
            listOf(
                shadowedContract.requirements[0].id to InputValue.Text(ENUM_ALPHA),
                shadowedContract.requirements[1].id to InputValue.Text(ENUM_ZEBRA),
                shadowedContract.requirements[2].id to InputValue.IntegerValue(BigInteger.TEN),
            ),
        )
        val shadowedPrepared = prepareXml(shadowedSrc, shadowedContract, shadowedEnv, pgTarget.effectiveDatabaseId)
        assertEquals(SQL_SELECT_STATUS_WHERE, normalize(shadowedPrepared.sqlWithPlaceholders))

        // Single direct (unannotated) enum parameter relational comparison must also fail closed
        val singleEnum = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity(TYPE_STATUS_ENUM),
            myBatisParamAlias = null,
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        val singleRelSrc = xmlSource(
            body = """<select id="find">SELECT 1 <if test="_parameter > 'ALPHA'">WHERE 1 = 1</if></select>""",
            parameters = listOf(singleEnum),
        )
        val singleRelContract = MyBatisInvocationContractFactory.build(singleRelSrc)
        val singleRelEnv = environment(singleRelContract, listOf(singleRelContract.requirements.single().id to InputValue.Text(ENUM_ZEBRA)))
        val singleRelReq = (MyBatisPreparationRequest.create(singleRelSrc, singleRelContract, singleRelEnv, pgTarget.effectiveDatabaseId) as PreparationRequestResult.Ready).request
        val singleRelRes = XmlMapperPreparationEngine.prepare(singleRelReq)
        assertTrue(singleRelRes is PreparationResult.Failed)
        assertEquals(CODE_ENUM_RELATIONAL, (singleRelRes as PreparationResult.Failed).failure.code)

        // Same-type enum equality (== / !=), null checks, explicit .name string comparison, and
        // unrelated relational comparisons remain supported
        val eqSrc = xmlSource(
            body = """<select id="find">SELECT 1 <if test="left != null and left.name == 'ALPHA' and left != right and limit > 5">WHERE status = #{left}</if></select>""",
            parameters = listOf(leftEnum, rightEnum, limitParam),
        )
        val eqContract = MyBatisInvocationContractFactory.build(eqSrc)
        val eqEnv = environment(
            eqContract,
            listOf(
                eqContract.requirements[0].id to InputValue.Text(ENUM_ALPHA),
                eqContract.requirements[1].id to InputValue.Text(ENUM_ZEBRA),
                eqContract.requirements[2].id to InputValue.IntegerValue(BigInteger.TEN),
            ),
        )
        val eqPrepared = prepareXml(eqSrc, eqContract, eqEnv, pgTarget.effectiveDatabaseId)
        assertEquals(SQL_SELECT_STATUS_WHERE, normalize(eqPrepared.sqlWithPlaceholders))

        // Cross-enum-type equality (Status.ALPHA == OtherStatus.ALPHA) and enum-to-String equality
        // (Status.ALPHA == 'ALPHA') throw IllegalArgumentException in stock MyBatis 3.6.0 OGNL and
        // must fail closed identically in the sandbox instead of collapsing to equal strings
        val otherEnum = JavaMethodParameterMetadata(
            index = 1,
            sourceName = PARAM_OTHER,
            typeIdentity = JavaTypeIdentity("com.acme.OtherStatus"),
            myBatisParamAlias = PARAM_OTHER,
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        listOf(
            """<select id="find">SELECT 1 <if test="left == $PARAM_OTHER">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left != $PARAM_OTHER">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left == 'ALPHA'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left != 'ALPHA'">WHERE 1 = 1</if></select>""",
        ).forEach { body ->
            val badEqSrc = xmlSource(body = body, parameters = listOf(leftEnum, otherEnum))
            val badEqContract = MyBatisInvocationContractFactory.build(badEqSrc)
            val badEqEnv = environment(
                badEqContract,
                listOf(
                    badEqContract.requirements[0].id to InputValue.Text(ENUM_ALPHA),
                    badEqContract.requirements[1].id to InputValue.Text(ENUM_ALPHA),
                ),
            )
            val badEqReq = (
                MyBatisPreparationRequest.create(badEqSrc, badEqContract, badEqEnv, pgTarget.effectiveDatabaseId)
                    as PreparationRequestResult.Ready
                ).request
            val badEqRes = XmlMapperPreparationEngine.prepare(badEqReq)
            assertTrue("Expected incompatible enum comparison to fail closed for $body, got $badEqRes", badEqRes is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.OGNL, (badEqRes as PreparationResult.Failed).failure.kind)
        }

        // Application-defined enum getters (getName()/isName() or getOrdinal()/isOrdinal()) shadow
        // Enum.name()/ordinal() in stock OGNL, so .name/.ordinal property access must fail closed
        // while ordinary same-type equality, null checks, and bound #{...} placeholders still work.
        val customGetterEnum = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity("com.acme.CustomGetterStatus"),
            myBatisParamAlias = PARAM_STATUS,
            enumMetadata = JavaEnumMetadata(
                listOf("OPEN", ENUM_CLOSED),
                overridesToString = false,
                declaredProperties = setOf("name", "ordinal"),
            ),
        )
        listOf(
            """<select id="find">SELECT 1 <if test="status.name == 'Active'">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="status.ordinal == 99">WHERE 1 = 1</if></select>""",
        ).forEach { body ->
            val getterSrc = xmlSource(body = body, parameters = listOf(customGetterEnum))
            val getterContract = MyBatisInvocationContractFactory.build(getterSrc)
            val getterEnv = environment(
                getterContract,
                listOf(getterContract.requirements.single().id to InputValue.Text("OPEN")),
            )
            val getterReq = (
                MyBatisPreparationRequest.create(getterSrc, getterContract, getterEnv, pgTarget.effectiveDatabaseId)
                    as PreparationRequestResult.Ready
                ).request
            val getterRes = XmlMapperPreparationEngine.prepare(getterReq)
            assertTrue("Expected custom enum getter property access to fail closed for $body, got $getterRes", getterRes is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (getterRes as PreparationResult.Failed).failure.kind)
            assertEquals("mybatis-ognl-runtime-capability-unsupported", getterRes.failure.code)
        }

        val customGetterBoundSrc = xmlSource(
            body = """<select id="find">SELECT 1 <if test="status != null">WHERE status = #{status}</if></select>""",
            parameters = listOf(customGetterEnum),
        )
        val customGetterBoundContract = MyBatisInvocationContractFactory.build(customGetterBoundSrc)
        val customGetterBoundEnv = environment(
            customGetterBoundContract,
            listOf(customGetterBoundContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val customGetterBoundPrepared = prepareXml(
            customGetterBoundSrc,
            customGetterBoundContract,
            customGetterBoundEnv,
            pgTarget.effectiveDatabaseId,
        )
        assertEquals(SQL_SELECT_STATUS_WHERE, normalize(customGetterBoundPrepared.sqlWithPlaceholders))
    }

    fun testDtoForeachRefusedAndSharedAliasIdentityAndTrimBindScopeEnforcedEndToEnd() {
        val pgTarget = target(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL)

        // 1. <foreach> over a reconstructed DTO must fail closed (stock MyBatis rejects non-iterable DTOs)
        val dtoForeachSrc = xmlSource(
            body = """<select id="find" parameterType="$TYPE_QUERY_DTO">SELECT <foreach collection="_parameter" item="v" separator=",">1</foreach></select>""",
            parameters = listOf(parameter(0, PARAM_QUERY, TYPE_QUERY_DTO, null)),
        )
        val dtoForeachContract = MyBatisInvocationContractFactory.build(dtoForeachSrc)
        val dtoForeachEnv = environment(
            dtoForeachContract,
            listOf(
                dtoForeachContract.requirements.single().id to InputValue.ObjectValue(
                    mapOf("a" to InputValue.IntegerValue(BigInteger.ONE), "b" to InputValue.IntegerValue(BigInteger.TWO)),
                ),
            ),
        )
        val dtoForeachReq = (MyBatisPreparationRequest.create(dtoForeachSrc, dtoForeachContract, dtoForeachEnv, pgTarget.effectiveDatabaseId) as PreparationRequestResult.Ready).request
        val dtoForeachRes = XmlMapperPreparationEngine.prepare(dtoForeachReq)
        assertTrue(dtoForeachRes is PreparationResult.Failed)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (dtoForeachRes as PreparationResult.Failed).failure.kind)
        assertEquals("mybatis-dto-foreach-iteration-unsupported", dtoForeachRes.failure.code)

        // 2. Shared identity across aliases (rows == param1 with List<String[]>) must evaluate true
        val sharedAliasSrc = xmlSource(
            body = """<select id="find">SELECT 1 <if test="rows == param1">WHERE 1 = 1</if></select>""",
            parameters = listOf(parameter(0, "rows", "java.util.List<java.lang.String[]>", "rows")),
        )
        val sharedAliasContract = MyBatisInvocationContractFactory.build(sharedAliasSrc)
        val sharedAliasEnv = environment(
            sharedAliasContract,
            listOf(
                sharedAliasContract.requirements.single().id to InputValue.ListValue(
                    listOf(InputValue.ArrayValue(listOf(InputValue.Text("x"), InputValue.Text("y")))),
                ),
            ),
        )
        val sharedAliasPrepared = prepareXml(sharedAliasSrc, sharedAliasContract, sharedAliasEnv, pgTarget.effectiveDatabaseId)
        assertEquals(SQL_SELECT_ONE_WHERE_TRUE, normalize(sharedAliasPrepared.sqlWithPlaceholders))

        // 3. The trim child discards its local col. The next raw use belongs to the caller.
        val trimScopeSrc = xmlSource(
            body = """<select id="find"><trim><bind name="col" value="'safe'"/></trim> SELECT ${raw("col")} FROM t WHERE id = #{id}</select>""",
            parameters = listOf(
                parameter(0, "col", JAVA_STRING, "col"),
                parameter(1, "id", JAVA_LONG, "id"),
            ),
        )
        val callerContract = MyBatisInvocationContractFactory.build(trimScopeSrc)
        val column = callerContract.requirements.first()
        assertTrue(column.usesRawInterpolation)
        val inputs = listOf(
            column.id to InputValue.Text("id"),
            callerContract.requirements[1].id to InputValue.IntegerValue(BigInteger.ONE),
        )
        val callerEnv = environment(callerContract, inputs)
        val prepared = prepareXml(trimScopeSrc, callerContract, callerEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT id FROM t WHERE id = ?", normalize(prepared.sqlWithPlaceholders))
        assertEquals(column.id, prepared.rawInterpolations.single().requirementId)

        // Negative control: even if static analysis misses raw usage, runtime must still
        // pop the trim scope and reject interpolation of an unapproved caller value.
        val trimScopeContract = withoutRawApproval(callerContract)
        val trimScopeEnv = environment(trimScopeContract, inputs)
        val trimScopeReq = (
            MyBatisPreparationRequest.create(trimScopeSrc, trimScopeContract, trimScopeEnv, pgTarget.effectiveDatabaseId)
                as PreparationRequestResult.Ready
            ).request
        val trimScopeRes = XmlMapperPreparationEngine.prepare(trimScopeReq)
        assertTrue("Expected unapproved caller raw interpolation after </trim> to fail closed, got $trimScopeRes", trimScopeRes is PreparationResult.Failed)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (trimScopeRes as PreparationResult.Failed).failure.kind)
        assertEquals(CODE_RAW_INPUT_UNSUPPORTED, trimScopeRes.failure.code)

        // 4. Unproven equality/inequality and hashing (DTO map keys) fail closed, while same-reference
        //    alias, null comparisons, and DTOs as map values remain admitted
        listOf(
            """<select id="find">SELECT 1 <if test="#{'id': 1} == left">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left == #{'id': 1}">WHERE 1 = 1</if></select>""",
            """<select id="find"><bind name="m" value="#{'id': 1}"/>SELECT 1 <if test="m != left">WHERE 1 = 1</if></select>""",
            """<select id="find">SELECT 1 <if test="left != right">WHERE id = #{left.id}</if></select>""",
            """<select id="find">SELECT 1 <if test="left == right">WHERE id = #{left.id}</if></select>""",
            """<select id="find"><bind name="items" value="#{left: 1, right: 2}"/>SELECT 1 <if test="items.size == 2">WHERE id = #{left.id}</if></select>""",
            """<select id="find"><bind name="items" value="#{{left}: 1}"/>SELECT 1 <if test="items.size == 1">WHERE id = #{left.id}</if></select>""",
        ).forEach { body ->
            val dtoEqSrc = xmlSource(
                body = body,
                parameters = listOf(
                    parameter(0, "left", TYPE_ITEM_DTO, "left"),
                    parameter(1, PARAM_RIGHT, TYPE_ITEM_DTO, PARAM_RIGHT),
                ),
            )
            val dtoEqContract = MyBatisInvocationContractFactory.build(dtoEqSrc)
            val dtoEqEnv = environment(
                dtoEqContract,
                listOf(
                    dtoEqContract.requirements[0].id to InputValue.ObjectValue(mapOf("id" to InputValue.IntegerValue(BigInteger.ONE))),
                    dtoEqContract.requirements[1].id to InputValue.ObjectValue(mapOf("id" to InputValue.IntegerValue(BigInteger.ONE))),
                ),
            )
            val dtoEqReq = (
                MyBatisPreparationRequest.create(dtoEqSrc, dtoEqContract, dtoEqEnv, pgTarget.effectiveDatabaseId)
                    as PreparationRequestResult.Ready
                ).request
            val dtoEqRes = XmlMapperPreparationEngine.prepare(dtoEqReq)
            assertTrue("Expected unproven DTO equality to fail closed for $body, got $dtoEqRes", dtoEqRes is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (dtoEqRes as PreparationResult.Failed).failure.kind)
            assertEquals("mybatis-dto-equality-unsupported", dtoEqRes.failure.code)
        }

        val dtoSelfAndNullSrc = xmlSource(
            body = """<select id="find"><bind name="byKey" value="#{'k': left}"/>SELECT 1 <if test="left != null and left == param1 and byKey['k'].id == 1">WHERE id = #{left.id}</if></select>""",
            parameters = listOf(
                parameter(0, "left", TYPE_ITEM_DTO, "left").copy(
                    dtoProperties = JavaDtoProperties(mapOf("id" to JavaTypeIdentity(JAVA_LONG))),
                ),
            ),
        )
        val dtoSelfContract = MyBatisInvocationContractFactory.build(dtoSelfAndNullSrc)
        val dtoSelfEnv = environment(
            dtoSelfContract,
            listOf(dtoSelfContract.requirements.single().id to InputValue.ObjectValue(mapOf("id" to InputValue.IntegerValue(BigInteger.ONE)))),
        )
        val dtoSelfPrepared = prepareXml(dtoSelfAndNullSrc, dtoSelfContract, dtoSelfEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT 1 WHERE id = ?", normalize(dtoSelfPrepared.sqlWithPlaceholders))
    }

    fun testRepeatedBindExpressionAfterDependencyReassignmentPreservesChronologicalOriginOrder() {
        val pgTarget = target("PostgreSQL", SqlDialect.POSTGRESQL)

        // 1. Rebinding `x` from a constant to caller `userId` and then repeating `<bind name="col" value="x"/>`
        //    must not deduplicate away the later `col -> x` entry; unapproved raw `userId` must fail closed.
        val unapprovedRawSrc = xmlSource(
            body = """
                <select id="find">
                  <bind name="x" value="'1'"/>
                  <bind name="col" value="x"/>
                  <bind name="x" value="$PARAM_USER_ID"/>
                  <bind name="col" value="x"/>
                  SELECT ${raw("col")}
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, PARAM_USER_ID, JAVA_STRING, PARAM_USER_ID)),
        )
        val actualContract = MyBatisInvocationContractFactory.build(unapprovedRawSrc)
        assertTrue(actualContract.requirements.single().usesRawInterpolation)
        val unapprovedContract = withoutRawApproval(actualContract)
        assertFalse(unapprovedContract.requirements.single().usesRawInterpolation)
        val unapprovedEnv = environment(
            unapprovedContract,
            listOf(unapprovedContract.requirements.single().id to InputValue.Text("evil_col")),
        )
        val unapprovedReq = (
            MyBatisPreparationRequest.create(
                unapprovedRawSrc,
                unapprovedContract,
                unapprovedEnv,
                pgTarget.effectiveDatabaseId,
            ) as PreparationRequestResult.Ready
            ).request
        val unapprovedRes = XmlMapperPreparationEngine.prepare(unapprovedReq)
        assertTrue(
            "Expected reassigned bind origin to fail closed without raw approval, got $unapprovedRes",
            unapprovedRes is PreparationResult.Failed,
        )
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (unapprovedRes as PreparationResult.Failed).failure.kind)
        assertEquals(CODE_RAW_INPUT_UNSUPPORTED, unapprovedRes.failure.code)

        // 2. Same rebind sequence pointing at a custom-toString() enum (even if raw-approved on another path)
        //    must fail closed with ENUM_RAW_TO_STRING_UNSUPPORTED.
        val customEnumParam = JavaMethodParameterMetadata(
            index = 0,
            sourceName = PARAM_STATUS,
            typeIdentity = JavaTypeIdentity(TYPE_CUSTOM_STATUS_ENUM),
            myBatisParamAlias = PARAM_STATUS,
            enumMetadata = JavaEnumMetadata(listOf("OPEN", ENUM_CLOSED), overridesToString = true),
        )
        val enumRebindSrc = xmlSource(
            body = """
                <select id="find">
                  <if test="false">SELECT ${raw(PARAM_STATUS)}</if>
                  <bind name="x" value="'1'"/>
                  <bind name="col" value="x"/>
                  <bind name="x" value="$PARAM_STATUS"/>
                  <bind name="col" value="x"/>
                  SELECT ${raw("col")}
                </select>
            """.trimIndent(),
            parameters = listOf(customEnumParam),
        )
        val enumRebindContract = MyBatisInvocationContractFactory.build(enumRebindSrc)
        assertTrue(enumRebindContract.requirements.single().usesRawInterpolation)
        val enumRebindEnv = environment(
            enumRebindContract,
            listOf(enumRebindContract.requirements.single().id to InputValue.Text("OPEN")),
        )
        val enumRebindReq = (
            MyBatisPreparationRequest.create(
                enumRebindSrc,
                enumRebindContract,
                enumRebindEnv,
                pgTarget.effectiveDatabaseId,
            ) as PreparationRequestResult.Ready
            ).request
        val enumRebindRes = XmlMapperPreparationEngine.prepare(enumRebindReq)
        assertTrue(
            "Expected custom-toString enum via reassigned bind origin to fail closed, got $enumRebindRes",
            enumRebindRes is PreparationResult.Failed,
        )
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (enumRebindRes as PreparationResult.Failed).failure.kind)
        assertEquals(CODE_ENUM_RAW_TO_STRING, enumRebindRes.failure.code)
    }

    fun testPaddedFragmentIdsMatchVerbatimAcrossContractDiscoveryAndOgnlAdmission() {
        val pgTarget = target("PostgreSQL", SqlDialect.POSTGRESQL)

        // 1. Contract discovery must retain raw-input authorization and bound parameters inside `<sql id="columns ">`.
        val paddedRawSrc = xmlSource(
            body = """
                <sql id="columns ">${raw(PARAM_COLUMN)} FROM orders WHERE id = #{id}</sql>
                <select id="find">SELECT <include refid="columns "/></select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, PARAM_COLUMN, JAVA_STRING, PARAM_COLUMN),
                parameter(1, "id", JAVA_LONG, "id"),
            ),
        )
        val paddedContract = MyBatisInvocationContractFactory.build(paddedRawSrc)
        val colId = paddedContract.aliases.single { it.name == PARAM_COLUMN }.requirementId
        val idParamId = paddedContract.aliases.single { it.name == "id" }.requirementId
        val colReq = paddedContract.requirements.single { it.id == colId }
        val idReq = paddedContract.requirements.single { it.id == idParamId }
        assertTrue("Padded include fragment must propagate raw approval to @Param(\"column\")", colReq.usesRawInterpolation)
        assertFalse(idReq.usesRawInterpolation)

        val paddedEnv = environment(
            paddedContract,
            listOf(
                colReq.id to InputValue.Text("order_name"),
                idReq.id to InputValue.IntegerValue(BigInteger.valueOf(7L)),
            ),
        )
        val prepared = prepareXml(paddedRawSrc, paddedContract, paddedEnv, pgTarget.effectiveDatabaseId)
        assertEquals("SELECT order_name FROM orders WHERE id = ?", normalize(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.isNotEmpty())

        // 2. DynamicOgnlSafetyAdmission must also resolve padded `<sql id="cmp ">` verbatim and reject enum comparisons.
        val enumParam = JavaMethodParameterMetadata(
            index = 0,
            sourceName = "left",
            typeIdentity = JavaTypeIdentity(TYPE_STATUS_ENUM),
            myBatisParamAlias = "left",
            enumMetadata = JavaEnumMetadata(listOf(ENUM_ZEBRA, ENUM_ALPHA), overridesToString = false),
        )
        val paddedEnumSrc = xmlSource(
            body = """
                <sql id="cmp "><if test="left &gt; 'ALPHA'">WHERE 1 = 1</if></sql>
                <select id="find">SELECT 1 <include refid="cmp "/></select>
            """.trimIndent(),
            parameters = listOf(enumParam),
        )
        val paddedEnumContract = MyBatisInvocationContractFactory.build(paddedEnumSrc)
        val paddedEnumEnv = environment(
            paddedEnumContract,
            listOf(paddedEnumContract.requirements.single().id to InputValue.Text(ENUM_ALPHA)),
        )
        val paddedEnumReq = (
            MyBatisPreparationRequest.create(
                paddedEnumSrc,
                paddedEnumContract,
                paddedEnumEnv,
                pgTarget.effectiveDatabaseId,
            ) as PreparationRequestResult.Ready
            ).request
        val paddedEnumRes = XmlMapperPreparationEngine.prepare(paddedEnumReq)
        assertTrue(
            "Expected enum relational comparison in padded <sql id=\"cmp \"> to fail closed, got $paddedEnumRes",
            paddedEnumRes is PreparationResult.Failed,
        )
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (paddedEnumRes as PreparationResult.Failed).failure.kind)
        assertEquals(CODE_ENUM_RELATIONAL, paddedEnumRes.failure.code)
    }

    fun testIncludePropertyResolvesRawEvidenceOnlyForItsCaller() {
        val target = "rawTarget"
        val source = xmlSource(
            body = """
                <sql id="dynCol">${raw("colExpr")}</sql>
                <select id="find">SELECT <include refid="dynCol"><property name="colExpr" value="${raw(target)}"/></include></select>
            """.trimIndent(),
            parameters = listOf(
                parameter(0, target, JAVA_STRING, target),
                parameter(1, PARAM_OTHER, JAVA_STRING, PARAM_OTHER),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(2, contract.requirements.size)
        val (column, unrelated) = contract.requirements
        assertTrue(column.usesRawInterpolation)
        assertFalse(unrelated.usesRawInterpolation)
        val evidence = column.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().single()
        assertEquals(InputKind.RAW_INTERPOLATION, evidence.kind)
        assertEquals(target, evidence.expression)
    }

    private fun selectFind(sql: String): String = """<select id="find">$sql</select>"""

    private fun xmlSource(
        body: String,
        parameters: List<JavaMethodParameterMetadata>?,
    ): XmlMapperPreparationSource {
        val xmlFile = SourceFileId("vfs:/pr2/Mapper.xml")
        val xmlRevision = SourceRevision("xml-r1")
        val content = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n" +
            "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n" +
            "<mapper namespace=\"com.acme.OrderMapper\">\n" +
            body + "\n" +
            "</mapper>"
        val statementId = XmlStatementId(xmlFile, "com.acme.OrderMapper", "find")
        val graph = StatementSourceGraph(
            rootStatement = CapturedStatement(statementId, StatementKind.SELECT, SourceRange(0, content.length)),
            sourceSnapshots = listOf(SourceSnapshot(xmlFile, xmlRevision, content)),
            dependencies = emptyList(),
        )
        val mapper = parameters?.let {
            XmlMapperMethodCapture(
                statementId = statementId,
                mapperSource = SourceSnapshot(SourceFileId("vfs:/pr2/OrderMapper.java"), SourceRevision("java-r1"), "interface OrderMapper {}"),
                methodSourceRange = SourceRange(0, 10),
                parameters = it,
            )
        }
        return XmlMapperPreparationSource(graph, mapperMethod = mapper)
    }

    private fun parameter(index: Int, sourceName: String, type: String, alias: String?) =
        JavaMethodParameterMetadata(index, sourceName, JavaTypeIdentity(type), alias)

    private fun environment(
        contract: ParameterContract,
        values: List<Pair<com.algorist.zMyBatis.core.input.InputRequirementId, InputValue>>,
    ): InputEnvironment {
        val provided = values.map { (id, value) -> ProvidedInput(id, value, ExecutionInputOrigin.USER_ENTERED) }
        return when (val result = InputEnvironment.validate(contract, provided)) {
            is InputEnvironmentResult.Success -> result.environment
            is InputEnvironmentResult.Failure -> error("input environment failed: ${result.failures}")
        }
    }

    private fun prepareXml(
        nestedSource: XmlMapperPreparationSource,
        contract: ParameterContract,
        env: InputEnvironment,
        databaseId: MyBatisDatabaseId?,
    ) = when (
        val req = MyBatisPreparationRequest.create(nestedSource, contract, env, effectiveDatabaseId = databaseId)
    ) {
        is PreparationRequestResult.Failed -> error("request failed: ${req.failure}")
        is PreparationRequestResult.Ready -> when (val prep = XmlMapperPreparationEngine.prepare(req.request)) {
            is PreparationResult.Success -> prep.execution
            is PreparationResult.Failed -> error("preparation failed: ${prep.failure}")
        }
    }

    private fun target(databaseId: String, dialect: SqlDialect) = ResolvedExecutionTarget(
        descriptor = ExecutionTargetDescriptor(
            ExecutionTargetId(StableDataSourceId("ds-$dialect"), ExplicitSchemaIdentity("public")),
            "DS $dialect",
        ),
        effectiveDatabaseId = MyBatisDatabaseId(databaseId),
        sqlDialect = dialect,
        bindingModes = JdbcBindingModes(postgresVarchar = dialect == SqlDialect.POSTGRESQL),
    )

    private fun freeze(
        prepared: com.algorist.zMyBatis.core.preparation.PreparedExecution,
        target: ResolvedExecutionTarget,
    ) = when (val frozen = PreparedExecutionPlanner.freeze(prepared, target)) {
        is PreparedExecutionPlanResult.Ready -> frozen.plan
        is PreparedExecutionPlanResult.Failed -> error("freeze failed: ${frozen.failure}")
    }

    private fun raw(expr: String): String = "\${$expr}"

    private fun normalize(sql: String): String = sql.trim().replace(Regex("\\s+"), " ")

    private companion object {
        private const val SQL_SELECT_ONE = "SELECT 1"
        private const val SQL_SELECT_ONE_WHERE_TRUE = "SELECT 1 WHERE 1 = 1"
        private const val FIRST_FILTER = "filters[0]"
        private const val JAVA_STRING = "java.lang.String"
        private const val JAVA_LONG = "java.lang.Long"
        private const val PARAM_USER_ID = "userId"
        private const val PARAM_QUERY = "query"
        private const val PARAM_STATUS = "status"
        private const val PARAM_LIMIT = "limit"
        private const val BOTH_MAP_PREDICATES = "SELECT 1 WHERE 1 = 1 AND 2 = 2"
        private const val PARAM_FILTERS = "filters"
        private const val PARAM_RIGHT = "right"
        private const val PARAM_OTHER = "other"
        private const val PARAM_COLUMN = "column"
        private const val PARAM_FIELD = "field"
        private const val PARAM_VALUE = "value"
        private const val PROP_NESTED = "nested"
        private const val PROP_DELTA = "delta"
        private const val PROP_OWNER_ID = "ownerId"
        private const val PROP_ITEMS = "items"
        private const val PROP_SIZE = "size"
        private const val PROP_IS_EMPTY = "isEmpty"
        private const val TYPE_STRING_LIST = "java.util.List<java.lang.String>"
        private const val CODE_DTO_STRING_UNSUPPORTED = "mybatis-dto-raw-interpolation-unsupported"
        private const val TYPE_QUERY_DTO = "com.acme.Query"
        private const val TYPE_STATUS_ENUM = "com.acme.Status"
        private const val TYPE_CUSTOM_STATUS_ENUM = "com.acme.CustomStatus"
        private const val TYPE_ITEM_DTO = "com.acme.ItemDto"
        private const val ENUM_ALPHA = "ALPHA"
        private const val ENUM_ZEBRA = "ZEBRA"
        private const val ENUM_CLOSED = "CLOSED"
        private const val SQL_SELECT_STATUS_WHERE = "SELECT 1 WHERE status = ?"
        private const val CODE_ENUM_RAW_TO_STRING = "mybatis-enum-raw-to-string-unsupported"
        private const val CODE_ENUM_RELATIONAL = "mybatis-enum-relational-comparison-unsupported"
        private const val CODE_RAW_INPUT_UNSUPPORTED = "xml-preparation-raw-input-unsupported"
    }
}
