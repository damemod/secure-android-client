package com.ygsandbox.secureclient.domain.usecase

import java.util.concurrent.atomic.AtomicBoolean

/** Process-local authorization for one explicit download. The native call
 * borrows the host list and the source's revocation signal for its lifetime. */
class DownloadAuthorization internal constructor(
    allowedHosts: List<String>,
    internal val revoked: AtomicBoolean,
    private val publicationLock: Any,
) {
    val allowedHosts: List<String> = allowedHosts.toList()
    internal val isCurrent: Boolean get() = !revoked.get()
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
            synchronized(publicationLock) { revoked.set(true) }
            onRevoked()
        }
    }

    private val sourceSignals = mutableMapOf<String, Signal>()
    private var closed = false

    @Synchronized
    fun isClosed(): Boolean = closed

    @Synchronized
    fun close() {
        closed = true
        sourceSignals.forEach { (id, signal) ->
            signal.revoke { onRevoked(id) }
        }
        sourceSignals.clear()
    }

    @Synchronized
    fun issue(sourceId: String, allowedHosts: List<String>): DownloadAuthorization? {
        if (closed || allowedHosts.isEmpty()) return null
        val signal = sourceSignals.getOrPut(sourceId, ::Signal)
        if (signal.revoked.get()) return null
        return DownloadAuthorization(allowedHosts, signal.revoked, signal.publicationLock)
    }

    @Synchronized
    fun revoke(sourceId: String) {
        if (closed) return
        val signal = sourceSignals.getOrPut(sourceId, ::Signal)
        signal.revoke { onRevoked(sourceId) }
    }

    /** Call after publishing the changed source. Existing holders keep their
     * revoked signal; a later, explicit approval can use a new one. */
    @Synchronized
    fun sourceChangePublished(sourceId: String) {
        sourceSignals.remove(sourceId)
    }
}
