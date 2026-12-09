package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The registry was readable, but assigning persistent identities failed. */
internal data class SourceIdentitySummary(val count: Int, val names: List<String>)

internal class SourceIdentityWriteException(val summary: SourceIdentitySummary, cause: Exception, val capacity: Boolean = false) :
    IllegalStateException("source installation identities could not be saved", cause)

/** The process owner of installed sources and all permits derived from them. */
class SourceRegistry(
    private val read: () -> List<InstalledPlugin>,
    private val save: (List<InstalledPlugin>) -> Unit,
    private val recovery: RegistryRecovery? = null,
) {
    internal class Snapshot(val plugins: List<InstalledPlugin>)
    private class Pending(val next: List<InstalledPlugin>, val changed: Set<String>)

    private val lock = Mutex()
    private val owners = mutableSetOf<DownloadAuthorizations>()
    private val current = MutableStateFlow<Snapshot?>(null)
    internal val snapshots = current.asStateFlow()
    private var pending: Pending? = null
    private val failedInitialRead = MutableStateFlow(false)
    internal val canRecover = failedInitialRead.asStateFlow()
    private val failedIdentityWrite = MutableStateFlow<SourceIdentitySummary?>(null)
    internal val identityWritePending = failedIdentityWrite.asStateFlow()
    private val readBackAfterRecoveryError = MutableStateFlow(false)
    internal val recoveryWriteWarning = readBackAfterRecoveryError.asStateFlow()

    private fun recoveryBackend(): RegistryRecovery {
        check(current.value == null && failedInitialRead.value) { "Recovery is unavailable" }
        return checkNotNull(recovery)
    }

    internal suspend fun previewRecovery(): RecoveryPreview = lock.withLock { recoveryBackend().preview() }

    internal suspend fun restoreSelection(selection: RecoverySelection) = lock.withLock {
        val backend = recoveryBackend()
        try {
            backend.restore(selection)
        } catch (e: Exception) {
            // A directory sync can report failure after the rename. A fresh normal
            // load reconciles all windows without granting authority to stale rows.
            try {
                recover()
                readBackAfterRecoveryError.value = true
            } catch (readError: Exception) {
                e.addSuppressed(readError)
            }
            throw e
        }
        recover()
        Unit
    }

    internal suspend fun load(): List<InstalledPlugin> = lock.withLock { recover().plugins }

    private fun recover(): Snapshot {
        val before = current.value
        val uncertain = pending
        if (before == null) {
            val loaded = try { read().toList() } catch (e: Exception) {
                if (e !is CancellationException) {
                    val migration = (e as? SourceIdentityWriteException)?.takeUnless { it.capacity }?.summary
                    failedInitialRead.value = migration == null && recovery != null
                    failedIdentityWrite.value = migration
                }
                throw e
            }
            return Snapshot(loaded).also {
                current.value = it
                failedInitialRead.value = false
                failedIdentityWrite.value = null
            }
        }
        if (uncertain == null) return before
        // Native read verifies the registry and syncs its directory before returning.
        val actual = read()
        val snapshot = when (actual) {
            uncertain.next -> Snapshot(uncertain.next)
            before.plugins -> before
            else -> error("source registry changed during recovery")
        }
        finish(snapshot, uncertain)
        return snapshot
    }

    private fun finish(snapshot: Snapshot, change: Pending) {
        current.value = snapshot
        pending = null
        change.changed.forEach { id -> owners.forEach { it.sourceChangePublished(id) } }
    }

    internal suspend fun commit(expected: List<InstalledPlugin>, next: List<InstalledPlugin>) = lock.withLock {
        val before = recover()
        check(matches(before.plugins, expected)) { "source registry changed" }
        if (matches(before.plugins, next)) return@withLock
        val old = expected.associateBy { it.manifest.id }
        val updated = next.associateBy { it.manifest.id }
        val changed = (old.keys + updated.keys).filterTo(mutableSetOf()) { old[it] !== updated[it] }
        val change = Pending(next.toList(), changed)
        owners.removeAll { it.isDrained() }
        changed.forEach { id -> owners.forEach { it.revoke(id) } }
        pending = change
        save(change.next)
        finish(Snapshot(change.next), change)
    }

    internal suspend fun issue(
        owner: DownloadAuthorizations,
        plugin: InstalledPlugin,
        hosts: List<String>,
        media: Boolean,
    ): DownloadAuthorization? = lock.withLock {
        if (current.value?.plugins?.none { it === plugin } != false ||
            !plugin.enabled || !plugin.domainConfirmed || plugin.manifest.kind != PluginKind.Site ||
            owner.isClosed()
        ) return@withLock null
        val site = plugin.manifest.site ?: return@withLock null
        val declared = if (media) site.mediaHosts else site.domains
        if (hosts.isEmpty() || !declared.containsAll(hosts)) return@withLock null
        if (pending?.changed?.contains(plugin.manifest.id) == true) {
            val recovered = try {
                withContext(Dispatchers.IO) { recover() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock null
            }
            // A retry belongs to the original reviewed installation even if
            // readback discovers that the replacement was published.
            if (recovered.plugins.none { it === plugin }) return@withLock null
        }
        owners.removeAll { it.isDrained() }
        if (owner.isClosed()) return@withLock null
        owners += owner
        owner.issue(plugin.manifest.id, hosts)
    }

    companion object {
        internal fun matches(first: List<InstalledPlugin>, second: List<InstalledPlugin>): Boolean =
            first.size == second.size && first.indices.all { first[it] === second[it] }
    }
}
