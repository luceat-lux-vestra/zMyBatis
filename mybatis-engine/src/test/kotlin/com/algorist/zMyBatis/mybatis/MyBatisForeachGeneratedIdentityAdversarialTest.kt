package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.input.InternalBindingKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyBatisForeachCapturedIdentityAdversarialTest {
    @Test
    fun capturedPropertyOutsideAdmittedLocalSetIsNeverClaimed() {
        val result = IsolatedMyBatisSandbox.prepareScript(
            script = """
                <script>
                  select
                  <foreach collection="ids" item="item" separator=",">#{item}</foreach>
                </script>
            """.trimIndent(),
            parameterType = MyBatisParameterType.Multi,
            parameterObject = linkedMapOf("ids" to listOf(41L)),
            foreachLocals = mapOf(
                "differentLocal" to InternalBindingKind.FOREACH_ITEM,
            ),
        )

        assertTrue(result is IsolatedMyBatisSandbox.Result.Ready)
        result as IsolatedMyBatisSandbox.Result.Ready
        val mapping = result.boundSql.mappings.single()

        assertEquals("item", mapping.property)
        assertTrue(!mapping.additionalParameter)
        assertNull(mapping.foreachLocal)
        val runtime = mapping.runtimeValue as MyBatisRuntimeValueSnapshot.Ready
        assertEquals(41L, runtime.value)
    }
}
