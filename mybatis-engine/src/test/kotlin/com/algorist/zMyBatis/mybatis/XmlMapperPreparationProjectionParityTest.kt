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
import org.apache.ibatis.builder.xml.XMLMapperBuilder
import org.apache.ibatis.mapping.BoundSql
import org.apache.ibatis.session.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(projected.contains("parameterType=\"map\""))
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
        assertTrue(projected.contains("parameterType=\"map\""))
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
    fun staticNestedRefidCanSelectDifferentFragmentsInSiblingCallSites() {
        val selected = "$" + "{selected}"
        val inherited = "$" + "{outer}"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="first">41</sql>
                    <sql id="user-columns">42</sql>
                    <sql id="inner"><include refid="$selected"/></sql>
                    <sql id="forward">
                        <include refid="inner"><property name="selected" value="$inherited"/></include>
                    </sql>
                    <select id="find">
                        SELECT <include refid="forward"><property name="outer" value="first"/></include>,
                        <include refid="forward"><property name="outer" value="user-columns"/></include>
                    </select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixture, null)
        val projected = ready(fixture).documents.single { !it.rootStatementDocument }.content
        assertTrue(projected.contains("id=\"first\""))
        assertTrue(projected.contains("id=\"user-columns\""))
    }

    @Test
    fun staticRefidUsesStockNestedRootNamespaceAndPreservesBindingProvenance() {
        val selected = "$" + "{selected}"
        val root = mapperDocument(
            "example.Mapper",
            """
                <sql id="value">#{record.id,jdbcType=BIGINT}</sql>
                <select id="find" parameterType="map">
                    SELECT <include refid="common.Mapper.forward"><property name="selected" value="value"/></include>
                </select>
            """.trimIndent(),
        )
        val shared = mapperDocument(
            "common.Mapper",
            """
                <sql id="value">0</sql>
                <sql id="forward">
                    <include refid="common.Mapper.indirection">
                        <property name=" selected " value="common.Mapper.value"/>
                    </include>
                </sql>
                <sql id="indirection"><include refid="$selected"/></sql>
            """.trimIndent(),
        )
        val base = inlineFixture(root)
        val sharedSnapshot = SourceSnapshot(SourceFileId("shared.xml"), SourceRevision("r-shared"), shared)
        val snapshots = base.snapshots + sharedSnapshot
        val fixture = base.copy(
            snapshots = snapshots,
            source = XmlMapperPreparationSource(
                StatementSourceGraph(base.source.sourceGraph.rootStatement, snapshots, emptyList()),
            ),
        )
        assertProjectionParity(fixture, mapOf("record" to mapOf("id" to 42L)))
        val contract = MyBatisInvocationContractFactory.XmlInvocationUsageScanner.scan(ready(fixture))
        assertTrue("the chosen fragment must own caller evidence", contract.requiresCallerObject)
        assertTrue(contract.rawUses.isEmpty())
    }

    @Test
    fun propertySelectedRefidRefusesCustomPropertyParserWhenStockSelectsADifferentFragment() {
        val selected = "${'$'}{choice_leaf}"
        val xml = mapperDocument(
            "example.Mapper",
            """
                <sql id="first">41</sql>
                <sql id="second">42</sql>
                <sql id="forward"><include refid="$selected"/></sql>
                <select id="find">
                    SELECT <include refid="forward">
                        <property name="choice_leaf" value="first"/>
                        <property name="choice" value="second"/>
                        <property name="org.apache.ibatis.parsing.PropertyParser.enable-default-value" value="true"/>
                        <property name="org.apache.ibatis.parsing.PropertyParser.default-value-separator" value="_"/>
                    </include>
                </select>
            """.trimIndent(),
        )
        val full = Configuration()
        parseMapper(full, xml, "full:custom-property-parser")
        val stockSql = snapshot(full, "example.Mapper.find", null).sql
        assertEquals("SELECT 42", stockSql.replace(Regex("\\s+"), " ").trim())

        val fixture = inlineFixture(xml)
        val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue(
            "custom parser controls must prevent static selection, got $result",
            result is XmlMapperPreparationProjection.Result.Failed,
        )
        assertEquals(
            "xml-preparation-projection-include-custom-property-parser-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun propertyParserControlsDoNotDisableFixedRefids() {
        val text = "${'$'}{choice_leaf}"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="value">$text</sql>
                    <select id="find">
                        SELECT <include refid="value">
                            <property name="choice_leaf" value="41"/>
                            <property name="choice" value="42"/>
                            <property name="org.apache.ibatis.parsing.PropertyParser.enable-default-value" value="true"/>
                            <property name="org.apache.ibatis.parsing.PropertyParser.default-value-separator" value="_"/>
                        </include>
                    </select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixture, null)
    }

    @Test
    fun numericLeadingFragmentIdIsSupportedWhenFixedButRefusedAsStaticSelector() {
        val selected = "${'$'}{selected}"
        val fixed = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="2nd_cols">42</sql>
                    <select id="find">SELECT <include refid="2nd_cols"/></select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixed, null)
        val xml = mapperDocument(
            "example.Mapper",
            """
                <sql id="2nd_cols">42</sql>
                <sql id="forward"><include refid="$selected"/></sql>
                <select id="find">
                    SELECT <include refid="forward"><property name="selected" value="2nd_cols"/></include>
                </select>
            """.trimIndent(),
        )
        val full = Configuration()
        parseMapper(full, xml, "full:numeric-leading-fragment-id")
        assertEquals(
            "SELECT 42",
            snapshot(full, "example.Mapper.find", null).sql.replace(Regex("\\s+"), " ").trim(),
        )

        val fixture = inlineFixture(xml)
        val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
        assertEquals(
            "xml-preparation-projection-include-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun commentSplitRawOpenerCannotBypassPropertySelectedRefidScope() {
        val selected = "${'$'}{selected}"
        val splitRaw = "${'$'}<!-- ignored -->{rewrite}"
        val include = """
            <include refid="forward">
                <property name="selected" value="value"/>
                <property name="rewrite" value="replacement"/>
            </include>
        """.trimIndent()
        for ((fragment, statement, stockSql) in listOf(
            Triple(splitRaw, "SELECT $include", "SELECT replacement"),
            Triple("42", "SELECT $include, $splitRaw", "SELECT 42 , replacement"),
        )) {
            val xml = mapperDocument(
                "example.Mapper",
                """
                    <sql id="value">$fragment</sql>
                    <sql id="forward"><include refid="$selected"/></sql>
                    <select id="find">$statement</select>
                """.trimIndent(),
            )
            val full = Configuration()
            parseMapper(full, xml, "full:comment-split-raw")
            assertEquals(
                stockSql,
                snapshot(full, "example.Mapper.find", mapOf("rewrite" to "replacement"))
                    .sql.replace(Regex("\\s+"), " ").trim(),
            )
            val fixture = inlineFixture(xml)
            val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
            assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
            assertEquals(
                "xml-preparation-projection-include-unsupported",
                (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
            )
        }
    }

    @Test
    fun commentSplitRuntimeMappingOptionCannotBypassClassLoadingGuard() {
        val xml = mapperDocument(
            "example.Mapper",
            """
                <select id="find">SELECT #{picked,java<!-- ignored -->Type=java.io.File}</select>
            """.trimIndent(),
        )
        val full = Configuration()
        parseMapper(full, xml, "full:comment-split-mapping-option")
        val stock = full.getMappedStatement("example.Mapper.find").getBoundSql(mapOf("picked" to 42L))
        assertEquals(java.io.File::class.java, stock.parameterMappings.single().javaType)

        val fixture = inlineFixture(xml)
        val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue(result is XmlMapperPreparationProjection.Result.Failed)
        assertEquals(
            "xml-preparation-runtime-class-loading-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun fixedIncludeStillSubstitutesCommentSplitPropertyAndIgnoresCommentOnlyMappingOption() {
        val splitRaw = "${'$'}<!-- ignored -->{rewrite}"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="value">$splitRaw <!-- javaType=java.io.File --></sql>
                    <select id="find">
                        SELECT <include refid="value"><property name="rewrite" value="replacement"/></include>
                    </select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixture, null)
    }

    @Test
    fun unprovenRefidAndCycleDoNotReachStockExecution() {
        val selected = "$" + "{selected}"
        val external = "$" + "{external.name}"
        for (
            properties in listOf(
                "",
                """<property name="selected" value="$external"/>""",
                """<property name="selected" value="forward"/>""",
            )
        ) {
            val fixture = inlineFixture(
                mapperDocument(
                    "example.Mapper",
                    """
                        <sql id="forward"><include refid="$selected"/></sql>
                        <select id="find">SELECT <include refid="forward">$properties</include></select>
                    """.trimIndent(),
                ),
            )
            assertTrue(
                XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
                    is XmlMapperPreparationProjection.Result.Failed,
            )
        }
    }

    @Test
    fun duplicateSelectorPropertiesRefuseIndividuallyValidFragmentTargets() {
        val selected = "$" + "{selected}"
        val first = """<property name="selected" value="first"/>"""
        val second = """<property name="selected" value="second"/>"""
        fun fixture(properties: String) = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="first">41</sql>
                    <sql id="second">42</sql>
                    <sql id="forward"><include refid="$selected"/></sql>
                    <select id="find">SELECT <include refid="forward">$properties</include></select>
                """.trimIndent(),
            ),
        )

        assertProjectionParity(fixture(first), null)
        assertProjectionParity(fixture(second), null)

        val duplicate = fixture(first + second)
        val result = XmlMapperPreparationProjection.project(duplicate.source, duplicate.statementId, null)
        assertTrue(
            "duplicate declarations must fail before stock execution, got $result",
            result is XmlMapperPreparationProjection.Result.Failed,
        )
        assertEquals(
            "xml-preparation-projection-include-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun fixedIncludeForwardingInterpolationAlongsideParameterizedRefidIsRefused() {
        val selected = "$" + "{selected}"
        val x = "$" + "{x}"
        val b = "$" + "{b}"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="value">42</sql>
                    <sql id="forward"><include refid="$selected"/></sql>
                    <sql id="frag">$x</sql>
                    <select id="find">
                        <bind name="b" value="'#{picked}'"/>
                        SELECT <include refid="forward"><property name="selected" value="value"/></include>,
                        <include refid="frag"><property name="x" value="$b"/></include>
                    </select>
                """.trimIndent(),
            ),
        )
        val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue(
            "expected projection refusal for non-selection interpolation, got $result",
            result is XmlMapperPreparationProjection.Result.Failed,
        )
        assertEquals(
            "xml-preparation-projection-include-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun cdataSplitDollarAndElementSplitDollarMatchStockWithoutFalseRefusal() {
        val selected = "$" + "{selected}"
        val cdataSplit = "$" + "<![CDATA[{x}]]>"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="value">'$cdataSplit'</sql>
                    <sql id="forward"><include refid="$selected"/></sql>
                    <select id="find">
                        SELECT <include refid="forward"><property name="selected" value="value"/></include>
                        <if test="ok">, '$' <if test="ok">||</if> '{x}'</if>
                    </select>
                """.trimIndent(),
            ),
        )
        assertProjectionParity(fixture, mapOf("ok" to true, "x" to "CALLER"))
    }

    @Test
    fun branchingDagWithUnusedInheritedPropertiesProjectsLinearly() {
        val depth = 24
        val fragments = buildString {
            for (i in 0 until depth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"><property name="p$i" value="a"/></include><include refid="n${i + 1}"><property name="p$i" value="b"/></include></sql>""",
                )
            }
            appendLine("""<sql id="n$depth">1</sql>""")
        }
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    $fragments
                    <select id="find">SELECT 1 FROM (SELECT <include refid="n0"/>) t</select>
                """.trimIndent(),
            ),
        )
        val projected = ready(fixture)
        assertFalse(projected.selectorOnlyPropertyUseProven)
        assertTrue(projected.documents.single { !it.rootStatementDocument }.content.contains("""id="n$depth""""))
    }

    @Test
    fun branchingDagWithReachableExponentialReferencedPropertiesFailsClosedAtVisitBudget() {
        val expDepth = 15
        val expFragments = buildString {
            appendLine("""<sql id="a">1</sql>""")
            appendLine("""<sql id="b">2</sql>""")
            for (i in 0 until expDepth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"><property name="p$i" value="a"/></include><include refid="n${i + 1}"><property name="p$i" value="b"/></include></sql>""",
                )
            }
            append("<sql id=\"n$expDepth\">")
            for (i in 0 until expDepth) {
                append("""<include refid="${'$'}{p$i}"/>""")
            }
            appendLine("</sql>")
        }
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    $expFragments
                    <select id="find">SELECT <include refid="n0"/></select>
                """.trimIndent(),
            ),
        )
        val result = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue("expected budget refusal, got $result", result is XmlMapperPreparationProjection.Result.Failed)
        assertEquals(
            "xml-preparation-projection-include-unsupported",
            (result as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
    }

    @Test
    fun propertySelectedFragmentDoesNotAdmitAdditionalSqlInterpolation() {
        val selected = "$" + "{selected}"
        val text = "$" + "{displayValue}"
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """
                    <sql id="plain">$text</sql>
                    <sql id="forward"><include refid="$selected"/></sql>
                    <select id="find">
                        SELECT <include refid="forward"><property name="selected" value="plain"/></include>
                    </select>
                """.trimIndent(),
            ),
        )
        val projection = XmlMapperPreparationProjection.project(fixture.source, fixture.statementId, null)
        assertTrue(projection is XmlMapperPreparationProjection.Result.Failed)
        assertEquals(
            "xml-preparation-projection-include-unsupported",
            (projection as XmlMapperPreparationProjection.Result.Failed).failure.code,
        )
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
    fun selectedApplicationParameterTypeRemainsTypedRefusalInP1() {
        val fixture = inlineFixture(
            mapperDocument(
                "example.Mapper",
                """<select id="find" parameterType="example.Payload">SELECT #{value}</select>""",
            ),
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
}
