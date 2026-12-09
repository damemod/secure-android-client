package com.ygsandbox.secureclient.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/** Schedules app-private thumbnails without changing the native host gate. */
internal class ThumbnailLoader(
    private val fetch: (url: String, allowed: List<String>) -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(4),
) {
    suspend fun load(
        candidates: List<Pair<String, String>>,
        allowed: List<String>,
        publish: suspend (Map<String, String>) -> Unit,
    ) {
        // A single page often repeats thumbnails. Fetch once per URL and
        // give every matching card the result.
        val byUrl = candidates.groupBy({ it.second }, { it.first })
        for (batch in byUrl.entries.chunked(4)) {
            val paths = withContext(io) {
                batch.map { (url, ids) ->
                    async {
                        try {
                            val path = fetch(url, allowed)
                            ids.map { it to path }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten().toMap()
            }
            if (paths.isNotEmpty()) publish(paths)
        }
    }
}
