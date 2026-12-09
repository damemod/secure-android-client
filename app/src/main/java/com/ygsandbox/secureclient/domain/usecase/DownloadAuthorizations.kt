package com.ygsandbox.secureclient.domain.usecase

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/** Process-local authorization for one explicit download. The native call
 * borrows the host list and the source's revocation signal for its lifetime. */
class DownloadAuthorization internal constructor(
    allowedHosts: List<String>,
    internal val revoked: AtomicBoolean,
    private val publicationLock: Any,
    private val ownerClosed: AtomicBoolean,
) {
    val allowedHosts: List<String> = allowedHosts.toList()
    internal val isCurrent: Boolean get() = !ownerClosed.get() && !revoked.get()
    internal fun publishIfCurrent(publish: () -> Unit): Boolean = synchronized(publicationLock) {
        if (!isCurrent) return@synchronized false
        publish()
        true
    }
}

/** One signal per installed source, shared by its queued and running requests.
 * The caller serializes these methods with changes to the confirmed source.
 * Only the signal is shared with the native worker. */
internal class DownloadAuthorizations(private val onRevoked: (String) -> Unit = {}) {
    private class Signal {
        val revoked = AtomicBoolean()
        // UI publication must not wait for disk work borrowing the native monitor.
        val publicationLock = Any()

        fun revoke(onRevoked: () -> Unit) = synchronized(revoked) {
            val changed = synchronized(publicationLock) { !revoked.getAndSet(true) }
            if (changed) onRevoked()
        }
    }

    private val sourceSignals = mutableMapOf<String, Signal>()
    private val closed = AtomicBoolean()

    fun isClosed(): Boolean = closed.get()

    @Synchronized
    fun isDrained(): Boolean = closed.get() && sourceSignals.isEmpty()

    private val drain = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
        val signals = synchronized(this@DownloadAuthorizations) { sourceSignals.toMap() }
        signals.forEach { (id, signal) -> signal.revoke { onRevoked(id) } }
        synchronized(this@DownloadAuthorizations) { sourceSignals.clear() }
    }

    fun close() = drain.also {
        closed.set(true)
        it.start()
    }

    @Synchronized
    fun issue(sourceId: String, allowedHosts: List<String>): DownloadAuthorization? {
        if (closed.get() || allowedHosts.isEmpty()) return null
        val signal = sourceSignals.getOrPut(sourceId, ::Signal)
        if (signal.revoked.get()) return null
        return DownloadAuthorization(allowedHosts, signal.revoked, signal.publicationLock, closed)
    }

    fun revoke(sourceId: String) {
        val signal = synchronized(this) {
            if (closed.get() && sourceId !in sourceSignals) return
            sourceSignals.getOrPut(sourceId, ::Signal)
        }
        signal.revoke { onRevoked(sourceId) }
    }

    /** Call after publishing the changed source. Existing holders keep their
     * revoked signal; a later, explicit approval can use a new one. */
    @Synchronized
    fun sourceChangePublished(sourceId: String) {
        if (!closed.get()) sourceSignals.remove(sourceId)
    }
}
