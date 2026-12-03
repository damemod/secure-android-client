package com.ygsandbox.secureclient.domain.model

/** Per-request transport policy. The confirmed domains are the sole network
 * allowlist; the connection mode and relay only select the transport used to
 * reach those domains and never widen what may be contacted. */
data class FetchOptions(
    val confirmedDomains: Set<String>,
    val connectionMode: String = "direct",
    val relayUrl: String = "",
)
