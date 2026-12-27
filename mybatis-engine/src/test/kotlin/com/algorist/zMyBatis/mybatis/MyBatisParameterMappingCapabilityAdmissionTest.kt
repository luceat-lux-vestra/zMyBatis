package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import org.apache.ibatis.type.TypeAliasRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyBatisParameterMappingCapabilityAdmissionTest {
    @Test
    fun customTypeHandlerIsRejectedAsApplicationRuntimeCapability() {
        val failure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
            "select #{id,typeHandler=fixture.CustomHandler}",
        )

        requireNotNull(failure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_TYPE_HANDLER, failure.kind)
        assertEquals("mybatis-custom-type-handler-unsupported", failure.code)
    }

    @Test
    fun stockTypeHandlerAndExplicitJavaTypeRemainStockOwned() {
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{id,typeHandler=org.apache.ibatis.type.LongTypeHandler,javaType=java.lang.Long}",
            ),
        )
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{id,javaType=java.lang.Long}",
            ),
        )
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{id,javaType=java.math.BigInteger,jdbcType=BIGINT}",
            ),
        )
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{createdAt,javaType=java.time.OffsetDateTime}",
            ),
        )
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{count,javaType=long}, #{flag,javaType=_boolean}",
            ),
        )
    }

    @Test
    fun escapedBoundTokenDoesNotAcquireMappingCapabilityAuthority() {
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select \\#{id,typeHandler=fixture.CustomHandler}",
            ),
        )
    }

    @Test
    fun nonDataJdkAndApplicationJavaTypesAreRejected() {
        val unsafeTypes = listOf(
            "java.lang.Runtime",
            "java.lang.ProcessBuilder",
            "java.lang.ClassLoader",
            "java.lang.Thread",
            "java.util.ServiceLoader",
            "example.Payload",
        )
        for (javaType in unsafeTypes) {
            assertFalse("Expected $javaType to be rejected", MyBatisParameterMappingCapabilityAdmission.isSafeJavaType(javaType))
            val failure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{id,javaType=$javaType}",
            )
            requireNotNull(failure)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
            assertEquals("mybatis-custom-java-type-unsupported", failure.code)
        }
    }

    @Test
    fun nestedRawTokenCannotHideMaliciousTypeHandlerOrJavaTypeOptions() {
        val raw = "$" + "{col}"
        val handlerFailure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
            "select #{$raw,typeHandler=fixture.EvilHandler}",
        )
        requireNotNull(handlerFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_TYPE_HANDLER, handlerFailure.kind)
        assertEquals("mybatis-custom-type-handler-unsupported", handlerFailure.code)

        val javaTypeFailure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
            "select #{$raw,javaType=java.lang.Runtime}",
        )
        requireNotNull(javaTypeFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, javaTypeFailure.kind)
        assertEquals("mybatis-custom-java-type-unsupported", javaTypeFailure.code)
    }

    @Test
    fun malformedTypeHandlerNameWithDoubleDotIsRejected() {
        assertFalse(
            MyBatisParameterMappingCapabilityAdmission.isSafeTypeHandler("org.apache.ibatis.type..Evil"),
        )
        assertTrue(
            MyBatisParameterMappingCapabilityAdmission.isSafeTypeHandler("org.apache.ibatis.type.LongTypeHandler"),
        )
    }

    @Test
    fun excessiveMappingOptionsFailBeforeRecursiveParameterExpressionParsing() {
        val excessive = "select #{id" + ",jdbcType=BIGINT".repeat(10_000) + "}"
        val failure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(excessive)
        requireNotNull(failure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, failure.kind)
        assertEquals("mybatis-parameter-mapping-options-budget-exceeded", failure.code)

        // Boundary check: exactly MAX_PARAMETER_MAPPING_OPTIONS commas is still parsed safely.
        val atLimit = "select #{id" + ",jdbcType=BIGINT".repeat(
            MyBatisParameterMappingCapabilityAdmission.MAX_PARAMETER_MAPPING_OPTIONS,
        ) + "}"
        assertNull(MyBatisParameterMappingCapabilityAdmission.failureForSourceText(atLimit))

        val overLimit = "select #{id" + ",jdbcType=BIGINT".repeat(
            MyBatisParameterMappingCapabilityAdmission.MAX_PARAMETER_MAPPING_OPTIONS + 1,
        ) + "}"
        val overFailure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(overLimit)
        requireNotNull(overFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, overFailure.kind)
        assertEquals("mybatis-parameter-mapping-options-budget-exceeded", overFailure.code)
    }

    @Test
    fun malformedPlaceholderSyntaxDeferringToStockParserDoesNotThrowOutOfAdmission() {
        // ParameterExpression("") and ParameterExpression("id,javaType=") throw
        // StringIndexOutOfBoundsException in MyBatis 3.6.0; admission must not abort with an
        // uncaught RuntimeException so inactive branches work like stock MyBatis and active
        // malformed placeholders reach the normal parse-failure path.
        assertNull(MyBatisParameterMappingCapabilityAdmission.failureForSourceText("select #{}"))
        assertNull(MyBatisParameterMappingCapabilityAdmission.failureForSourceText("select #{id,javaType=}"))
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "<script>SELECT 1<if test=\"false\">#{}</if></script>",
            ),
        )
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "<script>SELECT 1<if test=\"false\">#{id,javaType=}</if></script>",
            ),
        )

        // End-to-end verification through sandbox: inactive malformed placeholder succeeds.
        val inactiveResult = IsolatedMyBatisSandbox.prepareScript(
            script = "<script>SELECT 1<if test=\"false\">#{}</if></script>",
            parameterType = MyBatisParameterType.None,
            parameterObject = null,
        )
        assertTrue(inactiveResult is IsolatedMyBatisSandbox.Result.Ready)
        inactiveResult as IsolatedMyBatisSandbox.Result.Ready
        assertEquals("SELECT 1", inactiveResult.boundSql.sql.trim())

        // Active malformed placeholder reaches normal typed MYBATIS_PARSE failure.
        val activeResult = IsolatedMyBatisSandbox.prepareScript(
            script = "SELECT #{id,javaType=}",
            parameterType = MyBatisParameterType.None,
            parameterObject = null,
        )
        assertTrue(activeResult is IsolatedMyBatisSandbox.Result.Failed)
        activeResult as IsolatedMyBatisSandbox.Result.Failed
        assertEquals(PreparationFailureKind.MYBATIS_PARSE, activeResult.failure.kind)
        assertEquals("mybatis-sql-source-parse-failure", activeResult.failure.code)
    }

    @Test
    fun allStockTypeAliasRegistryDataAliasesIncludingPrimitiveByteArrayAreAdmitted() {
        assertNull(
            MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                "select #{payload,javaType=_byte[],jdbcType=VARBINARY}",
            ),
        )

        val stockAliases = TypeAliasRegistry().typeAliases.keys
        val expectedSafeAliases = stockAliases - "resultset"
        assertTrue("Expected _byte[] in stock TypeAliasRegistry", "_byte[]" in expectedSafeAliases)
        for (alias in expectedSafeAliases) {
            assertTrue(
                "Expected stock TypeAliasRegistry alias '$alias' to be admitted",
                MyBatisParameterMappingCapabilityAdmission.isSafeJavaType(alias),
            )
            assertNull(
                "Expected placeholder with javaType=$alias to be admitted",
                MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
                    "select #{value,javaType=$alias}",
                ),
            )
        }

        // JDBC ResultSet alias must remain rejected.
        assertFalse(MyBatisParameterMappingCapabilityAdmission.isSafeJavaType("ResultSet"))
        assertFalse(MyBatisParameterMappingCapabilityAdmission.isSafeJavaType("resultset"))
        val resultSetFailure = MyBatisParameterMappingCapabilityAdmission.failureForSourceText(
            "select #{cursor,javaType=ResultSet}",
        )
        requireNotNull(resultSetFailure)
        assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, resultSetFailure.kind)
        assertEquals("mybatis-custom-java-type-unsupported", resultSetFailure.code)

        // End-to-end sandbox preparation with javaType=_byte[],jdbcType=VARBINARY succeeds.
        val prepared = IsolatedMyBatisSandbox.prepareScript(
            script = "SELECT #{payload,javaType=_byte[],jdbcType=VARBINARY}",
            parameterType = MyBatisParameterType.Multi,
            parameterObject = linkedMapOf<String, Any?>("payload" to byteArrayOf(1, 2, 3)),
        )
        assertTrue("Expected _byte[] mapping to prepare cleanly: $prepared", prepared is IsolatedMyBatisSandbox.Result.Ready)
        prepared as IsolatedMyBatisSandbox.Result.Ready
        assertEquals("SELECT ?", prepared.boundSql.sql.trim())
        assertEquals("[B", prepared.boundSql.mappings.single().mappingJavaTypeIdentity)
    }
}
