package com.ygsandbox.secureclient.presentation

import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowRequestTest {
    @Test
    fun closeInvalidatesOldGenerationBeforeCancellationAndLeavesNewRequestAlone() {
        val requests = WindowRequest()
        val first = requests.invalidate()
        val old = Job()
        var currentAtCancellation = true
        old.invokeOnCompletion { currentAtCancellation = requests.isCurrent(first) }
        requests.track(first, old)

        val second = requests.invalidate()
        val replacement = Job()
        requests.track(second, replacement)
        val late = Job()
        requests.track(first, late)
        assertTrue(late.isCancelled)
        assertFalse(currentAtCancellation)
        assertTrue(old.isCancelled)
        assertFalse(requests.isCurrent(first))
        assertTrue(requests.isCurrent(second))
        assertFalse(replacement.isCancelled)
        requests.invalidate()
        assertTrue(replacement.isCancelled)
    }
}
