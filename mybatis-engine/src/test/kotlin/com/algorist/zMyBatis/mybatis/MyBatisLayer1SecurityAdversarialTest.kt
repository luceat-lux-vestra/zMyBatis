package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyBatisLayer1SecurityAdversarialTest {
    @Test
    fun mixedContentRawExpressionAfterChildElementIsRejectedInScriptAndXml() {
        val script = """
            <script>
                SELECT 1
                <if test="flag">AND active = 1</if>
                ${'$'}{@java.lang.Runtime@getRuntime().exec('id')}
            </script>
        """.trimIndent()

        val scriptFailure = DynamicOgnlSafetyAdmission.failureForScript(script)
        requireNotNull(scriptFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, scriptFailure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", scriptFailure.code)

        val mapperXml = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <mapper namespace="example.Mapper">
                <select id="find">
                    SELECT 1
                    <where>
                        <if test="flag">AND active = 1</if>
                    </where>
                    <![CDATA[ ${'$'}{@java.lang.System@getProperty('user.home')} ]]>
                </select>
            </mapper>
        """.trimIndent()

        val xmlFailure = DynamicOgnlSafetyAdmission.failureForMapperDocuments(listOf(mapperXml))
        requireNotNull(xmlFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, xmlFailure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", xmlFailure.code)
    }

    @Test
    fun escapedClosingBraceInsideRawExpressionDoesNotTruncateMaliciousSuffix() {
        val sql = "SELECT " + "$" + "{'a\\}' + @java.lang.System@exit(0)}"
        val extracted = DynamicOgnlSafetyAdmission.extractRawExpressions(sql)
        assertEquals(listOf("'a}' + @java.lang.System@exit(0)"), extracted)

        val failure = DynamicOgnlSafetyAdmission.failureForExpressions(extracted)
        requireNotNull(failure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", failure.code)
        assertEquals("ASTStaticMethod", failure.bindingProperty)

        val script = "<script>$sql</script>"
        val scriptFailure = DynamicOgnlSafetyAdmission.failureForScript(script)
        requireNotNull(scriptFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, scriptFailure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", scriptFailure.code)
    }

    @Test
    fun databaseIdDetectionUsesAstAcrossMixedContentAndIgnoresStringLiterals() {
        val mixedAfterIf = """
            <script>
                SELECT 1
                <if test="flag">AND active = 1</if>
                ${'$'}{_databaseId}
            </script>
        """.trimIndent()
        val missingAuthority = DynamicOgnlSafetyAdmission.failureForScript(
            mixedAfterIf,
            databaseIdAvailable = false,
        )
        requireNotNull(missingAuthority)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, missingAuthority.kind)
        assertEquals("mybatis-database-id-authority-unavailable", missingAuthority.code)

        val stringLiteralOnly = """
            <script>
                <if test="label == '_databaseId'">SELECT 1</if>
            </script>
        """.trimIndent()
        assertNull(
            DynamicOgnlSafetyAdmission.failureForScript(
                stringLiteralOnly,
                databaseIdAvailable = false,
            ),
        )

        // Root-level constant indexed access `['_databaseId']` reads the root context's
        // _databaseId entry and must be refused when databaseId authority is unavailable.
        val indexedRootDatabaseId = """
            <script>
                <if test="['_databaseId'] == 'PostgreSQL'">SELECT 1</if>
            </script>
        """.trimIndent()
        val indexedRootFailure = DynamicOgnlSafetyAdmission.failureForScript(
            indexedRootDatabaseId,
            databaseIdAvailable = false,
        )
        requireNotNull(indexedRootFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, indexedRootFailure.kind)
        assertEquals("mybatis-database-id-authority-unavailable", indexedRootFailure.code)
        assertEquals(
            setOf("_databaseId"),
            StaticOgnlAstParser.extractRootIdentifiers("['_databaseId'] == 'PostgreSQL'"),
        )

        // Nested constant indexed access `options['_databaseId']` references root `options`,
        // not root `_databaseId`, so it must not falsely trigger databaseId refusal.
        val nestedIndexedKey = """
            <script>
                <if test="options['_databaseId'] == 'PostgreSQL'">SELECT 1</if>
            </script>
        """.trimIndent()
        assertNull(
            DynamicOgnlSafetyAdmission.failureForScript(
                nestedIndexedKey,
                databaseIdAvailable = false,
            ),
        )
        assertEquals(
            setOf("options"),
            StaticOgnlAstParser.extractRootIdentifiers("options['_databaseId'] == 'PostgreSQL'"),
        )
    }

    @Test
    fun astMapWithExplicitClassNameIsRejectedWhilePlainMapLiteralRemainsAdmitted() {
        val maliciousMaps = listOf(
            "#@java.lang.Runtime@{}",
            "#@java.util.HashMap@{'a': 1}",
            "#@java.lang.ProcessBuilder@{'cmd': 'id'}",
        )
        for (expr in maliciousMaps) {
            val result = IsolatedOgnlAstAdmission.inspectCapabilities(listOf(expr))
            assertEquals(
                "Expected ASTMap[class] refusal for $expr",
                IsolatedOgnlAstAdmission.Result.Unsupported("ASTMap[class]"),
                result,
            )
        }

        assertEquals(
            IsolatedOgnlAstAdmission.Result.Admitted,
            IsolatedOgnlAstAdmission.inspectCapabilities(listOf("#{'a': 1, 'b': 'two'}")),
        )
    }

    @Test
    fun astInstanceofProjectionSelectionSequenceAndDynamicIndexingAreRejected() {
        val cases = listOf(
            "x instanceof java.lang.String" to "ASTInstanceof",
            "x instanceof example.EvilClass" to "ASTInstanceof",
            "items.{id}" to "ASTProject",
            "items.{? #this > 0}" to "ASTSelect",
            "items.{^ #this > 0}" to "ASTSelectFirst",
            "items.{$ #this > 0}" to "ASTSelectLast",
            "(a, b)" to "ASTSequence",
            "x['cl' + 'ass']" to "ASTProperty[dynamic-index]",
            "x[key]" to "ASTProperty[dynamic-index]",
            "x[a.b]" to "ASTProperty[dynamic-index]",
            "x['class']" to "ASTProperty[class]",
            "x['classLoader']" to "ASTProperty[class]",
            "x['protectionDomain']" to "ASTProperty[class]",
            "x['declaringClass']" to "ASTProperty[class]",
            "x['getClass']" to "ASTProperty[class]",
        )
        for ((expr, expectedNode) in cases) {
            val result = IsolatedOgnlAstAdmission.inspectCapabilities(listOf(expr))
            assertEquals(
                "Unexpected result for [$expr]",
                IsolatedOgnlAstAdmission.Result.Unsupported(expectedNode),
                result,
            )
        }

        // Static literal indexing remains admitted by capability-only check.
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Admitted,
            IsolatedOgnlAstAdmission.inspectCapabilities(listOf("map['key'] != null and list[0] > 0")),
        )
    }

    @Test
    fun staticOgnlAstParserExtractsRootIdentifiersAndConstantLiteralsAccurately() {
        assertEquals(
            setOf("a", "b", "c", "d", "_databaseId"),
            StaticOgnlAstParser.extractRootIdentifiers(
                "a.prop != null ? b[c + d.x] : (_databaseId == 'PostgreSQL' and 'ignored_literal' != null)",
            ),
        )
        assertEquals(emptySet<String>(), StaticOgnlAstParser.extractRootIdentifiers("'foo _databaseId bar'"))

        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant("hello"),
            StaticOgnlAstParser.parseConstantLiteral("'hello'"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(42),
            StaticOgnlAstParser.parseConstantLiteral("42"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(-42),
            StaticOgnlAstParser.parseConstantLiteral("-42"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(-Long.MAX_VALUE),
            StaticOgnlAstParser.parseConstantLiteral("-${Long.MAX_VALUE}L"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(BigInteger.valueOf(Long.MIN_VALUE)),
            StaticOgnlAstParser.parseConstantLiteral("-9223372036854775808H"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(null),
            StaticOgnlAstParser.parseConstantLiteral("null"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.Constant(true),
            StaticOgnlAstParser.parseConstantLiteral("true"),
        )
        assertEquals(
            StaticOgnlAstParser.ConstantLiteralResult.NotConstant,
            StaticOgnlAstParser.parseConstantLiteral("userId"),
        )
        assertTrue(
            StaticOgnlAstParser.parseConstantLiteral("(") is StaticOgnlAstParser.ConstantLiteralResult.Malformed,
        )
    }
}
