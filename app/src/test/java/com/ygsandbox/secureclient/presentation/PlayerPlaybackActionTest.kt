package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerPlaybackActionTest {
    private val source = InstalledPlugin(
        manifest = PluginManifest(id = "site", kind = PluginKind.Site, site = SiteSpec()),
        installationId = "install",
        checksum = "checksum",
        enabled = true,
        domainConfirmed = true,
    )
    private val detail = Detail(id = "origin")
    private val current = AppState(
        plugins = listOf(source), activePluginId = "site", detail = detail, detailOriginId = "origin",
    )

    @Test fun callbackBelongsToTheOriginalWindowSourceAndDetail() {
        val grant = checkNotNull(DownloadAuthorizations().issue("site", listOf("example.invalid")))
        var stillOpen = true
        val action = PlayerPlaybackAction(source, "origin", grant) { stillOpen }

        assertTrue(action.isCurrent(current, detail))
        assertFalse(action.isCurrent(current.copy(plugins = listOf(source.copy())), detail))
        assertFalse(action.isCurrent(current.copy(detailOriginId = "other"), detail))
        assertFalse(action.isCurrent(current.copy(detail = detail.copy()), detail))
        stillOpen = false
        assertFalse(action.isCurrent(current, detail))
    }

    @Test fun revocationDoesNotReviveAnOldCallbackAfterReapproval() {
        val issuer = DownloadAuthorizations()
        val oldGrant = checkNotNull(issuer.issue("site", listOf("example.invalid")))
        val action = PlayerPlaybackAction(source, "origin", oldGrant) { true }
        issuer.revoke("site")
        issuer.sourceChangePublished("site")
        val newGrant = checkNotNull(issuer.issue("site", listOf("example.invalid")))

        assertFalse(action.isCurrent(current, detail))
        assertTrue(PlayerPlaybackAction(source, "origin", newGrant) { true }.isCurrent(current, detail))
    }

    @Test fun revokedOrDetachedPlayerCannotCommitLocalQueueChanges() {
        val issuer = DownloadAuthorizations()
        val grant = checkNotNull(issuer.issue("site", listOf("example.invalid")))
        var stillOpen = true
        var writes = 0
        val action = PlayerPlaybackAction(source, "origin", grant) { stillOpen }
        assertTrue(action.publishIfCurrent({ current }, detail) { writes++ })
        stillOpen = false
        assertFalse(action.publishIfCurrent({ current }, detail) { writes++ })
        stillOpen = true
        issuer.revoke("site")
        assertFalse(action.publishIfCurrent({ current }, detail) { writes++ })
        assertTrue(writes == 1)
    }

}
