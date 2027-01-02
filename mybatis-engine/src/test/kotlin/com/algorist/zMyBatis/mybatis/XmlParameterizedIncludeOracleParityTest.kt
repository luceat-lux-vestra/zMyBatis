package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.SourceDependencyEdge
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import org.apache.ibatis.builder.xml.XMLMapperBuilder
import org.apache.ibatis.session.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlParameterizedIncludeOracleParityTest {
    private val openProp = "\${"
    private val rootFile = SourceFileId("vfs:/root.xml")
    private val sharedFile = SourceFileId("vfs:/shared.xml")
    private val rootNamespace = "fixture.Mapper"
    private val findId = "find"
    private val rootResource = "root.xml"
    private val rev = SourceRevision("r1")
    private val boxedLong = JavaTypeIdentity("java.lang.Long")

    @Test
    fun literalAndPropertySelectedNestedTargetsMatchStockMyBatis() {
        val mapperXml = wrapMapper(
            rootNamespace,
            """
                <sql id="leaf">42</sql>
                <sql id="pick"><include refid="${openProp}target}"/></sql>
                <select id="$findId">
                  SELECT <include refid="pick"><property name="target" value="leaf"/></include>
                </select>
            """.trimIndent(),
        )
        val stockSql = normalize(stockBoundSql(listOf(rootResource to mapperXml), emptyMap()))
        assertEquals("SELECT 42", stockSql)

        val source = singleSource(mapperXml)
        val contract = MyBatisInvocationContractFactory.build(source)
        assertTrue(contract.requirements.isEmpty())
        assertTrue(contract.aliases.isEmpty())
        val env = (InputEnvironment.validate(contract, emptyList()) as InputEnvironmentResult.Success).environment
        val req = (MyBatisPreparationRequest.create(source, contract, env) as PreparationRequestResult.Ready).request
        val prepared = XmlMapperPreparationEngine.prepare(req) as PreparationResult.Success
        assertEquals(stockSql, normalize(prepared.execution.sqlWithPlaceholders))
    }

    @Test
    fun multiplePropertyContextsExcludeUnselectedFragmentsFromContractAndOracle() {
        val mapperXml = wrapMapper(
            rootNamespace,
            """
                <sql id="a">a_col = #{aId}</sql>
                <sql id="b">b_col = #{bId}</sql>
                <sql id="c">c_col = #{cId}</sql>
                <sql id="branch"><include refid="${openProp}sel}"/></sql>
                <select id="$findId">
                  SELECT 1 WHERE
                  <include refid="branch"><property name="sel" value="a"/></include>
                  AND <include refid="branch"><property name="sel" value="b"/></include>
                </select>
            """.trimIndent(),
        )
        val params = linkedMapOf<String, Any?>("aId" to 10L, "bId" to 20L, "cId" to 30L)
        val stockSql = normalize(stockBoundSql(listOf(rootResource to mapperXml), params))
        assertEquals("SELECT 1 WHERE a_col = ? AND b_col = ?", stockSql)

        val aName = "aId"
        val bName = "bId"
        val cName = "cId"
        val source = singleSource(
            mapperXml,
            mapperParameters = listOf(
                JavaMethodParameterMetadata(0, aName, boxedLong, aName),
                JavaMethodParameterMetadata(1, bName, boxedLong, bName),
                JavaMethodParameterMetadata(2, cName, boxedLong, cName),
            ),
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = (
            InputEnvironment.validate(
                contract,
                listOf(
                    ProvidedInput(contract.requirements[0].id, InputValue.IntegerValue(BigInteger.valueOf(10)), ExecutionInputOrigin.USER_ENTERED),
                    ProvidedInput(contract.requirements[1].id, InputValue.IntegerValue(BigInteger.valueOf(20)), ExecutionInputOrigin.USER_ENTERED),
                    ProvidedInput(contract.requirements[2].id, InputValue.IntegerValue(BigInteger.valueOf(30)), ExecutionInputOrigin.USER_ENTERED),
                ),
            ) as InputEnvironmentResult.Success
        ).environment
        val req = (MyBatisPreparationRequest.create(source, contract, env) as PreparationRequestResult.Ready).request
        val prepared = XmlMapperPreparationEngine.prepare(req) as PreparationResult.Success
        assertEquals(stockSql, normalize(prepared.execution.sqlWithPlaceholders))
        assertEquals(
            listOf(BigInteger.valueOf(10), BigInteger.valueOf(20)).map(InputValue::IntegerValue),
            prepared.execution.orderedBindings.map { it.value },
        )
    }

    @Test
    fun crossNamespaceQualifiedAndUnqualifiedPropertyTargetsPreserveNamespace() {
        val sharedXml = wrapMapper(
            "shared.Fragments",
            """
                <sql id="nested">99</sql>
                <sql id="entry"><include refid="${openProp}next}"/></sql>
            """.trimIndent(),
        )
        val rootXml = wrapMapper(
            rootNamespace,
            """
                <sql id="nested">42</sql>
                <select id="$findId">
                  SELECT
                    <include refid="shared.Fragments.entry"><property name="next" value="nested"/></include>,
                    <include refid="shared.Fragments.entry"><property name="next" value="shared.Fragments.nested"/></include>
                </select>
            """.trimIndent(),
        )
        val stockSql = normalize(stockBoundSql(listOf("shared.xml" to sharedXml, rootResource to rootXml), emptyMap()))
        assertEquals("SELECT 42 , 99", stockSql)

        val stmtId = XmlStatementId(rootFile, rootNamespace, findId)
        val graph = StatementSourceGraph(
            CapturedStatement(stmtId, StatementKind.SELECT, SourceRange(0, rootXml.length)),
            listOf(
                SourceSnapshot(rootFile, rev, rootXml),
                SourceSnapshot(sharedFile, rev, sharedXml),
            ),
            listOf(SourceDependencyEdge(rootFile, sharedFile, SourceRange(0, 1))),
        )
        val source = XmlMapperPreparationSource(graph)
        val contract = MyBatisInvocationContractFactory.build(source)
        val env = (InputEnvironment.validate(contract, emptyList()) as InputEnvironmentResult.Success).environment
        val req = (MyBatisPreparationRequest.create(source, contract, env) as PreparationRequestResult.Ready).request
        val prepared = XmlMapperPreparationEngine.prepare(req) as PreparationResult.Success
        assertEquals(stockSql, normalize(prepared.execution.sqlWithPlaceholders))
    }

    @Test
    fun unresolvedAndCyclicPropertyTargetsFailClosed() {
        val unresolvedXml = wrapMapper(
            rootNamespace,
            """
                <sql id="pick"><include refid="${openProp}missing}"/></sql>
                <select id="$findId">SELECT <include refid="pick"/></select>
            """.trimIndent(),
        )
        val unresolved = projectFailure(unresolvedXml)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, unresolved.failure.kind)

        val cyclicXml = wrapMapper(
            rootNamespace,
            """
                <sql id="loop"><include refid="${openProp}target}"/></sql>
                <select id="$findId">
                  SELECT <include refid="loop"><property name="target" value="loop"/></include>
                </select>
            """.trimIndent(),
        )
        val cyclic = projectFailure(cyclicXml)
        assertEquals(PreparationFailureKind.MYBATIS_PARSE, cyclic.failure.kind)
    }

    private fun projectFailure(xml: String): XmlMapperPreparationProjection.Result.Failed {
        val source = singleSource(xml)
        val contract = MyBatisInvocationContractFactory.build(source)
        assertTrue(contract.isPreparationBlocked)
        return XmlMapperPreparationProjection.project(
            source = source,
            statementId = source.sourceGraph.rootStatement.id as XmlStatementId,
            effectiveDatabaseId = null,
        ) as XmlMapperPreparationProjection.Result.Failed
    }

    private fun singleSource(
        xml: String,
        mapperParameters: List<JavaMethodParameterMetadata>? = null,
    ): XmlMapperPreparationSource {
        val stmtId = XmlStatementId(rootFile, rootNamespace, findId)
        val graph = StatementSourceGraph(
            CapturedStatement(stmtId, StatementKind.SELECT, SourceRange(0, xml.length)),
            listOf(SourceSnapshot(rootFile, rev, xml)),
            emptyList(),
        )
        val method = mapperParameters?.let { params ->
            XmlMapperMethodCapture(
                stmtId,
                SourceSnapshot(SourceFileId("vfs:/Mapper.java"), rev, "x".repeat(256)),
                SourceRange(10, 60),
                params,
            )
        }
        return XmlMapperPreparationSource(graph, mapperMethod = method)
    }

    private fun stockBoundSql(documents: List<Pair<String, String>>, params: Map<String, Any?>): String {
        val configuration = Configuration()
        for ((resource, xml) in documents) {
            XMLMapperBuilder(
                ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)),
                configuration,
                resource,
                configuration.sqlFragments,
            ).parse()
        }
        return configuration.getMappedStatement("$rootNamespace.$findId").getBoundSql(params).sql
    }

    private fun wrapMapper(namespace: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n" +
            "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n" +
            "<mapper namespace=\"$namespace\">\n$body\n</mapper>"

    private fun normalize(sql: String): String =
        sql.trim()
            .replace(Regex("\\s*,\\s*"), " , ")
            .replace(Regex("\\s+"), " ")
}
