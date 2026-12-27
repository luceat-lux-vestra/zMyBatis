package com.algorist.zMyBatis.core.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StaticXmlIncludeTest {
    @Test
    fun longDottedLiteralValuesValidateIterativelyWithoutStackOverflow() {
        val longFragment = "a.".repeat(5_000) + "a"
        val child = StaticXmlInclude.childProperties(
            emptyMap(),
            listOf("selected" to longFragment),
        )
        assertEquals(longFragment, child?.get("selected"))

        val longPropertyKey = "a.".repeat(5_000) + "a"
        assertEquals(
            longPropertyKey,
            StaticXmlInclude.referencedPropertyKey("\${$longPropertyKey}"),
        )
    }

    @Test
    fun identifierGrammarRejectsEmptySegmentsAndLeadingOrTrailingDots() {
        for (invalid in listOf("", ".a", "a.", "a..b", "2nd", "a.2nd", "a b", "a/b")) {
            val child = StaticXmlInclude.childProperties(
                mapOf("selected" to "previous"),
                listOf("selected" to invalid),
            )
            assertNull("expected rejection for <$invalid>", child?.get("selected"))
        }
        val valid = StaticXmlInclude.childProperties(
            emptyMap(),
            listOf("selected" to "common.Mapper.my-fragment_1"),
        )
        assertEquals("common.Mapper.my-fragment_1", valid?.get("selected"))
    }
}
