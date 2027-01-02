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
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidationResult
import com.algorist.zMyBatis.core.materialization.SqlLexicalContextValidator
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputCodec
import com.algorist.zMyBatis.core.input.InputDecodeResult
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputEvidence
import com.algorist.zMyBatis.core.input.InputProvenance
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
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementCapture
import com.algorist.zMyBatis.core.source.JavaDtoProperties
import com.algorist.zMyBatis.core.source.JavaEnumMetadata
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
import java.lang.reflect.InaccessibleObjectException
import java.lang.reflect.Method
import java.math.BigInteger
import org.apache.ibatis.builder.BuilderException
import org.apache.ibatis.reflection.ParamNameResolver
import org.apache.ibatis.reflection.ReflectionException
import org.apache.ibatis.reflection.Reflector
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver
import org.apache.ibatis.session.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val COLLECTION_ALIAS = "collection"
private const val BYTE_ARRAY_METHOD = "bytes"
private const val ARRAY_ALIAS = "array"
private const val BOXED_LONG = "java.lang.Long"
private const val LONG_LIST_TYPE = "java.util.List<java.lang.Long>"
private const val VALUE_ALIAS = "value"
private const val DTO_FIELD = "field"
private const val ENABLED = "enabled"
private const val STATUS_PARAM = "status"
private const val ORDINAL_PROPERTY = "ordinal"
private const val PARAMETER_NOT_NULL = "_parameter != null"
private const val DTO_PROPERTY_UNPROVEN = "mybatis-dto-property-type-unproven"
private const val QUERY_PARAM = "query"
private const val IGNORED_VALUE = "ignored"
private const val FIXTURE_QUERY = "fixture.Query"

class P2CallerAuthorityParityTest {
    private val rawOpen = String(charArrayOf(36.toChar(), 123.toChar()))

    @Test
    fun javaObjectElementsPreserveExplicitMapsAndRejectAmbiguousDescendants() {
        val source = javaFixture(
            sql = """<script>SELECT 1 <if test="rows[0].group.size > 0">WHERE active = 1</if></script>""",
            parameters = listOf(parameter(0, "rows", "java.util.List<java.lang.Object>", "rows")),
        ).source
        val contract = MyBatisInvocationContractFactory.build(source)
        fun rows(group: InputValue) = InputValue.ListValue(listOf(InputValue.MapValue(mapOf("group" to group))))
        fun prepare(input: InputValue): PreparationResult {
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            return MyBatisPreparationEngine.prepare(request(source, contract, env))
        }
        val fields = mapOf("size" to integer(0))
        val ambiguous = rows(InputValue.ObjectValue(fields))
        val plain = payload(source, mapOf(0 to ambiguous)).parameterObject
        check(plain is Map<*, *>) { "Expected a parameter map for the rows alias" }
        assertEquals(listOf(mapOf("group" to mapOf("size" to BigInteger.ZERO))), plain["rows"])
        val failure = prepare(ambiguous) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.failure.kind)

        val explicit = prepare(rows(InputValue.MapValue(fields))) as PreparationResult.Success
        assertTrue(explicit.execution.sqlWithPlaceholders.contains("WHERE active = 1"))
    }

    @Test
    fun mapperMethodPayloadMatchesStockParamNameResolverForScalarMultiAndCollectionShapes() {
        val scalar = javaFixture(
            sql = "SELECT #{value,jdbcType=BIGINT}",
            parameters = listOf(parameter(0, VALUE_ALIAS, BOXED_LONG, null)),
        )
        val scalarPayload = payload(scalar.source, mapOf(0 to integer(41)))
        val scalarMethod = method("scalar")
        assertEquals(
            normalizeRuntime(
                ParamNameResolver(Configuration(), scalarMethod, scalarMethod.declaringClass)
                    .getNamedParams(arrayOf<Any?>(41L)),
            ),
            normalizeRuntime(scalarPayload.parameterObject),
        )

        val multiple = javaFixture(
            sql = "SELECT #{id,jdbcType=BIGINT}, #{name,jdbcType=VARCHAR}",
            parameters = listOf(
                parameter(0, "id", BOXED_LONG, "id"),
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
            declaredType = LONG_LIST_TYPE,
            value = InputValue.ListValue(listOf(integer(1), integer(2))),
            runtimeValue = listOf(1L, 2L),
            requiredAliases = setOf(COLLECTION_ALIAS, "list"),
        )
        collectionCase(
            methodName = COLLECTION_ALIAS,
            declaredType = "java.util.Collection<java.lang.Long>",
            value = InputValue.ListValue(listOf(integer(3), integer(4))),
            runtimeValue = listOf(3L, 4L),
            requiredAliases = setOf(COLLECTION_ALIAS),
        )
        collectionCase(
            methodName = "array",
            declaredType = "java.lang.Long[]",
            value = InputValue.ArrayValue(listOf(integer(5), integer(6))),
            runtimeValue = boxedLongArray(5L, 6L),
            requiredAliases = setOf(ARRAY_ALIAS),
        )
    }

    @Test
    fun nullableArrayAndCollectionRootsMatchStockResolverAndDynamicSql() {
        val script = """<script>SELECT 1 <if test="_parameter != null">WHERE 1 = 0</if></script>"""
        val configuration = Configuration()
        for (name in listOf(BYTE_ARRAY_METHOD, "namedBytes", ARRAY_ALIAS, "list", COLLECTION_ALIAS)) {
            val method = method(name)
            val declared = method.genericParameterTypes.single()
            val type = if (name == BYTE_ARRAY_METHOD) ByteArray::class.java.name else declared.typeName
            val alias = if (name == "namedBytes") "ids" else null
            val parameter = parameter(0, method.parameters.single().name, type, alias)
            val source = javaFixture(script, listOf(parameter)).source
            val contract = MyBatisInvocationContractFactory.build(source)
            val resolver = ParamNameResolver(configuration, method, method.declaringClass)
            val oracle = XMLLanguageDriver().createSqlSource(configuration, script, method.parameterTypes.single())
            val (provided, runtime) = when (name) {
                "list", COLLECTION_ALIAS -> InputValue.ListValue(listOf(integer(1))) to listOf(1L)
                ARRAY_ALIAS -> InputValue.ArrayValue(listOf(integer(1))) to boxedLongArray(1L)
                else -> InputValue.ArrayValue(listOf(integer(1))) to byteArrayOf(1)
            }
            for ((input, argument) in listOf(InputValue.NullValue to null, provided to runtime)) {
                val stock = resolver.getNamedParams(arrayOf<Any?>(argument))
                val actual = payload(source, mapOf(0 to input)).parameterObject
                assertEquals(name, stock == null, actual == null)
                val env = environment(contract, listOf(contract.requirements.single().id to input))
                val prepared = MyBatisPreparationEngine.prepare(request(source, contract, env)) as PreparationResult.Success
                assertEquals(
                    name,
                    normalizeSql(oracle.getBoundSql(stock).sql),
                    normalizeSql(prepared.execution.sqlWithPlaceholders),
                )
            }
        }
    }

    @Test
    fun unnamedJvmByteArrayKeepsArrayAliasAndPrimitiveComponent() {
        val fixture = javaFixture(
            sql = "SELECT #{array[0]}",
            parameters = listOf(parameter(0, "data", ByteArray::class.java.name, null)),
        )
        val contract = MyBatisInvocationContractFactory.build(fixture.source)
        val requirement = contract.requirements.single()
        assertEquals(InputShape.ARRAY, requirement.expectedType.shape)
        assertTrue(contract.aliases.any { it.name == ARRAY_ALIAS && it.requirementId == requirement.id })
        val bytes = InputValue.ArrayValue(listOf(integer(42)))
        val wrapped = payload(fixture.source, mapOf(0 to bytes)).parameterObject
        check(wrapped is Map<*, *>) { "Expected a parameter map for the byte array" }
        val array = wrapped[ARRAY_ALIAS]
        check(array is ByteArray) { "Expected the array alias to hold a primitive byte array" }
        assertTrue(byteArrayOf(42).contentEquals(array))
    }

    private fun prepareDtoProperty(type: String, json: String, path: String = DTO_FIELD): PreparationResult =
        prepareDtoSql(type, json, "SELECT #{$path}")

    private fun prepareDtoSql(
        type: String,
        json: String?,
        sql: String,
        xmlType: String = FIXTURE_QUERY,
        defaultFields: Set<String> = emptySet(),
    ): PreparationResult {
        val dto = parameter(0, QUERY_PARAM, FIXTURE_QUERY, null).copy(
            dtoProperties = JavaDtoProperties(mapOf(DTO_FIELD to JavaTypeIdentity(type)), defaultFields),
        )
        val source = xmlSource(
            body = """<select id="find" parameterType="$xmlType">$sql</select>""",
            mapperParameters = listOf(dto),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val requirement = contract.requirements.single()
        val input = InputCodec.decode(if (json == null) "{}" else """{"field":$json}""", requirement) as InputDecodeResult.Success
        val env = environment(contract, listOf(requirement.id to input.value))
        return XmlMapperPreparationEngine.prepare(request(source, contract, env))
    }

    @Test
    fun stockTypeResolutionRequiresTheBinaryNameForNestedClasses() {
        val registry = Configuration().typeAliasRegistry
        val nested = NullableField::class.java
        assertEquals(nested, registry.resolveAlias<Any>(nested.name))
        assertThrows(org.apache.ibatis.type.TypeException::class.java) {
            registry.resolveAlias<Any>(nested.canonicalName)
        }
    }

    @Test
    fun normalizedXmlParameterTypeMustIdentifyTheMapperDtoForActiveBindings() {
        val sql = "SELECT #{field}"
        val dateType = java.time.LocalDate::class.java.name
        val json = """"2026-01-01""""
        for (xmlType in listOf("other.Query", "Query")) {
            val mismatch = prepareDtoSql(dateType, json, sql, xmlType) as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, mismatch.failure.kind)
            assertEquals("xml-preparation-dto-property-type-unproven", mismatch.failure.code)
        }
        val ready = prepareDtoSql(dateType, json, sql) as PreparationResult.Success
        assertEquals(InputValue.DateValue(java.time.LocalDate.of(2026, 1, 1)), ready.execution.orderedBindings.single().value)
    }

    @Test
    fun dtoJsonArraysRetainTheirComponentTypeAtEachNestingLevel() {
        val arrayType = IntArray::class.java.typeName
        val direct = prepareDtoProperty(arrayType, "[1,2]", "field[1]") as PreparationResult.Success
        assertEquals(integer(2), direct.execution.orderedBindings.single().value)
        val nestedType = "java.util.List<java.lang.String[]>"
        val nested = prepareDtoSql(nestedType, """[["a"]]""", """<foreach collection="field" item="row">SELECT #{row[0]}</foreach>""")
        assertEquals(InputValue.Text("a"), (nested as PreparationResult.Success).execution.orderedBindings.single().value)
        assertTrue(prepareDtoProperty(arrayType, "[null]") is PreparationResult.Failed)
        assertTrue(prepareDtoProperty(arrayType, "[2147483648]") is PreparationResult.Failed)
        assertTrue(prepareDtoProperty(nestedType, "[[1]]") is PreparationResult.Failed)
    }

    private fun findSelect(sql: String) = """<select id="find">$sql</select>"""

    private fun selectIfActive(condition: String) =
        """SELECT 1 <if test="$condition">WHERE active = 1</if>"""

    private fun stockScript(sql: String, type: Class<*>) =
        XMLLanguageDriver().createSqlSource(Configuration(), "<script>$sql</script>", type)

    private enum class Status { OPEN, CLOSED }

    @Test
    fun bareEnumLookupDoesNotExposeSandboxFields() {
        val metadata = JavaEnumMetadata(Status.entries.map { it.name })
        val parameter = parameter(0, STATUS_PARAM, Status::class.java.name, null)
        fun prepare(sql: String, enum: JavaEnumMetadata): PreparationResult {
            val source = xmlSource(findSelect(sql), listOf(parameter.copy(enumMetadata = enum)))
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to InputValue.Text(Status.OPEN.name)))
            return XmlMapperPreparationEngine.prepare(request(source, contract, env))
        }
        // MyBatis ContextMap falls back to the scalar when there is no getter for a bare name.
        val expressions = listOf(
            "overridesToString", "definesNamePropertyGetter", "definesOrdinalPropertyGetter", "propertyNames == _parameter",
            "constantName == _parameter", "enumType == _parameter", PARAMETER_NOT_NULL,
        )
        for (expression in expressions) {
            val sql = selectIfActive(expression)
            val stock = stockScript(sql, Status::class.java)
            val expected = normalizeSql(stock.getBoundSql(Status.OPEN).sql)
            assertEquals("SELECT 1 WHERE active = 1", expected)
            val result = prepare(sql, metadata) as PreparationResult.Success
            assertEquals(expression, expected, normalizeSql(result.execution.sqlWithPlaceholders))
        }
        val custom = JavaEnumMetadata(metadata.constantNames, declaredProperties = setOf("name", ORDINAL_PROPERTY))
        for (property in listOf("name", ORDINAL_PROPERTY, "_parameter.name", "_parameter.ordinal")) {
            val result = prepare(selectIfActive("$property != null"), custom)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (result as PreparationResult.Failed).failure.kind)
        }
    }

    @Test
    fun bareEnumNameAndOrdinalFailClosedMatchingStockMyBatis() {
        val metadata = JavaEnumMetadata(Status.entries.map { it.name })
        val parameter = parameter(0, STATUS_PARAM, Status::class.java.name, null).copy(enumMetadata = metadata)
        fun prepare(sql: String): PreparationResult {
            val source = xmlSource(findSelect(sql), listOf(parameter))
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to InputValue.Text(Status.OPEN.name)))
            return XmlMapperPreparationEngine.prepare(request(source, contract, env))
        }

        // Stock MyBatis fails to read private Enum.ordinal/name via MetaObject on encapsulated JVMs.
        val javaLangOpened = Enum::class.java.module.isOpen("java.lang", Reflector::class.java.module)
        for (expression in listOf("ordinal == 0", "name == 'OPEN'")) {
            val sql = selectIfActive(expression)
            if (!javaLangOpened) {
                assertThrows(InaccessibleObjectException::class.java) {
                    stockScript(sql, Status::class.java).getBoundSql(Status.OPEN)
                }
            }
            val result = prepare(sql)
            assertEquals(
                "Expected fail-closed refusal for bare $expression",
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                (result as PreparationResult.Failed).failure.kind,
            )
        }

        // Qualified enum properties and null check continue to match stock MyBatis.
        for (expression in listOf(PARAMETER_NOT_NULL, "_parameter.ordinal == 0", "_parameter.name == 'OPEN'")) {
            val sql = selectIfActive(expression)
            val expected = normalizeSql(stockScript(sql, Status::class.java).getBoundSql(Status.OPEN).sql)
            val result = prepare(sql) as PreparationResult.Success
            assertEquals(expression, expected, normalizeSql(result.execution.sqlWithPlaceholders))
        }

        // Ordinary enum bindings resolve via TypeHandlerRegistry without touching bare properties.
        for (placeholder in listOf(STATUS_PARAM, "_parameter", "name", ORDINAL_PROPERTY)) {
            val sql = "SELECT #{$placeholder}"
            val expected = normalizeSql(stockScript(sql, Status::class.java).getBoundSql(Status.OPEN).sql)
            val result = prepare(sql) as PreparationResult.Success
            assertEquals(placeholder, expected, normalizeSql(result.execution.sqlWithPlaceholders))
            assertEquals(placeholder, InputValue.Text(Status.OPEN.name), result.execution.orderedBindings.single().value)
        }
    }

    @Test
    fun localDerivedRawRootUsesReservedPrimaryNameAliasPrecedence() {
        val parameters = listOf(
            parameter(0, "first", String::class.java.name, null),
            parameter(1, "param1", String::class.java.name, null),
        )
        for (xml in listOf(
            """<select id="find"><bind name="local" value="param1"/>SELECT ${rawOpen}local}</select>""",
            """<select id="find">SELECT ${rawOpen}param1}</select>""",
        )) {
            val source = xmlSource(xml, parameters)
            val contract = MyBatisInvocationContractFactory.build(source)
            assertEquals(2, contract.requirements.size)
            assertFalse("first must not gain raw approval for param1", contract.requirements[0].usesRawInterpolation)
            assertTrue("param1 must carry raw approval", contract.requirements[1].usesRawInterpolation)
            val env = environment(
                contract,
                listOf(
                    contract.requirements[0].id to InputValue.Text(IGNORED_VALUE),
                    contract.requirements[1].id to InputValue.Text("42"),
                ),
            )
            val prepared = xmlSuccess(request(source, contract, env))
            val stockParam = linkedMapOf<String, Any?>("first" to IGNORED_VALUE, "param1" to "42", "param2" to "42")
            val stockSql = normalizeSql(
                stockScript(xml.substringAfter("""<select id="find">""").substringBefore("</select>"), Map::class.java)
                    .getBoundSql(stockParam).sql,
            )
            assertEquals(stockSql, normalizeSql(prepared.sqlWithPlaceholders))
            assertTrue(prepared.rawInterpolations.any { it.requirementId == contract.requirements[1].id })
        }
    }

    @Test
    fun omittedPrimitiveFieldsMatchStockBeanValuesAndConditionalSql() {
        val bean = OracleParameterMapper.PrimitiveFields()
        val fields = bean.javaClass.fields.associate { it.name to JavaTypeIdentity(it.type.name) }
        val dto = parameter(0, "criteria", bean.javaClass.name, null).copy(
            dtoProperties = JavaDtoProperties(fields, fields.keys),
        )
        val sql = """SELECT 1 <if test="!enabled and count == 0">WHERE total = #{total}</if>"""
        val stock = stockScript(sql, bean.javaClass)
        val source = xmlSource(findSelect(sql), listOf(dto))
        val empty = InputValue.ObjectValue(emptyMap())
        val envelope = payload(source, mapOf(0 to empty)).parameterObject
        check(envelope is Map.Entry<*, *>) { "Expected the DTO parameter envelope" }
        val actual = envelope.value
        check(actual is Map<*, *>) { "Expected captured DTO properties" }
        val stockProperties = org.apache.ibatis.reflection.SystemMetaObject.forObject(bean)
        for (name in fields.keys) {
            assertEquals(name, stockProperties.getValue(name), actual[name])
        }
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, listOf(contract.requirements.single().id to empty))
        val prepared = xmlSuccess(request(source, contract, env))
        assertEquals(normalizeSql(stock.getBoundSql(bean).sql), normalizeSql(prepared.sqlWithPlaceholders))
        assertEquals(integer(0), prepared.orderedBindings.single().value)
        assertTrue(prepareDtoSql("int", null, "SELECT #{field}") is PreparationResult.Failed)
    }

    private data class NullableField(val field: String? = null)

    @Test
    fun omittedDeclaredDtoPropertyAndUnknownPropertyFollowStockConditions() {
        val missing = mapOf("missing" to ReflectionException::class.java, "_parameter.missing" to BuilderException::class.java)
        for (path in listOf(DTO_FIELD, "_parameter.field") + missing.keys) {
            val sql = selectIfActive("$path == null")
            val stock = stockScript(sql, NullableField::class.java)
            val prepared = prepareDtoSql(String::class.java.name, null, sql, defaultFields = setOf(DTO_FIELD))
            val exception = missing[path]
            if (exception != null) {
                assertThrows(exception) { stock.getBoundSql(NullableField()) }
                assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (prepared as PreparationResult.Failed).failure.kind)
            } else {
                val expected = normalizeSql(stock.getBoundSql(NullableField()).sql)
                assertEquals("SELECT 1 WHERE active = 1", expected)
                assertEquals(expected, normalizeSql((prepared as PreparationResult.Success).execution.sqlWithPlaceholders))
            }
        }
        // Unproven reference getter (absent from defaultFields) must fail closed instead of inferring null.
        val unproven = prepareDtoSql(String::class.java.name, null, selectIfActive("$DTO_FIELD != null"))
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (unproven as PreparationResult.Failed).failure.kind)
    }

    @Test
    fun constantNullProofBelongsToEachGeneratedMapping() {
        val constant = """<bind name="n" value="null"/>"""
        val dependent = """<bind name="n" value="field"/>"""
        val sql = "SELECT #{n,jdbcType=VARCHAR}"
        val type = String::class.java.name
        val stock = XMLLanguageDriver().createSqlSource(Configuration(), "<script>$constant$sql</script>", NullableField::class.java)
        val mapping = stock.getBoundSql(NullableField()).parameterMappings.single()
        assertTrue(mapping.hasValue())
        assertEquals(null, mapping.value)
        val result = prepareDtoSql(type, "null", constant + sql) as PreparationResult.Success
        val binding = result.execution.orderedBindings.single()
        assertEquals(InputValue.NullValue, binding.value)
        assertEquals("VARCHAR", binding.metadata.jdbcTypeIdentity)
        val scoped = """<trim>$dependent</trim>"""
        val restored = prepareDtoSql(type, "null", constant + scoped + sql) as PreparationResult.Success
        assertEquals(InputValue.NullValue, restored.execution.orderedBindings.single().value)
        for (body in listOf(dependent + sql, constant + dependent + sql, dependent + sql + constant + ", #{n}")) {
            val failure = (prepareDtoSql(type, "null", body) as PreparationResult.Failed).failure
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        }
    }

    @Test
    fun structuredJsonCannotSupplyScalarOrTemporalDtoBindings() {
        for (type in listOf(java.time.LocalDate::class.java.name, String::class.java.name, "int")) {
            val result = prepareDtoProperty(type, """{"year":2026}""", "field.year") as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, result.failure.kind)
            assertEquals("java-parameter-value-type-mismatch", result.failure.code)
            assertTrue(prepareDtoProperty(type, "[2026]", "field[0]") is PreparationResult.Failed)
        }
        val map = prepareDtoProperty("java.util.Map<java.lang.String,java.lang.Integer>", """{"year":2026}""", "field.year")
        assertEquals(integer(2026), (map as PreparationResult.Success).execution.orderedBindings.single().value)
    }

    private val floatingTypes = listOf(
        Float::class.java.name,
        Double::class.java.name,
        Float::class.javaObjectType.name,
        Double::class.javaObjectType.name,
    )

    @Test
    fun scalarAndNestedFloatingInputsRefuseExplicitNegativeZero() {
        for (type in floatingTypes) {
            val source = xmlSource(
                body = """<select id="find">SELECT #{value}</select>""",
                mapperParameters = listOf(parameter(0, "value", type, null)),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val requirement = contract.requirements.single()
            fun prepare(text: String): PreparationResult {
                val decoded = InputCodec.decode(text, requirement) as InputDecodeResult.Success
                val env = environment(contract, listOf(requirement.id to decoded.value))
                return XmlMapperPreparationEngine.prepare(request(source, contract, env))
            }
            assertTrue(prepare("0.0") is PreparationResult.Success)
            for (token in listOf("-0", "-0.0", "-0.000e+02")) {
                val failures = listOf(
                    prepare(" $token "),
                    prepareDtoProperty(type, token),
                    prepareDtoProperty("$type[]", "[$token]", "field[0]"),
                )
                for (result in failures) {
                    val failure = (result as PreparationResult.Failed).failure
                    assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, failure.kind)
                }
            }
        }
    }

    @Test
    fun exactNumericDtoFieldsStillAcceptZeroWithAMinusSign() {
        val decimal = prepareDtoProperty(java.math.BigDecimal::class.java.name, "-0.00") as PreparationResult.Success
        assertEquals(InputValue.DecimalValue("0.00".toBigDecimal()), decimal.execution.orderedBindings.single().value)
        val whole = prepareDtoProperty("int", "-0") as PreparationResult.Success
        assertEquals(integer(0), whole.execution.orderedBindings.single().value)
    }

    @Test
    fun negativeZeroCannotLoseItsSignDuringBindingCapture() {
        for (type in floatingTypes) {
            val rejected = prepareDtoProperty(type, "-1e-1000") as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, rejected.failure.kind)
            val zero = prepareDtoProperty(type, "0.0") as PreparationResult.Success
            assertEquals(0, (zero.execution.orderedBindings.single().value as InputValue.DecimalValue).value.signum())
        }
        for (zero in listOf(-0.0f, -0.0)) {
            assertEquals(null, MyBatisValueConversion.toCoreValue(zero, null, DTO_FIELD, null))
        }
    }

    @Test
    fun decimalDtoPropertiesAcceptIntegralTokensWithoutLosingRangeChecks() {
        val types = floatingTypes + java.math.BigDecimal::class.java.name
        for (type in types) {
            for (json in listOf("10", "10.0", "1e1")) {
                val result = prepareDtoProperty(type, json) as PreparationResult.Success
                val decimal = result.execution.orderedBindings.single().value as InputValue.DecimalValue
                assertEquals(0, java.math.BigDecimal.TEN.compareTo(decimal.value))
            }
        }
        val large = "987654321098765432109876543210"
        val exact = prepareDtoProperty(java.math.BigDecimal::class.java.name, large) as PreparationResult.Success
        assertEquals(InputValue.DecimalValue(large.toBigDecimal()), exact.execution.orderedBindings.single().value)
        for (type in listOf("float", "double")) {
            val result = prepareDtoProperty(type, "9".repeat(320)) as PreparationResult.Failed
            assertEquals("java-parameter-value-out-of-range", result.failure.code)
        }
    }

    @Test
    fun declaredObjectPropertyPreservesScalarAndIndexedValuesButRejectsAmbiguousMapAccess() {
        val json = """{"size":7}"""
        for (type in listOf(Any::class.java.name, Any::class.java.simpleName)) {
            val scalar = prepareDtoProperty(type, "42") as PreparationResult.Success
            assertEquals(integer(42), scalar.execution.orderedBindings.single().value)
            val indexed = prepareDtoSql(type, json, """SELECT 1 <if test="field['size'] == 7">WHERE active = 1</if>""")
            assertTrue((indexed as PreparationResult.Success).execution.sqlWithPlaceholders.contains("WHERE active = 1"))
            val ambiguous = prepareDtoSql(type, json, """SELECT 1 <if test="field.size > 0">WHERE active = 1</if>""")
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (ambiguous as PreparationResult.Failed).failure.kind)
        }
        assertTrue(prepareDtoProperty("fixture.Object", "42") is PreparationResult.Failed)
        assertTrue(prepareDtoProperty("fixture.Nested", json, "field.size") is PreparationResult.Failed)
    }

    @Test
    fun nullReferencePropertyCanSkipEnumBindingWithoutAssumingItsConstants() {
        val type = java.time.DayOfWeek::class.java.name
        val sql = """SELECT 1 <if test="field != null">WHERE day = #{field}</if>"""
        val skipped = prepareDtoSql(type, "null", sql) as PreparationResult.Success
        assertEquals("SELECT 1", normalizeSql(skipped.execution.sqlWithPlaceholders))
        val active = prepareDtoProperty(type, "null") as PreparationResult.Failed
        assertEquals(DTO_PROPERTY_UNPROVEN, active.failure.code)
        assertTrue(prepareDtoSql("int", "null", sql) is PreparationResult.Failed)
    }

    private class CharFlagDto {
        @Suppress("unused")
        val flag: Char = '1'
    }

    @Test
    fun untypedDtoConditionsFailClosedWhileCapturedCharFieldMatchesStock() {
        val dtoType = "fixture.CharFlagDto"
        val flagProp = "flag"
        val flagCheck = "$flagProp == '1'"
        val body = """<select id="find" parameterType="$dtoType">${selectIfActive(flagCheck)}</select>"""
        val input = InputValue.ObjectValue(mapOf(flagProp to InputValue.Text("1")))
        fun prepare(mapperParameters: List<JavaMethodParameterMetadata>?): PreparationResult {
            val source = xmlSource(body, mapperParameters = mapperParameters)
            val contract = MyBatisInvocationContractFactory.build(source)
            val env = environment(contract, listOf(contract.requirements.single().id to input))
            return XmlMapperPreparationEngine.prepare(request(source, contract, env))
        }
        val uncaptured = parameter(0, QUERY_PARAM, dtoType, null)
        for (params in listOf(null, listOf(uncaptured))) {
            val failed = prepare(params) as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failed.failure.kind)
            assertEquals(DTO_PROPERTY_UNPROVEN, failed.failure.code)
        }
        val captured = uncaptured.copy(dtoProperties = JavaDtoProperties(mapOf(flagProp to JavaTypeIdentity("char"))))
        val expected = normalizeSql(stockScript(selectIfActive(flagCheck), CharFlagDto::class.java).getBoundSql(CharFlagDto()).sql)
        val actual = prepare(listOf(captured)) as PreparationResult.Success
        assertEquals(expected, normalizeSql(actual.execution.sqlWithPlaceholders))
    }

    @Test
    fun dottedParamAliasViaBindAttributesRawApprovalToCompleteAliasName() {
        val dottedAlias = "col.name"
        val source = xmlSource(
            findSelect("""<bind name="local" value="['$dottedAlias']"/>SELECT ${rawOpen}local}"""),
            mapperParameters = listOf(
                parameter(0, "col", String::class.java.name, "col"),
                parameter(1, "colName", String::class.java.name, dottedAlias),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val rawIds = contract.requirements.filter { it.usesRawInterpolation }.map { it.id }
        assertEquals(listOf(contract.requirements[1].id), rawIds)
        val env = environment(
            contract,
            listOf(
                contract.requirements[0].id to InputValue.Text(IGNORED_VALUE),
                contract.requirements[1].id to InputValue.Text("safe_col"),
            ),
        )
        val result = XmlMapperPreparationEngine.prepare(request(source, contract, env)) as PreparationResult.Success
        assertEquals("SELECT safe_col", normalizeSql(result.execution.sqlWithPlaceholders))
        val callerRawIds = result.execution.rawInterpolations
            .filter { it.origin != ExecutionInputOrigin.RUNTIME_OBSERVED }
            .map { it.requirementId }
        assertEquals(listOf(contract.requirements[1].id), callerRawIds)
    }

    @Test
    fun normalizedXmlDtoRefusesMultiParameterMethodWhoseBindingIsNotFromThatDto() {
        val dayField = "day"
        val source = xmlSource(
            """<select id="find" parameterType="$FIXTURE_QUERY">SELECT #{$dayField}</select>""",
            mapperParameters = listOf(
                parameter(0, "q", FIXTURE_QUERY, "q").copy(
                    dtoProperties = JavaDtoProperties(
                        types = mapOf(dayField to JavaTypeIdentity(java.util.Date::class.java.name)),
                        binaryName = FIXTURE_QUERY,
                    ),
                ),
                parameter(1, dayField, java.sql.Date::class.java.name, dayField),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(
            contract,
            listOf(
                contract.requirements[0].id to InputValue.ObjectValue(emptyMap()),
                contract.requirements[1].id to InputValue.DateValue(java.time.LocalDate.of(2026, 1, 1)),
            ),
        )
        val failed = XmlMapperPreparationEngine.prepare(request(source, contract, env)) as PreparationResult.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failed.failure.kind)
        assertEquals("xml-preparation-dto-property-type-unproven", failed.failure.code)
    }

    @Test
    fun foreachProvenanceTracksActiveScopeRatherThanDocumentWideName() {
        val source = xmlSource(
            findSelect("""SELECT #{item[0]} <foreach collection="ids" item="item">, #{item}</foreach>"""),
            mapperParameters = null,
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val input = InputValue.ObjectValue(
            mapOf(
                "item" to InputValue.ListValue(listOf(integer(7))),
                "ids" to InputValue.ListValue(listOf(integer(9))),
            ),
        )
        val env = environment(contract, listOf(contract.requirements.single().id to input))
        val prepared = xmlSuccess(request(source, contract, env))
        assertEquals(2, prepared.orderedBindings.size)
        assertTrue(
            prepared.orderedBindings[0].origin is com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin.CallerInput,
        )
        assertTrue(
            prepared.orderedBindings[1].origin is com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin.MyBatisAdditional,
        )
    }

    @Test
    fun foreachResolvesConflictingItemAndIndexRolesPerSlot() {
        val idsName = "ids"
        val namesList = "otherIds"
        val source = xmlSource(
            findSelect(
                """SELECT <foreach collection="$idsName" item="i" separator=",">#{i}</foreach>, """ +
                    """<foreach collection="$namesList" index="i" separator=",">#{i}</foreach>""",
            ),
            mapperParameters = listOf(
                parameter(0, idsName, LONG_LIST_TYPE, idsName),
                parameter(1, namesList, LONG_LIST_TYPE, namesList),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(
            contract,
            listOf(
                contract.requirements[0].id to InputValue.ListValue(listOf(integer(11))),
                contract.requirements[1].id to InputValue.ListValue(listOf(integer(22))),
            ),
        )
        val prepared = xmlSuccess(request(source, contract, env))
        assertEquals(2, prepared.orderedBindings.size)
        val first = prepared.orderedBindings[0].origin as com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin.MyBatisAdditional
        val second = prepared.orderedBindings[1].origin as com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin.MyBatisAdditional
        assertEquals(com.algorist.zMyBatis.core.input.InternalBindingKind.FOREACH_ITEM, first.internalBinding.kind)
        assertEquals(com.algorist.zMyBatis.core.input.InternalBindingKind.FOREACH_INDEX, second.internalBinding.kind)
    }

    @Test
    fun foreachIncludePropertyPreservesTrackedLocalProvenance() {
        val collectionParam = "ids"
        val secondaryParam = "otherIds"
        val fragmentXml = """
            <sql id="foreachPropFrag"><foreach collection="$collectionParam" item="${rawOpen}local}" separator=",">#{${rawOpen}local}}</foreach></sql>
            <select id="find">SELECT <include refid="foreachPropFrag"><property name="local" value="i"/></include></select>
        """.trimIndent()
        val source = xmlSource(
            fragmentXml,
            mapperParameters = listOf(
                parameter(0, collectionParam, LONG_LIST_TYPE, collectionParam),
                parameter(1, secondaryParam, LONG_LIST_TYPE, secondaryParam),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(
            contract,
            listOf(
                contract.requirements[0].id to InputValue.ListValue(listOf(integer(33))),
                contract.requirements[1].id to InputValue.ListValue(listOf(integer(44))),
            ),
        )
        val prepared = xmlSuccess(request(source, contract, env))
        val binding = prepared.orderedBindings.single()
        val origin = binding.origin as com.algorist.zMyBatis.core.preparation.PreparedBindingOrigin.MyBatisAdditional
        assertEquals(com.algorist.zMyBatis.core.input.InternalBindingKind.FOREACH_ITEM, origin.internalBinding.kind)
        assertEquals("i", origin.internalBinding.name)
    }

    @Test
    fun enumDtoPropertiesWithoutConstantMetadataStayUnsupported() {
        for (name in listOf("MONDAY", "BOGUS")) {
            val result = prepareDtoProperty(java.time.DayOfWeek::class.java.name, "\"$name\"") as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_BINDING_VALUE, result.failure.kind)
            assertEquals("mybatis-binding-value-unsupported", result.failure.code)
        }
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
                parameter(0, "filter", "com.acme.Filter", "filter").copy(
                    dtoProperties = JavaDtoProperties(
                        mapOf(ENABLED to JavaTypeIdentity("boolean"), "tenantId" to JavaTypeIdentity("long")),
                    ),
                ),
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
                        ENABLED to InputValue.BooleanValue(true),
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
                        ENABLED to InputValue.BooleanValue(true),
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
            val result = NativeExecutionPlanMaterializer.materialize(
                plan,
                SqlLexicalContextValidator { _, _, _ -> SqlLexicalContextValidationResult.VALID },
            )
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
        assertEquals(BOXED_LONG, failure.diagnosticType)

        val inferred = xmlSuccess(bindRequest("jdbcType=BIGINT"))
        assertEquals(BOXED_LONG, inferred.orderedBindings.single().metadata.mappingJavaTypeIdentity)
        assertEquals("org.apache.ibatis.type.LongTypeHandler", inferred.orderedBindings.single().metadata.typeHandlerIdentity)
        val target = ResolvedExecutionTarget(
            ExecutionTargetDescriptor(ExecutionTargetId(StableDataSourceId("fixture"), ExplicitSchemaIdentity("public")), null),
            MyBatisDatabaseId("PostgreSQL"),
        )
        val plan = (PreparedExecutionPlanner.freeze(inferred, target) as PreparedExecutionPlanResult.Ready).plan
        val result = NativeExecutionPlanMaterializer.materialize(
                plan,
                SqlLexicalContextValidator { _, _, _ -> SqlLexicalContextValidationResult.VALID },
            ) as PreparedPlanSqlMaterializationResult.Ready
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
        val rejectedTypes = listOf("java.lang.Byte", "java.lang.Short", "java.lang.Integer", BOXED_LONG)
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
            val result = NativeExecutionPlanMaterializer.materialize(
                plan,
                SqlLexicalContextValidator { _, _, _ -> SqlLexicalContextValidationResult.VALID },
            ) as PreparedPlanSqlMaterializationResult.Ready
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
    fun includedBindNamesStayInsideMyBatisChildContexts() {
        for (scope in listOf("trim", "where", "set")) {
            val source = xmlSource(
                body = """
                    <sql id="scoped"><$scope><bind name="${rawOpen}local}" value="'local'"/></$scope></sql>
                    <select id="find">
                        <include refid="scoped"><property name="local" value="col"/></include>
                        SELECT #{col}
                    </select>
                """.trimIndent(),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val caller = contract.requirements.single()
            val value = InputValue.Text("caller")
            val env = environment(contract, listOf(caller.id to InputValue.ObjectValue(mapOf("col" to value))))
            val prepared = xmlSuccess(request(source, contract, env))
            assertEquals(listOf(value), prepared.orderedBindings.map { it.value })
        }
    }

    @Test
    fun includedConditionalBindsDoNotHideCallerRawUseOnAlternativePaths() {
        val bind = """<bind name="${rawOpen}localName}" value="'safe'"/>"""
        val select = "SELECT ${rawOpen}col}"
        val scenarios = listOf(
            """<choose><when test="flag">$bind $select</when><otherwise>$select</otherwise></choose>""",
            """<choose><when test="flag">$bind</when></choose> $select""",
            """<if test="flag">$bind</if> $select""",
        )
        for (scenario in scenarios) {
            val source = xmlSource(
                body = """
                    <sql id="fragment">$scenario</sql>
                    <select id="find">
                        <include refid="fragment"><property name="localName" value="col"/></include>
                    </select>
                """.trimIndent(),
                mapperParameters = listOf(
                    parameter(0, "flag", "boolean", "flag"),
                    parameter(1, "col", String::class.java.name, "col"),
                ),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val (flag, column) = contract.requirements
            assertFalse(flag.usesRawInterpolation)
            assertTrue(scenario, column.usesRawInterpolation)
            for (enabled in listOf(false, true)) {
                val env = environment(
                    contract,
                    listOf(flag.id to InputValue.BooleanValue(enabled), column.id to InputValue.Text("caller")),
                )
                val prepared = xmlSuccess(request(source, contract, env))
                assertEquals(if (enabled) "SELECT safe" else "SELECT caller", normalizeSql(prepared.sqlWithPlaceholders))
                assertEquals(column.id, prepared.rawInterpolations.single().requirementId)
            }
        }
    }

    @Test
    fun chooseRetainsOnlyBindingsGuaranteedByEveryPath() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="outer" value="'before'"/>
                    <choose>
                        <when test="first">
                            <bind name="shared" value="'a'"/>
                            <bind name="partial" value="'one'"/>
                            #{partial}
                        </when>
                        <when test="second">
                            <bind name="shared" value="'b'"/>
                            #{partial}
                        </when>
                        <otherwise>
                            <bind name="shared" value="'c'"/>
                            <if test="third"><bind name="partial" value="'three'"/></if>
                        </otherwise>
                    </choose>
                    #{outer}, #{shared}, #{partial}
                </select>
            """.trimIndent(),
        )
        val evidence = MyBatisInvocationContractFactory.build(source).requirements.single().provenance.evidence
        assertEquals(
            listOf("partial", "partial"),
            evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
    }

    @Test
    fun nullableArrayAndObjectValueResetsMatchStockRawInterpolation() {
        val sql = """<bind name="value" value="'safe'"/>SELECT '${rawOpen}value}'"""
        val arrayInput = InputValue.ArrayValue(listOf(integer(1)))
        val cases = listOf(
            Triple(ARRAY_ALIAS, arrayInput, boxedLongArray(1L)),
            Triple(BYTE_ARRAY_METHOD, arrayInput, byteArrayOf(1)),
            Triple("untyped", InputValue.ObjectValue(emptyMap()), Any()),
        )
        for ((name, input, argument) in cases) {
            val method = method(name)
            val type = method.parameterTypes.single()
            val resolver = ParamNameResolver(Configuration(), method, method.declaringClass)
            val oracle = stockScript(sql, type)
            val source = xmlSource(
                body = findSelect(sql),
                mapperParameters = listOf(parameter(0, method.parameters.single().name, type.typeName, null)),
            )
            val contract = MyBatisInvocationContractFactory.build(source)
            val caller = contract.requirements.single()
            assertTrue(name, caller.usesRawInterpolation)
            for ((provided, runtime) in listOf(InputValue.NullValue to null, input to argument)) {
                val stock = resolver.getNamedParams(arrayOf<Any?>(runtime))
                val expected = normalizeSql(oracle.getBoundSql(stock).sql)
                assertEquals(name, if (runtime == null) "SELECT ''" else "SELECT 'safe'", expected)
                val env = environment(contract, listOf(caller.id to provided))
                val execution = xmlSuccess(request(source, contract, env))
                assertEquals(name, expected, normalizeSql(execution.sqlWithPlaceholders))
                assertEquals(name, caller.id, execution.rawInterpolations.single().requirementId)
            }
        }
    }

    @Test
    fun nullableDirectMapMayResetTheValueBindBeforeInterpolation() {
        val source = xmlSource(
            body = """<select id="find"><bind name="value" value="'safe'"/>SELECT '${rawOpen}value}'</select>""",
            mapperParameters = listOf(parameter(0, "row", "java.util.Map<java.lang.String,java.lang.String>", null)),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val caller = contract.requirements.single()
        assertTrue(caller.usesRawInterpolation)
        for ((argument, sql) in listOf(InputValue.NullValue to "SELECT ''", InputValue.MapValue(emptyMap()) to "SELECT 'safe'")) {
            val env = environment(contract, listOf(caller.id to argument))
            val execution = xmlSuccess(request(source, contract, env))
            assertEquals(sql, normalizeSql(execution.sqlWithPlaceholders))
            assertEquals(caller.id, execution.rawInterpolations.single().requirementId)
        }
    }

    @Test
    fun repeatedSharedRawEvidenceIsCountedPerRequirement() {
        val source = xmlSource(
            body = """<select id="find"><bind name="x" value="_parameter.a"/>SELECT ${rawOpen}x}, ${rawOpen}x}</select>""",
            mapperParameters = listOf(
                parameter(0, "a", String::class.java.name, "a"),
                parameter(1, "b", String::class.java.name, "b"),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = environment(contract, contract.requirements.mapIndexed { i, r -> r.id to InputValue.Text((i + 1).toString()) })
        val execution = xmlSuccess(request(source, contract, env))
        assertEquals("SELECT 1, 1", normalizeSql(execution.sqlWithPlaceholders))
        assertEquals(contract.requirements.map { it.id }, execution.rawInterpolations
            .filter { it.origin != ExecutionInputOrigin.RUNTIME_OBSERVED }.map { it.requirementId })

        // Keep both approvals but drop only the last occurrence for one owner.
        val (first, second) = contract.requirements
        val partial = ParameterContract(
            contract.statementId,
            listOf(first, second.copy(provenance = InputProvenance(second.provenance.evidence.dropLast(1)))),
            contract.aliases, contract.internalBindings, contract.blockingProblems, contract.sourceRevisions,
        )
        val inputs = environment(partial, partial.requirements.map { it.id to InputValue.Text("1") })
        val failure = XmlMapperPreparationEngine.prepare(request(source, partial, inputs)) as PreparationResult.Failed
        assertEquals("xml-preparation-raw-input-unsupported", failure.failure.code)
    }

    @Test
    fun paddedBindNameLeavesUnpaddedCallerRaw() {
        val body = """<bind name=" x " value="'safe'"/>SELECT ${rawOpen}x}"""
        val source = xmlSource(
            body = findSelect(body),
            mapperParameters = listOf(parameter(0, "x", String::class.java.name, "x")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val caller = contract.requirements.single()
        assertTrue(caller.usesRawInterpolation)
        val env = environment(contract, listOf(caller.id to InputValue.Text("userColumn")))
        val prepared = xmlSuccess(request(source, contract, env))
        val stock = stockScript(body, Map::class.java).getBoundSql(mapOf("x" to "userColumn"))
        assertEquals("SELECT userColumn", normalizeSql(stock.sql))
        assertEquals(normalizeSql(stock.sql), normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == caller.id })
    }

    @Test
    fun parameterShadowWithoutLocalValueAdmitsBothPossibleRawOrigins() {
        val body = """<foreach collection="rows" item="_parameter">SELECT ${rawOpen}value}</foreach>"""
        val source = xmlSource(
            body = findSelect(body),
            mapperParameters = listOf(
                parameter(0, "rows", "java.util.List<java.lang.String>", "rows"),
                parameter(1, VALUE_ALIAS, String::class.java.name, VALUE_ALIAS),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val (rows, original) = contract.requirements
        assertTrue(rows.usesRawInterpolation)
        assertTrue(original.usesRawInterpolation)
        val env = environment(
            contract,
            listOf(
                rows.id to InputValue.ListValue(listOf(InputValue.Text("item"))),
                original.id to InputValue.Text("outside"),
            ),
        )
        val prepared = xmlSuccess(request(source, contract, env))
        val stock = stockScript(body, Map::class.java)
            .getBoundSql(mapOf("rows" to listOf("item"), VALUE_ALIAS to "outside"))
        assertEquals("SELECT item", normalizeSql(stock.sql))
        assertEquals(normalizeSql(stock.sql), normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == rows.id })
    }

    @Test
    fun rawTokenUnderCompositeParameterShadowKeepsConditionalValueOptional() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <foreach collection="{{1}}" item="_parameter">
                        <if test="flag"><bind name="value" value="'local'"/></if>
                        <bind name="fixed" value="1"/>
                        SELECT ${rawOpen}fixed}
                        <if test="true">, #{value}</if>
                    </foreach>
                </select>
            """.trimIndent(),
        )
        val caller = MyBatisInvocationContractFactory.build(source).requirements.single()
        val placeholders = caller.provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
        assertEquals(listOf(VALUE_ALIAS), placeholders.map { it.expression })
        assertFalse(caller.usesRawInterpolation)
    }

    private fun shadowedIndexSource(type: String) =
        xmlSource(
            body = """
                <select id="find">
                    <bind name="value" value="ids"/>
                    <foreach collection="{{1}}" item="_parameter">
                        <bind name="fixed" value="1"/>
                        SELECT ${rawOpen}fixed}
                        <foreach collection="value" item="row" index="ordinal">, ${rawOpen}ordinal}</foreach>
                    </foreach>
                </select>
            """.trimIndent(),
            mapperParameters = listOf(parameter(0, "ids", type, "ids")),
        )

    @Test
    fun rawTokenUnderCompositeParameterShadowKeepsMapKeysCallerOwned() {
        val source = shadowedIndexSource("java.util.Map<java.lang.String,java.lang.Long>")
        val contract = MyBatisInvocationContractFactory.build(source)
        val ids = contract.requirements.single()
        assertTrue(ids.usesRawInterpolation)
        val env = environment(contract, listOf(ids.id to InputValue.MapValue(mapOf("columnName" to integer(8)))))
        val prepared = xmlSuccess(request(source, contract, env))
        assertEquals("SELECT 1 , columnName", normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == ids.id })
    }

    @Test
    fun rawTokenUnderCompositeParameterShadowKeepsListIndexesGenerated() {
        val source = shadowedIndexSource(LONG_LIST_TYPE)
        val contract = MyBatisInvocationContractFactory.build(source)
        val ids = contract.requirements.single()
        assertFalse(ids.usesRawInterpolation)
        val env = environment(contract, listOf(ids.id to InputValue.ListValue(listOf(integer(8), integer(9)))))
        val prepared = xmlSuccess(request(source, contract, env))
        assertEquals("SELECT 1 , 0 , 1", normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.isNotEmpty())
        assertTrue(prepared.rawInterpolations.all { it.origin == ExecutionInputOrigin.RUNTIME_OBSERVED })
    }

    @Test
    fun foreachRestoresOuterBindingsAndExposesOnlyPostLoopCallerReferences() {
        val source = xmlSource(
            body = """
                <select id="find">
                    <bind name="outer" value="'preserved'"/>
                    <foreach collection="rows" item="item" index="idx">
                        <bind name="local" value="'inner'"/>
                        #{item}, #{idx}, #{local}, #{outer}
                    </foreach>
                    #{item}, #{idx}, #{local}, #{outer}
                </select>
            """.trimIndent(),
        )
        val evidence = MyBatisInvocationContractFactory.build(source).requirements.single().provenance.evidence
        assertEquals(
            listOf("item", "idx", "local"),
            evidence.filterIsInstance<InputEvidence.Placeholder>().map { it.expression },
        )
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
            parameters = listOf(parameter(0, VALUE_ALIAS, "java.lang.String", VALUE_ALIAS)),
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
    fun explicitEmptyIncludeKeyRemainsDistinctFromAMissingName() {
        val source = xmlSource(
            body = """
                <sql id="leaf">SELECT ${rawOpen}}, ${rawOpen} }, ${rawOpen}prefix}id</sql>
                <select id="find">
                    <include refid="leaf">
                        <property name="" value="a"/>
                        <property name=" " value="b"/>
                        <property name="prefix" value=""/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        assertFalse(contract.isPreparationBlocked)
        assertTrue(contract.requirements.isEmpty())
        val prepared = xmlSuccess(request(source, contract, environment(contract, emptyList())))
        assertEquals("SELECT a, b, id", normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.isEmpty())
    }

    @Test
    fun escapedIncludePropertyKeepsRuntimeCallerApproval() {
        val source = xmlSource(
            body = """
                <sql id="leaf">SELECT ${rawOpen}v}</sql>
                <sql id="forward">
                    <include refid="leaf"><property name="v" value="\${rawOpen}v}"/></include>
                </sql>
                <select id="find">
                    <include refid="forward"><property name="v" value="fixed"/></include>
                </select>
            """.trimIndent(),
            mapperParameters = listOf(parameter(0, "v", String::class.java.name, "v")),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val caller = contract.requirements.single()
        assertTrue(caller.usesRawInterpolation)
        val inputs = environment(contract, listOf(caller.id to InputValue.Text("chosen")))
        val prepared = xmlSuccess(request(source, contract, inputs))
        assertEquals("SELECT chosen", normalizeSql(prepared.sqlWithPlaceholders))
        assertTrue(prepared.rawInterpolations.any { it.requirementId == caller.id })
    }

    @Test
    fun nestedIncludesDistinguishEscapedTokensFromGrowingReplacements() {
        fun chain(replacement: String): XmlMapperPreparationSource = xmlSource(
            body = buildString {
                append("""<sql id="f0">SELECT ${rawOpen}v}</sql>""")
                for (level in 1..5) {
                    append("""<sql id="f$level"><include refid="f${level - 1}">""")
                    append("""<property name="v" value="$replacement"/></include></sql>""")
                }
                append("""<select id="find"><include refid="f5"><property name="v" value="seed"/></include></select>""")
            },
        )
        val token = "${rawOpen}v}"
        val escaped = MyBatisInvocationContractFactory.build(chain("\\$token".repeat(4)))
        val uses = escaped.requirements.single().provenance.evidence.filterIsInstance<InputEvidence.Placeholder>()
        assertEquals(List(4) { "v" }, uses.map { it.expression })
        val growing = MyBatisInvocationContractFactory.build(chain(token.repeat(16)))
        assertEquals("xml-include-expansion-budget-exceeded", growing.blockingProblems.single().code)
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

    // OracleParameterMapper.array declares Long[], so the stock resolver must receive a reference array.
    private fun boxedLongArray(vararg values: Long) = values.toTypedArray()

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
        val actual = normalizeRuntime(payload(fixture.source, mapOf(0 to value)).parameterObject)
        check(actual is Map<*, *>) { "Expected a parameter map for $methodName" }
        val method = method(methodName)
        assertTrue(method.parameterTypes.single().isInstance(runtimeValue))
        val expected = normalizeRuntime(
            ParamNameResolver(Configuration(), method, method.declaringClass)
                .getNamedParams(arrayOf(runtimeValue)),
        )
        check(expected is Map<*, *>) { "Expected a stock parameter map for $methodName" }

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
            MethodSignature(QUERY_PARAM, parameters.map { it.typeIdentity }),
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
