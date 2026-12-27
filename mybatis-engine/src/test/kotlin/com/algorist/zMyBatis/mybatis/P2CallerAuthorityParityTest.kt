package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.execution.ExecutionTargetDescriptor
import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanResult
import com.algorist.zMyBatis.core.execution.PreparedExecutionPlanner
import com.algorist.zMyBatis.core.execution.ResolvedExecutionTarget
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.materialization.NativeExecutionPlanMaterializer
import com.algorist.zMyBatis.core.materialization.PreparedPlanSqlMaterializationResult
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputKind
import com.algorist.zMyBatis.core.input.InputRequirementId
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputUsageKind
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ParameterContract
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.PreparationSource
import com.algorist.zMyBatis.core.preparation.PreparedExecution
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaStatementId
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MethodSignature
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.mybatis.parity.OracleParameterMapper
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Method
import java.math.BigInteger
import org.apache.ibatis.builder.xml.XMLMapperBuilder
import org.apache.ibatis.reflection.ParamNameResolver
import org.apache.ibatis.session.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P2CallerAuthorityParityTest {
    private val rawOpen = String(charArrayOf(36.toChar(), 123.toChar()))

    @Test
    fun mapperMethodPayloadMatchesStockParamNameResolverForScalarMultiAndCollectionShapes() {
        val scalar = javaFixture(
            sql = "SELECT #{value,jdbcType=BIGINT}",
            parameters = listOf(parameter(0, "value", "java.lang.Long", null)),
        )
        val scalarPayload = payload(scalar.source, mapOf(0 to integer(41)))
        val scalarMethod = method("scalar")
        assertEquals(
            normalizeRuntime(
                ParamNameResolver(Configuration(), scalarMethod, scalarMethod.declaringClass)
                    .getNamedParams(arrayOf(41L)),
            ),
            normalizeRuntime(scalarPayload.parameterObject),
        )

        val multiple = javaFixture(
            sql = "SELECT #{id,jdbcType=BIGINT}, #{name,jdbcType=VARCHAR}",
            parameters = listOf(
                parameter(0, "id", "java.lang.Long", "id"),
                parameter(1, "name", "java.lang.String", "name"),
            ),
        )
        val multiplePayload = payload(
            multiple.source,
            mapOf(0 to integer(7), 1 to InputValue.Text("seven")),
        )
        val multipleMethod = method("multiple")
        assertEquals(
            normalizeRuntime(
                ParamNameResolver(Configuration(), multipleMethod, multipleMethod.declaringClass)
                    .getNamedParams(arrayOf<Any?>(7L, "seven")),
            ),
            normalizeRuntime(multiplePayload.parameterObject),
        )

        collectionCase(
            methodName = "list",
            declaredType = "java.util.List<java.lang.Long>",
            value = InputValue.ListValue(listOf(integer(1), integer(2))),
            runtimeValue = listOf(1L, 2L),
            requiredAliases = setOf("collection", "list"),
        )
        collectionCase(
            methodName = "collection",
            declaredType = "java.util.Collection<java.lang.Long>",
            value = InputValue.ListValue(listOf(integer(3), integer(4))),
            runtimeValue = listOf(3L, 4L),
            requiredAliases = setOf("collection"),
        )
        collectionCase(
            methodName = "array",
            declaredType = "java.lang.Long[]",
            value = InputValue.ArrayValue(listOf(integer(5), integer(6))),
            runtimeValue = arrayOf(5L, 6L),
            requiredAliases = setOf("array"),
        )
    }

    @Test
    fun xmlMapperMethodObjectAndNestedPropertiesUseCallerAuthorityWithoutSyntaxAdmission() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT id FROM products
                    <where>
                        <if test="filter.enabled">AND tenant_id = #{filter.tenantId,jdbcType=BIGINT}</if>
                    </where>
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "filter", "com.acme.Filter", "filter"),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(InputShape.OBJECT, contract.requirements.single().expectedType.shape)
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), contract.requirements.single().usageKinds)

        val environment = environment(
            contract,
            listOf(
                contract.requirements.single().id to InputValue.ObjectValue(
                    linkedMapOf(
                        "enabled" to InputValue.BooleanValue(true),
                        "tenantId" to integer(77),
                    ),
                ),
            ),
        )
        val execution = xmlSuccess(request(source, contract, environment))

        assertEquals(
            "SELECT id FROM products WHERE tenant_id = ?",
            normalizeSql(execution.sqlWithPlaceholders),
        )
        assertEquals(listOf("filter.tenantId"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(77)), execution.orderedBindings.map { it.value })
        assertEquals(source.sourceGraph.rootStatement.id, execution.statementId)
        assertEquals(source.sourceRevisions, execution.sourceRevisions)
    }

    @Test
    fun xmlOnlyObjectEnvironmentOwnsChooseForeachBindAndRawUsage() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="pattern" value="'%' + name + '%'"/>
                    SELECT ${rawOpen}column} FROM products
                    <where>
                        <if test="enabled">AND active = TRUE</if>
                        <choose>
                            <when test="ids != null and ids.size > 0">
                                AND id IN
                                <foreach collection="ids" item="item" index="idx" open="(" separator="," close=")">
                                    #{item,jdbcType=BIGINT}
                                </foreach>
                            </when>
                            <otherwise>AND 1 = 0</otherwise>
                        </choose>
                        <if test="name != null">AND name LIKE #{pattern,jdbcType=VARCHAR}</if>
                    </where>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val requirement = contract.requirements.single()
        assertEquals("xml-parameter-object", requirement.id.value)
        assertEquals(InputShape.OBJECT, requirement.expectedType.shape)
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            requirement.usageKinds,
        )

        val environment = environment(
            contract,
            listOf(
                requirement.id to InputValue.ObjectValue(
                    linkedMapOf(
                        "column" to InputValue.Text("name"),
                        "enabled" to InputValue.BooleanValue(true),
                        "ids" to InputValue.ListValue(listOf(integer(7), integer(9))),
                        "name" to InputValue.Text("pro"),
                    ),
                ),
            ),
        )
        val execution = xmlSuccess(request(source, contract, environment))

        assertEquals(
            "SELECT name FROM products WHERE active = TRUE AND id IN ( ? , ? ) AND name LIKE ?",
            normalizeSql(execution.sqlWithPlaceholders),
        )
        assertEquals(
            listOf(integer(7), integer(9), InputValue.Text("%pro%")),
            execution.orderedBindings.map { it.value },
        )
        assertEquals(1, execution.rawInterpolations.size)
        assertEquals(requirement.id, execution.rawInterpolations.single().requirementId)
        assertEquals(source.sourceGraph.rootStatement.id, execution.statementId)
        assertEquals(source.sourceRevisions, execution.sourceRevisions)
    }

    @Test
    fun xmlOnlyNestedValuesWithExplicitBigintPreserveStockNumericBinding() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT #{test,jdbcType=BIGINT}::BIGINT AS result_value
                    <if test="user.id == 1">, 1::BIGINT AS user_match</if>
                    <if test="cust.name == 'test'">, 1::BIGINT AS customer_match</if>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val requirement = contract.requirements.single()
        val databaseId = MyBatisDatabaseId("PostgreSQL")
        val target = ResolvedExecutionTarget(
            ExecutionTargetDescriptor(ExecutionTargetId(StableDataSourceId("fixture"), ExplicitSchemaIdentity("public")), null),
            databaseId,
        )
        for (testValue in listOf(42L, 43L)) {
            val matched = testValue == 42L
            val input = InputValue.ObjectValue(
                mapOf(
                    "test" to integer(testValue),
                    "user" to InputValue.ObjectValue(mapOf("id" to integer(if (matched) 1 else 2))),
                    "cust" to InputValue.ObjectValue(mapOf("name" to InputValue.Text(if (matched) "test" else "different"))),
                ),
            )
            val request = (MyBatisPreparationRequest.create(source, contract, environment(contract, listOf(requirement.id to input)), databaseId)
                as PreparationRequestResult.Ready).request
            val prepared = xmlSuccess(request)
            val binding = prepared.orderedBindings.single()
            assertEquals("java.math.BigInteger", binding.metadata.mappingJavaTypeIdentity)
            assertEquals("org.apache.ibatis.type.BigIntegerTypeHandler", binding.metadata.typeHandlerIdentity)
            assertEquals("BIGINT", binding.metadata.effectiveJdbcTypeIdentity)
            val plan = (PreparedExecutionPlanner.freeze(prepared, target) as PreparedExecutionPlanResult.Ready).plan
            val result = NativeExecutionPlanMaterializer.materialize(plan)
            assertTrue("M18 native SQL expected; got $result", result is PreparedPlanSqlMaterializationResult.Ready)
            val sql = normalizeSql((result as PreparedPlanSqlMaterializationResult.Ready).artifact.executionSql)
            val addons = if (matched) " , 1::BIGINT AS user_match , 1::BIGINT AS customer_match" else ""
            assertEquals("SELECT CAST('$testValue' AS numeric)::BIGINT AS result_value$addons", sql)
        }
    }

    @Test
    fun explicitBigIntegerHandlerRejectsGeneratedLongButInferredLongStillMaterializes() {
        fun bindRequest(options: String): MyBatisPreparationRequest {
            val source = xmlSource(
                """
                <select id="find">
                    <bind name="amount" value="42L"/>
                    SELECT #{amount,$options}
                </select>
                """.trimIndent(),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val databaseId = MyBatisDatabaseId("PostgreSQL")
            return (MyBatisPreparationRequest.create(source, contract, environment(contract, emptyList()), databaseId)
                as PreparationRequestResult.Ready).request
        }

        val rejected = XmlMapperPreparationEngine.prepare(bindRequest("javaType=java.math.BigInteger,jdbcType=BIGINT"))
        assertTrue(rejected is PreparationResult.Failed)
        val failure = (rejected as PreparationResult.Failed).failure
        assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, failure.kind)
        assertEquals("amount", failure.bindingProperty)
        assertEquals("java.lang.Long", failure.diagnosticType)

        val inferred = xmlSuccess(bindRequest("jdbcType=BIGINT"))
        assertEquals("java.lang.Long", inferred.orderedBindings.single().metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.LongTypeHandler", inferred.orderedBindings.single().metadata.typeHandlerIdentity)
        val target = ResolvedExecutionTarget(
            ExecutionTargetDescriptor(ExecutionTargetId(StableDataSourceId("fixture"), ExplicitSchemaIdentity("public")), null),
            MyBatisDatabaseId("PostgreSQL"),
        )
        val plan = (PreparedExecutionPlanner.freeze(inferred, target) as PreparedExecutionPlanResult.Ready).plan
        val result = NativeExecutionPlanMaterializer.materialize(plan) as PreparedPlanSqlMaterializationResult.Ready
        assertEquals("SELECT CAST('42' AS bigint)", normalizeSql(result.artifact.executionSql))
    }

    @Test
    fun explicitBigIntegerHandlerRequiresBigIntegerRuntimeForBigint() {
        val databaseId = MyBatisDatabaseId("PostgreSQL")
        val target = ResolvedExecutionTarget(
            ExecutionTargetDescriptor(ExecutionTargetId(StableDataSourceId("fixture"), ExplicitSchemaIdentity("public")), null),
            databaseId,
        )
        fun prepare(runtimeType: String, options: String, value: Long = 42): PreparationResult {
            val source = xmlSource(
                body = """<select id="find">SELECT #{amount,$options} <if test="amount != null">AS value</if></select>""",
                mapperParameters = listOf(parameter(0, "amount", runtimeType, null)),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = environment(contract, listOf(contract.requirements.single().id to integer(value)))
            val request = (MyBatisPreparationRequest.create(source, contract, input, databaseId)
                as PreparationRequestResult.Ready).request
            return XmlMapperPreparationEngine.prepare(request)
        }

        val explicit = "javaType=java.math.BigInteger,jdbcType=BIGINT"
        val rejectedTypes = listOf("java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long")
        rejectedTypes.forEach { runtimeType ->
            val rejected = prepare(runtimeType, explicit)
            assertTrue("Expected $runtimeType to be incompatible with the stock BigInteger handler", rejected is PreparationResult.Failed)
            val failure = (rejected as PreparationResult.Failed).failure
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, failure.kind)
            assertEquals("amount", failure.bindingProperty)
            assertEquals(runtimeType, failure.diagnosticType)

            val inferred = prepare(runtimeType, "jdbcType=BIGINT") as PreparationResult.Success
            assertEquals(runtimeType, inferred.execution.orderedBindings.single().metadata.mappingJavaTypeIdentity)
        }

        listOf(Long.MIN_VALUE, Long.MAX_VALUE).forEach { boundary ->
            val accepted = prepare("java.math.BigInteger", explicit, boundary) as PreparationResult.Success
            val plan = (PreparedExecutionPlanner.freeze(accepted.execution, target) as PreparedExecutionPlanResult.Ready).plan
            val result = NativeExecutionPlanMaterializer.materialize(plan) as PreparedPlanSqlMaterializationResult.Ready
            assertEquals("SELECT CAST('$boundary' AS numeric) AS value", normalizeSql(result.artifact.executionSql))
        }
    }

    @Test
    fun xmlOnlyObjectContractCarriesCallerPathHintsWithoutPromotingMyBatisInternals() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="pattern" value="'%' + search + '%'"/>
                    SELECT
                    <if test="user.id == 1">id</if>
                    <if test="cust.name == 'test'">, name</if>
                    FROM customers
                    WHERE id = #{test}
                    AND name LIKE #{pattern}
                    AND id IN
                    <foreach collection="ids" item="item" open="(" separator="," close=")">
                        #{item}
                    </foreach>
                </select>
            """.trimIndent(),
        )

        val contract = MyBatisInvocationContractFactory.build(source)
        val requirement = contract.requirements.single()
        val evidence = requirement.provenance.evidence

        assertTrue(evidence.any {
            it is InputEvidence.OgnlExpression && it.expression == "user.id == 1"
        })
        assertTrue(evidence.any {
            it is InputEvidence.OgnlExpression && it.expression == "cust.name == 'test'"
        })
        assertTrue(evidence.any {
            it is InputEvidence.OgnlExpression && it.expression == "'%' + search + '%'"
        })
        assertTrue(evidence.any {
            it is InputEvidence.Placeholder &&
                it.kind == com.algorist.zMyBatis.core.input.InputKind.BOUND &&
                it.expression == "test"
        })
        assertTrue(evidence.any {
            it is InputEvidence.ForeachCollection && it.expression == "ids"
        })
        assertFalse(evidence.any {
            it is InputEvidence.Placeholder && it.expression in setOf("pattern", "item")
        })
    }

    @Test
    fun xmlOnlyStaticBindLiteralDoesNotManufactureCallerInput() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="value" value="41L"/>
                    SELECT #{value,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )

        val contract = MyBatisInvocationContractFactory.build(source)

        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())
    }

    @Test
    fun javaDynamicScriptKeepsOneTypedCallerForBoundAndRawUse() {
        val fixture = javaFixture(
            sql = """
                <script>
                    SELECT ${rawOpen}value} AS raw_value, #{value,jdbcType=VARCHAR} AS bound_value
                    <if test="value != null">, 1 AS enabled</if>
                </script>
            """.trimIndent(),
            parameters = listOf(parameter(0, "value", "java.lang.String", "value")),
        )
        val contract = MyBatisInvocationContractFactory.build(fixture.source)
        assertFalse(contract.isPreparationBlocked)
        val requirement = contract.requirements.single()
        assertEquals(InputShape.SCALAR, requirement.expectedType.shape)
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            requirement.usageKinds,
        )

        val environment = environment(contract, listOf(requirement.id to InputValue.Text("42")))
        val prepared = MyBatisPreparationEngine.prepare(request(fixture.source, contract, environment))
        val execution = (prepared as PreparationResult.Success).execution

        assertEquals(
            "SELECT 42 AS raw_value, ? AS bound_value , 1 AS enabled",
            normalizeSql(execution.sqlWithPlaceholders),
        )
        assertEquals(listOf(InputValue.Text("42")), execution.orderedBindings.map { it.value })
        assertEquals(1, execution.rawInterpolations.size)
        assertEquals(requirement.id, execution.rawInterpolations.single().requirementId)
        assertEquals(fixture.source.sourceGraph.rootStatement.id, execution.statementId)
        assertEquals(
            fixture.source.sourceGraph.sourceSnapshots.associate { it.fileId to it.revision },
            execution.sourceRevisions,
        )
    }

    @Test
    fun parameterizedIncludePropertyDoesNotBecomeRuntimeRawCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="columns">${rawOpen}alias}.id, ${rawOpen}alias}.name</sql>
                <select id="find">
                    SELECT
                    <include refid="columns">
                        <property name="alias" value="p"/>
                    </include>
                    FROM products p
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)

        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())
        val environment = environment(contract, emptyList())
        val execution = xmlSuccess(request(source, contract, environment))
        assertEquals("SELECT p.id, p.name FROM products p", normalizeSql(execution.sqlWithPlaceholders))
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun nestedPropertySelectedRefidKeepsActualCallerBindingWithoutRawApproval() {
        val source = xmlSource(
            body = """
                <sql id="value">#{answer,jdbcType=BIGINT}</sql>
                <sql id="forward"><include refid="${rawOpen}picked}"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("answer" to integer(42)))),
        )
        val execution = xmlSuccess(request(source, contract, environment))
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun includeSelectorNameDoesNotHideTheSameNamedRuntimeBoundParameter() {
        val source = xmlSource(
            body = """
                <sql id="value">#{picked,jdbcType=BIGINT}</sql>
                <sql id="forward"><include refid="${rawOpen}picked}"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(1, contract.requirements.size)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
        )

        val execution = xmlSuccess(request(source, contract, environment))

        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("picked"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun rootXmlCommentsDoNotManufactureCallerInputOrRawApproval() {
        assertZeroInputMatchesStock(
            """
                <select id="find">
                    SELECT 42 <!-- #{ignored,jdbcType=BIGINT} ${rawOpen}ignored} -->
                </select>
            """.trimIndent(),
            "SELECT 42",
        )
    }

    @Test
    fun propertySelectedFragmentCommentsDoNotManufactureCallerInputOrRawApproval() {
        assertZeroInputMatchesStock(
            """
                <sql id="value">42 <!-- #{ignored,jdbcType=BIGINT} ${rawOpen}ignored} --></sql>
                <sql id="forward"><include refid="${rawOpen}picked}"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
            "SELECT 42",
        )
    }

    @Test
    fun commentInsideBoundTokenDoesNotSplitItsStockCallerEvidence() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT #{pick<!-- ignored -->ed,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
        )
        val execution = xmlSuccess(request(source, contract, environment))

        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("picked"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun fixedIncludeBindStringLiteralDoesNotManufactureCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    #{literal,jdbcType=VARCHAR}
                </sql>
                <select id="find">
                    SELECT <include refid="value"><property name="picked" value="unused"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun fixedIncludeBindStringLiteralDoesNotHideRealSameNamedSqlBinding() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    #{literal,jdbcType=VARCHAR}, #{picked,jdbcType=BIGINT}
                </sql>
                <select id="find">
                    SELECT <include refid="value"><property name="picked" value="unused"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
        )

        val execution = xmlSuccess(request(source, contract, environment))

        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertEquals(listOf("literal", "picked"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}"), integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun selectedIncludeBindStringLiteralDoesNotManufactureCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    #{literal,jdbcType=VARCHAR}
                </sql>
                <sql id="forward"><include refid="${rawOpen}picked}"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun forwardedSelectorBindLiteralDoesNotHideRealSameNamedSqlBinding() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    #{literal,jdbcType=VARCHAR}, #{picked,jdbcType=BIGINT}
                </sql>
                <sql id="inner"><include refid="${rawOpen}selected}"/></sql>
                <sql id="forward">
                    <include refid="inner"><property name="selected" value="${rawOpen}picked}"/></include>
                </sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
        )

        val execution = xmlSuccess(request(source, contract, environment))

        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertEquals(listOf("literal", "picked"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}"), integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun multiHopRenamedAndPropertySelectedForwardingWithBindLiteralNeedsNoCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    #{literal,jdbcType=VARCHAR}
                </sql>
                <sql id="leaf"><include refid="${rawOpen}target}"/></sql>
                <sql id="inner">
                    <include refid="${rawOpen}next}"><property name="target" value="${rawOpen}selected}"/></include>
                </sql>
                <sql id="forward">
                    <include refid="inner"><property name="selected" value="${rawOpen}picked}"/></include>
                </sql>
                <select id="find">
                    SELECT <include refid="forward">
                        <property name="next" value="leaf"/>
                        <property name="picked" value="value"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun cdataSplitDollarInFixedIncludeDoesNotManufactureBindLiteralCallerInput() {
        val cdataSplit = "$" + "<![CDATA[{x}]]>"
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    '$cdataSplit', #{literal,jdbcType=VARCHAR}
                </sql>
                <select id="find">
                    SELECT <include refid="value"><property name="picked" value="unused"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals("SELECT '$ {x} ', ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun processingInstructionDoesNotManufactureCallerInputOrRawUse() {
        assertZeroInputMatchesStock(
            """
                <sql id="value">42 <?hint #{ghost} ${rawOpen}ghost}?></sql>
                <sql id="forward"><include refid="${rawOpen}picked}"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
            "SELECT 42",
        )
    }

    @Test
    fun conditionalBindAndForeachLocalsDoNotSuppressSubsequentCallerRawInterpolation() {
        val conditionalBindSource = xmlSource(
            body = """
                <select id="find">
                    <if test="flag"><bind name="x" value="'a'"/></if>
                    SELECT '${rawOpen}x}'
                </select>
            """.trimIndent(),
        )
        val bindContract = MyBatisInvocationContractFactory.build(conditionalBindSource)
        val bindInput = bindContract.requirements.single()
        assertTrue(InputUsageKind.RAW_INTERPOLATION in bindInput.usageKinds)
        val bindEnv = environment(
            bindContract,
            listOf(
                bindInput.id to InputValue.ObjectValue(
                    mapOf("flag" to InputValue.BooleanValue(false), "x" to InputValue.Text("caller")),
                ),
            ),
        )
        val bindExec = xmlSuccess(request(conditionalBindSource, bindContract, bindEnv))
        assertMatchesStock(conditionalBindSource, mapOf("flag" to false, "x" to "caller"), bindExec)
        assertEquals("SELECT 'caller'", normalizeSql(bindExec.sqlWithPlaceholders))
        assertEquals(listOf(bindInput.id), bindExec.rawInterpolations.map { it.requirementId })

        val foreachSource = xmlSource(
            body = """
                <select id="find">
                    SELECT <foreach collection="ids" item="item" separator=",">#{item,jdbcType=BIGINT}</foreach>, '${rawOpen}item}'
                </select>
            """.trimIndent(),
        )
        val foreachContract = MyBatisInvocationContractFactory.build(foreachSource)
        val foreachInput = foreachContract.requirements.single()
        assertTrue(InputUsageKind.RAW_INTERPOLATION in foreachInput.usageKinds)
        val foreachEnv = environment(
            foreachContract,
            listOf(
                foreachInput.id to InputValue.ObjectValue(
                    mapOf(
                        "ids" to InputValue.ListValue(listOf(integer(1))),
                        "item" to InputValue.Text("caller"),
                    ),
                ),
            ),
        )
        val foreachExec = xmlSuccess(request(foreachSource, foreachContract, foreachEnv))
        assertMatchesStock(foreachSource, mapOf("ids" to listOf(1L), "item" to "caller"), foreachExec)
        assertEquals("SELECT ? , 'caller'", normalizeSql(foreachExec.sqlWithPlaceholders))
        assertEquals(listOf(foreachInput.id), foreachExec.rawInterpolations.map { it.requirementId })
    }

    @Test
    fun resolvedFixedIncludePropertyDoesNotDisableBindLiteralSuppression() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    ${rawOpen}alias}, #{literal,jdbcType=VARCHAR}
                </sql>
                <select id="find">
                    SELECT <include refid="value">
                        <property name="picked" value="unused"/>
                        <property name="alias" value="42"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals("SELECT 42, ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun exhaustiveChooseBindDoesNotMisclassifySubsequentRawInterpolation() {
        val exhaustiveXml = """
            <select id="find">
                <choose>
                    <when test="flag"><bind name="sort" value="'name'"/></when>
                    <otherwise><bind name="sort" value="'id'"/></otherwise>
                </choose>
                SELECT '${rawOpen}sort}', #{id,jdbcType=BIGINT}
            </select>
        """.trimIndent()
        val multiParamSource = xmlSource(
            body = exhaustiveXml,
            mapperParameters = listOf(
                parameter(0, "flag", "boolean", "flag"),
                parameter(1, "id", "long", "id"),
            ),
        )
        val multiContract = MyBatisInvocationContractFactory.build(multiParamSource)
        assertFalse(multiContract.isPreparationBlocked)
        assertTrue(multiContract.requirements.none { InputUsageKind.RAW_INTERPOLATION in it.usageKinds })
        val multiEnv = environment(
            multiContract,
            listOf(
                multiContract.requirements[0].id to InputValue.BooleanValue(true),
                multiContract.requirements[1].id to integer(7),
            ),
        )
        val multiExec = xmlSuccess(request(multiParamSource, multiContract, multiEnv))
        assertMatchesStock(multiParamSource, mapOf("flag" to true, "id" to 7L), multiExec)
        assertEquals("SELECT 'name', ?", normalizeSql(multiExec.sqlWithPlaceholders))
        assertTrue(multiExec.rawInterpolations.isEmpty())

        val partialSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag"><bind name="sort" value="'name'"/></when>
                        <otherwise>/* unbound */</otherwise>
                    </choose>
                    SELECT '${rawOpen}sort}'
                </select>
            """.trimIndent(),
        )
        val partialContract = MyBatisInvocationContractFactory.build(partialSource)
        val partialInput = partialContract.requirements.single()
        assertTrue(InputUsageKind.RAW_INTERPOLATION in partialInput.usageKinds)
    }

    @Test
    fun fixedIncludePropertyIntroducingBoundPlaceholderCapturesOnlyUsedCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    ${rawOpen}column}, #{literal,jdbcType=VARCHAR}
                </sql>
                <select id="find">
                    SELECT <include refid="value">
                        <property name="column" value="#{picked,jdbcType=BIGINT}"/>
                        <property name="unused" value="#{ghost,jdbcType=BIGINT}"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(contract, listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42))))),
            ),
        )
        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertEquals("SELECT ?, ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("picked", "literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(42), InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun unresolvedRawOpenerInsideBindValueDoesNotRequireCallerInputWhileSqlInterpolationStillDoes() {
        val bindOnlySource = xmlSource(
            body = """
                <select id="find">
                    <bind name="other" value="'${rawOpen}lit}'"/>
                    <bind name="literal" value="'#{picked}'"/>
                    SELECT #{other,jdbcType=VARCHAR}, #{literal,jdbcType=VARCHAR}
                </select>
            """.trimIndent(),
        )
        val bindOnlyContract = MyBatisInvocationContractFactory.build(bindOnlySource)
        assertFalse(bindOnlyContract.isPreparationBlocked)
        assertTrue(bindOnlyContract.requirements.isEmpty())
        val bindOnlyExec = xmlSuccess(
            request(bindOnlySource, bindOnlyContract, environment(bindOnlyContract, emptyList())),
        )
        assertMatchesStock(bindOnlySource, null, bindOnlyExec)
        assertEquals("SELECT ?, ?", normalizeSql(bindOnlyExec.sqlWithPlaceholders))
        assertEquals(
            listOf(InputValue.Text("${rawOpen}lit}"), InputValue.Text("#{picked}")),
            bindOnlyExec.orderedBindings.map { it.value },
        )
        assertTrue(bindOnlyExec.rawInterpolations.isEmpty())

        val sqlInterpSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="literal" value="'#{picked,jdbcType=BIGINT}'"/>
                    SELECT ${rawOpen}literal}
                </select>
            """.trimIndent(),
        )
        val sqlInterpContract = MyBatisInvocationContractFactory.build(sqlInterpSource)
        assertFalse(sqlInterpContract.isPreparationBlocked)
        val input = sqlInterpContract.requirements.single()
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.BOUND }
                .map { it.expression },
        )
        val sqlInterpExec = xmlSuccess(
            request(
                sqlInterpSource,
                sqlInterpContract,
                environment(
                    sqlInterpContract,
                    listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
                ),
            ),
        )
        assertMatchesStock(sqlInterpSource, mapOf("picked" to 42L), sqlInterpExec)
        assertEquals("SELECT ?", normalizeSql(sqlInterpExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), sqlInterpExec.orderedBindings.map { it.value })
    }

    @Test
    fun exponentialBinaryIncludeDagBlocksContractWithinOccurrenceBudget() {
        val depth = 24
        val fragments = buildString {
            for (i in 0 until depth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"/><include refid="n${i + 1}"/></sql>""",
                )
            }
            appendLine("""<sql id="n$depth">#{answer,jdbcType=BIGINT}</sql>""")
            appendLine("""<sql id="entry"><include refid="${rawOpen}target}"/></sql>""")
        }
        val source = xmlSource(
            body = """
                $fragments
                <select id="find">
                    SELECT <include refid="entry"><property name="target" value="n0"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertTrue("expected blocked contract on exponential binary DAG", contract.isPreparationBlocked)
        assertEquals(
            listOf("xml-preparation-projection-include-unsupported"),
            contract.blockingProblems.map { it.code },
        )
    }

    @Test
    fun fixedIncludeSubstitutingBindNameSuppressesSubstitutedInternalPlaceholder() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="${rawOpen}alias}" value="'fixed'"/>
                    ${rawOpen}column}
                </sql>
                <select id="find">
                    SELECT <include refid="value">
                        <property name="alias" value="v"/>
                        <property name="column" value="#{v,jdbcType=VARCHAR}"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))
        assertMatchesStock(source, null, execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("v"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("fixed")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun constantLiteralBindInterpolationDoesNotActivateUnrelatedBindLiteralCallerInput() {
        val source = xmlSource(
            body = """
                <sql id="value">
                    <bind name="literal" value="'#{picked}'"/>
                    <bind name="sort" value="'id'"/>
                    '${rawOpen}sort}', #{literal,jdbcType=VARCHAR}
                </sql>
                <select id="find">
                    SELECT <include refid="value"><property name="picked" value="unused"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())

        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))
        assertMatchesStock(source, null, execution)
        assertEquals("SELECT 'id', ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("literal"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(InputValue.Text("#{picked}")), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun deepIncludeChainBlocksContractWithinRecursionDepthBudget() {
        val depth = 300
        val fragments = buildString {
            for (i in 0 until depth) {
                appendLine("""<sql id="f$i"><include refid="f${i + 1}"/></sql>""")
            }
            appendLine("""<sql id="f$depth">1</sql>""")
        }
        val source = xmlSource(
            body = """
                $fragments
                <select id="find">SELECT <include refid="f0"/></select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertTrue("expected blocked contract on deep include chain", contract.isPreparationBlocked)
        assertEquals(
            listOf("xml-preparation-projection-include-unsupported"),
            contract.blockingProblems.map { it.code },
        )
    }

    @Test
    fun unconditionalBindReassignmentUpdatesConstantLiteralClassification() {
        val overwrittenToConstant = xmlSource(
            body = """
                <select id="find">
                    <bind name="v" value="'#{picked}'"/>
                    <bind name="v" value="'id'"/>
                    SELECT ${rawOpen}v}
                </select>
            """.trimIndent(),
        )
        val constantContract = MyBatisInvocationContractFactory.build(overwrittenToConstant)
        assertFalse(constantContract.isPreparationBlocked)
        assertTrue(constantContract.requirements.isEmpty())
        val constantExec = xmlSuccess(
            request(overwrittenToConstant, constantContract, environment(constantContract, emptyList())),
        )
        assertMatchesStock(overwrittenToConstant, null, constantExec)
        assertEquals("SELECT id", normalizeSql(constantExec.sqlWithPlaceholders))
        assertTrue(constantExec.rawInterpolations.isEmpty())

        val overwrittenToBound = xmlSource(
            body = """
                <select id="find">
                    <bind name="v" value="'id'"/>
                    <bind name="v" value="'#{picked,jdbcType=BIGINT}'"/>
                    SELECT ${rawOpen}v}
                </select>
            """.trimIndent(),
        )
        val boundContract = MyBatisInvocationContractFactory.build(overwrittenToBound)
        val input = boundContract.requirements.single()
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.BOUND }
                .map { it.expression },
        )
        val boundExec = xmlSuccess(
            request(
                overwrittenToBound,
                boundContract,
                environment(boundContract, listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42))))),
            ),
        )
        assertMatchesStock(overwrittenToBound, mapOf("picked" to 42L), boundExec)
        assertEquals("SELECT ?", normalizeSql(boundExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), boundExec.orderedBindings.map { it.value })
    }

    @Test
    fun escapedBoundOpenerInBindLiteralDiscoversDeferredBindEvidenceWithoutSecondBind() {
        for (escapedOpener in listOf("""\u0023""", """\043""")) {
            val source = xmlSource(
                body = """
                    <select id="find">
                        <bind name="sort" value="'$escapedOpener{picked,jdbcType=BIGINT}'"/>
                        SELECT ${rawOpen}sort}
                    </select>
                """.trimIndent(),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            assertFalse(contract.isPreparationBlocked)
            val input = contract.requirements.single()
            assertEquals(
                listOf("picked"),
                input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                    .filter { it.kind == InputKind.BOUND }
                    .map { it.expression },
            )
            val execution = xmlSuccess(
                request(
                    source,
                    contract,
                    environment(contract, listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42))))),
                ),
            )
            assertMatchesStock(source, mapOf("picked" to 42L), execution)
            assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
            assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        }
    }

    @Test
    fun foreachBodyBindDoesNotLeakConstantClassificationIntoOuterScope() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="sort" value="'#{picked,jdbcType=BIGINT}'"/>
                    <foreach collection="ids" item="item">
                        <bind name="sort" value="'id'"/>
                    </foreach>
                    SELECT ${rawOpen}sort}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        val boundEvidence = input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("picked"), boundEvidence)

        val emptyLoopExec = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf(
                                "ids" to InputValue.ListValue(emptyList()),
                                "picked" to integer(42),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("ids" to emptyList<Long>(), "picked" to 42L), emptyLoopExec)
        assertEquals("SELECT ?", normalizeSql(emptyLoopExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), emptyLoopExec.orderedBindings.map { it.value })

        val rebindSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="v" value="'id'"/>
                    <foreach collection="ids" item="item">
                        <bind name="v" value="callerValue"/>
                    </foreach>
                    SELECT ${rawOpen}v}
                </select>
            """.trimIndent(),
        )
        // Stock MyBatis gives each foreach iteration a copied binding context:
        // the inner non-constant bind does not replace the outer constant, so
        // the post-loop raw token stays constant-suppressed for any iteration
        // count. Only the bind value expression itself is caller evidence.
        val rebindContract = MyBatisInvocationContractFactory.build(rebindSource)
        assertFalse(rebindContract.isPreparationBlocked)
        val rebindInput = rebindContract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), rebindInput.usageKinds)
        assertFalse(
            rebindInput.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .any { it.kind == InputKind.RAW_INTERPOLATION },
        )
        for (ids in listOf(emptyList(), listOf(integer(1)), listOf(integer(1), integer(2)))) {
            val rebindExec = xmlSuccess(
                request(
                    rebindSource,
                    rebindContract,
                    environment(
                        rebindContract,
                        listOf(
                            rebindInput.id to InputValue.ObjectValue(
                                mapOf(
                                    "ids" to InputValue.ListValue(ids),
                                    "callerValue" to InputValue.Text("caller_col"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            assertMatchesStock(
                rebindSource,
                mapOf("ids" to ids.map { 1L }, "callerValue" to "caller_col"),
                rebindExec,
            )
            assertEquals("SELECT id", normalizeSql(rebindExec.sqlWithPlaceholders))
            assertTrue(rebindExec.rawInterpolations.isEmpty())
        }
    }

    @Test
    fun multiRootRawExpressionRequiresRawConfirmationForEveryCallerRoot() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT ${rawOpen}prefix + suffix} FROM t WHERE id = #{id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "prefix", "java.lang.String", "prefix"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
                parameter(2, "id", "java.lang.Long", "id"),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(3, contract.requirements.size)
        val rawRequirementIds = contract.requirements
            .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
            .map { it.id }
        assertEquals(
            listOf(contract.requirements[0].id, contract.requirements[1].id),
            rawRequirementIds,
        )
        contract.requirements.take(2).forEach { requirement ->
            assertTrue(
                requirement.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                    .any {
                        it.kind == InputKind.RAW_INTERPOLATION &&
                            it.expression == "prefix + suffix"
                    },
            )
        }

        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        contract.requirements[0].id to InputValue.Text("pre_"),
                        contract.requirements[1].id to InputValue.Text("col"),
                        contract.requirements[2].id to integer(42),
                    ),
                ),
            ),
        )
        assertMatchesStock(
            source,
            mapOf("prefix" to "pre_", "suffix" to "col", "id" to 42L),
            execution,
        )
        assertEquals(
            "SELECT pre_col FROM t WHERE id = ?",
            normalizeSql(execution.sqlWithPlaceholders),
        )
        assertEquals(rawRequirementIds, execution.rawInterpolations.map { it.requirementId })
    }

    @Test
    fun indexedRootAndBindShadowedAliasRawExpressionsFanOutSafely() {
        val parameters = listOf(
            parameter(0, "prefix", "java.lang.String", "prefix"),
            parameter(1, "suffix", "java.lang.String", "suffix"),
            parameter(2, "id", "java.lang.Long", "id"),
        )
        val indexedSource = xmlSource(
            body = """
                <select id="find">
                    SELECT ${rawOpen}prefix + ['suffix']} FROM t WHERE id = #{id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
            mapperParameters = parameters,
        )
        val indexedContract = MyBatisInvocationContractFactory.build(indexedSource)
        assertFalse(indexedContract.isPreparationBlocked)
        assertEquals(
            listOf(indexedContract.requirements[0].id, indexedContract.requirements[1].id),
            indexedContract.requirements
                .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
                .map { it.id },
        )
        val indexedExec = xmlSuccess(
            request(
                indexedSource,
                indexedContract,
                environment(
                    indexedContract,
                    listOf(
                        indexedContract.requirements[0].id to InputValue.Text("pre_"),
                        indexedContract.requirements[1].id to InputValue.Text("col"),
                        indexedContract.requirements[2].id to integer(42),
                    ),
                ),
            ),
        )
        assertMatchesStock(
            indexedSource,
            mapOf("prefix" to "pre_", "suffix" to "col", "id" to 42L),
            indexedExec,
        )
        assertEquals("SELECT pre_col FROM t WHERE id = ?", normalizeSql(indexedExec.sqlWithPlaceholders))

        // A local bind shadowing a mapper alias may carry caller dependencies
        // the expression text cannot prove, so attribution fans out to every
        // parameter instead of trusting the alias map.
        val shadowSource = xmlSource(
            body = """
                <select id="find">
                    <bind name="column" value="suffix"/>
                    SELECT ${rawOpen}prefix + column} FROM t
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "prefix", "java.lang.String", "prefix"),
                parameter(1, "column", "java.lang.String", "column"),
                parameter(2, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val shadowContract = MyBatisInvocationContractFactory.build(shadowSource)
        assertFalse(shadowContract.isPreparationBlocked)
        assertEquals(
            shadowContract.requirements.map { it.id },
            shadowContract.requirements
                .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
                .map { it.id },
        )
        val shadowExec = xmlSuccess(
            request(
                shadowSource,
                shadowContract,
                environment(
                    shadowContract,
                    listOf(
                        shadowContract.requirements[0].id to InputValue.Text("pre_"),
                        shadowContract.requirements[1].id to InputValue.Text("ignored"),
                        shadowContract.requirements[2].id to InputValue.Text("col"),
                    ),
                ),
            ),
        )
        assertMatchesStock(
            shadowSource,
            mapOf("prefix" to "pre_", "column" to "ignored", "suffix" to "col"),
            shadowExec,
        )
        assertEquals("SELECT pre_col FROM t", normalizeSql(shadowExec.sqlWithPlaceholders))
        assertEquals(
            shadowContract.requirements.map { it.id },
            shadowExec.rawInterpolations.map { it.requirementId },
        )
    }

    @Test
    fun multiRootMethodCallRawExpressionRoutesEveryRootAndFailsClosedUnderLayer1() {
        val source = xmlSource(
            body = """
                <select id="find">
                    SELECT ${rawOpen}prefix.concat(suffix)} FROM t WHERE id = #{id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "prefix", "java.lang.String", "prefix"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
                parameter(2, "id", "java.lang.Long", "id"),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(
            listOf(contract.requirements[0].id, contract.requirements[1].id),
            contract.requirements
                .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
                .map { it.id },
        )
        val result = XmlMapperPreparationEngine.prepare(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        contract.requirements[0].id to InputValue.Text("pre_"),
                        contract.requirements[1].id to InputValue.Text("col"),
                        contract.requirements[2].id to integer(42),
                    ),
                ),
            ),
        )
        val failure = (result as PreparationResult.Failed).failure
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", failure.code)
        assertEquals("ASTMethod", failure.bindingProperty)
    }

    @Test
    fun rawAttributionSurvivesKeywordIndexedRootsCompactionAndRepeatedScopes() {
        // Indexed root after a textual OGNL operator is still a caller root.
        val keywordSource = xmlSource(
            body = """
                <select id="find">
                    SELECT ${rawOpen}prefix or [('suffix')]} FROM t
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "prefix", "boolean", "prefix"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val keywordContract = MyBatisInvocationContractFactory.build(keywordSource)
        assertFalse(keywordContract.isPreparationBlocked)
        assertEquals(
            keywordContract.requirements.map { it.id },
            keywordContract.requirements
                .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
                .map { it.id },
        )
        val keywordExec = xmlSuccess(
            request(
                keywordSource,
                keywordContract,
                environment(
                    keywordContract,
                    listOf(
                        keywordContract.requirements[0].id to InputValue.BooleanValue(false),
                        keywordContract.requirements[1].id to InputValue.Text("col"),
                    ),
                ),
            ),
        )
        assertMatchesStock(keywordSource, mapOf("prefix" to false, "suffix" to "col"), keywordExec)
        assertEquals("SELECT col FROM t", normalizeSql(keywordExec.sqlWithPlaceholders))

        // Branch-state compaction (>32 states) must not lose a possible
        // alias shadow for raw attribution.
        val conditionalBinds = (1..6).joinToString("\n") { index ->
            if (index == 1) {
                "<if test=\"flag\"><bind name=\"column\" value=\"suffix\"/></if>"
            } else {
                "<if test=\"flag\"><bind name=\"b$index\" value=\"suffix\"/></if>"
            }
        }
        val compactionSource = xmlSource(
            body = """
                <select id="find">
                    $conditionalBinds
                    SELECT ${rawOpen}prefix + column} FROM t
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "flag", "boolean", "flag"),
                parameter(1, "prefix", "java.lang.String", "prefix"),
                parameter(2, "column", "java.lang.String", "column"),
                parameter(3, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val compactionContract = MyBatisInvocationContractFactory.build(compactionSource)
        assertFalse(compactionContract.isPreparationBlocked)
        val compactionRawIds = compactionContract.requirements
            .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
            .map { it.id }
        assertTrue(compactionContract.requirements[3].id in compactionRawIds)

        // The same raw expression before and after shadowing aggregates
        // evidence per requirement instead of rejecting the valid contract.
        val repeatedSource = xmlSource(
            body = """
                <select id="find">
                    SELECT ${rawOpen}column}, <bind name="column" value="suffix"/>${rawOpen}column} FROM t
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "column", "java.lang.String", "column"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val repeatedContract = MyBatisInvocationContractFactory.build(repeatedSource)
        assertFalse(repeatedContract.isPreparationBlocked)
        val repeatedExec = xmlSuccess(
            request(
                repeatedSource,
                repeatedContract,
                environment(
                    repeatedContract,
                    listOf(
                        repeatedContract.requirements[0].id to InputValue.Text("first_col"),
                        repeatedContract.requirements[1].id to InputValue.Text("second_col"),
                    ),
                ),
            ),
        )
        assertMatchesStock(
            repeatedSource,
            mapOf("column" to "first_col", "suffix" to "second_col"),
            repeatedExec,
        )
        assertEquals(
            "SELECT first_col, second_col FROM t",
            normalizeSql(repeatedExec.sqlWithPlaceholders),
        )

        // Unterminated indexed quoted name fails closed instead of throwing.
        // The annotation path captures the raw token with a regex, so the
        // expression reaching rawExpressionRoots is exactly "['a\\".
        val malformedFixture = javaFixture(
            sql = "SELECT ${rawOpen}['a\\} FROM t",
            parameters = listOf(
                parameter(0, "prefix", "java.lang.String", "prefix"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val malformedContract = MyBatisInvocationContractFactory.build(malformedFixture.source)
        assertEquals(2, malformedContract.requirements.size)
        assertEquals(
            malformedContract.requirements.map { it.id },
            malformedContract.requirements
                .filter { InputUsageKind.RAW_INTERPOLATION in it.usageKinds }
                .map { it.id },
        )

        // The XML capture path treats the escaped closer as literal text
        // (stock GenericTokenParser semantics); it must neither throw nor
        // manufacture a raw requirement.
        val malformedXmlSource = xmlSource(
            body = "<select id=\"find\">SELECT ${rawOpen}['a\\} FROM t</select>",
            mapperParameters = listOf(
                parameter(0, "prefix", "java.lang.String", "prefix"),
                parameter(1, "suffix", "java.lang.String", "suffix"),
            ),
        )
        val malformedXmlContract = MyBatisInvocationContractFactory.build(malformedXmlSource)
        assertEquals(2, malformedXmlContract.requirements.size)
        assertTrue(
            malformedXmlContract.requirements.none {
                InputUsageKind.RAW_INTERPOLATION in it.usageKinds
            },
        )
        val malformedXmlExec = xmlSuccess(
            request(
                malformedXmlSource,
                malformedXmlContract,
                environment(
                    malformedXmlContract,
                    malformedXmlContract.requirements.map { it.id to InputValue.Text("col") },
                ),
            ),
        )
        assertEquals(
            "SELECT ${rawOpen}['a\\} FROM t",
            normalizeSql(malformedXmlExec.sqlWithPlaceholders),
        )
        assertTrue(malformedXmlExec.rawInterpolations.isEmpty())
    }

    @Test
    fun branchStateCopyWorkIsBoundedAndSequentialBindsStayLinear() {
        val binds = (1..2_000).joinToString("\n") { index ->
            "<bind name=\"b$index\" value=\"'v$index'\"/>"
        }
        val sequentialSource = xmlSource(
            body = "<select id=\"find\">$binds SELECT 1</select>",
            mapperParameters = emptyList(),
        )
        val sequentialContract = MyBatisInvocationContractFactory.build(sequentialSource)
        assertFalse(sequentialContract.isPreparationBlocked)
        assertTrue(sequentialContract.requirements.isEmpty())

        val branches = (1..2_000).joinToString("\n") {
            "<when test=\"flag\"> </when>"
        }
        val adversarialSource = xmlSource(
            body = "<select id=\"find\">$binds<choose>$branches</choose>SELECT 1</select>",
        )
        val adversarialContract = MyBatisInvocationContractFactory.build(adversarialSource)
        assertTrue(adversarialContract.isPreparationBlocked)
    }

    @Test
    fun conditionalBindOverrideInvalidatesConstantRawSuppression() {
        val source = xmlSource(
            body = """
                <sql id="frag">
                    <bind name="${rawOpen}alias}" value="'id'"/>
                    <if test="flag"><bind name="${rawOpen}alias}" value="column"/></if>
                    SELECT ${rawOpen}v}
                </sql>
                <select id="find">
                    <include refid="frag">
                        <property name="alias" value="v"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            input.usageKinds,
        )
        assertTrue(
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .any { it.kind == InputKind.RAW_INTERPOLATION && it.expression == "v" },
        )
    }

    @Test
    fun propertyNamedBindWithCallerDerivedValuePreservesRawInterpolationEvidence() {
        val source = xmlSource(
            body = """
                <sql id="frag">
                    <bind name="${rawOpen}alias}" value="column"/>
                    SELECT ${rawOpen}v}
                </sql>
                <select id="find">
                    <include refid="frag">
                        <property name="alias" value="v"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            input.usageKinds,
        )
        assertEquals(
            listOf("v"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.RAW_INTERPOLATION }
                .map { it.expression },
        )
        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf("column" to InputValue.Text("caller_col")),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("column" to "caller_col"), execution)
        assertEquals("SELECT caller_col", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(input.id), execution.rawInterpolations.map { it.requirementId })
    }

    @Test
    fun multiParameterMapperWithCallerDerivedBindAliasPreparesWithRawApproval() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="v" value="column"/>
                    SELECT ${rawOpen}v} WHERE id = #{id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
            mapperParameters = listOf(
                parameter(0, "column", "java.lang.String", "column"),
                parameter(1, "id", "long", "id"),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertEquals(2, contract.requirements.size)
        assertTrue(contract.requirements.all { InputUsageKind.RAW_INTERPOLATION in it.usageKinds })

        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        contract.requirements[0].id to InputValue.Text("name"),
                        contract.requirements[1].id to integer(7),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("column" to "name", "id" to 7L), execution)
        assertEquals("SELECT name WHERE id = ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(integer(7)), execution.orderedBindings.map { it.value })
        assertEquals(contract.requirements.map { it.id }, execution.rawInterpolations.map { it.requirementId })
    }

    @Test
    fun conditionalBindDoesNotDropSubsequentBoundPlaceholderEvidence() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <if test="flag"><bind name="x" value="'a'"/></if>
                    SELECT #{x,jdbcType=VARCHAR}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        val boundEvidence = input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("x"), boundEvidence)

        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf("flag" to InputValue.BooleanValue(false), "x" to InputValue.Text("caller")),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("flag" to false, "x" to "caller"), execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(InputValue.Text("caller")), execution.orderedBindings.map { it.value })
    }

    @Test
    fun backslashEscapedRawOpenerInRootSqlStillActivatesDeferredBindEvidence() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="sort" value="'#{picked,jdbcType=BIGINT}'"/>
                    SELECT \${rawOpen}sort}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        val boundEvidence = input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("picked"), boundEvidence)

        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(contract, listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42))))),
            ),
        )
        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertEquals("SELECT ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
    }

    @Test
    fun substitutedBindNamePreservesWhitespaceAndDoesNotSuppressTrimmedCallerRawUse() {
        val source = xmlSource(
            body = """
                <sql id="frag">
                    <bind name="${rawOpen}alias}" value="'fixed'"/>
                    SELECT ${rawOpen}v}, #{id,jdbcType=BIGINT}
                </sql>
                <select id="find">
                    <include refid="frag">
                        <property name="alias" value=" v "/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            input.usageKinds,
        )
        val execution = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf("v" to InputValue.Text("caller_col"), "id" to integer(42)),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("v" to "caller_col", "id" to 42L), execution)
        assertEquals("SELECT caller_col, ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf(input.id), execution.rawInterpolations.map { it.requirementId })
    }

    @Test
    fun constantBindContainingHashOrMethodCallPreservesCallerInputAndRawEvidence() {
        val hashBoundarySource = xmlSource(
            body = """
                <sql id="frag">
                    <bind name="${rawOpen}alias}" value="'#'"/>
                    ${rawOpen}h}{picked,jdbcType=BIGINT}
                </sql>
                <select id="find">
                    SELECT <include refid="frag">
                        <property name="alias" value="h"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val hashContract = MyBatisInvocationContractFactory.build(hashBoundarySource)
        assertFalse(hashContract.isPreparationBlocked)
        val hashInput = hashContract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), hashInput.usageKinds)
        assertEquals(
            listOf(InputKind.BOUND to "picked"),
            hashInput.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .map { it.kind to it.expression },
        )
        val hashExec = xmlSuccess(
            request(
                hashBoundarySource,
                hashContract,
                environment(hashContract, listOf(hashInput.id to InputValue.ObjectValue(mapOf("picked" to integer(42))))),
            ),
        )
        assertMatchesStock(hashBoundarySource, mapOf("picked" to 42L), hashExec)
        assertEquals("SELECT ?", normalizeSql(hashExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), hashExec.orderedBindings.map { it.value })

        val methodCallSource = xmlSource(
            body = """
                <sql id="frag">
                    <bind name="${rawOpen}alias}" value="'id'"/>
                    SELECT ${rawOpen}v.concat(column)}, #{id,jdbcType=BIGINT}
                </sql>
                <select id="find">
                    <include refid="frag">
                        <property name="alias" value="v"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val methodContract = MyBatisInvocationContractFactory.build(methodCallSource)
        assertFalse(methodContract.isPreparationBlocked)
        val methodInput = methodContract.requirements.single()
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            methodInput.usageKinds,
        )
        // The contract still preserves caller/raw evidence, but the Layer 1
        // sandbox admission (#637) refuses OGNL method invocation (ASTMethod)
        // before preparation, so this shape now fails closed typed instead of
        // executing like stock MyBatis.
        val methodResult = XmlMapperPreparationEngine.prepare(
            request(
                methodCallSource,
                methodContract,
                environment(
                    methodContract,
                    listOf(
                        methodInput.id to InputValue.ObjectValue(
                            mapOf("column" to InputValue.Text("_caller"), "id" to integer(42)),
                        ),
                    ),
                ),
            ),
        )
        val methodFailure = (methodResult as PreparationResult.Failed).failure
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, methodFailure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", methodFailure.code)
        assertEquals("ASTMethod", methodFailure.bindingProperty)
    }

    @Test
    fun harmlessConstantBindLiteralsKeepZeroArgumentAndXmlOnlyExecutionCallerFree() {
        val zeroArgEmptySuffix = xmlSource(
            body = """
                <select id="find">
                    <bind name="suffix" value="''"/>
                    SELECT 1 ${rawOpen}suffix}
                </select>
            """.trimIndent(),
            mapperParameters = emptyList(),
        )
        val zeroArgContract = MyBatisInvocationContractFactory.build(zeroArgEmptySuffix)
        assertFalse(zeroArgContract.isPreparationBlocked)
        assertTrue(zeroArgContract.requirements.isEmpty())
        val zeroArgExec = xmlSuccess(
            request(zeroArgEmptySuffix, zeroArgContract, environment(zeroArgContract, emptyList())),
        )
        assertMatchesStock(zeroArgEmptySuffix, null, zeroArgExec)
        assertEquals("SELECT 1", normalizeSql(zeroArgExec.sqlWithPlaceholders))
        assertTrue(zeroArgExec.rawInterpolations.isEmpty())

        assertZeroInputMatchesStock(
            """
                <select id="find">
                    <bind name="suffix" value="''"/>
                    <bind name="hash" value="'#'"/>
                    SELECT 1 ${rawOpen}suffix}, '${rawOpen}hash}'
                </select>
            """.trimIndent(),
            "SELECT 1 , '#'",
        )
    }

    @Test
    fun decimalAndScientificBindLiteralsRemainCallerFreeForZeroArgAndXmlOnlyStatements() {
        for (literal in listOf("1.5", "1e3", "2.5f", "0.25d")) {
            val zeroArgSource = xmlSource(
                body = """
                    <select id="find">
                        <bind name="rate" value="$literal"/>
                        SELECT ${rawOpen}rate}
                    </select>
                """.trimIndent(),
                mapperParameters = emptyList(),
            )
            val zeroArgContract = MyBatisInvocationContractFactory.build(zeroArgSource)
            assertFalse(zeroArgContract.isPreparationBlocked)
            assertTrue(zeroArgContract.requirements.isEmpty())
            val zeroArgExec = xmlSuccess(
                request(zeroArgSource, zeroArgContract, environment(zeroArgContract, emptyList())),
            )
            assertMatchesStock(zeroArgSource, null, zeroArgExec)
            assertTrue(zeroArgExec.rawInterpolations.isEmpty())

            val xmlOnlySource = xmlSource(
                body = """
                    <select id="find">
                        <bind name="rate" value="$literal"/>
                        SELECT ${rawOpen}rate}
                    </select>
                """.trimIndent(),
            )
            val xmlOnlyContract = MyBatisInvocationContractFactory.build(xmlOnlySource)
            assertFalse(xmlOnlyContract.isPreparationBlocked)
            assertTrue(xmlOnlyContract.requirements.isEmpty())
            val xmlOnlyExec = xmlSuccess(
                request(xmlOnlySource, xmlOnlyContract, environment(xmlOnlyContract, emptyList())),
            )
            assertMatchesStock(xmlOnlySource, null, xmlOnlyExec)
            assertTrue(xmlOnlyExec.rawInterpolations.isEmpty())
        }
    }

    @Test
    fun exhaustiveChooseConstantBindPreservesAllSelectedBoundFieldNames() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag"><bind name="field" value="'primaryId'"/></when>
                        <otherwise><bind name="field" value="'fallbackId'"/></otherwise>
                    </choose>
                    SELECT #{${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("primaryId", "fallbackId"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.BOUND }
                .map { it.expression },
        )

        val trueExec = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf(
                                "flag" to InputValue.BooleanValue(true),
                                "primaryId" to integer(10),
                                "fallbackId" to integer(20),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("flag" to true, "primaryId" to 10L, "fallbackId" to 20L), trueExec)
        assertEquals(listOf(integer(10)), trueExec.orderedBindings.map { it.value })
        assertTrue(trueExec.rawInterpolations.isEmpty())
    }

    @Test
    fun correlatedReusedAndOverBudgetConstantBindBranchesMaintainExactOrFailClosedContracts() {
        // 1. Same 2-valued bind reused 5 times in one SQL text node keeps both fields (no 2^5 blow-up)
        val reusedSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag"><bind name="field" value="'primaryId'"/></when>
                        <otherwise><bind name="field" value="'fallbackId'"/></otherwise>
                    </choose>
                    SELECT #{${rawOpen}field},jdbcType=BIGINT},
                           #{${rawOpen}field},jdbcType=BIGINT},
                           #{${rawOpen}field},jdbcType=BIGINT},
                           #{${rawOpen}field},jdbcType=BIGINT},
                           #{${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val reusedContract = MyBatisInvocationContractFactory.build(reusedSource)
        assertFalse(reusedContract.isPreparationBlocked)
        val reusedFields = reusedContract.requirements.single().provenance.evidence
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
            .toSet()
        assertEquals(setOf("primaryId", "fallbackId"), reusedFields)

        // 2. Correlated parent + field binds from the same choose branch emit zero cross-pairs
        val correlatedSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag">
                            <bind name="parent" value="'customer'"/>
                            <bind name="field" value="'customerId'"/>
                        </when>
                        <otherwise>
                            <bind name="parent" value="'order'"/>
                            <bind name="field" value="'orderId'"/>
                        </otherwise>
                    </choose>
                    SELECT #{${rawOpen}parent}.${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val correlatedContract = MyBatisInvocationContractFactory.build(correlatedSource)
        assertFalse(correlatedContract.isPreparationBlocked)
        val correlatedFields = correlatedContract.requirements.single().provenance.evidence
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("customer.customerId", "order.orderId"), correlatedFields)

        // 3. Exhaustive 9-branch choose preserves all 9 selectable bound fields
        val nineBranches = (1..8).joinToString("\n") { i ->
            """<when test="branch == $i"><bind name="field" value="'id$i'"/></when>"""
        } + """\n<otherwise><bind name="field" value="'id9'"/></otherwise>"""
        val nineSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        $nineBranches
                    </choose>
                    SELECT #{${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val nineContract = MyBatisInvocationContractFactory.build(nineSource)
        assertFalse(nineContract.isPreparationBlocked)
        val nineFields = nineContract.requirements.single().provenance.evidence
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals((1..9).map { "id$it" }, nineFields)

        // 4. Over-budget (>32) choose branches fail closed when entering #{...}, while staying caller-free outside #{...}
        val manyBranches = (1..34).joinToString("\n") { i ->
            """<when test="branch == $i"><bind name="field" value="'id$i'"/></when>"""
        } + """\n<otherwise><bind name="field" value="'id35'"/></otherwise>"""
        val overBudgetBoundSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        $manyBranches
                    </choose>
                    SELECT #{${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val overBudgetBoundContract = MyBatisInvocationContractFactory.build(overBudgetBoundSource)
        assertTrue(overBudgetBoundContract.isPreparationBlocked)
        assertEquals(
            listOf("xml-preparation-projection-include-unsupported"),
            overBudgetBoundContract.blockingProblems.map { it.code },
        )

        val overBudgetOrderSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        $manyBranches
                    </choose>
                    SELECT 1 AS ${rawOpen}field}
                </select>
            """.trimIndent(),
        )
        val overBudgetOrderContract = MyBatisInvocationContractFactory.build(overBudgetOrderSource)
        assertFalse(overBudgetOrderContract.isPreparationBlocked)
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER),
            overBudgetOrderContract.requirements.single().usageKinds,
        )
    }

    @Test
    fun widenedEmptyStringAlternativeFailsClosedInBoundPlaceholderAndCorrelatedBranchInternalBindStaysHidden() {
        // 1. Widened empty-string alternative ('' vs 'billing') across >32 states fails closed in #{${prefix}Id}
        val unrelatedIfs = (1..5).joinToString("\n") { i ->
            """<if test="f$i"><bind name="k$i" value="'v$i'"/></if>"""
        }
        val widenedPrefixBound = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag"><bind name="prefix" value="''"/></when>
                        <otherwise><bind name="prefix" value="'billing'"/></otherwise>
                    </choose>
                    $unrelatedIfs
                    SELECT #{${rawOpen}prefix}Id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val widenedBoundContract = MyBatisInvocationContractFactory.build(widenedPrefixBound)
        assertTrue(widenedBoundContract.isPreparationBlocked)
        assertEquals(
            listOf("xml-preparation-projection-include-unsupported"),
            widenedBoundContract.blockingProblems.map { it.code },
        )

        // Same widened empty-string alternative in harmless SQL text remains non-raw & unblocked
        val widenedPrefixHarmless = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag"><bind name="prefix" value="''"/></when>
                        <otherwise><bind name="prefix" value="'billing'"/></otherwise>
                    </choose>
                    $unrelatedIfs
                    SELECT 1 AS ${rawOpen}prefix}col
                </select>
            """.trimIndent(),
        )
        val widenedHarmlessContract = MyBatisInvocationContractFactory.build(widenedPrefixHarmless)
        assertFalse(widenedHarmlessContract.isPreparationBlocked)
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER),
            widenedHarmlessContract.requirements.single().usageKinds,
        )

        // 2. Branch-local internal bind selected by the same choose branch is NOT exposed as a caller field
        val correlatedInternalSource = xmlSource(
            body = """
                <select id="find">
                    <choose>
                        <when test="flag">
                            <bind name="localId" value="42"/>
                            <bind name="field" value="'localId'"/>
                        </when>
                        <otherwise>
                            <bind name="field" value="'fallbackId'"/>
                        </otherwise>
                    </choose>
                    SELECT #{${rawOpen}field},jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val correlatedContract = MyBatisInvocationContractFactory.build(correlatedInternalSource)
        assertFalse(correlatedContract.isPreparationBlocked)
        val correlatedInput = correlatedContract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), correlatedInput.usageKinds)
        val boundFields = correlatedInput.provenance.evidence
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("fallbackId"), boundFields)

        val localBranchExec = xmlSuccess(
            request(
                correlatedInternalSource,
                correlatedContract,
                environment(
                    correlatedContract,
                    listOf(correlatedInput.id to InputValue.ObjectValue(mapOf("flag" to InputValue.BooleanValue(true)))),
                ),
            ),
        )
        assertMatchesStock(correlatedInternalSource, mapOf("flag" to true), localBranchExec)
        assertEquals("SELECT ?", normalizeSql(localBranchExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(42)), localBranchExec.orderedBindings.map { it.value })

        val fallbackBranchExec = xmlSuccess(
            request(
                correlatedInternalSource,
                correlatedContract,
                environment(
                    correlatedContract,
                    listOf(
                        correlatedInput.id to InputValue.ObjectValue(
                            mapOf("flag" to InputValue.BooleanValue(false), "fallbackId" to integer(99)),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(correlatedInternalSource, mapOf("flag" to false, "fallbackId" to 99L), fallbackBranchExec)
        assertEquals("SELECT ?", normalizeSql(fallbackBranchExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(99)), fallbackBranchExec.orderedBindings.map { it.value })
    }

    @Test
    fun widenedOptionalConstantBindFailsClosedInBoundPlaceholderWhilePreservingRawUseOutside() {
        val unrelatedNonConstantIfs = (1..5).joinToString("\n") { i ->
            """<if test="f$i"><bind name="k$i" value="value$i"/></if>"""
        }
        val optionalBoundSource = xmlSource(
            body = """
                <select id="find">
                    <if test="flag"><bind name="prefix" value="'billing'"/></if>
                    $unrelatedNonConstantIfs
                    SELECT #{${rawOpen}prefix}Id,jdbcType=BIGINT}
                </select>
            """.trimIndent(),
        )
        val optionalBoundContract = MyBatisInvocationContractFactory.build(optionalBoundSource)
        assertTrue(optionalBoundContract.isPreparationBlocked)
        assertEquals(
            listOf("xml-preparation-projection-include-unsupported"),
            optionalBoundContract.blockingProblems.map { it.code },
        )

        val optionalRawSource = xmlSource(
            body = """
                <select id="find">
                    <if test="flag"><bind name="prefix" value="'billing'"/></if>
                    $unrelatedNonConstantIfs
                    SELECT 1 AS ${rawOpen}prefix}col
                </select>
            """.trimIndent(),
        )
        val optionalRawContract = MyBatisInvocationContractFactory.build(optionalRawSource)
        assertFalse(optionalRawContract.isPreparationBlocked)
        val input = optionalRawContract.requirements.single()
        assertEquals(
            setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION),
            input.usageKinds,
        )
        assertTrue(
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .any { it.kind == InputKind.RAW_INTERPOLATION && it.expression == "prefix" },
        )
    }

    @Test
    fun foreachScopedNameConditionallyBoundBeforeLoopPreservesPostLoopBoundEvidence() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <if test="flag"><bind name="item" value="'bound_x'"/></if>
                    SELECT <foreach collection="ids" item="item" separator=",">#{item,jdbcType=BIGINT}</foreach>, #{item,jdbcType=VARCHAR}
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        val boundFields = input.provenance.evidence
            .filterIsInstance<InputEvidence.Placeholder>()
            .filter { it.kind == InputKind.BOUND }
            .map { it.expression }
        assertEquals(listOf("item"), boundFields)

        val falseExec = xmlSuccess(
            request(
                source,
                contract,
                environment(
                    contract,
                    listOf(
                        input.id to InputValue.ObjectValue(
                            mapOf(
                                "flag" to InputValue.BooleanValue(false),
                                "ids" to InputValue.ListValue(listOf(integer(1))),
                                "item" to InputValue.Text("caller"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertMatchesStock(source, mapOf("flag" to false, "ids" to listOf(1L), "item" to "caller"), falseExec)
        assertEquals("SELECT ? , ?", normalizeSql(falseExec.sqlWithPlaceholders))
        assertEquals(listOf(integer(1), InputValue.Text("caller")), falseExec.orderedBindings.map { it.value })
    }

    @Test
    fun escapedBoundTokensInFixedIncludesDoNotManufactureCallerInput() {
        // Stock GenericTokenParser treats the backslash immediately before the opener
        // as an escape even when another backslash precedes it.
        for (escape in listOf("\\", "\\\\")) {
            assertZeroInputMatchesStock(
                """
                    <sql id="literal">'${escape}#{picked}'</sql>
                    <select id="find">
                        SELECT <include refid="literal"><property name="picked" value="value"/></include>
                    </select>
                """.trimIndent(),
                "SELECT '${escape.dropLast(1)}#{picked}'",
            )
        }
    }

    @Test
    fun escapedBoundTokensDoNotHideARealSameNamedBindingInCdata() {
        val source = xmlSource(
            body = """
                <sql id="literal">'\#{ghost}', <![CDATA[#{picked,jdbcType=BIGINT}]]>, '\#{picked}'</sql>
                <select id="find">
                    SELECT <include refid="literal"><property name="picked" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER), input.usageKinds)
        assertEquals(
            listOf("picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .filter { it.kind == InputKind.BOUND }
                .map { it.expression },
        )
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to integer(42)))),
        )
        val execution = xmlSuccess(request(source, contract, environment))

        assertMatchesStock(source, mapOf("picked" to 42L), execution)
        assertTrue(execution.sqlWithPlaceholders.contains("'#{ghost}'"))
        assertTrue(execution.sqlWithPlaceholders.contains("'#{picked}'"))
        assertEquals(listOf("picked"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    @Test
    fun includeLiteralPropertyMatchingUsesTheExactStockWhitespaceKey() {
        for (key in listOf("picked", " picked ")) {
            assertZeroInputMatchesStock(
                """
                    <sql id="literal">'${rawOpen}$key}'</sql>
                    <select id="find">
                        SELECT <include refid="literal"><property name="$key" value="literal"/></include>
                    </select>
                """.trimIndent(),
                "SELECT 'literal'",
            )
        }
    }

    @Test
    fun mismatchedIncludePropertyWhitespacePreservesRuntimeRawCallerEvidence() {
        for ((name, token) in listOf(" picked " to "picked", "picked" to " picked ")) {
            val source = xmlSource(
                body = """
                    <sql id="literal">'${rawOpen}$token}'</sql>
                    <select id="find">
                        SELECT <include refid="literal"><property name="$name" value="literal"/></include>
                    </select>
                """.trimIndent(),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            assertFalse(contract.isPreparationBlocked)
            assertEquals(1, contract.requirements.size)
            val input = contract.requirements.single()
            assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION), input.usageKinds)
            assertEquals(
                listOf("picked"),
                input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                    .filter { it.kind == InputKind.RAW_INTERPOLATION }.map { it.expression },
            )
            val environment = environment(
                contract,
                listOf(input.id to InputValue.ObjectValue(mapOf("picked" to InputValue.Text("caller")))),
            )
            val execution = xmlSuccess(request(source, contract, environment))

            assertMatchesStock(source, mapOf("picked" to "caller"), execution)
            assertEquals("SELECT 'caller'", normalizeSql(execution.sqlWithPlaceholders))
            assertTrue(execution.orderedBindings.isEmpty())
            assertEquals(listOf(input.id), execution.rawInterpolations.map { it.requirementId })
        }
    }

    @Test
    fun mismatchedIncludePropertyWhitespacePreservesRawAndBoundProvenance() {
        val source = xmlSource(
            body = """
                <sql id="literal">'${rawOpen}picked}', #{id,jdbcType=BIGINT}</sql>
                <select id="find">
                    SELECT <include refid="literal"><property name=" picked " value="literal"/></include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        val input = contract.requirements.single()
        assertEquals(setOf(InputUsageKind.BOUND_PLACEHOLDER, InputUsageKind.RAW_INTERPOLATION), input.usageKinds)
        assertEquals(
            setOf(InputKind.BOUND to "id", InputKind.RAW_INTERPOLATION to "picked"),
            input.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
                .map { it.kind to it.expression }.toSet(),
        )
        val environment = environment(
            contract,
            listOf(input.id to InputValue.ObjectValue(mapOf("picked" to InputValue.Text("caller"), "id" to integer(42)))),
        )
        val execution = xmlSuccess(request(source, contract, environment))

        assertMatchesStock(source, mapOf("picked" to "caller", "id" to 42L), execution)
        assertEquals("SELECT 'caller', ?", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(listOf("id"), execution.orderedBindings.map { it.property })
        assertEquals(listOf(integer(42)), execution.orderedBindings.map { it.value })
        assertEquals(listOf(input.id), execution.rawInterpolations.map { it.requirementId })
    }

    private fun assertZeroInputMatchesStock(body: String, expectedSql: String) {
        val source = xmlSource(body)
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())
        val execution = xmlSuccess(request(source, contract, environment(contract, emptyList())))

        assertMatchesStock(source, null, execution)
        assertEquals(expectedSql, normalizeSql(execution.sqlWithPlaceholders))
        assertTrue(execution.orderedBindings.isEmpty())
        assertTrue(execution.rawInterpolations.isEmpty())
    }

    private fun assertMatchesStock(
        source: XmlMapperPreparationSource,
        parameterObject: Any?,
        execution: PreparedExecution,
    ) {
        val configuration = Configuration()
        val snapshot = source.sourceGraph.sourceSnapshots.single()
        snapshot.content.byteInputStream().use { input ->
            XMLMapperBuilder(input, configuration, snapshot.fileId.value, configuration.sqlFragments).parse()
        }
        val id = source.sourceGraph.rootStatement.id as XmlStatementId
        val stock = configuration.getMappedStatement("${id.namespace}.${id.statementId}").getBoundSql(parameterObject)

        assertEquals(normalizeSql(stock.sql), normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(stock.parameterMappings.map { it.property }, execution.orderedBindings.map { it.property })
    }

    private fun collectionCase(
        methodName: String,
        declaredType: String,
        value: InputValue,
        runtimeValue: Any,
        requiredAliases: Set<String>,
    ) {
        val fixture = javaFixture(
            sql = "SELECT 1",
            parameters = listOf(parameter(0, "ids", declaredType, null)),
        )
        val actual = normalizeRuntime(payload(fixture.source, mapOf(0 to value)).parameterObject) as Map<*, *>
        val method = method(methodName)
        val expected = normalizeRuntime(
            ParamNameResolver(Configuration(), method, method.declaringClass)
                .getNamedParams(arrayOf(runtimeValue)),
        ) as Map<*, *>

        for (alias in requiredAliases) {
            assertTrue("stock ParamNameResolver missing $alias", expected.containsKey(alias))
            assertTrue("P2 payload missing $alias", actual.containsKey(alias))
            assertEquals(expected[alias], actual[alias])
        }
    }

    private fun payload(
        source: PreparationSource,
        valuesByParameterIndex: Map<Int, InputValue>,
    ): MyBatisInvocationParameterObjectFactory.Ready {
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(
            "fixture contract blocked: " + contract.blockingProblems.map { it.code },
            contract.isPreparationBlocked,
        )
        val provided = contract.requirements.map { requirement ->
            val parameter = requirement.provenance.evidence
                .filterIsInstance<InputEvidence.MapperMethodParameter>()
                .single()
            ProvidedInput(
                requirement.id,
                requireNotNull(valuesByParameterIndex[parameter.index]),
                ExecutionInputOrigin.USER_ENTERED,
            )
        }
        val environment = (InputEnvironment.validate(contract, provided) as InputEnvironmentResult.Success).environment
        val request = request(source, contract, environment)
        return when (val result = MyBatisInvocationParameterObjectFactory.create(request)) {
            is MyBatisInvocationParameterObjectFactory.Result.Success -> result.payload
            is MyBatisInvocationParameterObjectFactory.Result.Failed ->
                throw AssertionError("expected payload success: " + result.failure)
        }
    }

    private fun request(
        source: PreparationSource,
        contract: ParameterContract,
        environment: InputEnvironment,
    ): MyBatisPreparationRequest =
        (MyBatisPreparationRequest.create(source, contract, environment) as PreparationRequestResult.Ready).request

    private fun environment(
        contract: ParameterContract,
        values: List<Pair<InputRequirementId, InputValue>>,
    ): InputEnvironment {
        val result = InputEnvironment.validate(
            contract,
            values.map { (id, value) -> ProvidedInput(id, value, ExecutionInputOrigin.USER_ENTERED) },
        )
        assertTrue("input environment must validate: " + result, result is InputEnvironmentResult.Success)
        return (result as InputEnvironmentResult.Success).environment
    }

    private fun xmlSuccess(request: MyBatisPreparationRequest) =
        when (val result = XmlMapperPreparationEngine.prepare(request)) {
            is PreparationResult.Success -> result.execution
            is PreparationResult.Failed -> throw AssertionError(
                "expected XML preparation success, got kind=" + result.failure.kind +
                    ", code=" + result.failure.code +
                    ", property=" + result.failure.bindingProperty +
                    ", diagnostic=" + result.failure.diagnosticType,
            )
        }

    private fun javaFixture(
        sql: String,
        parameters: List<JavaMethodParameterMetadata>,
    ): JavaFixture {
        val fileId = SourceFileId("fixture/OracleMapper.java")
        val statementId = JavaStatementId(
            fileId,
            "fixture.OracleMapper",
            MethodSignature("query", parameters.map { it.typeIdentity }),
        )
        val snapshot = SourceSnapshot(fileId, SourceRevision("java-r1"), "authoritative-java-source")
        val graph = StatementSourceGraph(
            CapturedStatement(statementId, StatementKind.SELECT, SourceRange(0, snapshot.content.length)),
            listOf(snapshot),
            emptyList(),
        )
        return JavaFixture(
            PreparationSource.JavaAnnotation(
                JavaAnnotationStatementCapture(graph, listOf(sql), parameters),
            ),
        )
    }

    private fun xmlSource(
        body: String,
        mapperParameters: List<JavaMethodParameterMetadata>? = null,
    ): XmlMapperPreparationSource {
        val xmlFile = SourceFileId("vfs:/mapper.xml")
        val xmlRevision = SourceRevision("xml-r1")
        val statementId = XmlStatementId(xmlFile, "fixture.Mapper", "find")
        val content =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n" +
                "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n" +
                "<mapper namespace=\"fixture.Mapper\">\n" +
                body +
                "\n</mapper>"
        val graph = StatementSourceGraph(
            CapturedStatement(statementId, StatementKind.SELECT, SourceRange(0, content.length)),
            listOf(SourceSnapshot(xmlFile, xmlRevision, content)),
            emptyList(),
        )
        val mapperMethod = mapperParameters?.let { parameters ->
            val javaSource = SourceSnapshot(
                SourceFileId("vfs:/Mapper.java"),
                SourceRevision("java-r1"),
                "x".repeat(256),
            )
            XmlMapperMethodCapture(
                statementId,
                javaSource,
                SourceRange(20, 120),
                parameters,
            )
        }
        return XmlMapperPreparationSource(graph, mapperMethod = mapperMethod)
    }

    private fun parameter(
        index: Int,
        sourceName: String,
        type: String,
        alias: String?,
    ) = JavaMethodParameterMetadata(index, sourceName, JavaTypeIdentity(type), alias)

    private fun method(name: String): Method =
        OracleParameterMapper::class.java.methods.single { it.name == name }

    private fun integer(value: Long): InputValue.IntegerValue =
        InputValue.IntegerValue(BigInteger.valueOf(value))

    private fun normalizeSql(sql: String): String =
        sql.trim().replace(Regex("\\s+"), " ")

    private fun normalizeRuntime(value: Any?): Any? = when {
        value == null -> null
        value is Map<*, *> -> value.entries
            .sortedBy { it.key.toString() }
            .associate { it.key to normalizeRuntime(it.value) }
        value is Iterable<*> -> value.map(::normalizeRuntime)
        value.javaClass.isArray -> (0 until ReflectArray.getLength(value))
            .map { index -> normalizeRuntime(ReflectArray.get(value, index)) }
        else -> value
    }

    private data class JavaFixture(val source: PreparationSource.JavaAnnotation)
}
