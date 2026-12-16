package com.algorist.zMyBatis.services

import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.algorist.zMyBatis.core.execution.ExplicitSchemaIdentity
import com.algorist.zMyBatis.core.execution.StableDataSourceId
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.execution.DatabaseToolsConsoleAcquisitionFailure
import com.algorist.zMyBatis.execution.DatabaseToolsConsoleAdapter
import com.algorist.zMyBatis.execution.DatabaseToolsSqlExecutionFailure
import com.algorist.zMyBatis.execution.isStandaloneSqlConsoleSurface
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.session.DatabaseSessionManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.model.DasNamespace
import com.intellij.database.psi.DbDataSource
import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.util.DbImplUtil
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.lang.reflect.Proxy

class ConsoleCacheServiceLifecycleTest : BasePlatformTestCase() {

    fun testRealConsoleDisposalInvalidatesLifetimeCacheAndExecution() {
        val cache = newIsolatedCache()
        val console = newConsole()
        val lifetime = Disposer.newCheckedDisposable(console)
        val key = "file:///tmp/zmybatis/DisposedConsole.xml"
        try {
            assertTrue("a newly created console must be valid", console.isValid)
            assertTrue(cache.putEphemeral(key, console))
            assertSame(console, cache.get(key))

            Disposer.dispose(console)

            assertTrue(lifetime.isDisposed)
            assertFalse(console.isValid)
            assertNull(cache.get(key))
            var failure: DatabaseToolsSqlExecutionFailure? = null
            var executed = false
            DatabaseToolsConsoleAdapter.getInstance(project).executeSql(
                console = console,
                sql = "SELECT 1",
                protectedSourceIds = emptySet(),
                preExecutionCheck = { true },
                onExecuted = { executed = true },
                onFailure = { failure = it },
            )
            assertEquals(DatabaseToolsSqlExecutionFailure.ConsoleUnavailable, failure)
            assertFalse("a disposed console must never execute", executed)
        } finally {
            if (!lifetime.isDisposed) Disposer.dispose(console)
        }
    }

    fun testBlankSqlRefusesWithoutConsoleMutationAndFinishesOnce() {
        val console = newConsole()
        val lifetime = Disposer.newCheckedDisposable(console)
        try {
            assertTrue(console.isValid)
            val original = console.document.text
            val revision = console.document.modificationStamp
            val adapter = DatabaseToolsConsoleAdapter.getInstance(project)

            for (sql in listOf("", " \t\n")) {
                val events = mutableListOf<String>()
                val failures = mutableListOf<DatabaseToolsSqlExecutionFailure>()
                adapter.executeSql(
                    console = console,
                    sql = sql,
                    protectedSourceIds = emptySet(),
                    preExecutionCheck = { true },
                    onExecuted = { events.add("dispatched") },
                    onFailure = { failure ->
                        failures.add(failure)
                        events.add("failed")
                    },
                    onFinished = { events.add("finished") },
                )
                assertEquals(listOf(DatabaseToolsSqlExecutionFailure.BlankSql), failures)
                assertEquals(listOf("failed", "finished"), events)
                assertEquals(original, console.document.text)
                assertEquals(revision, console.document.modificationStamp)
            }
        } finally {
            if (!lifetime.isDisposed) Disposer.dispose(console)
        }
    }

    fun testInvalidConsoleStillDisposesOwnedChildrenWhenEvicted() {
        val cache = newIsolatedCache()
        val console = newConsole()
        val lifetime = Disposer.newCheckedDisposable(console)
        val key = "file:///tmp/zmybatis/InvalidConsole.xml"
        try {
            assertTrue(console.isValid)
            assertTrue(cache.putEphemeral(key, console))
            // The platform invalidates the parent before disposing its children.
            console.beforeTreeDispose()
            assertFalse(console.isValid)
            assertFalse(lifetime.isDisposed)

            cache.evict(key)

            assertTrue("invalidity must not skip actual resource cleanup", lifetime.isDisposed)
            assertNull(cache.get(key))
        } finally {
            if (!lifetime.isDisposed) Disposer.dispose(console)
        }
    }

    fun testWrongDatasourceRememberedConsoleIsRefusedWithoutMutationAndReleasesLease() {
        val approved = registeredDbDataSource("Approved fixture", "jdbc:h2:mem:zmybatis_approved_ds")
        val foreign = registeredDbDataSource("Foreign fixture", "jdbc:h2:mem:zmybatis_foreign_ds")
        assertFalse(
            "two independently registered datasources must have distinct stable IDs",
            requireNotNull(DbImplUtil.getMaybeLocalDataSource(approved)).uniqueId ==
                requireNotNull(DbImplUtil.getMaybeLocalDataSource(foreign)).uniqueId,
        )
        val approvedConsole = newConsole(approved, "Approved.sql")
        val foreignConsole = newConsole(foreign, "Foreign.sql")
        val cache = ConsoleCacheService.getInstance(project)
        val key = "vfs:file:///tmp/zmybatis/TargetMismatch.xml"
        val target = targetId(requireNotNull(DbImplUtil.getMaybeLocalDataSource(approved)).uniqueId, "public")
        try {
            val original = foreignConsole.document.text
            val revision = foreignConsole.document.modificationStamp
            val path = foreignConsole.searchPath
            cache.rememberConsole(key, target, foreignConsole)
            // Negative control only: datasource rejection must precede even
            // reading the non-null namespace, never reach a schema mutation.
            // This poison is not a fabricated resolved SDK schema or positive proof.
            val forbiddenSchema = Proxy.newProxyInstance(
                DasNamespace::class.java.classLoader,
                arrayOf(DasNamespace::class.java),
            ) { _, method, _ ->
                throw AssertionError("foreign datasource touched namespace: ${method.name}")
            } as DasNamespace
            var delivered = false
            var failure: DatabaseToolsConsoleAcquisitionFailure? = null
            DatabaseToolsConsoleAdapter.getInstance(project).acquireAndDeliverConsole(
                dataSource = approved,
                schema = forbiddenSchema,
                targetId = target,
                resourceKey = key,
                protectedSourceIds = emptySet(),
                onConsoleReady = { _, _, release -> delivered = true; release() },
                onFailure = { failure = it },
            )
            assertFalse(delivered)
            assertEquals(DatabaseToolsConsoleAcquisitionFailure.ConsoleTargetMismatch, failure)
            assertTrue(foreignConsole.isValid)
            assertEquals(original, foreignConsole.document.text)
            assertEquals(revision, foreignConsole.document.modificationStamp)
            assertEquals(path, foreignConsole.searchPath)
            assertTrue(cache.beginReuseLease(key))
            cache.endReuseLease(key)
            assertNull("rejected runtime hint must not poison the next invocation", cache.rememberedConsole(key, target))
            // Verify the separate console lease, not just the mapper lease.
            var foreignDelivered = false
            var foreignFailure: DatabaseToolsConsoleAcquisitionFailure? = null
            DatabaseToolsConsoleAdapter.getInstance(project).acquireAndDeliverConsole(
                dataSource = foreign,
                schema = null,
                targetId = targetId(requireNotNull(DbImplUtil.getMaybeLocalDataSource(foreign)).uniqueId, "public"),
                resourceKey = "$key/foreign",
                protectedSourceIds = emptySet(),
                onConsoleReady = { console, check, release ->
                    try {
                        assertSame(foreignConsole, console)
                        assertTrue(check())
                        foreignDelivered = true
                    } finally {
                        release()
                    }
                },
                onFailure = { foreignFailure = it },
            )
            assertNull(foreignFailure)
            assertTrue("foreign console lease must also be released", foreignDelivered)
            // Retry through normal discovery, without manually replacing the hint.
            failure = null
            DatabaseToolsConsoleAdapter.getInstance(project).acquireAndDeliverConsole(
                dataSource = approved,
                schema = null,
                targetId = target,
                resourceKey = key,
                protectedSourceIds = emptySet(),
                onConsoleReady = { console, check, release ->
                    try {
                        assertSame(approvedConsole, console)
                        assertTrue(check())
                        delivered = true
                    } finally {
                        release()
                    }
                },
                onFailure = { failure = it },
            )
            assertTrue(delivered)
            assertNull(failure)
            assertSame(approvedConsole, cache.rememberedConsole(key, target))
            // A stale rejection must not remove a different remembered console.
            cache.forgetConsoleIfSame(key, target, foreignConsole)
            assertSame(approvedConsole, cache.rememberedConsole(key, target))
            assertTrue(foreignConsole.isValid)
        } finally {
            if (approvedConsole.isValid) Disposer.dispose(approvedConsole)
            if (foreignConsole.isValid) Disposer.dispose(foreignConsole)
        }
    }

    fun testAdapterBorrowsExistingConsoleAndRejectsOverlapUntilRelease() {
        val cache = ConsoleCacheService.getInstance(project)
        val dataSource = registeredDbDataSource(
            name = "zMyBatis existing-console fixture",
            url = "jdbc:h2:mem:zmybatis_existing_console",
        )
        val existing = newConsole(dataSource, "ReuseMapper.xml")
        val lifetime = Disposer.newCheckedDisposable(existing)

        val key = "vfs:file:///tmp/zmybatis/ReuseMapper.xml"
        val adapter = DatabaseToolsConsoleAdapter.getInstance(project)
        var first: JdbcConsole? = null
        var firstRelease: (() -> Unit)? = null
        var failure: DatabaseToolsConsoleAcquisitionFailure? = null

        try {
            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = setOf(SourceFileId(key)),
                onConsoleReady = { console, _, release ->
                    first = console
                    firstRelease = release
                },
                onFailure = { failure = it },
            )
            assertNull(failure)
            assertSame("shipping acquisition must borrow the existing Database Tools console", existing, first)
            assertTrue(isStandaloneSqlConsoleSurface(existing.file, existing.document, setOf(SourceFileId(key))))
            assertFalse("zMyBatis must not dispose a borrowed console", lifetime.isDisposed)
            assertNull("borrowed Database Tools consoles must not enter the zMyBatis resource cache", cache.get(key))

            var overlapping: JdbcConsole? = null
            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = setOf(SourceFileId(key)),
                onConsoleReady = { console, _, release ->
                    overlapping = console
                    release()
                },
                onFailure = { failure = it },
            )

            assertNull("same-source overlap must not concurrently mutate the shared console", overlapping)
            assertSame(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy, failure)

            firstRelease!!.invoke()
            failure = null

            var reused: JdbcConsole? = null
            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = setOf(SourceFileId(key)),
                onConsoleReady = { console, _, release ->
                    reused = console
                    release()
                },
                onFailure = { failure = it },
            )

            assertNull(failure)
            assertSame("released invocation must borrow the same platform-owned console", existing, reused)
            assertFalse("terminal handoff must leave the platform console alive", lifetime.isDisposed)
        } finally {
            firstRelease?.invoke()
            if (!lifetime.isDisposed) Disposer.dispose(existing)
        }
    }

    fun testDifferentMapperSourcesCannotConcurrentlyBorrowTheSameDatabaseToolsConsole() {
        val dataSource = registeredDbDataSource(
            name = "zMyBatis shared-console fixture",
            url = "jdbc:h2:mem:zmybatis_shared_console",
        )
        val existing = newConsole(dataSource, "SharedConsole.sql")
        val lifetime = Disposer.newCheckedDisposable(existing)
        val adapter = DatabaseToolsConsoleAdapter.getInstance(project)
        val firstKey = "vfs:file:///tmp/zmybatis/FirstMapper.xml"
        val secondKey = "vfs:file:///tmp/zmybatis/SecondMapper.xml"
        var firstRelease: (() -> Unit)? = null
        var failure: DatabaseToolsConsoleAcquisitionFailure? = null

        try {
            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = firstKey,
                protectedSourceIds = setOf(SourceFileId(firstKey)),
                onConsoleReady = { console, _, release ->
                    assertSame(existing, console)
                    firstRelease = release
                },
                onFailure = { failure = it },
            )
            assertNull(failure)

            var secondDelivered = false
            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = secondKey,
                protectedSourceIds = setOf(SourceFileId(secondKey)),
                onConsoleReady = { _, _, release ->
                    secondDelivered = true
                    release()
                },
                onFailure = { failure = it },
            )

            assertFalse("one console document must never be mutated by two mapper invocations", secondDelivered)
            assertSame(DatabaseToolsConsoleAcquisitionFailure.ReuseBusy, failure)

            firstRelease!!.invoke()
            firstRelease = null
            failure = null

            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = secondKey,
                protectedSourceIds = setOf(SourceFileId(secondKey)),
                onConsoleReady = { console, _, release ->
                    assertSame(existing, console)
                    release()
                },
                onFailure = { failure = it },
            )
            assertNull("console identity lease must become reusable after terminal release", failure)
            assertFalse(lifetime.isDisposed)
        } finally {
            firstRelease?.invoke()
            if (!lifetime.isDisposed) Disposer.dispose(existing)
        }
    }

    fun testAdapterCreatesConsoleWhenNoExistingDatabaseToolsClientExists() {
        val dataSource = registeredDbDataSource(
            name = "zMyBatis no-existing-console fixture",
            url = "jdbc:h2:mem:zmybatis_no_existing_console",
        )
        val key = "vfs:file:///tmp/zmybatis/MissingMapper.xml"
        val sessionDataSource = requireNotNull(DbImplUtil.getMaybeLocalDataSource(dataSource))
        val adapter = DatabaseToolsConsoleAdapter.getInstance(project)
        var delivered: JdbcConsole? = null
        var failure: DatabaseToolsConsoleAcquisitionFailure? = null

        adapter.acquireAndDeliverConsole(
            dataSource = dataSource,
            schema = null,
            resourceKey = key,
            protectedSourceIds = setOf(SourceFileId(key)),
            onConsoleReady = { console, _, release ->
                delivered = console
                release()
            },
            onFailure = { failure = it },
        )

        assertNull(failure)
        val createdConsole = requireNotNull(delivered) {
            "no-candidate flow must create a usable Database Tools console"
        }
        assertTrue(createdConsole.isValid)
        assertTrue(isStandaloneSqlConsoleSurface(createdConsole.file, createdConsole.document, setOf(SourceFileId(key))))
        assertEquals("MissingMapper.xml - zMyBatis", createdConsole.file.virtualFile?.name)
        val sessionCandidates = DatabaseSessionManager.getSessions(project, sessionDataSource)
        val attachedSessions = sessionCandidates.filter { session ->
            session.clients.any { client -> client === createdConsole }
        }
        val sessionDiagnostics = sessionCandidates.joinToString("; ") { session ->
            "sessionIdentity=${System.identityHashCode(session)} clients=" +
                session.clients.joinToString { client ->
                    "${client.javaClass.simpleName}@${System.identityHashCode(client)}"
                }
        }
        assertEquals(
            "created console must be owned by exactly one registered Database Tools session; " +
                "createdConsole=${System.identityHashCode(createdConsole)} " +
                "consoleSession=${System.identityHashCode(createdConsole.session)} " +
                "sessionCandidates=[$sessionDiagnostics]",
            1,
            attachedSessions.size,
        )
        val authoritativeSession = attachedSessions.single()
        assertSame(
            "the platform-returned JdbcConsole.session must be the registered session that owns the console",
            createdConsole.session,
            authoritativeSession,
        )
        assertTrue(
            "created console session must remain registered for the selected datasource",
            sessionCandidates.any { session -> session === authoritativeSession },
        )
        assertTrue("terminal completion must release the source lease", ConsoleCacheService.getInstance(project).beginReuseLease(key))
        ConsoleCacheService.getInstance(project).endReuseLease(key)

        Disposer.dispose(createdConsole)
        assertFalse(
            "disposing a zMyBatis-created console must detach it from its authoritative Database Tools session",
            authoritativeSession.clients.any { client -> client === createdConsole },
        )
    }

    fun testProtectedRealConsoleIsNotMutatedOrReusedAndStillReservesItsName() {
        val dataSource = registeredDbDataSource(
            name = "zMyBatis protected-console fixture",
            url = "jdbc:h2:mem:zmybatis_protected_console",
        )
        val key = "vfs:file:///tmp/zmybatis/ProtectedMapper.xml"
        val baseName = "ProtectedMapper.xml - zMyBatis"
        val existing = newConsole(dataSource, baseName)
        val lifetime = Disposer.newCheckedDisposable(existing)
        val sourceId = SourceFileId("vfs:" + requireNotNull(existing.file.virtualFile).url)
        val protectedIds = setOf(SourceFileId(key), sourceId)
        val original = existing.document.immutableCharSequence.toString()
        val revision = existing.document.modificationStamp
        var executed = false
        var finished = 0
        var executionFailure: DatabaseToolsSqlExecutionFailure? = null
        var acquisitionFailure: DatabaseToolsConsoleAcquisitionFailure? = null
        var created: JdbcConsole? = null
        val adapter = DatabaseToolsConsoleAdapter.getInstance(project)

        try {
            assertTrue(isStandaloneSqlConsoleSurface(existing.file, existing.document, emptySet()))
            adapter.executeSql(
                console = existing,
                sql = "SELECT 1",
                protectedSourceIds = protectedIds,
                preExecutionCheck = { true },
                onExecuted = { executed = true },
                onFailure = { executionFailure = it },
                onFinished = { finished++ },
            )
            assertSame(DatabaseToolsSqlExecutionFailure.ConsoleSurfaceUnsafe, executionFailure)
            assertFalse(executed)
            assertEquals(1, finished)
            assertEquals(original, existing.document.text)
            assertEquals(revision, existing.document.modificationStamp)

            adapter.acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = protectedIds,
                onConsoleReady = { console, _, release ->
                    created = console
                    release()
                },
                onFailure = { acquisitionFailure = it },
            )
            assertNull(acquisitionFailure)
            val replacement = requireNotNull(created)
            assertNotSame(existing, replacement)
            assertEquals("$baseName (2)", replacement.file.virtualFile?.name)
            assertTrue(isStandaloneSqlConsoleSurface(replacement.file, replacement.document, protectedIds))
            assertFalse(lifetime.isDisposed)
            assertEquals(original, existing.document.text)
            assertEquals(revision, existing.document.modificationStamp)
        } finally {
            created?.takeIf { it !== existing && it.isValid }?.let(Disposer::dispose)
            if (!lifetime.isDisposed) Disposer.dispose(existing)
        }
    }

    fun testUniqueGeneratedNameStillMatchesRegisteredSqlTypeAmongMultipleConsoles() {
        val dataSource = registeredDbDataSource(
            name = "zMyBatis named-console fixture",
            url = "jdbc:h2:mem:zmybatis_named_console",
        )
        val key = "vfs:file:///tmp/zmybatis/NamedMapper.xml"
        val matching = newConsole(dataSource, "NamedMapper.xml - zMyBatis")
        val other = newConsole(dataSource, "Other.sql")
        try {
            var delivered: JdbcConsole? = null
            var failure: DatabaseToolsConsoleAcquisitionFailure? = null
            DatabaseToolsConsoleAdapter.getInstance(project).acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = setOf(SourceFileId(key)),
                dataContext = null,
                onConsoleReady = { console, _, release ->
                    delivered = console
                    release()
                },
                onFailure = { failure = it },
            )
            assertNull(failure)
            assertSame(matching, delivered)
        } finally {
            if (matching.isValid) Disposer.dispose(matching)
            if (other.isValid) Disposer.dispose(other)
        }
    }

    fun testAdapterRequiresChooserContextWhenMultipleExistingConsolesRemainAmbiguous() {
        val dataSource = registeredDbDataSource(
            name = "zMyBatis ambiguous-console fixture",
            url = "jdbc:h2:mem:zmybatis_ambiguous_console",
        )
        val first = newConsole(dataSource, "AmbiguousMapper.xml")
        val second = newConsole(dataSource, "AmbiguousMapper.xml")
        val firstLifetime = Disposer.newCheckedDisposable(first)
        val secondLifetime = Disposer.newCheckedDisposable(second)
        val key = "vfs:file:///tmp/zmybatis/AmbiguousMapper.xml"
        var delivered: JdbcConsole? = null
        var failure: DatabaseToolsConsoleAcquisitionFailure? = null

        try {
            DatabaseToolsConsoleAdapter.getInstance(project).acquireAndDeliverConsole(
                dataSource = dataSource,
                schema = null,
                resourceKey = key,
                protectedSourceIds = setOf(SourceFileId(key)),
                dataContext = null,
                onConsoleReady = { console, _, release ->
                    delivered = console
                    release()
                },
                onFailure = { failure = it },
            )

            assertNull(delivered)
            assertSame(DatabaseToolsConsoleAcquisitionFailure.ConsoleSelectionUnavailable, failure)
            assertFalse("candidate selection must not dispose the first platform-owned console", firstLifetime.isDisposed)
            assertFalse("candidate selection must not dispose the second platform-owned console", secondLifetime.isDisposed)
        } finally {
            if (!firstLifetime.isDisposed) Disposer.dispose(first)
            if (!secondLifetime.isDisposed) Disposer.dispose(second)
        }
    }

    fun testCacheTargetMismatchEvictsInsteadOfReusingWrongTarget() {
        val cache = newIsolatedCache()
        val console = newConsole()
        val lifetime = Disposer.newCheckedDisposable(console)
        val key = "file:///tmp/zmybatis/TargetMismatch.xml"
        val targetA = targetId("ds-a", "public")
        val targetB = targetId("ds-b", "public")

        assertTrue(cache.putEphemeral(key, console, targetA))
        assertNull(cache.get(key, targetB))
        assertTrue("wrong-target cache entry must be disposed after eviction", lifetime.isDisposed)
    }

    fun testRuntimeConsoleAssociationPrefersRememberedSourceTargetAndDropsStaleConsole() {
        val cache = newIsolatedCache()
        val dataSource = registeredDbDataSource(
            name = "zMyBatis remembered-console fixture",
            url = "jdbc:h2:mem:zmybatis_remembered_console",
        )
        val first = newConsole(dataSource, "First.sql")
        val second = newConsole(dataSource, "Second.sql")
        val secondLifetime = Disposer.newCheckedDisposable(second)
        val key = "vfs:file:///tmp/zmybatis/Mapper.xml"
        val target = targetId("remembered-ds", "public")

        try {
            cache.rememberConsole(key, target, second)
            assertSame(
                "explicit source+target association must outrank filename/order heuristics",
                second,
                cache.rememberedConsole(key, target),
            )

            Disposer.dispose(second)
            assertTrue(secondLifetime.isDisposed)
            assertNull(
                "disposed remembered console must invalidate the runtime association",
                cache.rememberedConsole(key, target),
            )
        } finally {
            if (first.isValid) Disposer.dispose(first)
            if (!secondLifetime.isDisposed) Disposer.dispose(second)
        }
    }

    fun testReuseLeaseIsKeyScopedAndReleasable() {
        val cache = ConsoleCacheService.getInstance(project)
        val mapperKey = "file:///tmp/zmybatis/Mapper.xml"
        val otherKey = "file:///tmp/zmybatis/OtherMapper.xml"

        assertTrue(cache.beginReuseLease(mapperKey))
        assertFalse("same source must not have overlapping REUSE ownership", cache.beginReuseLease(mapperKey))
        assertTrue("unrelated sources must remain independently usable", cache.beginReuseLease(otherKey))
        cache.endReuseLease(mapperKey)
        assertTrue(cache.beginReuseLease(mapperKey))
        cache.endReuseLease(mapperKey)
        cache.endReuseLease(otherKey)
    }

    fun testCacheTargetIdentityPolicyRejectsCrossTargetAndNullMismatch() {
        val targetA = targetId("ds-a", "public")
        val targetB = targetId("ds-b", "public")

        assertTrue(consoleCacheTargetIdentityMatches(targetA, targetA))
        assertFalse(consoleCacheTargetIdentityMatches(targetA, targetB))
        assertFalse(consoleCacheTargetIdentityMatches(targetA, null))
        assertFalse(consoleCacheTargetIdentityMatches(null, targetA))
        assertTrue(
            "null-to-null is the deliberate non-persisted in-process path only",
            consoleCacheTargetIdentityMatches(null, null),
        )
    }

    fun testShutdownGateRejectsNewSelection() {
        val cache = newIsolatedCache()
        val mapperKey = "file:///tmp/zmybatis/ClosingMapper.xml"

        assertFalse(cache.isShuttingDown())
        assertTrue(cache.beginReuseLease(mapperKey))
        cache.endReuseLease(mapperKey)

        cache.markShuttingDown()

        assertTrue(cache.isShuttingDown())
        assertFalse(cache.beginReuseLease(mapperKey))
    }

    fun testProjectClosingHookEntersSameShutdownGate() {
        val cache = newIsolatedCache()

        assertFalse(cache.isShuttingDown())

        cache.handleProjectClosing(project)

        assertTrue(cache.isShuttingDown())
        assertFalse(cache.beginReuseLease("file:///tmp/zmybatis/AfterCloseMapper.xml"))
    }


    private fun targetId(
        dataSourceId: String,
        schema: String,
    ): ExecutionTargetId =
        ExecutionTargetId(
            StableDataSourceId(dataSourceId),
            ExplicitSchemaIdentity(schema),
        )

    private fun newIsolatedCache(): ConsoleCacheService =
        ConsoleCacheService(project).also { Disposer.register(testRootDisposable, it) }

    private fun registeredDbDataSource(
        name: String,
        url: String,
    ): DbDataSource {
        val local = LocalDataSource().apply {
            this.name = name
            driverClass = "org.h2.Driver"
            this.url = url
            isAutoSynchronize = false
        }
        val manager = LocalDataSourceManager.getInstance(project)
        manager.addDataSource(local)
        Disposer.register(testRootDisposable) { manager.removeDataSource(local) }

        // Registration notifies the PSI facade through IDE events. Use the
        // same event boundary as the PostgreSQL runtime fixture, especially
        // when registering a second datasource in an already initialized facade.
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val resolved = requireNotNull(DbPsiFacade.getInstance(project).findDataSource(local.uniqueId)) {
            "registered LocalDataSource must be exposed as DbDataSource after registration events"
        }
        assertSame(local, DbImplUtil.getMaybeLocalDataSource(resolved))
        return resolved
    }

    private fun newConsole(
        dataSource: DbDataSource,
        fileName: String,
    ): JdbcConsole =
        JdbcConsole.newConsole(project)
            .fromDataSource(dataSource)
            .forFile(
                LightVirtualFile(
                    fileName,
                    FileTypeManager.getInstance().getFileTypeByExtension("sql"),
                    "",
                ),
            )
            .build()

    private fun newConsole(): JdbcConsole {
        // Console validity includes registered datasource authority, even without a connection.
        val dataSource = LocalDataSource().apply {
            name = "zMyBatis lifetime fixture"
            driverClass = "org.h2.Driver"
            url = "jdbc:h2:mem:zmybatis_lifetime"
            isAutoSynchronize = false
        }
        val manager = LocalDataSourceManager.getInstance(project)
        manager.addDataSource(dataSource)
        Disposer.register(testRootDisposable) { manager.removeDataSource(dataSource) }
        return JdbcConsole.newConsole(project)
            .fromDataSource(dataSource)
            .forFile(LightVirtualFile("lifetime.sql", FileTypeManager.getInstance().getFileTypeByExtension("sql"), ""))
            .build()
    }
}
