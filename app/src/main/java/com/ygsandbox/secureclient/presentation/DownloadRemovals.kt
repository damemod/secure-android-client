package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.DownloadQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** One pending removal per stored key, including time spent waiting for a download. */
internal class DownloadRemovals(private val queue: DownloadQueue) {
    private val pendingMutable = MutableStateFlow<Set<String>>(emptySet())
    val pending = pendingMutable.asStateFlow()

    @Synchronized
    fun start(key: String, scope: CoroutineScope, remove: suspend () -> Unit): Boolean {
        val reservation = queue.reserveRemoval(key) ?: return false
        pendingMutable.value = pendingMutable.value + key
        scope.launch {
            reservation.preceding?.await()
            queue.writer.withLock { remove() }
        }.invokeOnCompletion { finish(key) }
        return true
    }

    @Synchronized
    private fun finish(key: String) {
        queue.releaseRemoval(key)
        pendingMutable.value = pendingMutable.value - key
    }

    companion object {
        val process = DownloadRemovals(DownloadQueue.process)
    }
}
