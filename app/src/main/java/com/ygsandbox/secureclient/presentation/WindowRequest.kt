package com.ygsandbox.secureclient.presentation

import kotlinx.coroutines.Job

/** Owns the latest request of one kind in a window. Mutations happen on the UI dispatcher. */
internal class WindowRequest {
    @Volatile
    var generation = 0
        private set

    private var job: Job? = null

    fun isCurrent(expected: Int): Boolean = expected == generation

    fun invalidate(): Int {
        val next = ++generation
        val previous = job
        job = null
        previous?.cancel()
        return next
    }

    fun track(expected: Int, request: Job) {
        // Main.immediate may run a launched coroutine before returning its Job.
        if (isCurrent(expected)) job = request else request.cancel()
    }
}
