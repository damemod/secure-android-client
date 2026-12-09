package com.ygsandbox.secureclient.presentation

import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailLoaderTest {
    @Test
    fun coalescedRequestForwardsTheFirstAllowlistToFetcher() = runBlocking {
        val calls = ConcurrentLinkedQueue<Pair<String, List<String>>>()
        val loader = ThumbnailLoader({ url, allowed ->
            calls.add(url to allowed)
            "thumb.png"
        })
        val allowed = listOf("example.invalid")
        val published = mutableMapOf<String, String>()
        loader.load(listOf("one" to "image", "two" to "image"), allowed) { published.putAll(it) }
        assertEquals(listOf("image" to allowed), calls.toList())
        assertEquals(mapOf("one" to "thumb.png", "two" to "thumb.png"), published)
    }

    @Test
    fun cancelingASupersededBatchDoesNotFetchTheRemainingCards() = runBlocking {
        val calls = ConcurrentLinkedQueue<String>()
        val loader = ThumbnailLoader({ url, _ -> calls.add(url); "thumb.png" })
        val published = mutableListOf<Set<String>>()
        val job = launch(start = CoroutineStart.LAZY) {
            loader.load((1..8).map { "$it" to "$it" }, listOf("example.invalid")) {
                published.add(it.keys)
                cancel()
            }
        }
        job.join()
        assertEquals(setOf("1", "2", "3", "4"), calls.toSet())
        assertEquals(listOf(setOf("1", "2", "3", "4")), published)
    }
}
