package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedMyBatisSandboxAdversarialTest {
    @Test
    fun directLayer2ScriptInvocationBlocksStaticInstanceArrayAndReflectiveExploits() {
        sideEffectCounter.set(0)
        val probeClass = IsolatedMyBatisSandboxAdversarialTest::class.java.name
        val payload = linkedMapOf<String, Any?>(
            "text" to "abc",
            "list" to arrayListOf("a", "b"),
            "map" to linkedMapOf("k" to "v"),
            "objArr" to arrayOf("x"),
            "boolArr" to booleanArrayOf(true),
            "byteArr" to byteArrayOf(1),
            "shortArr" to shortArrayOf(1),
            "charArr" to charArrayOf('a'),
            "intArr" to intArrayOf(1),
            "longArr" to longArrayOf(1L),
            "floatArr" to floatArrayOf(1.0f),
            "doubleArr" to doubleArrayOf(1.0),
        )

        // 1. Host application class is invisible to the child sandbox classloader.
        val hostStaticCall = IsolatedMyBatisSandbox.prepareScript(
            script = "<script><if test=\"@$probeClass@recordSideEffect() != null\">SELECT 1</if></script>",
            parameterType = MyBatisParameterType.Multi,
            parameterObject = payload,
        )
        assertTrue(hostStaticCall is IsolatedMyBatisSandbox.Result.Failed)
        hostStaticCall as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.OGNL, hostStaticCall.failure.kind)
        assertEquals("mybatis-ognl-evaluation-failure", hostStaticCall.failure.code)
        assertEquals("java.lang.ClassNotFoundException", hostStaticCall.failure.diagnosticType)

        // 2. JDK static methods, instance methods (including all primitive arrays),
        //    reflective properties, and mutations are denied by OgnlSandboxGuard.
        val exploits = listOf(
            "<script><if test=\"@java.lang.Runtime@getRuntime() != null\">SELECT 1</if></script>",
            "<script><if test=\"@java.lang.System@getProperty('user.home') != null\">SELECT 1</if></script>",
            "<script><if test=\"text.trim() != ''\">SELECT 1</if></script>",
            "<script><if test=\"list.add('evil')\">SELECT 1</if></script>",
            "<script><if test=\"map.put('a', 'b') == null\">SELECT 1</if></script>",
            "<script><if test=\"objArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"boolArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"byteArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"shortArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"charArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"intArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"longArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"floatArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"doubleArr.clone() != null\">SELECT 1</if></script>",
            "<script><if test=\"text.class != null\">SELECT 1</if></script>",
            "<script><if test=\"text['class'] != null\">SELECT 1</if></script>",
            "<script><if test=\"(map.k = 'mutated') != null\">SELECT 1</if></script>",
        )

        for (script in exploits) {
            val result = IsolatedMyBatisSandbox.prepareScript(
                script = script,
                parameterType = MyBatisParameterType.Multi,
                parameterObject = payload,
            )
            assertTrue("Expected Layer 2 failure for $script", result is IsolatedMyBatisSandbox.Result.Failed)
            result as IsolatedMyBatisSandbox.Result.Failed
            assertEquals(
                "Expected UNSUPPORTED_SEMANTIC for $script but got ${result.failure}",
                PreparationFailureKind.UNSUPPORTED_SEMANTIC,
                result.failure.kind,
            )
            assertEquals(
                "mybatis-ognl-runtime-capability-unsupported",
                result.failure.code,
            )
        }
        assertEquals("Exploit side effect must never execute", 0, sideEffectCounter.get())
    }

    @Test
    fun directLayer2XmlInvocationEnforcesIdenticalOgnlAndResourcesLockdown() {
        sideEffectCounter.set(0)
        val probeClass = IsolatedMyBatisSandboxAdversarialTest::class.java.name

        // 1. Host class static call is invisible inside the child XML sandbox loader.
        val xmlWithHostStaticCall = mapperDocument(
            """
                <select id="find">
                    SELECT 1
                    <if test="@$probeClass@recordSideEffect() != null">WHERE 1 = 1</if>
                </select>
            """.trimIndent(),
        )
        val hostResult = IsolatedMyBatisSandbox.prepareXml(
            documentResources = listOf("zmybatis:test@1"),
            documentContents = listOf(xmlWithHostStaticCall),
            rootResourceIdentity = "zmybatis:test@1",
            canonicalStatementId = "example.Mapper.find",
            expectedCommandType = "SELECT",
            parameterType = MyBatisParameterType.None,
            parameterObject = null,
            fresh = true,
        )
        assertTrue(hostResult is IsolatedMyBatisSandbox.Result.Failed)
        hostResult as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.OGNL, hostResult.failure.kind)
        assertEquals("mybatis-ognl-evaluation-failure", hostResult.failure.code)
        assertEquals("java.lang.ClassNotFoundException", hostResult.failure.diagnosticType)
        assertEquals(0, sideEffectCounter.get())

        // 2. JDK static call is denied by OgnlSandboxGuard inside the XML sandbox.
        val xmlWithJdkStaticCall = mapperDocument(
            """
                <select id="find">
                    SELECT 1
                    <if test="@java.lang.Runtime@getRuntime() != null">WHERE 1 = 1</if>
                </select>
            """.trimIndent(),
        )
        val jdkResult = IsolatedMyBatisSandbox.prepareXml(
            documentResources = listOf("zmybatis:test@1b"),
            documentContents = listOf(xmlWithJdkStaticCall),
            rootResourceIdentity = "zmybatis:test@1b",
            canonicalStatementId = "example.Mapper.find",
            expectedCommandType = "SELECT",
            parameterType = MyBatisParameterType.None,
            parameterObject = null,
            fresh = true,
        )
        assertTrue(jdkResult is IsolatedMyBatisSandbox.Result.Failed)
        jdkResult as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, jdkResult.failure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", jdkResult.failure.code)

        // Resources.classForName inside XML sandbox cannot load host application classes.
        val xmlWithHostClass = mapperDocument(
            """
                <select id="find" parameterType="$probeClass">
                    SELECT 1
                </select>
            """.trimIndent(),
        )
        val classResult = IsolatedMyBatisSandbox.prepareXml(
            documentResources = listOf("zmybatis:test@2"),
            documentContents = listOf(xmlWithHostClass),
            rootResourceIdentity = "zmybatis:test@2",
            canonicalStatementId = "example.Mapper.find",
            expectedCommandType = "SELECT",
            parameterType = MyBatisParameterType.None,
            parameterObject = null,
            fresh = true,
        )
        assertTrue(classResult is IsolatedMyBatisSandbox.Result.Failed)
        classResult as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.MYBATIS_PARSE, classResult.failure.kind)
        assertEquals("mybatis-xml-mapper-parse-failure", classResult.failure.code)
    }

    @Test
    fun nonJdkContainersCustomTypesAndCyclesAreRejectedAtInboundBoundary() {
        val customMap = object : LinkedHashMap<String, Any?>() {
            init {
                put("id", 1L)
            }
        }
        val customList = object : ArrayList<Any?>() {
            init {
                add(1L)
            }
        }
        val cyclicMap = linkedMapOf<String, Any?>()
        cyclicMap["self"] = cyclicMap

        val cyclicList = ArrayList<Any?>()
        cyclicList.add(cyclicList)

        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(customMap))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(customList))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(mapOf("nested" to customMap)))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(listOf(CustomValue())))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(arrayOf(CustomValue())))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(cyclicMap))
        assertFalse(IsolatedMyBatisSandbox.safeInboundValue(cyclicList))
        assertFalse(
            IsolatedMyBatisSandbox.safeParameterType(MyBatisParameterType.Single(CustomValue::class.java)),
        )

        val rejected = IsolatedMyBatisSandbox.prepareScript(
            script = "SELECT #{id}",
            parameterType = MyBatisParameterType.Multi,
            parameterObject = customMap,
        )
        assertTrue(rejected is IsolatedMyBatisSandbox.Result.Failed)
        rejected as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.PREPARATION_INVARIANT, rejected.failure.kind)
        assertEquals("mybatis-isolated-parameter-value-not-jdk-owned", rejected.failure.diagnosticType)
    }

    @Test
    fun concurrentScriptAndXmlSandboxInvocationsPreserveTcclAndNeverCrossContaminate() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 16).map { index ->
                executor.submit(
                    Callable {
                        val thread = Thread.currentThread()
                        val originalTccl = thread.contextClassLoader
                        val sql = if (index % 2 == 0) {
                            val res = IsolatedMyBatisSandbox.prepareScript(
                                script = "<script><if test=\"id == $index\">SELECT #{id}</if></script>",
                                parameterType = MyBatisParameterType.Multi,
                                parameterObject = linkedMapOf<String, Any?>("id" to index.toLong()),
                            )
                            check(res is IsolatedMyBatisSandbox.Result.Ready) { "script failed: $res" }
                            assertEquals(index.toLong(), (res.boundSql.mappings.single().runtimeValue as MyBatisRuntimeValueSnapshot.Ready).value)
                            res.boundSql.sql.trim()
                        } else {
                            val res = IsolatedMyBatisSandbox.prepareXml(
                                documentResources = listOf("zmybatis:concurrent-$index@1"),
                                documentContents = listOf(
                                    mapperDocument("<select id=\"find\">SELECT $index</select>"),
                                ),
                                rootResourceIdentity = "zmybatis:concurrent-$index@1",
                                canonicalStatementId = "example.Mapper.find",
                                expectedCommandType = "SELECT",
                                parameterType = MyBatisParameterType.None,
                                parameterObject = null,
                                fresh = false,
                            )
                            check(res is IsolatedMyBatisSandbox.Result.Ready) { "xml failed: $res" }
                            res.boundSql.sql.trim()
                        }
                        assertSame(originalTccl, thread.contextClassLoader)
                        sql
                    },
                )
            }

            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            results.forEachIndexed { index, sql ->
                val expected = if (index % 2 == 0) "SELECT ?" else "SELECT $index"
                assertEquals(expected, sql)
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
        }
    }

    @Test
    fun stackOverflowErrorIsClassifiedAsControlledUnsupportedDepthFailureWhileFatalErrorsRethrow() {
        val wrappedOverflow = InvocationTargetException(StackOverflowError("deep OGNL evaluation"))
        // Must not rethrow StackOverflowError as fatal.
        IsolatedMyBatisSandbox.rethrowFatal(wrappedOverflow)

        val classified = IsolatedMyBatisSandbox.classifyFailure(wrappedOverflow, isXml = false)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, classified.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", classified.code)
        assertEquals("OGNL[evaluation-depth]", classified.bindingProperty)
        assertEquals("java.lang.StackOverflowError", classified.diagnosticType)

        // Direct deep expression through Layer 2 must return a typed Failure instead of escaping
        // as an unhandled StackOverflowError.
        val deepExpr = "!".repeat(10_000) + "flag"
        val deepResult = IsolatedMyBatisSandbox.prepareScript(
            script = "<script><if test=\"$deepExpr\">SELECT 1</if></script>",
            parameterType = MyBatisParameterType.Multi,
            parameterObject = linkedMapOf<String, Any?>("flag" to true),
        )
        assertTrue(deepResult is IsolatedMyBatisSandbox.Result.Failed)
        deepResult as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, deepResult.failure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", deepResult.failure.code)
        assertEquals("OGNL[evaluation-depth]", deepResult.failure.bindingProperty)

        // Genuine fatal errors and CancellationException still rethrow with original identity.
        for (fatal in listOf(AssertionError("fatal"), LinkageError("linkage"), CancellationException("cancelled"))) {
            val caught = runCatching {
                IsolatedMyBatisSandbox.rethrowFatal(InvocationTargetException(RuntimeException("wrap", fatal)))
            }.exceptionOrNull()
            assertSame(fatal, caught)
        }
    }

    private fun mapperDocument(body: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n" +
            "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n" +
            "<mapper namespace=\"example.Mapper\">$body</mapper>"

    private class CustomValue

    companion object {
        private val sideEffectCounter = AtomicInteger(0)

        @JvmStatic
        fun recordSideEffect(): String {
            sideEffectCounter.incrementAndGet()
            return "executed"
        }
    }
}
