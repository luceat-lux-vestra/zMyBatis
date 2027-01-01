package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2OgnlSafetyAdmissionTest {
    @Test
    fun sequentialEnumBindsReuseOneScopeAndIsolateBranchWrites() {
        val initial = IsolatedOgnlAstAdmission.EnumTrackingState(singleDirectEnum = true)
        val bindings = IsolatedOgnlAstAdmission.EnumBindings(initial)
        val names = bindings.state.nonEnumBindNames
        repeat(4096) { bindings.assign("v$it", IsolatedOgnlAstAdmission.EnumExpressionClassification.NONE) }
        assertTrue(names === bindings.state.nonEnumBindNames)
        assertEquals(4096, names.size)
        assertTrue(initial.nonEnumBindNames.isEmpty())

        fun inspect(body: String) = DynamicOgnlSafetyAdmission.failureForScript(
            """<script>$body<if test="x gt 0">SELECT 1</if></script>""",
            enumContext = DynamicOgnlSafetyAdmission.EnumRelationalContext(singleDirectEnum = true),
        )
        val bind = """<bind name="x" value="1"/>"""
        assertNull(inspect(bind))
        assertNull(inspect("""<choose><when test="true">$bind</when><otherwise>$bind</otherwise></choose>"""))
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, inspect("""<if test="true">$bind</if>""")?.kind)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, inspect("""<bind name=" x " value="1"/>""")?.kind)
    }

    @Test
    fun repeatedRawOriginsParseOnceWithoutSharingResolvedScopes() {
        val counts = mutableMapOf<String, Int>()
        val origins = RuntimeRawInterpolationRecorder.CallerOrigins { expression ->
            counts[expression] = counts.getOrDefault(expression, 0) + 1
            StaticOgnlAstParser.extractRootIdentifiers(expression)
        }
        val literal = "'" + "a".repeat(32_768) + "'"
        val constant = listOf("x" to literal)
        val caller = "caller"
        repeat(512) {
            assertEquals(emptySet<String>(), origins.resolve("x", constant))
            assertEquals(setOf(caller), origins.resolve("x", listOf("x" to caller)))
        }
        assertEquals(mapOf("x" to 1, literal to 1, caller to 1), counts)
        assertNull(origins.resolve("x", listOf("x" to "(")))
    }

    @Test
    fun rawEnumTrackingReusesPrefixesAndRestoresShadowedAliases() {
        val enumName = "status"
        val sibling = "other"
        val initial = IsolatedOgnlAstAdmission.EnumTrackingState(enumIdentifiers = setOf(enumName))
        var calls = 0
        val tracker = RuntimeRawInterpolationRecorder.EnumOrigins(initial) { expression, state ->
            calls++
            IsolatedOgnlAstAdmission.classifyEnumExpression(expression, state)
        }
        val assignments = mutableListOf<Pair<String, String>>()
        val count = 512
        repeat(count) {
            assignments += "x" to "'a'"
            assertTrue(!tracker.hasEnumTaint("1", assignments.toList()))
        }
        assertEquals(2 * count, calls)
        val active = assignments + ("x" to enumName)
        assertTrue(tracker.hasEnumTaint("x", active))
        assertTrue(!tracker.hasEnumTaint("x", active + ("x" to "'a'")))
        assertTrue(tracker.hasEnumTaint("x", active))
        assertTrue(!tracker.hasEnumTaint("x", assignments))
        assertTrue(tracker.hasEnumTaint("x", assignments + (sibling to enumName) + ("x" to sibling)))
        assertTrue(!tracker.hasEnumTaint("x", assignments + (sibling to "'a'") + ("x" to sibling)))
        assertEquals(setOf(enumName), initial.enumIdentifiers)
    }

    @Test
    fun standardPropertyExpressionsRemainStockOwned() {
        val script = """
            <script>
                <bind name="pattern" value="'%' + name + '%'"/>
                SELECT id FROM products
                <where>
                    <if test="user.id != null and ids.size > 0">
                        AND owner_id = #{user.id}
                    </if>
                    <foreach collection="ids" item="id" open=" AND id IN (" separator="," close=")">
                        #{id}
                    </foreach>
                </where>
            </script>
        """.trimIndent()

        assertNull(DynamicOgnlSafetyAdmission.failureForScript(script))
    }

    @Test
    fun executableOgnlCapabilitiesRemainRejectedBeforeEvaluation() {
        val expressions = listOf(
            "@java.lang.System@getProperty('user.home')",
            "new java.lang.String('x')",
            "name.trim()",
            "name.class",
        )

        expressions.forEach { expression ->
            val failure = DynamicOgnlSafetyAdmission.failureForExpressions(listOf(expression))
            requireNotNull(failure)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
            assertEquals("mybatis-ognl-runtime-capability-unsupported", failure.code)
            assertTrue(failure.bindingProperty?.isNotBlank() == true)
        }
    }

    @Test
    fun malformedXmlAndMissingRootAreDistinctTypedParseFailures() {
        val malformed = requireNotNull(DynamicOgnlSafetyAdmission.failureForScript("<script><if></script>"))
        assertEquals(PreparationFailureKind.MYBATIS_PARSE, malformed.kind)
        assertEquals("mybatis-dynamic-script-malformed", malformed.code)
        assertEquals(org.apache.ibatis.builder.BuilderException::class.java.name, malformed.diagnosticType)

        val absent = requireNotNull(DynamicOgnlSafetyAdmission.failureForScript("<mapper/>"))
        assertEquals(malformed.kind, absent.kind)
        assertEquals(malformed.code, absent.code)
        assertNull(absent.diagnosticType)
    }

    @Test
    fun malformedOgnlRemainsTypedWithoutCallerPropertyAllowlist() {
        val failure = DynamicOgnlSafetyAdmission.failureForExpressions(listOf("("))
        requireNotNull(failure)
        assertEquals(PreparationFailureKind.OGNL, failure.kind)
        assertEquals("mybatis-ognl-expression-malformed", failure.code)
    }

    @Test
    fun reservedBindContextMutationRemainsRejected() {
        val failure = DynamicOgnlSafetyAdmission.failureForScript(
            """
                <script>
                    <bind name="_parameter" value="name"/>
                    SELECT 1
                </script>
            """.trimIndent(),
        )
        requireNotNull(failure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals("mybatis-ognl-runtime-capability-unsupported", failure.code)
        assertEquals("Bind[reserved-context]", failure.bindingProperty)
    }
}
