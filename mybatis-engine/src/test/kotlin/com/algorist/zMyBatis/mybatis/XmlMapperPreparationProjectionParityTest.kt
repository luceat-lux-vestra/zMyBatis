package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlStatementId
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Properties
import org.apache.ibatis.builder.BuilderException
import org.apache.ibatis.builder.xml.XMLMapperBuilder
import org.apache.ibatis.mapping.BoundSql
import org.apache.ibatis.parsing.PropertyParser
import org.apache.ibatis.session.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlMapperPreparationProjectionParityTest {
    @Test
    fun ordinaryResultMetadataIsExcludedWithoutChangingBoundSql() {
        val fixture = resourceFixture(
            rootResource = "parity/ordinary-full.xml",
            namespace = "parity.OrdinaryFull",
            statementId = "withResultMap",
        )
        assertProjectionParity(fixture, mapOf("id" to 42L))

        val projected = ready(fixture).documents.single { it.rootStatementDocument }.content
        assertFalse(projected.contains("<resultMap"))
        assertFalse(projected.contains("resultMap="))
        assertFalse(projected.contains("resultType="))
        assertTrue(projected.contains(PARAMETER_TYPE_MAP_ATTR))
    }

    @Test
    fun resultTypeIsPreparationIrrelevantButBuiltInParameterTypeRemains() {
        val fixture = resourceFixture(
            rootResource = "parity/ordinary-full.xml",
            namespace = "parity.OrdinaryFull",
            statementId = "withResultType",
        )
        assertProjectionParity(fixture, mapOf("name" to "pro"))

        val projected = ready(fixture).documents.single { it.rootStatementDocument }.content
        assertFalse(projected.contains("resultType="))
        assertTrue(projected.contains(PARAMETER_TYPE_MAP_ATTR))
    }

    @Test
    fun historicalLongParameterTypeAndResultMapMatchFullStockMapper() {
        val fixture = resourceFixture(
            rootResource = "parity/historical-product.xml",
            namespace = "com.san.sprinboot.mybatis.h2.spring_boot_myBatis_h2.mapper.ProductMapper",
            statementId = "findById",
        )
        assertProjectionParity(
            fixture = fixture,
            parameterObject = 7L,
            configure = {
                typeAliasRegistry.registerAlias(
                    "Product",
                    com.algorist.zMyBatis.mybatis.parity.HistoricalProduct::class.java,
                )
            },
        )

        val projected = ready(fixture).documents.single { it.rootStatementDocument }.content
        assertTrue(projected.contains("parameterType=\"long\""))
        assertFalse(projected.contains("resultMap="))
    }

    @Test
    fun sameCrossAndNestedIncludesProjectOnlyReachableFragments() {
        val same = resourceFixture(
            rootResource = "parity/include-root.xml",
            namespace = "parity.IncludeMapper",
            statementId = "sameNamespace",
            additionalResources = listOf("parity/include-shared.xml"),
        )
        assertProjectionParity(same, null)

        val cross = resourceFixture(
            rootResource = "parity/include-root.xml",
            namespace = "parity.IncludeMapper",
            statementId = "crossNamespace",
            additionalResources = listOf("parity/include-shared.xml"),
        )
        assertProjectionParity(cross, mapOf("active" to true))

        val nested = resourceFixture(
            rootResource = "parity/include-root.xml",
            namespace = "parity.IncludeMapper",
            statementId = "nested",
            additionalResources = listOf("parity/include-shared.xml"),
        )
        assertProjectionParity(nested, mapOf("tenantId" to 77L))

        val nestedProjection = ready(nested)
        val fragmentText = nestedProjection.documents
            .filterNot { it.rootStatementDocument }
            .joinToString("\n") { it.content }
        assertTrue(fragmentText.contains("id=\"nestedOuter\""))
        assertTrue(fragmentText.contains("id=\"nestedInner\""))
        assertFalse(fragmentText.contains("id=\"columns\""))
        assertFalse(fragmentText.contains("id=\"activePredicate\""))
    }

    @Test
    fun databaseIdSelectsTheSameFragmentVariantAsFullStockMyBatis() {
        val fixture = resourceFixture(
            rootResource = "parity/include-root.xml",
            namespace = "parity.IncludeMapper",
            statementId = "databaseId",
            additionalResources = listOf("parity/include-shared.xml"),
        )
        val databaseId = MyBatisDatabaseId("PostgreSQL")
        assertProjectionParity(fixture, null, databaseId)

        val projected = ready(fixture, databaseId).documents
            .filterNot { it.rootStatementDocument }
            .joinToString("\n") { it.content }
        assertTrue(projected.contains("vendor = 'postgres'"))
        assertFalse(projected.contains("vendor = 'default'"))
    }

    @Test
    fun standardDynamicNodesArePreservedStructurallyByProjection() {
        for (
            statement in listOf(
                "ifCase" to mapOf("enabled" to true, "id" to 7L),
                "chooseCase" to mapOf("mode" to "name", "name" to "pro", "id" to 1L),
                "foreachCase" to mapOf("ids" to listOf(7L, 9L)),
                "whereCase" to mapOf("name" to "pro", "active" to true),
                "trimCase" to mapOf("name" to "pro", "active" to true),
                "bindCase" to mapOf("name" to "pro"),
                "chooseForeach" to mapOf("ids" to listOf(2L, 4L)),
                "bindIf" to mapOf("name" to "customer"),
                "foreachWhere" to mapOf("ids" to listOf(10L, 20L)),
            )
        ) {
            val fixture = resourceFixture(
                rootResource = "parity/dynamic.xml",
                namespace = "parity.DynamicMapper",
                statementId = statement.first,
            )
            assertProjectionParity(fixture, statement.second)
        }
    }

    @Test
    fun updateSetAndWhereNodesPreserveStockBoundSql() {
        val setCase = resourceFixture(
            rootResource = "parity/dynamic.xml",
            namespace = "parity.DynamicMapper",
            statementId = "setCase",
            kind = StatementKind.UPDATE,
        )
        assertProjectionParity(
            setCase,
            mapOf("name" to "pro", "active" to true, "id" to 9L),
        )

        val setWhere = resourceFixture(
            rootResource = "parity/dynamic.xml",
            namespace = "parity.DynamicMapper",
            statementId = "setWhere",
            kind = StatementKind.UPDATE,
        )
        assertProjectionParity(
            setWhere,
            mapOf("name" to "updated", "active" to null, "id" to 5L, "tenantId" to 8L),
        )
    }

    @Test
    fun stockJavaTypeAndTypeHandlerMetadataRemainInProjection() {
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <select id="find" parameterType="map">
                        SELECT #{value,javaType=java.lang.Long,jdbcType=BIGINT,typeHandler=org.apache.ibatis.type.LongTypeHandler}
                    </select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixture, mapOf("value" to 42L))

        val projected = ready(fixture).documents.single().content
        assertTrue(projected.contains("javaType=java.lang.Long"))
        assertTrue(projected.contains("jdbcType=BIGINT"))
        assertTrue(projected.contains("typeHandler=org.apache.ibatis.type.LongTypeHandler"))
    }

    @Test
    fun selectedSelectKeyRemainsTypedRefusalInP1() {
        val fixture = inlineFixture(
            content = mapperDocument(
                "example.Mapper",
                """
                    <insert id="find" parameterType="map">
                        <selectKey keyProperty="id" resultType="long" order="BEFORE">
                            SELECT 1
                        </selectKey>
                        INSERT INTO products(id) VALUES(#{id,jdbcType=BIGINT})
                    </insert>
                """.trimIndent(),
            ),
            kind = StatementKind.INSERT,
        )
        val result = XmlMapperPreparationProjection.project(
            fixture.source,
            fixture.statementId,
            null,
        )
        assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
        result as XmlMapperPreparationProjection.Result.Failed
        assertEquals(
            "xml-preparation-runtime-class-loading-unsupported",
            result.failure.code,
        )
    }

    @Test
    fun unrelatedRuntimeDeclarationsDoNotEnterSelectedStatementProjection() {
        val xml = mapperDocument(
            "example.Mapper",
            """
                <cache type="example.CustomCache"/>
                <resultMap id="PayloadMap" type="example.Payload">
                    <id property="id" column="id"/>
                </resultMap>
                <select id="other" resultType="example.Payload" lang="example.Driver">SELECT 2</select>
                <select id="find">SELECT 1</select>
            """.trimIndent(),
        )
        val fixture = inlineFixture(xml)
        val projection = ready(fixture)

        assertEquals(1, projection.documents.size)
        val projected = projection.documents.single().content
        assertFalse(projected.contains("CustomCache"))
        assertFalse(projected.contains("PayloadMap"))
        assertFalse(projected.contains("example.Payload"))
        assertFalse(projected.contains("example.Driver"))
        assertTrue(projected.contains("SELECT 1"))
    }

    @Test
    fun invalidIncludePropertiesFailBeforeCallerDiscovery() {
        val namespace = "example.Malformed"
        for (declaration in listOf(
            """<property value="x"/>""",
            """<property name="v"/>""",
            """<property name="v" value="first"/><property name="v" value="second"/>""",
        )) {
            val xml = mapperDocument(
                namespace,
                """
                    <sql id="leaf">SELECT 1</sql>
                    <sql id="wrapper"><include refid="leaf">$declaration</include></sql>
                    <select id="find"><include refid="wrapper"/></select>
                """.trimIndent(),
            )
            assertThrows(BuilderException::class.java) { parseMapper(Configuration(), xml, "invalid.xml") }
            val fixture = inlineFixture(xml, namespace)
            val contract = MyBatisInvocationContractFactory.build(fixture.source)
            assertEquals("mybatis-xml-mapper-parse-failure", contract.blockingProblems.single().code)
            assertTrue(contract.requirements.isEmpty())
        }
    }

    @Test
    fun includeFormattingDoesNotCopyInheritedProperties() {
        val namespace = "example.Scopes"
        val inherited = (1..256).joinToString("") { """<property name="p$it" value="x"/>""" }
        fun nested(child: String): Fixture {
            val edges = """<include refid="leaf">$child</include>""".repeat(256)
            val body = """
                <sql id="leaf">x</sql>
                <sql id="many">$edges</sql>
                <select id="find">SELECT <include refid="many">$inherited</include></select>
            """.trimIndent()
            return inlineFixture(mapperDocument(namespace, body), namespace)
        }
        ready(nested(""))
        ready(nested("  \n  "))
        ready(nested("<!-- shared -->"))
        val copying = nested("""<property name="p1" value="override"/>""")
        val result = XmlMapperPreparationProjection.project(copying.source, copying.statementId, null)
        assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
        result as XmlMapperPreparationProjection.Result.Failed
        assertEquals("xml-include-expansion-budget-exceeded", result.failure.code)
    }

    @Test
    fun includeLengthMatchesStockEscapingAndDefaultsBeforeAllocation() {
        val properties = Properties().apply {
            setProperty("v", "x")
            setProperty("a}b", "longer")
            setProperty("empty", "")
        }
        val samples = listOf(
            "\${v}".repeat(32), "\\\${v}", "\${empty}", "\${missing}", "\${a\\}b}",
            "\${v:fallback}", "\${missing:fallback}", "\${v::other}", "\${v", "a\${v}b",
        )
        fun compare() {
            for (sample in samples) {
                val expected = PropertyParser.parse(sample, properties)
                assertEquals(expected, applyIncludeProperties(sample, properties))
                assertEquals(expected.length.toLong(), expandedIncludeLength(sample, properties))
            }
        }
        compare()
        properties.setProperty(PropertyParser.KEY_ENABLE_DEFAULT_VALUE, "true")
        compare()
        properties.setProperty(PropertyParser.KEY_DEFAULT_VALUE_SEPARATOR, "::")
        compare()
    }

    @Test
    fun expandedIncludeWorkIsBoundedBeforeStockParsing() {
        val namespace = "example.Shared"
        fun shared(levels: Int, leaf: String): Fixture {
            val body = buildString {
                append("""<sql id="f0">$leaf</sql>""")
                for (level in 1..levels) {
                    val edge = """<include refid="f${level - 1}"/>"""
                    append("""<sql id="f$level">$edge$edge</sql>""")
                }
                append("""<select id="find" parameterType="example.Query">SELECT <include refid="f$levels"/></select>""")
            }
            return inlineFixture(mapperDocument(namespace, body), namespace)
        }
        assertEquals("example.Query", ready(shared(3, "x")).normalizedDtoParameterType)
        val substituted = inlineFixture(
            mapperDocument(
                namespace,
                """
                    <sql id="leaf">${("${'$'}{v}").repeat(512)}</sql>
                    <select id="find"><include refid="leaf"><property name="v" value="${"x".repeat(8192)}"/></include></select>
                """.trimIndent(),
            ),
            namespace,
        )
        for (fixture in listOf(shared(16, "x"), shared(7, "x".repeat(32768)), substituted)) {
            val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
            assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
            result as XmlMapperPreparationProjection.Result.Failed
            assertEquals("xml-include-expansion-budget-exceeded", result.failure.code)
        }
    }

    @Test
    fun selectedDtoParameterTypeNormalizesToMapWhileReflectiveParameterTypeRemainsRefused() {
        val dtoFixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """<select id="find" parameterType="example.Payload">SELECT #{value}</select>""",
            ),
        )
        val projected = ready(dtoFixture, null)
        val dtoType = "example.Payload"
        assertEquals(dtoType, projected.normalizedDtoParameterType)
        val rootContent = projected.documents.single { it.rootStatementDocument }.content
        assertTrue(rootContent.contains(PARAMETER_TYPE_MAP_ATTR))
        assertFalse(rootContent.contains(dtoType))

        listOf(
            " example.Payload ",
            "example.Payload ",
            " ResultSet",
            "ResultSet",
            "rEsUlTsEt",
            "java.sql.ResultSet",
            "java.lang.Runtime",
            "java.lang.ProcessBuilder.Redirect",
            "org.w3c.dom.Document",
            "org.xml.sax.XMLReader",
            "org.ietf.jgss.GSSName",
        ).forEach { jdkType ->
            val reflectiveFixture = inlineFixture(
                mapperDocument(
                    "example.Mapper",
                    """<select id="find" parameterType="$jdkType">SELECT #{value}</select>""",
                ),
            )
            val result = XmlMapperPreparationProjection.project(
                reflectiveFixture.source,
                reflectiveFixture.statementId,
                null,
            )
            assertTrue("Expected $jdkType to be refused, got $result", result is XmlMapperPreparationProjection.Result.Failed)
            result as XmlMapperPreparationProjection.Result.Failed
            assertEquals(
                "xml-preparation-runtime-class-loading-unsupported",
                result.failure.code,
            )
        }
    }

    @Test
    fun externalEntityRemainsFailClosedBeforeProjectionParse() {
        val fixture = inlineFixture(
            """
                <!DOCTYPE mapper [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <mapper namespace="example.Mapper">
                    <select id="find">SELECT 1</select>
                </mapper>
            """.trimIndent(),
        )
        val result = XmlMapperPreparationProjection.project(
            fixture.source,
            fixture.statementId,
            null,
        )
        assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
        result as XmlMapperPreparationProjection.Result.Failed
        assertEquals("xml-preparation-external-entity-unsupported", result.failure.code)
    }

    @Test
    fun nestedUnqualifiedIncludeResolvesInRootStatementNamespace() {
        val rootNs = "nested.Root"
        val commonNs = "nested.Common"
        val rootFile = SourceFileId("a.xml")
        val commonFile = SourceFileId("b.xml")
        val commonXml = mapperDocument(
            commonNs,
            """
                <sql id="inner">2</sql>
                <sql id="outer"><include refid="inner"/></sql>
            """.trimIndent(),
        )
        val rootXml = mapperDocument(
            rootNs,
            """
                <sql id="inner">1</sql>
                <select id="find">
                    SELECT <include refid="$commonNs.outer"/>
                </select>
            """.trimIndent(),
        )
        val rootSnapshot = SourceSnapshot(rootFile, SourceRevision("r-a"), rootXml)
        val commonSnapshot = SourceSnapshot(commonFile, SourceRevision("r-b"), commonXml)
        val stmtId = XmlStatementId(rootFile, rootNs, "find")
        val graph = StatementSourceGraph(
            CapturedStatement(stmtId, StatementKind.SELECT, SourceRange(0, rootXml.length)),
            listOf(rootSnapshot, commonSnapshot),
            emptyList(),
        )
        val fixture = Fixture(stmtId, listOf(commonSnapshot, rootSnapshot), XmlMapperPreparationSource(graph))
        assertProjectionParity(fixture, mapOf<String, Any?>())

        val rootWithoutInner = mapperDocument(
            rootNs,
            """
                <select id="find">
                    SELECT <include refid="$commonNs.outer"/>
                </select>
            """.trimIndent(),
        )
        val missingSnap = SourceSnapshot(rootFile, SourceRevision("r-a2"), rootWithoutInner)
        val missingGraph = StatementSourceGraph(
            CapturedStatement(stmtId, StatementKind.SELECT, SourceRange(0, rootWithoutInner.length)),
            listOf(missingSnap, commonSnapshot),
            emptyList(),
        )
        val missing = XmlMapperPreparationProjection.project(XmlMapperPreparationSource(missingGraph), stmtId, null)
        assertTrue(missing is XmlMapperPreparationProjection.Result.Failed)
    }

    private fun assertProjectionParity(
        fixture: Fixture,
        parameterObject: Any?,
        databaseId: MyBatisDatabaseId? = null,
        configure: Configuration.() -> Unit = {},
    ) {
        val full = Configuration().apply {
            this.databaseId = databaseId?.value
            configure()
        }
        fixture.snapshots
            .sortedBy { if (it.fileId == fixture.statementId.sourceFileId) 1 else 0 }
            .forEach { snapshot ->
                parseMapper(full, snapshot.content, "full:${snapshot.fileId.value}")
            }

        val projection = ready(fixture, databaseId)
        val projected = Configuration().apply {
            this.databaseId = databaseId?.value
        }
        projection.documents.forEachIndexed { index, document ->
            parseMapper(projected, document.content, "projected:$index")
        }

        val canonical = "${fixture.statementId.namespace}.${fixture.statementId.statementId}"
        val expected = snapshot(full, canonical, parameterObject)
        val actual = snapshot(projected, canonical, parameterObject)

        assertEquals(expected.sql, actual.sql)
        assertEquals(expected.bindings, actual.bindings)
    }

    private fun ready(
        fixture: Fixture,
        databaseId: MyBatisDatabaseId? = null,
    ): XmlMapperPreparationProjection.Result.Ready {
        val result = XmlMapperPreparationProjection.project(
            fixture.source,
            fixture.statementId,
            databaseId,
        )
        assertTrue("expected projection success, got $result", result is XmlMapperPreparationProjection.Result.Ready)
        return result as XmlMapperPreparationProjection.Result.Ready
    }

    private fun snapshot(
        configuration: Configuration,
        statementId: String,
        parameterObject: Any?,
    ): Snapshot {
        val boundSql = configuration.getMappedStatement(statementId).getBoundSql(parameterObject)
        return Snapshot(
            sql = boundSql.sql,
            bindings = boundSql.parameterMappings.map { mapping ->
                val metadata = stockEffectiveParameterMappingMetadata(
                    configuration,
                    boundSql,
                    parameterObject,
                    mapping,
                )
                Binding(
                    property = mapping.property,
                    runtimeValue = comparableValue(metadata.runtimeValue),
                    javaType = metadata.javaTypeIdentity,
                    jdbcType = metadata.jdbcTypeIdentity,
                    typeHandler = metadata.typeHandlerIdentity,
                    mode = metadata.parameterMode,
                    numericScale = metadata.numericScale,
                    mappingValue = mapping.hasValue(),
                    additionalParameter = boundSql.hasAdditionalParameter(mapping.property),
                )
            },
        )
    }

    private fun comparableValue(value: Any?): Any? = when (value) {
        is Array<*> -> value.toList()
        is LongArray -> value.toList()
        is IntArray -> value.toList()
        else -> value
    }

    private fun parseMapper(
        configuration: Configuration,
        content: String,
        resource: String,
    ) {
        ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8)).use { input ->
            XMLMapperBuilder(input, configuration, resource, configuration.sqlFragments).parse()
        }
    }

    @Test
    fun longDottedParameterTypeFailsClosedWithoutRegexStackOverflow() {
        val longIdentifier = "a.".repeat(2500) + "Dto"
        assertFalse(XmlMapperPreparationProjection.isNormalizableDtoParameterType(longIdentifier))
        assertTrue(XmlMapperPreparationProjection.isNormalizableDtoParameterType("com.acme.Order\$Item"))
        assertFalse(XmlMapperPreparationProjection.isNormalizableDtoParameterType("com..acme.Order"))
        assertFalse(XmlMapperPreparationProjection.isNormalizableDtoParameterType("com.acme."))
        assertFalse(XmlMapperPreparationProjection.isNormalizableDtoParameterType("a\$b.Order"))
    }

    private fun resourceFixture(
        rootResource: String,
        namespace: String,
        statementId: String,
        additionalResources: List<String> = emptyList(),
        kind: StatementKind = StatementKind.SELECT,
    ): Fixture {
        val rootFileId = SourceFileId(rootResource)
        val root = SourceSnapshot(rootFileId, SourceRevision("r:$rootResource"), resourceText(rootResource))
        val additional = additionalResources.map { resource ->
            SourceSnapshot(SourceFileId(resource), SourceRevision("r:$resource"), resourceText(resource))
        }
        val statement = XmlStatementId(rootFileId, namespace, statementId)
        val graph = StatementSourceGraph(
            CapturedStatement(statement, kind, SourceRange(0, root.content.length)),
            listOf(root) + additional,
            emptyList(),
        )
        return Fixture(
            statementId = statement,
            snapshots = listOf(root) + additional,
            source = XmlMapperPreparationSource(graph),
        )
    }

    private fun inlineFixture(
        content: String,
        namespace: String = "example.Mapper",
        statementId: String = "find",
        kind: StatementKind = StatementKind.SELECT,
    ): Fixture {
        val fileId = SourceFileId("inline.xml")
        val snapshot = SourceSnapshot(fileId, SourceRevision("r-inline"), content)
        val statement = XmlStatementId(fileId, namespace, statementId)
        val graph = StatementSourceGraph(
            CapturedStatement(statement, kind, SourceRange(0, content.length)),
            listOf(snapshot),
            emptyList(),
        )
        return Fixture(statement, listOf(snapshot), XmlMapperPreparationSource(graph))
    }

    private fun resourceText(name: String): String =
        resource(name).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }

    private fun resource(name: String): InputStream =
        requireNotNull(javaClass.classLoader.getResourceAsStream(name)) {
            "missing parity fixture: $name"
        }

    private fun mapperDocument(namespace: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n" +
            "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n" +
            "<mapper namespace=\"$namespace\">\n" +
            body +
            "\n</mapper>"

    private data class Fixture(
        val statementId: XmlStatementId,
        val snapshots: List<SourceSnapshot>,
        val source: XmlMapperPreparationSource,
    )

    private data class Snapshot(
        val sql: String,
        val bindings: List<Binding>,
    )

    private data class Binding(
        val property: String,
        val runtimeValue: Any?,
        val javaType: String?,
        val jdbcType: String?,
        val typeHandler: String?,
        val mode: String?,
        val numericScale: Int?,
        val mappingValue: Boolean,
        val additionalParameter: Boolean,
    )

    private companion object {
        private const val PARAMETER_TYPE_MAP_ATTR = "parameterType=\"map\""
    }
}
