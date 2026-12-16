package com.algorist.zMyBatis.services

import com.algorist.zMyBatis.core.execution.ExecutionTargetId
import com.intellij.database.console.JdbcConsole
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ProjectManagerListener
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.CheckedDisposable
import com.intellij.openapi.util.Disposer
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Project-level owner of live JdbcConsole cache/resource lifecycle.
 *
 * Persisted target identity is owned independently by [ExecutionTargetDescriptorStore]. This service
 * has no persistence storage surface: registering, observing, or disposing a live console cannot
 * create, mutate, or delete persisted target identity.
 */
internal fun consoleCacheTargetIdentityMatches(
    cachedTargetId: ExecutionTargetId?,
    expectedTargetId: ExecutionTargetId?,
): Boolean = cachedTargetId == expectedTargetId

@Suppress("TooGenericExceptionCaught")
internal fun <T> disposeOwnedResourcesPreservingFailureSemantics(
    resources: Iterable<T>,
    isDisposed: (T) -> Boolean,
    disposeResource: (T) -> Unit,
) {
    var primaryFailure: Throwable? = null

    for (resource in resources) {
        if (isDisposed(resource)) continue
        try {
            disposeResource(resource)
        } catch (failure: Throwable) {
            primaryFailure = combineResourceDisposalFailure(primaryFailure, failure)
        }
    }

    primaryFailure?.let { throw it }
}

private fun combineResourceDisposalFailure(
    primaryFailure: Throwable?,
    nextFailure: Throwable,
): Throwable {
    if (primaryFailure == null) return nextFailure

    val primaryIsStrong = primaryFailure is ProcessCanceledException || primaryFailure !is Exception
    val nextIsStrong = nextFailure is ProcessCanceledException || nextFailure !is Exception

    return if (!primaryIsStrong && nextIsStrong) {
        addSuppressedIfDistinct(nextFailure, primaryFailure)
        nextFailure
    } else {
        addSuppressedIfDistinct(primaryFailure, nextFailure)
        primaryFailure
    }
}

private fun addSuppressedIfDistinct(
    primaryFailure: Throwable,
    suppressedFailure: Throwable,
) {
    if (primaryFailure === suppressedFailure) return
    primaryFailure.addSuppressed(suppressedFailure)
}

@Service(Service.Level.PROJECT)
class ConsoleCacheService(private val project: Project) : com.intellij.openapi.Disposable {

    companion object {
        private val LOG = Logger.getInstance(ConsoleCacheService::class.java)

        fun getInstance(project: Project): ConsoleCacheService = project.service()
    }

    private class Entry(
        val console: JdbcConsole,
        val sentinel: CheckedDisposable,
        val targetId: ExecutionTargetId?,
    )

    private data class AssociationKey(
        val resourceKey: String,
        val targetId: ExecutionTargetId,
    )

    private val cache = ConcurrentHashMap<String, Entry>()
    private val consoleAssociations = ConcurrentHashMap<AssociationKey, WeakReference<JdbcConsole>>()
    private val activeReuseLeases = ConcurrentHashMap.newKeySet<String>()
    private val lifecycleLock = Any()

    @Volatile
    private var shuttingDown = false

    init {
        // The connection is parented to this project service, not to Project itself. IntelliJ
        // disposes project services on both project close and dynamic plugin unload, so the
        // listener cannot outlive the plugin classloader. projectClosing only flips the already
        // created service into the same shutdown gate; it never performs a new service lookup.
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(ProjectManager.TOPIC, object : ProjectManagerListener {
                override fun projectClosing(closingProject: Project) {
                    handleProjectClosing(closingProject)
                }
            })
    }

    internal fun isShuttingDown(): Boolean = shuttingDown

    internal fun handleProjectClosing(closingProject: Project) {
        if (closingProject !== project) return
        LOG.info("zMyBatis: project closing — marking shutdown")
        markShuttingDown()
    }

    /**
     * Returns a live cached console only while the project session lifecycle is active.
     * Ephemeral console disposal affects only the in-memory cache.
     */
    fun get(mapperKey: String): JdbcConsole? = get(mapperKey, expectedTargetId = null)

    /**
     * Returns a cached console only when its immutable target identity matches the invocation.
     *
     * A null identity is deliberate in-process-only state (default schema or unavailable stable
     * datasource id). It never matches a persisted exact target id.
     */
    fun get(
        mapperKey: String,
        expectedTargetId: ExecutionTargetId?,
    ): JdbcConsole? {
        var rejectedEntry: Entry? = null
        val result = synchronized(lifecycleLock) {
            if (shuttingDown) return@synchronized null
            val entry = cache[mapperKey] ?: return@synchronized null
            if (entry.sentinel.isDisposed) {
                if (cache.remove(mapperKey, entry)) {
                    LOG.info("zMyBatis: disposed ephemeral console observed")
                }
                return@synchronized null
            }
            if (!entry.console.isValid) {
                if (cache.remove(mapperKey, entry)) {
                    rejectedEntry = entry
                    LOG.info("zMyBatis: invalid ephemeral console observed — evicting")
                }
                return@synchronized null
            }
            if (!consoleCacheTargetIdentityMatches(entry.targetId, expectedTargetId)) {
                if (cache.remove(mapperKey, entry)) {
                    rejectedEntry = entry
                    LOG.info("zMyBatis: cached console target no longer matches invocation — evicting")
                }
                return@synchronized null
            }
            entry.console
        }

        rejectedEntry?.let { staleEntry ->
            if (!staleEntry.sentinel.isDisposed) {
                Disposer.dispose(staleEntry.console)
            }
        }
        return result
    }

    fun evict(mapperKey: String) {
        val entry = synchronized(lifecycleLock) {
            cache.remove(mapperKey)
        } ?: return

        if (!entry.sentinel.isDisposed) {
            Disposer.dispose(entry.console)
        }
    }

    internal fun beginReuseLease(mapperKey: String): Boolean = synchronized(lifecycleLock) {
        !shuttingDown && activeReuseLeases.add(mapperKey)
    }

    internal fun endReuseLease(mapperKey: String) {
        synchronized(lifecycleLock) {
            activeReuseLeases.remove(mapperKey)
        }
    }


    /**
     * Returns the remembered console for one source+target pair only when that exact console is
     * still among the current Database Tools candidates. Associations are runtime hints only:
     * they never become persisted execution-target authority and never imply console ownership.
     */
    internal fun rememberedConsole(
        resourceKey: String,
        targetId: ExecutionTargetId,
    ): JdbcConsole? {
        val key = AssociationKey(resourceKey, targetId)
        val reference = consoleAssociations[key] ?: return null
        val console = reference.get()
        if (console == null || !console.isValid) {
            consoleAssociations.remove(key, reference)
            return null
        }
        return console
    }

    /** Remove only the rejected runtime hint; never dispose a borrowed console. */
    internal fun forgetConsoleIfSame(
        resourceKey: String,
        targetId: ExecutionTargetId,
        console: JdbcConsole,
    ) {
        val key = AssociationKey(resourceKey, targetId)
        val reference = consoleAssociations[key] ?: return
        if (reference.get() === console) consoleAssociations.remove(key, reference)
    }

    internal fun rememberConsole(
        resourceKey: String,
        targetId: ExecutionTargetId,
        console: JdbcConsole,
    ) {
        if (shuttingDown || !console.isValid) return
        consoleAssociations[AssociationKey(resourceKey, targetId)] = WeakReference(console)
    }

    /**
     * Registers a live console only as an in-memory REUSE optimization.
     *
     * Registration/disposal has no persisted target side effects.
     */
    fun putEphemeral(
        mapperKey: String,
        console: JdbcConsole,
        targetId: ExecutionTargetId? = null,
    ): Boolean = registerConsole(mapperKey, console, targetId)

    private fun registerConsole(
        mapperKey: String,
        console: JdbcConsole,
        targetId: ExecutionTargetId?,
    ): Boolean {
        val sentinel = Disposer.newCheckedDisposable(console)
        if (sentinel.isDisposed) {
            LOG.warn("zMyBatis: console already disposed at registration — rejecting")
            return false
        }

        val entry = Entry(console, sentinel, targetId)
        try {
            Disposer.register(sentinel) {
                synchronized(lifecycleLock) {
                    if (!cache.remove(mapperKey, entry)) {
                        LOG.info("zMyBatis: stale console sentinel fired — ignoring")
                    } else {
                        LOG.info("zMyBatis: ephemeral console disposed")
                    }
                }
            }
        } catch (ex: ProcessCanceledException) {
            disposeSentinelAfterRegistrationFailure(sentinel, ex)
            throw ex
        } catch (ex: Exception) {
            LOG.warn(
                "zMyBatis: failed to register console sentinel " +
                    "(type=${ex.javaClass.name})"
            )
            disposeSentinelAfterRegistrationFailure(sentinel, ex)
            return false
        } catch (fatal: Throwable) {
            LOG.error("zMyBatis: fatal console sentinel registration failure", fatal)
            disposeSentinelAfterRegistrationFailure(sentinel, fatal)
            throw fatal
        }

        var supersededEntry: Entry? = null
        val accepted = synchronized(lifecycleLock) {
            if (shuttingDown || sentinel.isDisposed) {
                false
            } else {
                supersededEntry = cache.put(mapperKey, entry)
                true
            }
        }

        if (!accepted) {
            LOG.info("zMyBatis: rejecting console registration during shutdown/disposal")
            if (!sentinel.isDisposed) Disposer.dispose(sentinel)
            return false
        }

        supersededEntry
            ?.takeIf { it.console !== console }
            ?.let { disposeDetachedEntries(listOf(it)) }

        LOG.info("zMyBatis: ephemeral console cached")
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    private fun disposeSentinelAfterRegistrationFailure(
        sentinel: CheckedDisposable,
        primaryFailure: Throwable,
    ) {
        if (sentinel.isDisposed) return

        try {
            Disposer.dispose(sentinel)
        } catch (cleanupFailure: ProcessCanceledException) {
            preservePrimaryOrRethrowCleanup(primaryFailure, cleanupFailure)
        } catch (cleanupFailure: Exception) {
            if (primaryFailure is ProcessCanceledException || primaryFailure !is Exception) {
                primaryFailure.addSuppressed(cleanupFailure)
            } else {
                primaryFailure.addSuppressed(cleanupFailure)
                LOG.warn(
                    "zMyBatis: failed to dispose rejected console sentinel " +
                        "(type=${cleanupFailure.javaClass.name})"
                )
            }
        } catch (cleanupFatal: Throwable) {
            preservePrimaryOrRethrowCleanup(primaryFailure, cleanupFatal)
        }
    }

    private fun preservePrimaryOrRethrowCleanup(
        primaryFailure: Throwable,
        cleanupFailure: Throwable,
    ) {
        if (primaryFailure is ProcessCanceledException || primaryFailure !is Exception) {
            primaryFailure.addSuppressed(cleanupFailure)
            return
        }

        cleanupFailure.addSuppressed(primaryFailure)
        throw cleanupFailure
    }

    /**
     * Atomically closes new resource acquisition.
     *
     * Persistence is owned by a separate service, so shutdown never writes target state from live
     * console resources.
     */
    fun markShuttingDown() {
        synchronized(lifecycleLock) {
            shuttingDown = true
            activeReuseLeases.clear()
            consoleAssociations.clear()
        }
        LOG.info("zMyBatis: markShuttingDown — console acquisition disabled")
    }

    private fun disposeDetachedEntries(entries: Iterable<Entry>) {
        disposeOwnedResourcesPreservingFailureSemantics(
            resources = entries,
            isDisposed = { it.sentinel.isDisposed },
            disposeResource = { Disposer.dispose(it.console) },
        )
    }

    override fun dispose() {
        val detachedEntries = synchronized(lifecycleLock) {
            shuttingDown = true
            activeReuseLeases.clear()
            consoleAssociations.clear()
            val entries = cache.values.toList()
            cache.clear()
            entries
        }

        disposeDetachedEntries(detachedEntries)
    }
}
