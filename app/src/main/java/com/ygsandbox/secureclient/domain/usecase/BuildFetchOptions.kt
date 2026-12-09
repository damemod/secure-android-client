package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.model.Settings

/** Builds one request policy from persisted settings so listing, search,
 * detail, and thumbnails share the same transport rules. */
class BuildFetchOptions {
    operator fun invoke(settings: Settings): FetchOptions = FetchOptions(
        connectionMode = settings.connectionMode,
        relayUrl = settings.bridgeUrl,
        relayHttpsOnly = settings.relayHttpsOnly,
    )
}
