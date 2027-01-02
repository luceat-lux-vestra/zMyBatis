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
    fun paddedFragmentIdsAndIncludeRefidsMatchVerbatimWithoutTrimming() {
        val padded = document(
            "padded.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="columns ">id</sql>
                  <select id="find">SELECT <include refid="columns "/> FROM t</select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(rootId(padded, "a.Mapper", "find"), padded))
        assertEquals(listOf("vfs:padded.xml"), graph.sourceSnapshots.map { it.fileId.value })
        assertEquals(1, graph.dependencies.size)

        val unpaddedRef = document(
            "unpadded-ref.xml",
            """
                <mapper namespace="a.Mapper">
                  <sql id="columns ">id</sql>
                  <select id="find">SELECT <include refid="columns"/> FROM t</select>
                </mapper>
            """.trimIndent(),
        )
        assertTrue(
            failed(resolve(rootId(unpaddedRef, "a.Mapper", "find"), unpaddedRef))
                is XmlStatementSourceGraphFailure.MissingFragment,
        )
    }

    @Test
    fun nestedUnqualifiedIncludeResolvesInRootStatementNamespace() {
        val rootNs = "nested.Root"
        val commonNs = "nested.Common"
        fun mapperXml(ns: String, body: String): String = """<mapper namespace="$ns">$body</mapper>"""
        val common = document(
            "common-nested.xml",
            mapperXml(
                commonNs,
                """<sql id="inner">2</sql><sql id="outer"><include refid="inner"/></sql>""",
            ),
        )
        val rootWithInner = document(
            "root-with-inner.xml",
            mapperXml(
                rootNs,
                """<sql id="inner">1</sql><select id="find">SELECT <include refid="$commonNs.outer"/></select>""",
            ),
        )
        val graph = resolved(resolve(rootId(rootWithInner, rootNs, "find"), rootWithInner, common))
        assertEquals(
            listOf(
                common.snapshot.fileId to rootWithInner.snapshot.fileId,
                rootWithInner.snapshot.fileId to common.snapshot.fileId,
            ),
            graph.dependencies.map { it.dependentFileId to it.requiredFileId },
        )

        val rootWithoutInner = document(
            "root-no-inner.xml",
            mapperXml(
                rootNs,
                """<select id="find">SELECT <include refid="$commonNs.outer"/></select>""",
            ),
        )
        assertTrue(
            failed(resolve(rootId(rootWithoutInner, rootNs, "find"), rootWithoutInner, common))
                is XmlStatementSourceGraphFailure.MissingFragment,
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

    private val propOpen = String(charArrayOf('$', '{'))

    @Test
    fun mapperLocalNestedIncludeSelectedByPropertyResolvesReachableGraph() {
        val ns = "a.Mapper"
        val findStmt = "find"
        val root = document(
            "prop-root.xml",
            """
                <mapper namespace="$ns">
                  <sql id="leafA">42</sql>
                  <sql id="leafB">99</sql>
                  <sql id="pick"><include refid="${propOpen}target}"/></sql>
                  <select id="$findStmt">
                    <include refid="pick"><property name="target" value="leafA"/></include>
                    <include refid="pick"><property name="target" value="leafB"/></include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(root, rootId(root, ns, findStmt)))
        assertEquals(listOf("vfs:prop-root.xml"), graph.sourceSnapshots.map { it.fileId.value })
        assertTrue(graph.dependencies.size >= 2)
    }

    @Test
    fun crossFilePropertySelectedIncludePreservesRootAndQualifiedNamespaces() {
        val ns = "a.Mapper"
        val findStmt = "find"
        val rootFile = "prop-ns-root.xml"
        val sharedFile = "prop-ns-shared.xml"
        val shared = document(
            sharedFile,
            """
                <mapper namespace="shared.Mapper">
                  <sql id="target">99</sql>
                  <sql id="entry"><include refid="${propOpen}next}"/></sql>
                </mapper>
            """.trimIndent(),
        )
        val unused = document(
            "prop-ns-unused.xml",
            """
                <mapper namespace="unused.Mapper">
                  <sql id="broken"><include refid="missing"><invalidChild/></include></sql>
                </mapper>
            """.trimIndent(),
        )
        val root = document(
            rootFile,
            """
                <mapper namespace="$ns">
                  <sql id="target">42</sql>
                  <select id="$findStmt">
                    <include refid="shared.Mapper.entry"><property name="next" value="target"/></include>
                    <include refid="shared.Mapper.entry"><property name="next" value="shared.Mapper.target"/></include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        val graph = resolved(resolve(rootId(root, ns, findStmt), root, shared, unused))
        assertEquals(listOf("vfs:$rootFile", "vfs:$sharedFile"), graph.sourceSnapshots.map { it.fileId.value })
    }

    @Test
    fun unresolvedAndCyclicPropertySelectedIncludesFailClosed() {
        val ns = "a.Mapper"
        val findStmt = "find"
        val unresolvedDoc = document(
            "prop-unresolved.xml",
            """
                <mapper namespace="$ns">
                  <sql id="pick"><include refid="${propOpen}missing}"/></sql>
                  <select id="$findStmt"><include refid="pick"/></select>
                </mapper>
            """.trimIndent(),
        )
        assertTrue(
            failed(resolve(unresolvedDoc, rootId(unresolvedDoc, ns, findStmt)))
                is XmlStatementSourceGraphFailure.UnsupportedReference,
        )

        val cyclicDoc = document(
            "prop-cyclic.xml",
            """
                <mapper namespace="$ns">
                  <sql id="loop"><include refid="${propOpen}target}"/></sql>
                  <select id="$findStmt">
                    <include refid="loop"><property name="target" value="loop"/></include>
                  </select>
                </mapper>
            """.trimIndent(),
        )
        assertTrue(
            failed(resolve(cyclicDoc, rootId(cyclicDoc, ns, findStmt)))
                is XmlStatementSourceGraphFailure.DependencyCycle,
        )
    }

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