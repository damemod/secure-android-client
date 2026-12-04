package com.ygsandbox.secureclient.domain.usecase

import java.util.concurrent.atomic.AtomicBoolean

/** Process-local authorization for one explicit download. The native call
 * borrows the host list and the source's revocation signal for its lifetime. */
class DownloadAuthorization internal constructor(
    allowedHosts: List<String>,
    internal val revoked: AtomicBoolean,
) {
    val allowedHosts: List<String> = allowedHosts.toList()
    internal val isCurrent: Boolean get() = !revoked.get()
}

/** One signal per installed source, shared by its queued and running requests.
 * The caller serializes these methods with changes to the confirmed source.
 * Only the signal is shared with the native worker. */
internal class DownloadAuthorizations {
    private val sourceSignals = mutableMapOf<String, AtomicBoolean>()

    fun issue(sourceId: String, allowedHosts: List<String>): DownloadAuthorization? {
        if (allowedHosts.isEmpty()) return null
        val revoked = sourceSignals.getOrPut(sourceId, ::AtomicBoolean)
        return if (revoked.get()) null else DownloadAuthorization(allowedHosts, revoked)
    }

    fun revoke(sourceId: String) {
        val revoked = sourceSignals.getOrPut(sourceId, ::AtomicBoolean)
        // The native downloader enters this monitor only for disk mutations.
        synchronized(revoked) { revoked.set(true) }
    }

    /** Call after publishing the changed source. Existing holders keep their
     * revoked signal; a later, explicit approval can use a new one. */
    fun sourceChangePublished(sourceId: String) {
        sourceSignals.remove(sourceId)
    }
}
