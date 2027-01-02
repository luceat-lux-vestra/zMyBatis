package com.algorist.zMyBatis.mybatis

import org.junit.Assert.assertEquals
import org.junit.Test

class IsolatedOgnlExactRootBatchAdmissionTest {
    @Test
    fun singleExactRootPropertyRemainsAvailableForFocusedAdmissionChecks() {
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Admitted,
            IsolatedOgnlAstAdmission.inspectExactRootProperty("ids", "ids"),
        )
    }

    @Test
    fun multipleExactRootPropertiesAreAdmittedInOneBatch() {
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Admitted,
            IsolatedOgnlAstAdmission.inspectExactRootProperties(
                listOf("ids", "otherIds", "entries"),
            ),
        )
    }

    @Test
    fun batchFailureIdentifiesTheExpressionThatIsNotAPropertyRoot() {
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Unsupported(
                nodeType = "ASTProperty[exact-root-required]",
                expression = "true",
            ),
            IsolatedOgnlAstAdmission.inspectExactRootProperties(
                listOf("ids", "true", "entries"),
            ),
        )
    }

    @Test
    fun namedPropertiesPreserveRootAndExpressionContext() {
        val roots = setOf("order")
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Admitted,
            IsolatedOgnlAstAdmission.inspect(listOf("order.id"), roots),
        )
        assertEquals(
            IsolatedOgnlAstAdmission.Result.UnprovenProperty("other"),
            IsolatedOgnlAstAdmission.inspect(listOf("other.id"), roots),
        )
        val denied = "classLoader"
        val reason = "ASTProperty[class]"
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Unsupported(reason, denied),
            IsolatedOgnlAstAdmission.inspectExactRootProperty(denied, denied),
        )
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Unsupported(reason),
            IsolatedOgnlAstAdmission.inspect(listOf("order.$denied"), roots),
        )
    }

    @Test
    fun ordinaryDynamicAdmissionKeepsItsPreexistingFailureShape() {
        val oversized = "a".repeat(65_537)
        assertEquals(
            IsolatedOgnlAstAdmission.Result.Unsupported("OGNL[expression-length]"),
            IsolatedOgnlAstAdmission.inspect(listOf(oversized), setOf("a")),
        )
    }
}
