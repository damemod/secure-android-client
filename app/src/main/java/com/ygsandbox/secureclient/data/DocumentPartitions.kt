package com.ygsandbox.secureclient.data

import com.ygsandbox.secureclient.domain.model.FetchOptions

internal object DocumentPartitions {
    fun writable(policy: FetchOptions): List<String> = when (policy.connectionMode) {
        "relay" -> listOf("relay")
        "auto" -> if (policy.relayUrl.isBlank()) listOf("direct") else listOf("direct", "relay")
        else -> listOf("direct")
    }
}
