package com.ygsandbox.secureclient.domain.model

import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import java.util.concurrent.atomic.AtomicBoolean

/** Per-request transport policy. The attached permit supplies the sole network
 * allowlist; the connection mode and relay only select the transport used to
 * reach those domains and never widen what may be contacted. */
data class FetchOptions(
    val connectionMode: String = "direct",
    val relayUrl: String = "",
    val authorization: DownloadAuthorization? = null,
    val temporary: Boolean = false,
    val relayHttpsOnly: Boolean = true,
    internal val installationId: String = "",
    internal val deadlineNanos: Long? = null,
    internal val transportRevoked: AtomicBoolean = AtomicBoolean(),
) {
    internal fun remainingMillis(): Long = deadlineNanos?.let {
        ((it - System.nanoTime()) / 1_000_000L).coerceIn(0, 20_000)
    } ?: 20_000L
    internal val isCurrent: Boolean
        get() = remainingMillis() > 0 && !transportRevoked.get() && authorization?.isCurrent == true
}

@kotlinx.serialization.Serializable
data class DocumentReceipt(val body: String, val route: String)
