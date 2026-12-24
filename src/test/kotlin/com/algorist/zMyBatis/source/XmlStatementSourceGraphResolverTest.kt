package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.ConventionalMyBatisDatabaseIds
import com.algorist.zMyBatis.core.source.MyBatisDatabaseId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.XmlStatementId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlStatementSourceGraphResolverTest {
    @Test
    fun databaseIdRootVariantsSelectPostgresqlAndOracleFromTargetAuthority() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <select id="find">SELECT default</select>
                  <select id="find" databaseId="PostgreSQL">SELECT postgres</select>
                  <select id="find" databaseId="Oracle">SELECT oracle</select>
                </mapper>
            """.trimIndent(),
        )
        val id = rootId(root, "a.Mapper", "find")

        val postgresResult = resolveWithDatabaseId(
            MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
            id,
            root,
        ) as XmlStatementSourceGraphResult.Resolved
        val oracleResult = resolveWithDatabaseId(
            MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.ORACLE),
            id,
            root,
        ) as XmlStatementSourceGraphResult.Resolved
        val postgres = postgresResult.graph
        val oracle = oracleResult.graph

        assertEquals(ConventionalMyBatisDatabaseIds.POSTGRESQL, postgresResult.effectiveDatabaseId?.value)
        assertEquals(ConventionalMyBatisDatabaseIds.ORACLE, oracleResult.effectiveDatabaseId?.value)

        val postgresTag = root.snapshot.content.substring(
            postgres.rootStatement.sourceRange.startOffset,
            postgres.rootStatement.sourceRange.endOffsetExclusive,
        )
        val oracleTag = root.snapshot.content.substring(
            oracle.rootStatement.sourceRange.startOffset,
            oracle.rootStatement.sourceRange.endOffsetExclusive,
        )
        assertTrue(postgresTag.contains("databaseId=\"PostgreSQL\""))
        assertTrue(oracleTag.contains("databaseId=\"Oracle\""))
    }

    @Test
    fun databaseIdFragmentVariantControlsReachableDependencyGraph() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="columns"><include refid="default.Common.base"/></sql>
                  <sql id="columns" databaseId="PostgreSQL"><include refid="pg.Common.base"/></sql>
                  <sql id="columns" databaseId="Oracle"><include refid="ora.Common.base"/></sql>
                  <select id="find">SELECT <include refid="columns"/></select>
                </mapper>
            """.trimIndent(),
        )
        val defaultCommon = document(
            "default.xml",
            """<mapper namespace="default.Common"><sql id="base">default_col</sql></mapper>""",
        )
        val pgCommon = document(
            "pg.xml",
            """<mapper namespace="pg.Common"><sql id="base">pg_col</sql></mapper>""",
        )
        val oraCommon = document(
            "ora.xml",
            """<mapper namespace="ora.Common"><sql id="base">ora_col</sql></mapper>""",
        )
        val id = rootId(root, "a.Mapper", "find")

        val postgres = resolved(
            resolveWithDatabaseId(
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
                id,
                root,
                defaultCommon,
                pgCommon,
                oraCommon,
            ),
        )
        val oracle = resolved(
            resolveWithDatabaseId(
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.ORACLE),
                id,
                root,
                defaultCommon,
                pgCommon,
                oraCommon,
            ),
        )

        assertEquals(
            setOf("vfs:root.xml", "vfs:pg.xml"),
            postgres.sourceSnapshots.map { it.fileId.value }.toSet(),
        )
        assertEquals(
            setOf("vfs:root.xml", "vfs:ora.xml"),
            oracle.sourceSnapshots.map { it.fileId.value }.toSet(),
        )
    }

    @Test
    fun databaseIdDependentRootFailsNarrowlyWithoutAuthorityOrWithUnprovenCustomMapping() {
        val conventional = document(
            "conventional.xml",
            """
                <mapper namespace="a.Mapper">
                  <select id="find">SELECT default</select>
                  <select id="find" databaseId="PostgreSQL">SELECT postgres</select>
                </mapper>
            """.trimIndent(),
        )
        val conventionalFailure = failed(
            resolve(conventional, rootId(conventional, "a.Mapper", "find")),
        )
        assertTrue(conventionalFailure is XmlStatementSourceGraphFailure.DatabaseIdAuthorityUnavailable)

        val custom = document(
            "custom.xml",
            """
                <mapper namespace="a.Mapper">
                  <select id="find">SELECT default</select>
                  <select id="find" databaseId="PostgreSQL">SELECT conventional</select>
                  <select id="find" databaseId="pg">SELECT custom</select>
                </mapper>
            """.trimIndent(),
        )
        val customFailure = failed(
            resolveWithDatabaseId(
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
                rootId(custom, "a.Mapper", "find"),
                custom,
            ),
        )
        assertTrue(customFailure is XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven)
        customFailure as XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven
        assertEquals(listOf("pg"), customFailure.declaredDatabaseIds)
    }

    @Test
    fun xmlDatabaseIdIdentityIsExactAndNeverWhitespaceNormalized() {
        fun assertUnproven(databaseId: String) {
            val document = document(
                "exact-database-id.xml",
                """
                    <mapper namespace="a.Mapper">
                      <select id="find">SELECT default</select>
                      <select id="find" databaseId="$databaseId">SELECT specific</select>
                    </mapper>
                """.trimIndent(),
            )
            val failure = failed(
                resolveWithDatabaseId(
                    MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
                    rootId(document, "a.Mapper", "find"),
                    document,
                ),
            )
            assertTrue(failure is XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven)
            failure as XmlStatementSourceGraphFailure.DatabaseIdMappingUnproven
            assertEquals(listOf(databaseId), failure.declaredDatabaseIds)
        }

        assertUnproven("")
        assertUnproven(" PostgreSQL ")
    }

    @Test
    fun conventionalOtherVendorVariantAllowsDefaultFallback() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <select id="find">SELECT default</select>
                  <select id="find" databaseId="Oracle">SELECT oracle</select>
                </mapper>
            """.trimIndent(),
        )

        val graph = resolved(
            resolveWithDatabaseId(
                MyBatisDatabaseId(ConventionalMyBatisDatabaseIds.POSTGRESQL),
                rootId(root, "a.Mapper", "find"),
                root,
            ),
        )
        val tag = root.snapshot.content.substring(
            graph.rootStatement.sourceRange.startOffset,
            graph.rootStatement.sourceRange.endOffsetExclusive,
        )
        assertEquals("<select id=\"find\">", tag)
    }

    @Test
    fun sameNamespaceIncludeResolvesToSameFileDependency() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="base">id, name</sql>
                  <select id="find">
                    SELECT <include refid="base"/> FROM users
                  </select>
                </mapper>
            """.trimIndent(),
        )

        val result = resolve(root, rootId(root, "a.Mapper", "find"))
        val graph = resolved(result)

        assertEquals(StatementKind.SELECT, graph.rootStatement.kind)
        assertEquals(listOf(root.snapshot), graph.sourceSnapshots)
        assertEquals(1, graph.dependencies.size)
        assertEquals(root.snapshot.fileId, graph.dependencies.single().dependentFileId)
        assertEquals(root.snapshot.fileId, graph.dependencies.single().requiredFileId)
        assertEquals(
            "<include refid=\"base\"/>",
            root.snapshot.content.substring(
                graph.dependencies.single().referenceRange.startOffset,
                graph.dependencies.single().referenceRange.endOffsetExclusive,
            ),
        )
    }

    @Test
    fun qualifiedCrossNamespaceAndNestedDependenciesResolveAcrossDocuments() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Root">
                  <select id="find">
                    SELECT <include refid="b.Common.mid"/>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val common = document(
            "common.xml",
            """
                <mapper namespace="b.Common">
                  <sql id="mid">
                    <include refid="c.Leaf.columns"/>
                  </sql>
                </mapper>
            """.trimIndent(),
        )
        val leaf = document(
            "leaf.xml",
            """
                <mapper namespace="c.Leaf">
                  <sql id="columns">id, name</sql>
                </mapper>
            """.trimIndent(),
        )

        val graph = resolved(resolve(rootId(root, "a.Root", "find"), root, common, leaf))

        assertEquals(
            listOf("vfs:common.xml", "vfs:leaf.xml", "vfs:root.xml"),
            graph.sourceSnapshots.map { it.fileId.value },
        )
        assertEquals(
            listOf(
                "vfs:common.xml->vfs:leaf.xml",
                "vfs:root.xml->vfs:common.xml",
            ),
            graph.dependencies.map { "${it.dependentFileId.value}->${it.requiredFileId.value}" },
        )
    }

    @Test
    fun repeatedIncludeOccurrencesRemainDistinctEdges() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="base">id</sql>
                  <select id="find">
                    <include refid="base"/>
                    <include refid="base"/>
                  </select>
                </mapper>
            """.trimIndent(),
        )

        val graph = resolved(resolve(root, rootId(root, "a.Mapper", "find")))

        assertEquals(2, graph.dependencies.size)
        assertNotEquals(graph.dependencies[0].referenceRange, graph.dependencies[1].referenceRange)
        assertEquals(
            listOf("<include refid=\"base\"/>", "<include refid=\"base\"/>"),
            graph.dependencies.map {
                root.snapshot.content.substring(it.referenceRange.startOffset, it.referenceRange.endOffsetExclusive)
            },
        )
    }

    @Test
    fun missingFragmentFailsTypedWithoutTruncatedGraph() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <select id="find"><include refid="missing"/></select>
                </mapper>
            """.trimIndent(),
        )

        val failure = failed(resolve(root, rootId(root, "a.Mapper", "find")))
        assertTrue(failure is XmlStatementSourceGraphFailure.MissingFragment)
        failure as XmlStatementSourceGraphFailure.MissingFragment
        assertEquals("missing", failure.refid)
        assertEquals(root.snapshot.fileId, failure.ownerFileId)
    }

    @Test
    fun duplicateCanonicalFragmentCandidatesFailAmbiguousIndependentOfInputOrder() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Root">
                  <select id="find"><include refid="shared.Common.base"/></select>
                </mapper>
            """.trimIndent(),
        )
        val first = document(
            "first.xml",
            """
                <mapper namespace="shared.Common"><sql id="base">first</sql></mapper>
            """.trimIndent(),
        )
        val second = document(
            "second.xml",
            """
                <mapper namespace="shared.Common"><sql id="base">second</sql></mapper>
            """.trimIndent(),
        )
        val id = rootId(root, "a.Root", "find")

        val left = failed(resolve(id, root, first, second))
        val right = failed(resolve(id, second, root, first))

        assertEquals(left, right)
        assertTrue(left is XmlStatementSourceGraphFailure.AmbiguousFragment)
        left as XmlStatementSourceGraphFailure.AmbiguousFragment
        assertEquals(
            listOf("vfs:first.xml", "vfs:second.xml"),
            left.candidates.map { it.sourceFileId.value },
        )
    }

    @Test
    fun directFragmentCycleFailsTypedWithClosedPath() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="loop"><include refid="loop"/></sql>
                  <select id="find"><include refid="loop"/></select>
                </mapper>
            """.trimIndent(),
        )

        val failure = failed(resolve(root, rootId(root, "a.Mapper", "find")))
        assertTrue(failure is XmlStatementSourceGraphFailure.DependencyCycle)
        failure as XmlStatementSourceGraphFailure.DependencyCycle
        assertEquals(listOf("loop", "loop"), failure.path.map { it.fragmentId })
    }

    @Test
    fun indirectCrossDocumentCycleFailsTypedDeterministically() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="root.Mapper">
                  <select id="find"><include refid="a.Mapper.one"/></select>
                </mapper>
            """.trimIndent(),
        )
        val a = document(
            "a.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="one"><include refid="b.Mapper.two"/></sql>
                </mapper>
            """.trimIndent(),
        )
        val b = document(
            "b.xml",
            """
                <mapper namespace="b.Mapper">
                  <sql id="two"><include refid="a.Mapper.one"/></sql>
                </mapper>
            """.trimIndent(),
        )

        val failure = failed(resolve(rootId(root, "root.Mapper", "find"), b, root, a))
        assertTrue(failure is XmlStatementSourceGraphFailure.DependencyCycle)
        failure as XmlStatementSourceGraphFailure.DependencyCycle
        assertEquals(
            listOf("a.Mapper.one", "b.Mapper.two", "a.Mapper.one"),
            failure.path.map { "${it.namespace}.${it.fragmentId}" },
        )
    }

    @Test
    fun unreachableBrokenFragmentAndUnreachableUnsupportedDocumentDoNotContaminateRoot() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="unused"><include refid="doesNotExist"/></sql>
                  <select id="find">SELECT 1</select>
                </mapper>
            """.trimIndent(),
        )
        val unrelatedUnsupported = document(
            "unsupported.xml",
            """
                <mapper namespace="x.Other">
                  <select id="other" databaseId="vendor">SELECT 2</select>
                </mapper>
            """.trimIndent(),
        )

        val graph = resolved(resolve(rootId(root, "a.Mapper", "find"), unrelatedUnsupported, root))

        assertEquals(listOf(root.snapshot), graph.sourceSnapshots)
        assertTrue(graph.dependencies.isEmpty())
    }

    @Test
    fun documentLevelUnsupportedSemanticsBlocksReachableDocumentConservatively() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="unused" lang="custom.Driver">unused</sql>
                  <select id="find">SELECT 1</select>
                </mapper>
            """.trimIndent(),
        )

        val failure = failed(resolve(root, rootId(root, "a.Mapper", "find")))
        assertTrue(failure is XmlStatementSourceGraphFailure.UnsupportedSemantics)
        failure as XmlStatementSourceGraphFailure.UnsupportedSemantics
        assertEquals(XmlUnsupportedSemanticsKind.LANGUAGE_DRIVER, failure.evidence.kind)
        assertEquals(root.snapshot.fileId, failure.sourceFileId)
    }

    @Test
    fun staticRefidRetainsDifferentSourceSnapshotsAcrossRepeatedFragmentCalls() {
        val selected = "$" + "{selected}"
        val root = document(
            "root.xml",
            """
                <mapper namespace="root.Mapper">
                  <sql id="forward"><include refid="$selected"/></sql>
                  <select id="find">
                    SELECT <include refid="forward"><property name="selected" value="a.Mapper.value"/></include>,
                    <include refid="forward"><property name="selected" value="b.Mapper.user-columns"/></include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val first = document("a.xml", """<mapper namespace="a.Mapper"><sql id="value">41</sql></mapper>""")
        val second = document("b.xml", """<mapper namespace="b.Mapper"><sql id="user-columns">42</sql></mapper>""")
        val graph = resolved(resolve(rootId(root, "root.Mapper", "find"), root, first, second))
        assertEquals(
            setOf(root.snapshot.fileId, first.snapshot.fileId, second.snapshot.fileId),
            graph.sourceSnapshots.map { it.fileId }.toSet(),
        )
        assertEquals(4, graph.dependencies.size)
    }

    @Test
    fun staticallySelectedMissingAndCyclicTargetsKeepTheirTypedGraphRefusal() {
        val selected = "$" + "{selected}"
        for ((value, kind) in listOf(
            "missing" to XmlStatementSourceGraphFailure.MissingFragment::class.java,
            "forward" to XmlStatementSourceGraphFailure.DependencyCycle::class.java,
        )) {
            val root = document(
                "root.xml",
                """
                    <mapper namespace="root.Mapper">
                      <sql id="forward"><include refid="$selected"/></sql>
                      <select id="find">
                        SELECT <include refid="forward"><property name="selected" value="$value"/></include>
                      </select>
                    </mapper>
                """.trimIndent(),
            )
            val failure = failed(resolve(root, rootId(root, "root.Mapper", "find")))
            assertEquals(kind, failure.javaClass)
            if (failure is XmlStatementSourceGraphFailure.MissingFragment) {
                assertEquals(selected, failure.refid)
                assertEquals("root.Mapper.missing", failure.resolvedCanonicalName)
            }
        }
    }

    @Test
    fun staticallySelectedAmbiguousTargetReportsResolvedCanonicalName() {
        val selected = "$" + "{selected}"
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Root">
                  <sql id="forward"><include refid="$selected"/></sql>
                  <select id="find">
                    <include refid="forward"><property name="selected" value="shared.Common.base"/></include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val first = document("first.xml", """<mapper namespace="shared.Common"><sql id="base">1</sql></mapper>""")
        val second = document("second.xml", """<mapper namespace="shared.Common"><sql id="base">2</sql></mapper>""")
        val failure = failed(resolve(rootId(root, "a.Root", "find"), root, first, second))
            as XmlStatementSourceGraphFailure.AmbiguousFragment
        assertEquals(selected, failure.refid)
        assertEquals("shared.Common.base", failure.resolvedCanonicalName)
    }

    @Test
    fun branchingDagWithUnusedInheritedPropertiesResolvesLinearly() {
        val depth = 24
        val fragments = buildString {
            for (i in 0 until depth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"><property name="p$i" value="a"/></include><include refid="n${i + 1}"><property name="p$i" value="b"/></include></sql>""",
                )
            }
            appendLine("""<sql id="n$depth">1</sql>""")
        }
        val root = document(
            "dag.xml",
            """
                <mapper namespace="a.Mapper">
                  $fragments
                  <select id="find">SELECT <include refid="n0"/></select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(root, rootId(root, "a.Mapper", "find")))
        assertEquals(listOf(root.snapshot), graph.sourceSnapshots)
        assertEquals(1 + depth * 2, graph.dependencies.size)
    }

    @Test
    fun branchingDagWithUnreachableReferencedPropertiesResolvesLinearlyAndReachableExponentialDagHitsVisitBudget() {
        val depth = 24
        val fragments = buildString {
            for (i in 0 until depth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"><property name="p$i" value="a"/></include><include refid="n${i + 1}"><property name="p$i" value="b"/></include></sql>""",
                )
            }
            appendLine("""<sql id="n$depth">1</sql>""")
            append("<sql id=\"unreachable\">")
            for (i in 0 until depth) {
                append("""<include refid="${'$'}{p$i}"/>""")
            }
            appendLine("</sql>")
        }
        val unreachableRefRoot = document(
            "dag-unreachable-ref.xml",
            """
                <mapper namespace="a.Mapper">
                  $fragments
                  <select id="find">SELECT <include refid="n0"/></select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(unreachableRefRoot, rootId(unreachableRefRoot, "a.Mapper", "find")))
        assertEquals(listOf(unreachableRefRoot.snapshot), graph.sourceSnapshots)
        assertEquals(1 + depth * 2, graph.dependencies.size)

        val expDepth = 15
        val expFragments = buildString {
            appendLine("""<sql id="a">1</sql>""")
            appendLine("""<sql id="b">2</sql>""")
            for (i in 0 until expDepth) {
                appendLine(
                    """<sql id="n$i"><include refid="n${i + 1}"><property name="p$i" value="a"/></include><include refid="n${i + 1}"><property name="p$i" value="b"/></include></sql>""",
                )
            }
            append("<sql id=\"n$expDepth\">")
            for (i in 0 until expDepth) {
                append("""<include refid="${'$'}{p$i}"/>""")
            }
            appendLine("</sql>")
        }
        val exponentialRoot = document(
            "dag-exponential.xml",
            """
                <mapper namespace="a.Mapper">
                  $expFragments
                  <select id="find">SELECT <include refid="n0"/></select>
                </mapper>
            """.trimIndent(),
        )
        val failure = failed(resolve(exponentialRoot, rootId(exponentialRoot, "a.Mapper", "find")))
            as XmlStatementSourceGraphFailure.UnsupportedReference
        assertEquals(
            XmlStatementSourceGraphFailure.UnsupportedReference.Reason.TRAVERSAL_BUDGET_EXCEEDED,
            failure.reason,
        )
    }

    @Test
    fun unrelatedInvalidIncludePropertyPreservesDuplicateFragmentDetectionWhileTraversedInvalidIncludeFailsClosed() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Root">
                  <select id="find"><include refid="shared.Common.base"/></select>
                </mapper>
            """.trimIndent(),
        )
        val first = document("first.xml", """<mapper namespace="shared.Common"><sql id="base">1</sql></mapper>""")
        for (invalidOther in listOf(
            """<include refid="other"><property name="x"/></include>""",
            """<include refid="other"><p:property xmlns:p="urn:x" name="x" value="1"/></include>""",
            """<include refid="other"><include refid="nested"/></include>""",
            """<include refid="other"><include/></include>""",
            """<include refid="other"><p:include xmlns:p="urn:x" refid="nested"/></include>""",
        )) {
            val second = document(
                "second.xml",
                """
                    <mapper namespace="shared.Common">
                      <sql id="base">2</sql>
                      <sql id="unused">$invalidOther</sql>
                    </mapper>
                """.trimIndent(),
            )
            val ambiguous = failed(resolve(rootId(root, "a.Root", "find"), root, first, second))
            assertTrue("expected AmbiguousFragment for $invalidOther but got $ambiguous", ambiguous is XmlStatementSourceGraphFailure.AmbiguousFragment)

            val traversed = document(
                "traversed.xml",
                """
                    <mapper namespace="a.Root">
                      <sql id="other">1</sql>
                      <sql id="nested">2</sql>
                      <select id="find">$invalidOther</select>
                    </mapper>
                """.trimIndent(),
            )
            val refused = failed(resolve(traversed, rootId(traversed, "a.Root", "find")))
            assertTrue("expected UnsupportedReference for $invalidOther but got $refused", refused is XmlStatementSourceGraphFailure.UnsupportedReference)
        }
    }

    @Test
    fun repeatedIncludesWithLargeInheritedPropertiesReuseContextOrHitPropertyWorkBudget() {
        val propCount = 400
        val callCount = 250
        val inheritedProps = buildString {
            appendLine("""<property name="selected" value="leaf"/>""")
            for (i in 0 until propCount) {
                appendLine("""<property name="p$i" value="v$i"/>""")
            }
        }
        val unreachableRefs = buildString {
            for (i in 0 until propCount) {
                append("""<include refid="${'$'}{p$i}"/>""")
            }
        }
        val repeatedPlainCalls = buildString {
            for (i in 0 until callCount) {
                appendLine("""<include refid="target"/>""")
            }
        }
        val plainRoot = document(
            "prop-reuse.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="leaf">1</sql>
                  <sql id="target"><include refid="${'$'}{selected}"/></sql>
                  <sql id="unreachable">$unreachableRefs</sql>
                  <sql id="wrapper">$repeatedPlainCalls</sql>
                  <select id="find">
                    SELECT <include refid="wrapper">$inheritedProps</include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(plainRoot, rootId(plainRoot, "a.Mapper", "find")))
        assertEquals(listOf(plainRoot.snapshot), graph.sourceSnapshots)
        assertEquals(1 + callCount + 1, graph.dependencies.size)

        val repeatedDeclaredCalls = buildString {
            for (i in 0 until callCount) {
                appendLine("""<include refid="target"><property name="dummy" value="x$i"/></include>""")
            }
        }
        val heavyRoot = document(
            "prop-budget.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="leaf">1</sql>
                  <sql id="target"><include refid="${'$'}{selected}"/></sql>
                  <sql id="unreachable">$unreachableRefs</sql>
                  <sql id="wrapper">$repeatedDeclaredCalls</sql>
                  <select id="find">
                    SELECT <include refid="wrapper">$inheritedProps</include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val failure = failed(resolve(heavyRoot, rootId(heavyRoot, "a.Mapper", "find")))
            as XmlStatementSourceGraphFailure.UnsupportedReference
        assertEquals(
            XmlStatementSourceGraphFailure.UnsupportedReference.Reason.TRAVERSAL_BUDGET_EXCEEDED,
            failure.reason,
        )
    }

    @Test
    fun propertySelectedRefidReportsCustomPropertyParserInsteadOfChoosingAFragment() {
        val selected = "${'$'}{chosen}"
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="value">42</sql>
                  <sql id="forward"><include refid="$selected"/></sql>
                  <select id="find">
                    SELECT <include refid="forward">
                      <property name="chosen" value="value"/>
                      <property name="org.apache.ibatis.parsing.PropertyParser.default-value-separator" value=":"/>
                    </include>
                  </select>
                </mapper>
            """.trimIndent(),
        )

        val failure = failed(resolve(root, rootId(root, "a.Mapper", "find")))
            as XmlStatementSourceGraphFailure.UnsupportedReference
        assertEquals(XmlStatementSourceGraphFailure.UnsupportedReference.Reason.CUSTOM_PROPERTY_PARSER, failure.reason)
        assertEquals(selected, failure.refid)
    }

    @Test
    fun duplicateAndRevisionMismatchedInputsFailClosedDeterministically() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper"><select id="find">SELECT 1</select></mapper>
            """.trimIndent(),
        )
        val id = rootId(root, "a.Mapper", "find")

        val duplicateSnapshot = XmlStatementSourceGraphResolver.resolve(
            rootStatementId = id,
            snapshots = listOf(root.snapshot, root.snapshot),
            discoveries = listOf(root.discovery),
        )
        assertEquals(
            XmlStatementSourceGraphFailure.InputMismatch(
                XmlSourceGraphInputMismatchReason.DUPLICATE_SNAPSHOT,
                root.snapshot.fileId,
            ),
            failed(duplicateSnapshot),
        )

        val mismatchedSnapshot = root.snapshot.copy(revision = SourceRevision("changed"))
        val revisionMismatch = XmlStatementSourceGraphResolver.resolve(
            rootStatementId = id,
            snapshots = listOf(mismatchedSnapshot),
            discoveries = listOf(root.discovery),
        )
        assertEquals(
            XmlStatementSourceGraphFailure.InputMismatch(
                XmlSourceGraphInputMismatchReason.REVISION_MISMATCH,
                root.snapshot.fileId,
            ),
            failed(revisionMismatch),
        )
    }

    @Test
    fun callerOrderingDoesNotChangeResolvedGraph() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Root">
                  <select id="find">
                    <include refid="b.Common.one"/>
                    <include refid="c.Common.two"/>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val b = document(
            "b.xml",
            """
                <mapper namespace="b.Common"><sql id="one">1</sql></mapper>
            """.trimIndent(),
        )
        val c = document(
            "c.xml",
            """
                <mapper namespace="c.Common"><sql id="two">2</sql></mapper>
            """.trimIndent(),
        )
        val id = rootId(root, "a.Root", "find")

        val left = resolved(resolve(id, root, b, c))
        val right = resolved(resolve(id, c, root, b))

        assertEquals(left, right)
        assertEquals(left.hashCode(), right.hashCode())
    }

    @Test
    fun missingRootSourceAndStatementFailTyped() {
        val root = document(
            "root.xml",
            """
                <mapper namespace="a.Mapper"><select id="find">SELECT 1</select></mapper>
            """.trimIndent(),
        )
        val absentFileId = XmlStatementId(SourceFileId("vfs:absent.xml"), "a.Mapper", "find")
        assertTrue(
            failed(
                XmlStatementSourceGraphResolver.resolve(absentFileId, emptyList(), emptyList()),
            ) is XmlStatementSourceGraphFailure.RootSourceMissing,
        )

        val absentStatement = rootId(root, "a.Mapper", "missing")
        assertTrue(
            failed(resolve(root, absentStatement)) is XmlStatementSourceGraphFailure.RootStatementMissing,
        )
    }

    private fun resolve(
        root: DocumentFixture,
        rootStatementId: XmlStatementId,
    ): XmlStatementSourceGraphResult = resolve(rootStatementId, root)

    private fun resolve(
        rootStatementId: XmlStatementId,
        vararg fixtures: DocumentFixture,
    ): XmlStatementSourceGraphResult = XmlStatementSourceGraphResolver.resolve(
        rootStatementId = rootStatementId,
        snapshots = fixtures.map { it.snapshot },
        discoveries = fixtures.map { it.discovery },
    )

    private fun resolveWithDatabaseId(
        databaseId: MyBatisDatabaseId,
        rootStatementId: XmlStatementId,
        vararg fixtures: DocumentFixture,
    ): XmlStatementSourceGraphResult = XmlStatementSourceGraphResolver.resolve(
        rootStatementId = rootStatementId,
        snapshots = fixtures.map { it.snapshot },
        discoveries = fixtures.map { it.discovery },
        effectiveDatabaseId = databaseId,
    )

    private fun resolved(result: XmlStatementSourceGraphResult) =
        (result as XmlStatementSourceGraphResult.Resolved).graph

    private fun failed(result: XmlStatementSourceGraphResult) =
        (result as XmlStatementSourceGraphResult.Failed).failure

    private fun rootId(
        fixture: DocumentFixture,
        namespace: String,
        statementId: String,
    ): XmlStatementId = XmlStatementId(
        sourceFileId = fixture.snapshot.fileId,
        namespace = namespace,
        statementId = statementId,
    )

    private fun document(
        fileName: String,
        content: String,
    ): DocumentFixture {
        val snapshot = SourceSnapshot(
            fileId = SourceFileId("vfs:$fileName"),
            revision = SourceRevision("revision:$fileName"),
            content = content,
        )
        val discoveryResult = XmlMapperSourceDiscovery.discover(snapshot)
        assertTrue(
            "fixture must be valid mapper XML but was $discoveryResult",
            discoveryResult is XmlMapperDiscoveryResult.Discovered,
        )
        return DocumentFixture(
            snapshot = snapshot,
            discovery = (discoveryResult as XmlMapperDiscoveryResult.Discovered).mapper,
        )
    }

    private data class DocumentFixture(
        val snapshot: SourceSnapshot,
        val discovery: XmlMapperDocumentDiscovery,
    )
}