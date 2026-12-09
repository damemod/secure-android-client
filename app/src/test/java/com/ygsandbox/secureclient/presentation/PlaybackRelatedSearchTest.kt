package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRelatedSearchTest {
    private val original = InstalledPlugin(
        manifest = PluginManifest(
            id = "source",
            kind = PluginKind.Site,
            site = SiteSpec(domains = listOf("example.invalid"), endpoints = mapOf("search" to "search")),
        ),
        installationId = "installation-one",
        checksum = "manifest-v1",
        enabled = true,
        domainConfirmed = true,
    )

    @Test
    fun onlyOriginalInstallationAndRevisionCanReceiveRelatedTitle() {
        val grant = checkNotNull(DownloadAuthorizations().issue("source", listOf("example.invalid")))
        assertTrue(PlaybackRelatedSearch.isAllowed(original.copy(), original, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(original.copy(installationId = "reinstalled"), original, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(original.copy(checksum = "manifest-v2"), original, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(original.copy(manifest = original.manifest.copy(id = "other")), original, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(original.copy(domainConfirmed = false), original, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(original.copy(enabled = false), original, grant))
    }

    @Test
    fun renewedAuthorizationDoesNotReviveAnOldPlayer() {
        val issuer = DownloadAuthorizations()
        val oldGrant = checkNotNull(issuer.issue("source", listOf("example.invalid")))
        issuer.revoke("source")
        issuer.sourceChangePublished("source")
        val newGrant = checkNotNull(issuer.issue("source", listOf("example.invalid")))

        assertFalse(PlaybackRelatedSearch.isAllowed(original, original, oldGrant))
        assertTrue(PlaybackRelatedSearch.isAllowed(original, original, newGrant))
    }

    @Test
    fun missingIdentityCannotMatchAnotherObjectOrEnableSearchWithoutAnEndpoint() {
        val grant = checkNotNull(DownloadAuthorizations().issue("source", listOf("example.invalid")))
        val identityless = original.copy(installationId = "")
        assertTrue(PlaybackRelatedSearch.isAllowed(identityless, identityless, grant))
        assertFalse(PlaybackRelatedSearch.isAllowed(identityless.copy(), identityless, grant))
        val withoutSearch = original.copy(manifest = original.manifest.copy(site = SiteSpec(domains = listOf("example.invalid"))))
        assertFalse(PlaybackRelatedSearch.isAllowed(withoutSearch, withoutSearch, grant))
    }
}
