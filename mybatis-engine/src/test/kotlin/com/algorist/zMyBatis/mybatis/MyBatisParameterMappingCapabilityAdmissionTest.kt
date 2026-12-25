package com.algorist.zMyBatis.mybatis

import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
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
}
