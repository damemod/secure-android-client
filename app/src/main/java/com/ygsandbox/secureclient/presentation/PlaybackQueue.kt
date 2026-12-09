package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.ReferenceKind

internal data class QueueRef(val id: String, val title: String, val kind: ReferenceKind)
internal enum class ContinueMode { Stop, Queue, Episodes, Recommendations }

/** Session-local intents. No media URL, file, or permission is retained here. */
internal data class PlaybackQueue(
    val entries: List<QueueRef> = emptyList(),
    val mode: ContinueMode = ContinueMode.Stop,
    val visited: Set<String> = emptySet(),
    val consecutiveRecommendations: Int = 0,
) {
    fun canAdd(row: QueueRef) = entries.size < 32 && row.id !in visited && entries.none { it.id == row.id }
    fun add(row: QueueRef) = if (canAdd(row)) copy(entries = entries + row) else this
    fun remove(id: String) = copy(entries = entries.filterNot { it.id == id })
    fun up(index: Int): PlaybackQueue {
        return move(index, index - 1)
    }
    fun move(index: Int, to: Int): PlaybackQueue {
        if (index !in entries.indices || to !in entries.indices || index == to) return this
        val next = entries.toMutableList()
        next.add(to, next.removeAt(index))
        return copy(entries = next)
    }
    fun choose(next: ContinueMode) = copy(mode = next, visited = emptySet(), consecutiveRecommendations = 0)
    fun next(current: String, episodes: List<QueueRef>, related: List<QueueRef>, manual: Boolean): QueueRef? {
        val candidate = when (if (manual) ContinueMode.Queue else mode) {
            ContinueMode.Stop -> null
            ContinueMode.Queue -> head(current)?.let { head ->
                (if (head.kind == ReferenceKind.Episode) episodes else related).firstOrNull { it.id == head.id }
            }
            ContinueMode.Episodes -> episodes.indexOfFirst { it.id == current }.takeIf { it >= 0 }?.let { episodes.getOrNull(it + 1) }
            ContinueMode.Recommendations -> related.firstOrNull { it.id != current && it.id !in visited }
                ?.takeIf { consecutiveRecommendations < 5 }
        }
        return candidate?.takeIf { it.id != current && it.id !in visited && visited.size < 200 }
    }
    private fun head(current: String) = entries.firstOrNull { it.id != current && it.id !in visited }

    fun referenceMissing(current: String, episodes: List<QueueRef>, related: List<QueueRef>, manual: Boolean): Boolean =
        when (if (manual) ContinueMode.Queue else mode) {
            ContinueMode.Queue -> head(current)?.let { it.id !in (if (it.kind == ReferenceKind.Episode) episodes else related).map { ref -> ref.id } } ?: false
            ContinueMode.Episodes -> episodes.none { it.id == current }
            else -> false
        }

    fun advanced(current: String, row: QueueRef, manual: Boolean = false) = copy(
        entries = entries.filterNot { it.id == current || it.id == row.id },
        visited = visited + current,
        consecutiveRecommendations = if (!manual && mode == ContinueMode.Recommendations) consecutiveRecommendations + 1 else 0,
    )
}
