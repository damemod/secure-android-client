package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.presentation.components.VideoCard
import java.io.File

@Composable
private fun thumbnailFile(relative: String?): File? {
    if (relative.isNullOrBlank()) return null
    val root = LocalContext.current.filesDir
    // canonicalPath touches the filesystem; remember both around recomposition
    // so scrolling does not re-resolve every card on every frame.
    val canonicalRoot = remember(root) { root.canonicalPath }
    val file = remember(relative, root) { File(root, relative.orEmpty()) }
    val canonical = remember(file) { runCatching { file.canonicalPath }.getOrNull() }
    return if (canonical != null && canonical.startsWith(canonicalRoot + File.separator)) file else null
}

@Composable
private fun CardList(
    state: AppState,
    cards: List<Card>,
    favoriteIds: Set<String>,
    vm: AppViewModel,
    showPager: Boolean = true,
) {
    when {
        state.isLoading -> CircularProgressIndicator(Modifier.padding(16.dp))
        cards.isEmpty() -> {
            // Keep navigation controls reachable even on an empty page; the
            // hint itself is a button that opens the plugin setup screen.
            Column(Modifier.padding(16.dp)) {
                Text("No items. Add a source to begin.")
                Spacer(Modifier.height(8.dp))
                Button(onClick = { vm.onTab(Tab.Plugins) }) { Text("Add source") }
                if (showPager) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = vm::previousPage, enabled = state.page > 1) { Text("Prev") }
                        Spacer(Modifier.weight(1f))
                        Text("Page ${state.page}")
                        Spacer(Modifier.weight(1f))
                        Button(onClick = vm::nextPage) { Text("Next") }
                    }
                }
            }
        }
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(cards, key = { it.id }) { card ->
                VideoCard(
                    card = card,
                    isFavorite = card.id in favoriteIds,
                    thumbFile = thumbnailFile(state.thumbnails[card.id]),
                    onOpen = { vm.openDetail(card.id) },
                    onFavorite = { vm.onFavorite(card.id) },
                )
            }
            if (showPager) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = vm::previousPage, enabled = state.page > 1) { Text("Prev") }
                        Spacer(Modifier.weight(1f))
                        Text("Page ${state.page}")
                        Spacer(Modifier.weight(1f))
                        Button(onClick = vm::nextPage) { Text("Next") }
                    }
                }
            }
        }
    }
}

@Composable
fun ListingScreen(state: AppState, vm: AppViewModel) {
    val favoriteIds = state.favorites.map { it.id }.toSet()
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        if (state.tab == Tab.Search) {
            var text by remember { mutableStateOf(state.query) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Search") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { vm.submitSearch(text) }) { Text("Go") }
            }
        }
        if (state.plugins.isNotEmpty()) {
            Text(
                "Source: ${state.activePluginId.ifBlank { "none" }}",
                style = MaterialTheme.typography.labelSmall,
            )
        }
        CardList(state, state.cards, favoriteIds, vm)
    }
}

@Composable
fun FavoriteScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Text("Favorites", style = MaterialTheme.typography.titleMedium)
        CardList(state, state.favorites, state.favorites.map { it.id }.toSet(), vm, showPager = false)
    }
}

@Composable
fun HistoryScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Text("History", style = MaterialTheme.typography.titleMedium)
        CardList(state, state.history, state.favorites.map { it.id }.toSet(), vm, showPager = false)
    }
}

@Composable
fun DownloadScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Text("Offline library", style = MaterialTheme.typography.titleMedium)
        if (state.downloads.isEmpty()) {
            Text(
                "No offline items yet. Use Download on a source to save it here.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        } else {
            LazyColumn {
                items(state.downloads, key = { it.title }) { record ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(record.title, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "${record.quality}p · ${formatBytes(record.total)}",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        IconButton(onClick = { vm.playDownloaded(record.title) }) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "Play offline")
                        }
                        IconButton(onClick = { vm.removeDownload(record.title) }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Remove offline item")
                        }
                    }
                }
            }
        }
    }
}

private fun formatBytes(total: Long): String = when {
    total <= 0 -> "unknown size"
    total < 1024 -> "$total B"
    total < 1024 * 1024 -> "${total / 1024} KB"
    else -> "${total / (1024 * 1024)} MB"
}

@Composable
fun DetailScreen(
    detail: Detail,
    isFavorite: Boolean,
    isWatched: Boolean,
    onFavorite: () -> Unit,
    onWatched: (Boolean) -> Unit,
    onPlay: (String, String) -> Unit,
    onDownload: (String, String, Int) -> Unit,
    onOpenRelated: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize().padding(8.dp)) {
        item {
            Text(detail.title, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            if (detail.description.isNotBlank()) {
                Text(detail.description, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
            }
            if (detail.tags.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    detail.tags.forEach { tag ->
                        AssistChip(onClick = {}, label = { Text(tag) })
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onFavorite) {
                    Text(if (isFavorite) "Unsave" else "Save")
                }
                Spacer(Modifier.padding(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = isWatched, onCheckedChange = onWatched)
                    Text("Watched")
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Sources", style = MaterialTheme.typography.titleSmall)
        }
        items(detail.sources, key = { it.url }) { source ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { onPlay(source.url, detail.title) },
                    modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                ) {
                    Text("${source.label} · ${source.quality}p")
                }
                IconButton(onClick = { onDownload(source.url, detail.title, source.quality) }) {
                    Icon(Icons.Filled.Download, contentDescription = "Download")
                }
            }
        }
        item {
            Spacer(Modifier.height(12.dp))
            Text("Related", style = MaterialTheme.typography.titleSmall)
        }
        items(detail.related, key = { it.id }) { card ->
            ListItem(
                headlineContent = { Text(card.title) },
                modifier = Modifier.clickable { onOpenRelated(card.id) },
            )
        }
    }
}

@Composable
fun PluginScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Text("Plugins (declarative JSON only)", style = MaterialTheme.typography.titleMedium)
        var text by remember { mutableStateOf(state.pluginImportText) }
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                vm.onPluginImportTextChanged(it)
            },
            label = { Text("Paste plugin manifest") },
            modifier = Modifier.fillMaxWidth().height(120.dp),
        )
        Button(onClick = vm::importPluginFromText) { Text("Import") }
        Spacer(Modifier.height(8.dp))
        LazyColumn {
            items(state.plugins, key = { it.manifest.id }) { plugin ->
                Column(Modifier.fillMaxWidth().padding(8.dp)) {
                    Text("${plugin.manifest.name} (${plugin.manifest.id})")
                    val siteDomains = plugin.manifest.site?.domains.orEmpty()
                    val mediaHosts = plugin.manifest.site?.mediaHosts.orEmpty()
                    // Show every host the plugin can reach. Confirming grants
                    // access to both lists, so the user must see both up front.
                    Text("Sites: ${siteDomains.joinToString(", ").ifBlank { "none" }}", style = MaterialTheme.typography.labelSmall)
                    Text("Media: ${mediaHosts.joinToString(", ").ifBlank { "none" }}", style = MaterialTheme.typography.labelSmall)
                    if (!plugin.domainConfirmed) {
                        Button(onClick = { vm.confirmPluginDomain(plugin.manifest.id) }) {
                            Text("Confirm ${siteDomains.size + mediaHosts.size} domains")
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = state.activePluginId == plugin.manifest.id,
                                onClick = { vm.onPluginSelected(plugin.manifest.id) },
                            )
                            Text("Use this source")
                        }
                    }
                    Button(onClick = { vm.removePlugin(plugin.manifest.id) }) { Text("Remove") }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(state: AppState, vm: AppViewModel) {
    val s = state.settings
    LazyColumn(Modifier.fillMaxSize().padding(8.dp)) {
        item { Text("Appearance", style = MaterialTheme.typography.titleMedium) }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Theme", Modifier.weight(1f))
                listOf("system", "light", "dark").forEach { mode ->
                    val selected = s.themeMode == mode
                    Button(
                        onClick = { vm.onThemeModeChanged(mode) },
                        colors = if (selected) ButtonDefaults.buttonColors()
                            else ButtonDefaults.outlinedButtonColors(),
                        modifier = Modifier.padding(end = 4.dp),
                    ) { Text(mode) }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = s.eyeComfort, onCheckedChange = vm::onEyeComfortChanged)
                Text("Eye comfort (warm palette)")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = s.showImages, onCheckedChange = vm::onShowImagesChanged)
                Text("Show thumbnails (allowlisted, local)")
            }
        }
        item { Spacer(Modifier.height(8.dp)); Text("Playback & privacy", style = MaterialTheme.typography.titleMedium) }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = s.autoplay, onCheckedChange = vm::onAutoplayChanged)
                Text("Autoplay")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = s.hideWatched, onCheckedChange = vm::onHideWatchedChanged)
                Text("Hide watched")
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Quality", Modifier.weight(1f))
                listOf(480, 720, 1080).forEach { q ->
                    val selected = s.quality == q
                    Button(
                        onClick = { vm.onQualityChanged(q) },
                        colors = if (selected) ButtonDefaults.buttonColors()
                            else ButtonDefaults.outlinedButtonColors(),
                        modifier = Modifier.padding(end = 4.dp),
                    ) { Text("$q") }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)); Text("Connection", style = MaterialTheme.typography.titleMedium) }
        item {
            Text("Mode", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                listOf("direct", "relay", "auto").forEach { mode ->
                    Button(
                        onClick = { vm.onConnectionModeChanged(mode) },
                        colors = if (s.connectionMode == mode) ButtonDefaults.buttonColors()
                            else ButtonDefaults.outlinedButtonColors(),
                        modifier = Modifier.padding(end = 4.dp),
                    ) { Text(mode) }
                }
            }
            Text(
                "auto: try direct, then relay. Confirm domains still blocks every request.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        item {
            var bridge by remember { mutableStateOf(s.bridgeUrl) }
            OutlinedTextField(
                value = bridge,
                onValueChange = { bridge = it },
                label = { Text("Relay URL (optional)") },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { vm.onBridgeUrlChanged(bridge) }) { Text("Save relay") }
        }
    }
}
