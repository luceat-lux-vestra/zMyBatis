package com.algorist.zMyBatis.core.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlIncludeGraphResolverPropertyTest {
    private val file = SourceFileId("vfs:/mapper.xml")
    private val namespace = "fixture.Mapper"
    private val targetKey = "target"
    private val leafA = "leafA"
    private val leafB = "leafB"
    private val leafC = "leafC"
    private val wrapper = "wrapper"
    private val dispatch = "dispatch"
    private val nextKey = "next"
    private val propOpen = String(charArrayOf('$', '{'))
    private val propA = "a"
    private val cycId = "cyc"

    private fun node(id: String, includes: List<XmlIncludeGraphResolver.IncludeRef<String>> = emptyList()) =
        XmlIncludeGraphResolver.FragmentNode(
            identity = XmlIncludeGraphResolver.FragmentIdentity(file, namespace, id, databaseId = null),
            payload = includes,
        )

    private fun ref(
        refid: String,
        properties: Map<String, String> = emptyMap(),
        hasInvalidProperties: Boolean = false,
        ownerNs: String = namespace,
    ) = XmlIncludeGraphResolver.IncludeRef(
        refid = refid,
        ownerFileId = file,
        ownerNamespace = ownerNs,
        payload = refid,
        properties = properties,
        hasInvalidProperties = hasInvalidProperties,
    )

    private fun resolve(
        rootIncludes: List<XmlIncludeGraphResolver.IncludeRef<String>>,
        fragments: List<XmlIncludeGraphResolver.FragmentNode<List<XmlIncludeGraphResolver.IncludeRef<String>>>>,
    ) = XmlIncludeGraphResolver.resolve<List<XmlIncludeGraphResolver.IncludeRef<String>>, String, Nothing>(
        rootIncludes = rootIncludes,
        candidatesByCanonicalName = fragments.groupBy { it.canonicalName },
        effectiveDatabaseId = null,
        includesOf = { it.payload },
    )

    @Test
    fun substitutorHandlesEscapingDefaultValuesAndLengthLimit() {
        val rawPlaceholder = "${propOpen}raw}"
        assertEquals(rawPlaceholder, XmlIncludePropertySubstitutor.substitute("\\$rawPlaceholder", emptyMap(), 64))
        assertEquals("a\\}b", XmlIncludePropertySubstitutor.substitute("${propOpen}k}", mapOf("k" to "a\\}b"), 64))
        val enableDefault = XmlIncludePropertySubstitutor.KEY_ENABLE_DEFAULT_VALUE
        val trueFlag = "true"
        assertEquals(
            "fb",
            XmlIncludePropertySubstitutor.substitute(
                "${propOpen}miss:fb}",
                mapOf(enableDefault to trueFlag),
                64,
            ),
        )
        assertEquals(
            "hit",
            XmlIncludePropertySubstitutor.substitute(
                "${propOpen}k|fb}",
                mapOf(
                    enableDefault to trueFlag,
                    XmlIncludePropertySubstitutor.KEY_DEFAULT_VALUE_SEPARATOR to "|",
                    "k" to "hit",
                ),
                64,
            ),
        )
        val unclosed = "${propOpen}unclosed"
        assertEquals(unclosed, XmlIncludePropertySubstitutor.substitute(unclosed, mapOf("x" to "1"), 64))
        assertNull(XmlIncludePropertySubstitutor.substitute("${propOpen}big}", mapOf("big" to "123456789"), 5))

        val overrideVal = "override"
        val outerVal = "outer"
        val merged = XmlIncludePropertySubstitutor.merge(
            declarations = linkedMapOf(propA to overrideVal, "b" to "$propOpen$propA}"),
            inherited = mapOf(propA to outerVal),
            maxLength = 64,
        )
        assertEquals(mapOf(propA to overrideVal, "b" to outerVal), merged)
    }

    @Test
    fun resolvesLiteralBaselineAndPropertySelectedNestedTargets() {
        val fragments = listOf(
            node(leafA),
            node(leafB),
            node(leafC),
            node(wrapper, listOf(ref("$propOpen$targetKey}"))),
        )
        val literal = resolve(listOf(ref(leafA)), fragments) as XmlIncludeGraphResolver.ResolutionResult.Resolved
        assertEquals(listOf(leafA), literal.visitedFragments.map { it.identity.fragmentId })

        val dynamic = resolve(
            listOf(
                ref(wrapper, mapOf(targetKey to leafA)),
                ref(wrapper, mapOf(targetKey to leafB)),
            ),
            fragments,
        ) as XmlIncludeGraphResolver.ResolutionResult.Resolved
        assertEquals(listOf(wrapper, leafA, leafB), dynamic.visitedFragments.map { it.identity.fragmentId })
        assertEquals(
            listOf(leafA, leafB),
            dynamic.edges.filter { it.inheritedProperties.isNotEmpty() }.map { it.target.identity.fragmentId },
        )
    }

    @Test
    fun forwardsPropertiesAndReentersDispatcherUnderDifferentContext() {
        val step1 = "step1"
        val fragments = listOf(
            node(leafA),
            node(step1, listOf(ref(dispatch, mapOf(nextKey to leafA)))),
            node(dispatch, listOf(ref("$propOpen$nextKey}"))),
        )
        val result = resolve(
            listOf(ref(dispatch, mapOf(nextKey to step1))),
            fragments,
        ) as XmlIncludeGraphResolver.ResolutionResult.Resolved
        assertEquals(listOf(dispatch, step1, leafA), result.visitedFragments.map { it.identity.fragmentId })
    }

    @Test
    fun rejectsUnresolvedInvalidCyclicAndBudgetExhaustedTargets() {
        val targetPlaceholder = "$propOpen$targetKey}"
        val missing = ref(wrapper, mapOf("other" to leafA))
        val fragments = listOf(
            node(leafA),
            node(wrapper, listOf(ref(targetPlaceholder))),
            node(cycId, listOf(ref(targetPlaceholder))),
        )
        val unresolved = resolve(listOf(missing), fragments) as XmlIncludeGraphResolver.ResolutionResult.Failed
        assertTrue(unresolved.failure is XmlIncludeGraphResolver.ResolutionFailure.UnsupportedReference)

        val invalid = resolve(
            listOf(ref(leafA, hasInvalidProperties = true)),
            fragments,
        ) as XmlIncludeGraphResolver.ResolutionResult.Failed
        assertTrue(invalid.failure is XmlIncludeGraphResolver.ResolutionFailure.InvalidIncludeProperties)

        val cyclic = resolve(
            listOf(ref(cycId, mapOf(targetKey to cycId))),
            fragments,
        ) as XmlIncludeGraphResolver.ResolutionResult.Failed
        assertTrue(cyclic.failure is XmlIncludeGraphResolver.ResolutionFailure.DependencyCycle)

        val valKey = "v"
        val doubleExpr = "$propOpen$valKey}$propOpen$valKey}"
        val bombChain = (0..18).map { idx ->
            val name = "b$idx"
            val next = if (idx == 0) {
                emptyList()
            } else {
                listOf(ref("b${idx - 1}", mapOf(valKey to doubleExpr)))
            }
            node(name, next)
        }
        val bomb = resolve(
            listOf(ref("b18", mapOf(valKey to "x"))),
            bombChain,
        ) as XmlIncludeGraphResolver.ResolutionResult.Failed
        assertTrue(bomb.failure is XmlIncludeGraphResolver.ResolutionFailure.BudgetExceeded)
    }
}
