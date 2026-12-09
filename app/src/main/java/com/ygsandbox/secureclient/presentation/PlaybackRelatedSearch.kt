package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts

/** A title supplied by an old player is scoped to its original source installation. */
internal object PlaybackRelatedSearch {
    fun isAllowed(active: InstalledPlugin?, original: InstalledPlugin, grant: DownloadAuthorization): Boolean =
        active != null && grant.isCurrent && HomeShortcuts.canSearch(active) &&
            (active === original || (
                original.installationId.isNotBlank() && original.checksum.isNotBlank() &&
                    active.manifest.id == original.manifest.id &&
                    active.installationId == original.installationId && active.checksum == original.checksum
                ))
}
