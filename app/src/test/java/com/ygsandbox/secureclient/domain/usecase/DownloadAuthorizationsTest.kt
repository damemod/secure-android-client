package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadAuthorizationsTest {
    @Test
    fun revokingOneSourceNeverRevivesItsOutstandingRequests() {
        val authority = DownloadAuthorizations()
        val hosts = listOf("media.example.invalid")
        val running = checkNotNull(authority.issue("a", hosts))
        val queued = checkNotNull(authority.issue("a", hosts))
        val unrelated = checkNotNull(authority.issue("b", hosts))

        authority.revoke("a")
        assertFalse(running.isCurrent)
        assertFalse(queued.isCurrent)
        assertTrue(unrelated.isCurrent)
        // A persistence failure leaves old UI state present but can't issue a permit.
        assertNull(authority.issue("a", hosts))

        authority.sourceChangePublished("a")
        assertTrue(checkNotNull(authority.issue("a", hosts)).isCurrent)
        assertFalse(queued.isCurrent)
    }

    @Test
    fun replacingOneSiteKeepsOnlySharedGrantsWithOtherApprovedSites() {
        val removed = site("a", "old.example.invalid", "shared.example.invalid")
        val survivor = site("b", "shared.example.invalid", "unapproved.example.invalid")
        val unconfirmed = site("c", "old.example.invalid", "new.example.invalid", approved = false)
        val prior = listOf("old.example.invalid", "shared.example.invalid", "unrelated.example.invalid")

        assertEquals(
            listOf("shared.example.invalid", "unrelated.example.invalid"),
            retainOtherSourceGrants(prior, removed, listOf(survivor, unconfirmed)),
        )
    }

    private fun site(id: String, domain: String, mediaHost: String, approved: Boolean = true) =
        InstalledPlugin(
            manifest = PluginManifest(id = id, site = SiteSpec(domains = listOf(domain), mediaHosts = listOf(mediaHost))),
            enabled = approved,
            domainConfirmed = approved,
        )
}
