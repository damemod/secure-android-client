package com.ygsandbox.secureclient.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackReadWindowTest {
    @Test
    fun boundedRequestCapsPrefetchAndDelivery() {
        val window = PlaybackReadWindow(start = 300, length = 50, resourceLength = 10_000)
        assertEquals(50L, window.openLength())
        assertEquals(50, window.limit(64 * 1024))
        assertEquals(349L, window.endFor(window.limit(64 * 1024)))
        window.advance(31)
        assertEquals(19, window.limit(50))
        window.advance(19)
        assertEquals(0, window.limit(1))
    }

    @Test
    fun resourceEndAndUnknownLengthHaveDistinctBehavior() {
        val window = PlaybackReadWindow(start = 300, length = 50, resourceLength = 330)
        assertEquals(50L, window.openLength())
        assertEquals(30, window.limit(50))
        assertEquals(0, PlaybackReadWindow(330, null, 330).limit(100))
        assertNull(PlaybackReadWindow(300, null, null).openLength())
        assertEquals(1, PlaybackReadWindow(Long.MAX_VALUE - 1, null, null).limit(100))
    }
}
