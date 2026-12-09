package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Episode

@Composable
internal fun EpisodeRail(episodes: List<Episode>, currentId: String, loading: Boolean, onSelect: (String) -> Unit) {
    if (episodes.none { it.id != currentId }) return
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)) {
        Text(stringResource(R.string.episodes), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(episodes) { index, episode ->
                val isCurrent = episode.id == currentId
                Surface(
                    modifier = Modifier.widthIn(min = 132.dp, max = 180.dp).heightIn(min = 56.dp)
                        .semantics { selected = isCurrent }
                        .clickable(enabled = !isCurrent && !loading, role = Role.Button) { onSelect(episode.id) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (isCurrent) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text((index + 1).toString().padStart(2, '0'), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                        Text(episode.title, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EpisodePicker(
    episodes: List<Episode>,
    currentId: String,
    loading: Boolean,
    onSelect: (String) -> Unit,
    iconOnly: Boolean = false,
    onOpenChanged: (Boolean) -> Unit = {},
) {
    if (episodes.none { it.id != currentId }) return
    var open by remember(currentId) { mutableStateOf(false) }
    val label = stringResource(if (loading) R.string.episode_loading else R.string.episodes)
    if (iconOnly) {
        IconButton(enabled = !loading, onClick = { open = true }) {
            Icon(Icons.AutoMirrored.Filled.PlaylistPlay, contentDescription = label)
        }
    } else {
        FilledTonalButton(
            enabled = !loading,
            onClick = { open = true },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        ) { Text(label) }
    }
    if (open) {
        val notifyOpen by rememberUpdatedState(onOpenChanged)
        DisposableEffect(Unit) {
            notifyOpen(true)
            onDispose { notifyOpen(false) }
        }
        ModalBottomSheet(onDismissRequest = { open = false }) {
            Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                Text(
                    stringResource(R.string.episodes),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                    itemsIndexed(episodes) { index, episode ->
                        if (episode.group.isNotEmpty() && episodes.getOrNull(index - 1)?.group != episode.group) {
                            Text(episode.group, style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        }
                        val selected = episode.id == currentId
                        ListItem(
                            headlineContent = {
                                Text(episode.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            },
                            trailingContent = if (selected) {
                                { Icon(Icons.Filled.Check, stringResource(R.string.episode_current)) }
                            } else null,
                            modifier = Modifier.clickable(enabled = !selected && !loading, role = Role.Button) {
                                open = false
                                onSelect(episode.id)
                            },
                        )
                    }
                }
            }
        }
    }
}
