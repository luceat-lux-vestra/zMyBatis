package com.algorist.zMyBatis.execution

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanResult
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanner
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.SqlDialect
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.materialization.NativeExecutionPlanMaterializer
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationFailureKind
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationResult
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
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
import com.algorist.zMyBatis.mybatis.MyBatisInvocationContractFactory
import com.algorist.zMyBatis.mybatis.XmlMapperPreparationEngine
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.math.BigInteger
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
            body = """<select id="find">SELECT #{${raw("field")}} FROM dual</select>""",
            parameters = listOf(
                parameter(0, "field", "java.lang.String", "field"),
                parameter(1, "userId", "java.lang.Long", "userId"),
            ),
        )
        val nestedContract = MyBatisInvocationContractFactory.build(nestedRawSource)
        val nestedEnv = environment(
            nestedContract,
            listOf(
                nestedContract.requirements[0].id to InputValue.Text("userId"),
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
            parameters = listOf(parameter(0, "userId", "java.lang.Long", "userId")),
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
        val source = xmlSource(
            body = """
                <select id="find" parameterType="com.acme.OrderSearchDto">
                    SELECT id FROM orders WHERE status = #{status} AND balance = balance-#{delta} AND owner_id = #{ownerId}
                </select>
            """.trimIndent(),
            parameters = listOf(parameter(0, "query", "com.acme.OrderSearchDto", null)),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val dtoInput = InputValue.ObjectValue(
            mapOf(
                "status" to InputValue.Text("OPEN"),
                "delta" to InputValue.IntegerValue(BigInteger.valueOf(-5)),
                "ownerId" to InputValue.UuidValue(ownerId),
            ),
        )
        val env = environment(contract, listOf(contract.requirements.single().id to dtoInput))

        val expectations = listOf(
            Triple(ConventionalMyBatisDatabaseIds.POSTGRESQL, SqlDialect.POSTGRESQL,
                "SELECT id FROM orders WHERE status = CAST(E'OPEN' AS varchar) AND balance = balance-CAST('-5' AS numeric) AND owner_id = CAST('$ownerId' AS uuid)"),
            Triple(ConventionalMyBatisDatabaseIds.MYSQL, SqlDialect.MYSQL,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-(-5) AND owner_id = '$ownerId'"),
            Triple(ConventionalMyBatisDatabaseIds.ORACLE, SqlDialect.ORACLE,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-(-5) AND owner_id = '$ownerId'"),
            Triple(ConventionalMyBatisDatabaseIds.MSSQL, SqlDialect.MSSQL,
                "SELECT id FROM orders WHERE status = N'OPEN' AND balance = balance-CAST('-5' AS decimal(1, 0)) AND owner_id = CAST('$ownerId' AS uniqueidentifier)"),
            Triple(ConventionalMyBatisDatabaseIds.H2, SqlDialect.H2,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-(-5) AND owner_id = CAST('$ownerId' AS uuid)"),
            Triple(ConventionalMyBatisDatabaseIds.SQLITE, SqlDialect.SQLITE,
                "SELECT id FROM orders WHERE status = 'OPEN' AND balance = balance-(-5) AND owner_id = '$ownerId'"),
        )

        expectations.forEach { (dbId, dialect, expectedSql) ->
            val target = target(dbId, dialect)
            val prepared = prepareXml(source, contract, env, target.effectiveDatabaseId)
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
                parameter(0, "id", "java.lang.Long", "id"),
                parameter(1, "limit", "java.lang.Integer", "limit"),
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
            "SELECT 'C:\\', CAST('99' AS bigint), 'a\\', CAST('99' AS bigint), 'b?c', E'x\\'y', payload ? 'flag' FROM items FETCH FIRST 10 ROWS ONLY",
            normalize((positiveMaterialized as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql),
        )

        // Negative: bind placeholder inside string literal or comment must fail closed via JetBrains SQL Lexer
        listOf(
            "SELECT '#{id}'",
            "SELECT 1 /* #{id} */",
        ).forEach { badSql ->
            val badSource = xmlSource(
                body = "<select id=\"find\">$badSql</select>",
                parameters = listOf(parameter(0, "id", "java.lang.Long", "id")),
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
        contract: com.algorist.zMyBatis.core.input.ParameterContract,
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
        contract: com.algorist.zMyBatis.core.input.ParameterContract,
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
}
