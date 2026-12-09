package com.ygsandbox.secureclient.data

import android.content.SharedPreferences
import com.ygsandbox.secureclient.domain.model.*
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorizations
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class RoutePairStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val hosts = listOf("example.invalid")
    private val owner = DownloadAuthorizations()
    private val auto = FetchOptions("auto", "https://relay.invalid/", owner.issue("site", hosts)!!, installationId = "installed")
    private val url = "https://example.invalid/"
    private fun store(shared: Boolean = false): DocumentCacheStoreImpl {
        val type = SharedPreferences::class.java
        val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            check(method.name == "getBoolean")
            if (args[0] == DocumentCacheStoreImpl.KEY_RELAY_SHARED) shared else args[1]
        } as SharedPreferences
        return DocumentCacheStoreImpl(folder.root, prefs)
    }
    private fun load(store: DocumentCacheStoreImpl, options: FetchOptions, body: String, route: String) =
        AuthorizedDocuments(store) { _, _ -> DocumentReceipt(body, route) }.load(url, hosts, options, "parser", true, null)

    private fun read(store: DocumentCacheStoreImpl, options: FetchOptions) =
        store.findFresh(url, hosts, options, "parser", null)

    @Test fun pairedRecordsCountBothSlotsTowardsEntryLimit() {
        val s = store(true)
        repeat(101) { index ->
            val address = "https://example.invalid/item-$index"
            for (route in listOf("direct", "relay")) {
                AuthorizedDocuments(s) { _, _ -> DocumentReceipt("$index-$route", route) }
                    .load(address, hosts, auto, "parser", true, null)
            }
        }
        val records = folder.root.listFiles()!!.filter { it.name.endsWith(".pair") }
        assertTrue(records.isNotEmpty())
        assertTrue(records.sumOf { RoutePair(it).slotCount() } <= DocumentCacheStoreImpl.MAX_ENTRIES)
        assertTrue(records.size < 101)
    }

    @Test fun pairedRecordsRemainWithinByteLimit() {
        val s = store(true)
        val body = "x".repeat(8 * 1024 * 1024)
        repeat(9) { index ->
            val address = "https://example.invalid/large-$index"
            AuthorizedDocuments(s) { _, _ -> DocumentReceipt(body, "direct") }
                .load(address, hosts, auto, "parser", true, null)
        }
        val files = folder.root.listFiles()!!.filter { it.isFile }
        assertTrue(files.isNotEmpty())
        assertTrue(files.sumOf { it.length() } <= 64L * 1024 * 1024)
        assertTrue(files.none { it.name.endsWith(".tmp") })
    }

    @Test fun revokeWhileParseIsInFlightPreventsPairPublication() {
        val s = store(true)
        val entered = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<String> {
                AuthorizedDocuments(s) { _, _ -> DocumentReceipt("private", "relay") }
                    .loadParsed(url, hosts, auto, "parser", true, null) {
                        entered.countDown()
                        check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        it
                    }
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            owner.revoke("site")
            proceed.countDown()
            assertThrows(java.util.concurrent.ExecutionException::class.java) {
                future.get(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertNull(read(s, auto))
            assertTrue(folder.root.listFiles()!!.none { it.name.endsWith(".pair") })
        } finally {
            proceed.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun invalidPairsConsumeTheMaximumSlotBudget() {
        val invalid = File(folder.root, "bad.pair")
        invalid.writeBytes(byteArrayOf(0, 0, 0, 0, 5))
        assertEquals(2, RoutePair(invalid).slotCount())
    }

    @Test fun malformedPairIsReplacedOnlyAfterAuthorizedFreshResult() {
        val s = store(true)
        load(s, auto, "old", "direct")
        val record = folder.root.listFiles()!!.single { it.name.endsWith(".pair") }
        record.appendBytes(byteArrayOf(0x41))
        assertNull(read(s, auto))
        val result = load(s, auto, "fresh", "relay")
        assertEquals("fresh", result)
        assertEquals("fresh", read(store(true), auto))
        assertNull(RoutePair(record).read(listOf("direct"), false, null))
    }

    @Test fun revocationBeforePublishDoesNotReplaceMalformedPair() {
        val s = store(true)
        load(s, auto, "old", "direct")
        val record = folder.root.listFiles()!!.single { it.name.endsWith(".pair") }
        record.appendBytes(byteArrayOf(0x41))
        val before = record.readBytes()
        assertThrows(IllegalStateException::class.java) {
            AuthorizedDocuments(s) { _, _ -> DocumentReceipt("fresh", "relay") }
                .loadParsed(url, hosts, auto, "parser", true, null) {
                    owner.revoke("site")
                    it
                }
        }
        assertArrayEquals(before, record.readBytes())
    }

    @Test fun failedReplacementOfMalformedPairPreservesOriginalBytes() {
        val file = File(folder.root, "invalid.pair")
        val bytes = byteArrayOf(0, 0, 0, 0, 5)
        file.writeBytes(bytes)
        val pair = RoutePair(file) { _, _ -> throw IOException("rename failed") }
        assertThrows(IOException::class.java) { pair.write("relay", "fresh", true, false) }
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(listOf("invalid.pair"), folder.root.list()!!.toList())
    }

    @Test fun directoryReadErrorIsNotTreatedAsMalformedData() {
        val directory = folder.newFolder("not-a-record")
        var published = false
        val pair = RoutePair(directory) { _, _ -> published = true }
        assertThrows(IOException::class.java) { pair.write("direct", "fresh", false, false) }
        assertFalse(published)
        assertTrue(directory.isDirectory)
    }

    @Test fun refreshRetiresOnlyAutoDirect() {
        for (shared in listOf(false,true)) {
            val s = store(shared)
            s.clear()
            val direct = auto.copy(connectionMode = "direct")
            val relay = auto.copy(connectionMode = "relay")
            load(s, direct, "explicit D", "direct")
            load(s, relay, "explicit R", "relay")
            load(s, auto, "D0", "direct")
            load(s, auto, "R1", "relay")
            val reopened = store(shared)
            assertEquals("R1", read(reopened,auto))
            assertEquals(if (shared) "D0" else "explicit D", read(reopened,direct))
            assertEquals(if (shared) "R1" else "explicit R", read(reopened,relay))
            load(reopened, auto, "D2", "direct")
            assertEquals("D2", read(reopened,auto))
        }
    }

    @Test fun supersessionClearAndRevocationDuringParsing() {
        val s = store(true)
        load(s,auto,"D0","direct")
        val docs = AuthorizedDocuments(s) { _, _ -> DocumentReceipt("R1","relay") }
        docs.loadParsed(url,hosts,auto,"parser",true,null) {
            load(s,auto.copy(connectionMode="direct"),"D2","direct")
        }
        assertEquals("D2",read(s,auto))
        docs.loadParsed(url,hosts,auto,"parser",true,null) { s.clear() }
        assertNull(read(s,auto))
        assertThrows(IllegalStateException::class.java) {
            docs.loadParsed(url,hosts,auto,"parser",true,null) { owner.revoke("site") }
        }
        assertNull(read(s,auto))
    }

    @Test fun v4SurvivesOfflineAndCannotReturnAfterEviction() {
        val s = store(true)
        fun oldFile(route: String): File {
            // Independent v4 shared identity from the supplied pre-patch format.
            val identity = listOf("dated-document-v4",url,hosts.single(),"installed",route,"parser",
                auto.relayUrl,"https-only","").joinToString("\n")
            val id = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return File(folder.root,"$id.html")
        }
        val old = oldFile("direct")
        old.writeText("1000000000000\nlegacy")
        assertEquals("legacy",read(s,auto))
        load(s,auto,"fresh","relay")
        assertFalse(old.exists())
        assertEquals("fresh",read(store(true),auto))
        val direct = auto.copy(connectionMode="direct")
        assertEquals("legacy",read(s,direct))
        // With a finite TTL the migrated D is expired; fresh shared R can be used.
        assertEquals("fresh",s.findFresh(url,hosts,direct,"parser",60))
        assertTrue(folder.root.listFiles()!!.single().delete())
        assertNull(read(store(true),auto))
    }

    @Test fun interruptedMigrationKeepsBothOriginalSlotsAndRetries() {
        val raw = listOf("D","R").map { slot ->
            File(folder.root,slot).apply { writeText("1000000000000\n$slot") }
        }
        val target = File(folder.root,"pair")
        val failing = RoutePair(target,raw) { tmp, dst ->
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
            throw IOException("baseline visible, sync interrupted")
        }
        assertThrows(IOException::class.java) { failing.write("relay","R1",true,true) }
        assertTrue(raw.all(File::exists))
        val resumed = RoutePair(target,raw)
        assertEquals("D",resumed.read(listOf("direct","relay"),true,null))
        resumed.write("relay","R1",true,true)
        assertTrue(raw.none(File::exists))
        assertEquals("R1",resumed.read(listOf("direct","relay"),true,null))
        assertEquals("D",resumed.read(listOf("direct","relay"),false,null))
    }

    @Test fun failedRenameRetainsOldPairAndFailedDirectorySyncDoesNotRollback() {
        val file = File(folder.root,"pair")
        RoutePair(file).write("direct","D0",false,false)
        for (published in listOf(false,true)) {
            val broken = RoutePair(file) { tmp, dst ->
                if (published) Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
                throw IOException(if (published) "directory sync" else "rename")
            }
            assertThrows(IOException::class.java) { broken.write("relay","R1",true,false) }
            val routes = listOf("direct","relay")
            assertEquals(if (published) "R1" else "D0", RoutePair(file).read(routes,true,null))
            assertEquals(listOf("pair"),folder.root.list()!!.toList())
        }
    }
}
