package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card as ContentCard
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PresentationSpec
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.presentation.theme.AppTheme
import java.io.File

@Composable
internal fun ContentPalette(palette: String?, settings: Settings, content: @Composable () -> Unit) {
    if (palette == null || settings.eyeComfort) content()
    else AppTheme(settings.themeMode, palette, content = content)
}

@Composable
internal fun VisualChoice(plugin: InstalledPlugin, state: AppState, vm: AppViewModel) {
    var preview by remember(plugin.installationId, plugin.checksum, state.pluginRevision, state.activePluginId, state.temporary) { mutableStateOf(false) }
    val source = state.activePlugin?.takeIf { it.domainConfirmed && it.bindingIdentity() != null }
    TextButton(enabled = !state.temporary && plugin.bindingIdentity() != null, onClick = { preview = true }) {
        Text(stringResource(R.string.pack_configure))
    }
    if (!preview) return
    var global by remember { mutableStateOf(source == null) }
    val target = if (global) null else source
    val saved = state.settings.packBindings.firstOrNull {
        it.source == target?.bindingIdentity() && it.pack == plugin.bindingIdentity() && it.kind == plugin.manifest.kind
    }
    var option by remember(global, saved) { mutableStateOf(saved?.option.orEmpty().takeUnless { it == BLOCK_INHERITED_PACK }.orEmpty()) }
    AlertDialog(onDismissRequest = { preview = false }, title = { Text(plugin.manifest.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.pack_scope))
                FilterChip(selected = global, onClick = { global = true }, label = { Text(stringResource(R.string.pack_global)) })
                if (source != null) FilterChip(selected = !global, onClick = { global = false },
                    label = { Text(source.manifest.name) })
                Text(stringResource(when {
                    saved?.option == BLOCK_INHERITED_PACK -> R.string.pack_blocked_here
                    saved != null -> R.string.pack_configured
                    else -> R.string.pack_unconfigured
                }))
                val options = plugin.packOptions()
                if (options.isNotEmpty()) {
                    Text(stringResource(when {
                        plugin.manifest.theme != null -> R.string.color_palette
                        plugin.manifest.presentation != null -> R.string.pack_layout
                        else -> R.string.pack_rule
                    }))
                    for (value in listOf("") + options) FilterChip(selected = option == value,
                        onClick = { option = value }, label = { Text(if (value.isEmpty()) stringResource(R.string.pack_default) else value) })
                }
                val descriptor = plugin.manifest.presentation
                var page by remember { mutableStateOf("home") }
                if (!descriptor?.pageLayouts.isNullOrEmpty()) Row {
                    listOf("home" to R.string.nav_home, "search" to R.string.nav_search).forEach { (key,label) ->
                        FilterChip(selected = page == key, onClick = { page = key }, label = { Text(stringResource(label)) })
                    }
                }
                if (plugin.visualPackage()) {
                    val layout = descriptor?.onPage(page)?.let { if (option.isEmpty()) it else it.copy(layout = option) }
                    ContentPalette(plugin.manifest.theme?.let { option.ifEmpty { it.palette } }, state.settings) {
                        PresetCard(ContentCard(title = stringResource(R.string.pack_sample), duration = "12:34"),
                            layout ?: PresentationSpec("list","dialog"), {}, {}, false, null, preview = true)
                    }
                } else plugin.manifest.feature?.let { feature ->
                    Text(feature.label)
                    Text(feature.config.entries.joinToString("\n") { (key, value) -> "$key: $value" })
                }
                if (target != null && saved?.option != BLOCK_INHERITED_PACK) TextButton(onClick = {
                    preview = false
                    vm.configurePack(plugin, target, BLOCK_INHERITED_PACK, false)
                }) { Text(stringResource(R.string.pack_disable_here)) }
                if (saved != null) TextButton(onClick = {
                    preview = false
                    vm.configurePack(plugin, target, "", true)
                }) { Text(stringResource(R.string.pack_reset)) }
            }
        },
        confirmButton = { TextButton(onClick = {
            preview = false
            vm.configurePack(plugin, target, option, false)
        }) { Text(stringResource(R.string.pack_apply)) } },
        dismissButton = { TextButton(onClick = { preview = false }) { Text(stringResource(R.string.cancel)) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetCard(card: ContentCard, layout: PresentationSpec, open: () -> Unit, favorite: () -> Unit,
                        saved: Boolean, thumb: File?, preview: Boolean = false, compact: Boolean = false) {
    var info by remember(card.id, layout) { mutableStateOf(false) }
    val metadata = listOf(card.author, card.duration, card.badges.joinToString(" · ")).filter { it.isNotBlank() }.joinToString("\n")
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 12.dp)) {
            if (layout.layout == "grid" && thumb != null) {
                coil3.compose.AsyncImage(thumb, null, Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (layout.layout != "grid" && thumb != null) {
                    coil3.compose.AsyncImage(thumb, null, Modifier.width(64.dp).aspectRatio(16f / 9f),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                }
                Text(card.title, Modifier.weight(if (layout.layout == "table") 2f else 1f),
                    style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (layout.layout == "table") Text(card.duration, Modifier.weight(1f))
            }
            Row {
                TextButton(enabled = !preview, onClick = open) { Text(stringResource(R.string.nav_details)) }
                IconButton(enabled = !preview, onClick = favorite) {
                    Icon(if (saved) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        stringResource(if (saved) R.string.remove_favorite else R.string.add_favorite))
                }
                if (metadata.isNotBlank()) Box {
                    IconButton(enabled = !preview, onClick = { info = true }) { Icon(Icons.Filled.Info, stringResource(R.string.pack_metadata)) }
                    if (layout.metadata == "menu") DropdownMenu(expanded = info,onDismissRequest = { info = false }) {
                        Text(metadata,Modifier.widthIn(max = 280.dp).padding(16.dp))
                    }
                }
            }
        }
    }
    if (!info || layout.metadata == "menu") return
    if (layout.metadata == "sheet") ModalBottomSheet(onDismissRequest = { info = false }) {
        Text(metadata,Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp))
    } else AlertDialog(onDismissRequest = { info = false },title = { Text(stringResource(R.string.pack_metadata)) },
        text = { Text(metadata) },confirmButton = { TextButton(onClick = { info = false }) { Text(stringResource(R.string.browse_filters_done)) } })
}
