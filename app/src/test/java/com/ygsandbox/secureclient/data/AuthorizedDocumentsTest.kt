package com.ygsandbox.secureclient.data

import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.store.*
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import org.junit.Assert.*
import org.junit.Test
import com.ygsandbox.secureclient.domain.model.DocumentReceipt

class AuthorizedDocumentsTest {
    private val hosts = listOf("example.invalid")
    private class Probe : DocumentCacheStore {
        val calls = mutableListOf<String>()
        var hit = false
        var cachedBody = "stored"
        var onLookup = {}
        var onBegin = {}
        override fun findFresh(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
                               maxAgeSeconds: Int?): String? {
            calls += "findFresh"
            onLookup()
            return cachedBody.takeIf { hit }
        }
        override fun begin(url:String,allowed:List<String>,options:FetchOptions,parserId:String,bypass:Boolean,maxAgeSeconds:Int?):DocumentLookup {
            calls += "begin"
            onBegin()
            return if (hit && !bypass) DocumentLookup(hit="stored") else DocumentLookup(tickets=DocumentPartitions.writable(options).associateWith(::DocumentTicket))
        }
        override fun put(ticket:DocumentTicket,html:String,canPublish:() -> Boolean) {
            if (canPublish()) calls += "put:" + ticket.key
        }
        override fun finish(ticket:DocumentTicket) { calls += "finish" }
        override fun clear() {}
        override fun isEnabled()=true
        override fun setEnabled(value:Boolean) {}
        override fun isRelayCacheShared()=false
        override fun setRelayCacheShared(value:Boolean) {}
    }

    @Test fun typedHomeCachesOnlyAValidCurrentResponseAndDecodesOnce() {
        for (failure in listOf("shape", "revoke", null)) {
            val cache = Probe()
            val owner = DownloadAuthorizations()
            val options = FetchOptions(installationId = "installed", authorization = owner.issue("site", hosts)!!)
            var decodes = 0
            val docs = AuthorizedDocuments(cache) { _, _ -> DocumentReceipt("grouped", "direct") }
            val outcome = runCatching {
                docs.loadParsed("https://example.invalid", hosts, options, "parser", false, 30) { raw ->
                    decodes++
                    if (failure == "shape") error("invalid group")
                    if (failure == "revoke") owner.revoke("site")
                    raw.length
                }
            }
            assertEquals(1, decodes)
            if (failure == null) {
                assertEquals(7, outcome.getOrThrow())
                assertEquals(listOf("begin", "put:direct", "finish"), cache.calls)
            } else {
                assertTrue(outcome.isFailure)
                assertEquals(listOf("begin", "finish"), cache.calls)
            }
        }
    }

    @Test fun cacheOnlyHitAndMissNeverFetchOrReserveAWrite() {
        val cache = Probe()
        val options = FetchOptions(installationId = "installed",
            authorization = DownloadAuthorizations().issue("site", hosts)!!)
        val docs = AuthorizedDocuments(cache) { _, _ -> error("cache-only must not fetch") }
        val url = "https://example.invalid"

        assertEquals(CacheOnlyDocument.NotLoaded, docs.readCached(url, hosts, options, "parser", 30))
        cache.hit = true
        cache.cachedBody = ""
        assertEquals(CacheOnlyDocument.Loaded(""), docs.readCached(url, hosts, options, "parser", 30))
        assertEquals(listOf("findFresh", "findFresh"), cache.calls)
    }

    @Test fun cacheOnlyWithoutAnEligibleStoreReturnsNotLoaded() {
        val cache = Probe().apply { hit = true }
        val options = FetchOptions(installationId = "installed",
            authorization = DownloadAuthorizations().issue("site", hosts)!!)
        val docs = AuthorizedDocuments(cache) { _, _ -> error("cache-only must not fetch") }
        val noStore = AuthorizedDocuments(null) { _, _ -> error("cache-only must not fetch") }
        val url = "https://example.invalid"

        assertEquals(CacheOnlyDocument.NotLoaded, docs.readCached(url, hosts, options.copy(temporary = true), "parser", 30))
        assertEquals(CacheOnlyDocument.NotLoaded, docs.readCached(url, hosts, options.copy(installationId = ""), "parser", 30))
        assertEquals(CacheOnlyDocument.NotLoaded, docs.readCached(url, hosts, options, "parser", 0))
        assertEquals(CacheOnlyDocument.NotLoaded, noStore.readCached(url, hosts, options, "parser", 30))
        assertTrue(cache.calls.isEmpty())
    }

    @Test fun cacheOnlyRejectsRevocationDuringLookupAndNeverReadsAfterRevocation() {
        val owner = DownloadAuthorizations()
        val options = FetchOptions(installationId = "installed", authorization = owner.issue("site", hosts)!!)
        val cache = Probe().apply { hit = true; onLookup = { owner.revoke("site"); Unit } }
        val docs = AuthorizedDocuments(cache) { _, _ -> error("cache-only must not fetch") }
        val url = "https://example.invalid"

        repeat(2) {
            assertThrows(IllegalStateException::class.java) { docs.readCached(url, hosts, options, "parser", 30) }
        }
        assertEquals(listOf("findFresh"), cache.calls)
    }

    @Test fun temporaryReadNeverInspectsOrUpdatesPersistentStore() {
        val cache=Probe().apply { hit=true }
        val auth=DownloadAuthorizations().issue("site",hosts)!!
        var reads=0
        val docs=AuthorizedDocuments(cache){_,_->reads++;DocumentReceipt("fresh","direct")}
        assertEquals("fresh",docs.load("https://example.invalid",hosts,FetchOptions(installationId="installed", authorization=auth,temporary=true),"id",false,30))
        assertEquals(1,reads)
        assertTrue(cache.calls.isEmpty())
        assertEquals("stored",docs.load("https://example.invalid",hosts,FetchOptions(installationId="installed", authorization=auth),"id",false,30))
        assertEquals(1,reads)
    }

    @Test fun revokedResponseCannotPublishEvenOnForcedRefresh() {
        val cache=Probe().apply { hit=true }
        val owner=DownloadAuthorizations()
        val auth=owner.issue("site",hosts)!!
        val docs=AuthorizedDocuments(cache){_,_->owner.revoke("site");DocumentReceipt("revoked-content","direct")}
        assertThrows(IllegalStateException::class.java) { docs.load("https://example.invalid",hosts,FetchOptions(installationId="installed", authorization=auth),"id",true,30) }
        assertEquals(listOf("begin","finish"),cache.calls)
    }
    @Test fun changedTransportCannotPopulateCacheOrDispatchAgain() {
        val cache = Probe()
        val auth = DownloadAuthorizations().issue("site", hosts)!!
        val options = FetchOptions(installationId="installed", authorization = auth)
        var reads = 0
        val docs = AuthorizedDocuments(cache) { _, policy ->
            reads++
            policy.transportRevoked.set(true)
            DocumentReceipt("late document","direct")
        }
        repeat(2) {
            assertThrows(IllegalStateException::class.java) {
                docs.load("https://example.invalid", hosts, options, "id", false, 30)
            }
        }
        assertEquals(1, reads)
        assertEquals(listOf("begin", "finish"), cache.calls)
    }
    @Test fun revocationWhileReservingCacheWriteCannotDispatch() {
        val options = FetchOptions(installationId="installed",
            authorization = DownloadAuthorizations().issue("site", hosts)!!)
        val cache = Probe().apply { onBegin = { options.transportRevoked.set(true) } }
        val docs = AuthorizedDocuments(cache) { _, _ -> error("revoked request dispatched") }

        val error = assertThrows(IllegalStateException::class.java) {
            docs.load("https://example.invalid", hosts, options, "id", false, 30)
        }
        assertEquals("document authorization ended", error.message)
        assertEquals(listOf("begin", "finish"), cache.calls)
    }

    @Test fun autoPublishesOnlyToNativeWinningRoute() {
        val cache = Probe()
        val auth = DownloadAuthorizations().issue("site", hosts)!!
        val options = FetchOptions(installationId="installation-a", authorization=auth,
            connectionMode="auto", relayUrl="https://relay.invalid/")
        val docs = AuthorizedDocuments(cache) { _,_ -> DocumentReceipt("data", "relay") }
        assertEquals("data", docs.load("https://example.invalid", hosts, options, "parser", true, null))
        assertEquals(listOf("begin", "put:relay", "finish", "finish"), cache.calls)
        assertThrows(IllegalStateException::class.java) {
            docs.load("https://example.invalid", hosts, options.copy(connectionMode="direct"), "parser", true, null)
        }
        cache.calls.clear()
        docs.load("https://example.invalid", hosts, options.copy(installationId=""), "parser", false, null)
        assertTrue(cache.calls.isEmpty())
    }
}
