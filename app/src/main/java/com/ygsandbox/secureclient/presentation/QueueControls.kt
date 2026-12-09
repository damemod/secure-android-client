package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QueueControls(queue: PlaybackQueue, episodes: List<QueueRef>, recommendations: List<QueueRef>,
                          current: String, enabled: Boolean, binding: String?, change: (PlaybackQueue) -> Unit,
                          publishLocal: (() -> Unit) -> Boolean, next: () -> Unit, onOpenChanged: (Boolean) -> Unit = {}) {
    if (episodes.none { it.id != current } && recommendations.isEmpty() && queue.entries.isEmpty() && queue.mode == ContinueMode.Stop) return
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Filled.QueueMusic, stringResource(R.string.play_queue)) }
    if (!open) return
    val notifyOpen by rememberUpdatedState(onOpenChanged)
    DisposableEffect(Unit) {
        notifyOpen(true)
        onDispose { notifyOpen(false) }
    }
    ModalBottomSheet(onDismissRequest = { open = false }) {
        val scroll = rememberLazyListState()
        LazyColumn(state = scroll, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                Text(stringResource(R.string.play_queue), style = MaterialTheme.typography.titleLarge)
                listOf(ContinueMode.Stop to R.string.queue_stop, ContinueMode.Queue to R.string.queue_play_all,
                    ContinueMode.Episodes to R.string.queue_follow_episodes, ContinueMode.Recommendations to R.string.queue_follow_related)
                    .filter { (m, _) -> m == queue.mode || when(m) {
                        ContinueMode.Queue -> queue.entries.isNotEmpty()
                        ContinueMode.Episodes -> episodes.any { it.id == current }
                        ContinueMode.Recommendations -> recommendations.isNotEmpty()
                        ContinueMode.Stop -> true
                    } }.forEach { (mode, label) ->
                        FilterChip(selected = queue.mode == mode, onClick = { change(queue.choose(mode)) },
                            enabled = enabled || mode == ContinueMode.Stop, label = { Text(stringResource(label)) })
                    }
                TextButton(enabled = enabled && queue.next(current, episodes, recommendations, true) != null,
                    onClick = { open = false; next() }) { Text(stringResource(R.string.queue_next)) }
            }
            if (binding != null) item {
                val context = androidx.compose.ui.platform.LocalContext.current
                val store = remember(context) { SavedQueue.store(context) }
                val saved by store.current.collectAsStateWithLifecycle()
                val displayed = saved?.takeIf { it.belongsTo(binding) }
                val restored = remember(binding, displayed, episodes, recommendations) {
                    SavedQueue.restore(binding, displayed?.raw, episodes + recommendations)
                }
                Row {
                    TextButton(enabled = enabled && queue.entries.isNotEmpty(), onClick = {
                        publishLocal { store.save(binding, queue.entries) }
                    }) { Text(stringResource(R.string.queue_save)) }
                    TextButton(enabled = enabled && restored != null, onClick = {
                        publishLocal { store.restore(binding, episodes + recommendations)?.let(change) }
                    }) { Text(stringResource(R.string.queue_restore)) }
                    TextButton(enabled = displayed != null, onClick = {
                        if (displayed != null) publishLocal { store.forget(binding, displayed) }
                    }) { Text(stringResource(R.string.queue_forget)) }
                }
            }
            itemsIndexed(queue.entries, key = { _, row -> "queued:" + row.id }) { i, row ->
                ListItem(headlineContent = { Text(row.title) }, leadingContent = {
                    Icon(Icons.Filled.DragHandle, stringResource(R.string.queue_drag),
                        Modifier.size(48.dp).pointerInput(enabled, queue) {
                            if (!enabled) return@pointerInput
                            var y = 0f
                            var destination = i
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    val item = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "queued:" + row.id }
                                    y = item?.let { it.offset + it.size / 2f } ?: 0f
                                    destination = i
                                },
                                onDragEnd = { if (destination != i) change(queue.move(i, destination)) },
                                onDrag = { pointer, delta ->
                                    pointer.consume()
                                    y += delta.y
                                    val nearest = scroll.layoutInfo.visibleItemsInfo
                                        .filter { (it.key as? String)?.startsWith("queued:") == true }
                                        .minByOrNull { kotlin.math.abs(y - (it.offset + it.size / 2f)) }
                                    val id = (nearest?.key as? String)?.removePrefix("queued:")
                                    queue.entries.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { destination = it }
                                },
                            )
                        }.padding(12.dp))
                }, trailingContent = {
                    Row {
                        TextButton(enabled = enabled && i > 0, onClick = { change(queue.up(i)) }) { Text(stringResource(R.string.queue_move_up)) }
                        TextButton(enabled = enabled, onClick = { change(queue.remove(row.id)) }) { Text(stringResource(R.string.queue_remove)) }
                    }
                })
            }
            items((episodes + recommendations).filterNot { it.id == current }.distinctBy { it.id }, key = { "option:" + it.id }) { row ->
                ListItem(headlineContent = { Text(row.title) }, trailingContent = {
                    TextButton(enabled = enabled && queue.canAdd(row),
                        onClick = { change(queue.add(row)) }) { Text(stringResource(R.string.queue_add)) }
                })
            }
        }
    }
}
