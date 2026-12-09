package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** A transport edit was refused because the previous write ended in an
 * uncertain state (or changed policy without explicit confirmation). The UI
 * must ask the user to re-select the connection mode in network settings —
 * simply retrying an unrelated edit cannot reopen the generation. Extends
 * IllegalStateException so existing callers that treat refusal as a state
 * error keep working. */
class TransportConfirmationRequired : IllegalStateException("transport settings must be confirmed again")

/** Process owner of persisted settings and the document transport generation.
 * Windows keep independent source grants, but cannot outlive a transport change. */
class SettingsStore(
    private val read: () -> Settings,
    private val save: (Settings) -> Unit,
) {
    private val lock = Mutex()
    private val current = MutableStateFlow<Settings?>(null)
    internal val snapshots = current.asStateFlow()
    private val buildOptions = BuildFetchOptions()
    private var transportRevoked = AtomicBoolean()

    private fun loaded(): Settings = current.value ?: read().also { current.value = it }

    internal suspend fun load(): Settings = lock.withLock { loaded() }

    internal suspend fun update(
        confirmTransport: Boolean = false,
        transform: (Settings) -> Settings?,
    ): Settings? = lock.withLock {
        val before = loaded()
        val next = transform(before) ?: return@withLock null
        val policyChanged = before.connectionMode != next.connectionMode ||
            before.bridgeUrl != next.bridgeUrl || before.relayHttpsOnly != next.relayHttpsOnly
        val uncertain = transportRevoked.get()
        // An explicit transport choice can re-save the original policy after
        // an ambiguous write. Unrelated settings cannot reopen that policy.
        if (!confirmTransport && (policyChanged || uncertain)) throw TransportConfirmationRequired()
        if (policyChanged) {
            // Cache commit takes the same monitor. Do this off the UI thread.
            // A failed settings write leaves the old generation revoked because
            // the new bytes may already have been published by atomic rename.
            synchronized(transportRevoked) { transportRevoked.set(true) }
        }
        if (next != before || uncertain) {
            try {
                save(next)
            } catch (e: Exception) {
                // A rename can succeed before directory sync reports failure.
                // Never base another edit on a stale in-memory copy.
                current.value = null
                try {
                    current.value = read()
                } catch (readFailure: Exception) {
                    e.addSuppressed(readFailure)
                }
                throw e
            }
        }
        if (policyChanged || uncertain) transportRevoked = AtomicBoolean()
        current.value = next
        next
    }

    internal suspend fun documentOptions(authorization: DownloadAuthorization, temporary: Boolean): FetchOptions =
        lock.withLock {
            buildOptions(loaded()).copy(
                authorization = authorization,
                temporary = temporary,
                transportRevoked = transportRevoked,
            )
        }

    // Keep the final publication check and callback in the same generation.
    // The callback does not acquire grants or perform network or disk IO.
    internal suspend fun <T> publishDocument(block: (Settings?) -> T): T = lock.withLock { block(current.value) }
}
