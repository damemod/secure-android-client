package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.presentation.components.TactileTonalButton
import com.ygsandbox.secureclient.presentation.theme.PALETTE_OPTIONS

internal enum class SettingsSection { Appearance, Blocking, Language, Downloads, Playback, Storage, Network, Sources }

internal val layoutDensities = listOf("compact", "cozy", "roomy")

internal fun densityLabel(density: String): Int = when (density) {
    "compact" -> R.string.density_compact
    "roomy" -> R.string.density_roomy
    else -> R.string.density_cozy
}

@Composable
internal fun settingsSectionTitle(section: SettingsSection): String = stringResource(when (section) {
    SettingsSection.Appearance -> R.string.appearance
    SettingsSection.Blocking -> R.string.content_blocking
    SettingsSection.Language -> R.string.language
    SettingsSection.Downloads -> R.string.settings_downloads
    SettingsSection.Playback -> R.string.playback_privacy
    SettingsSection.Storage -> R.string.settings_storage
    SettingsSection.Network -> R.string.connection
    SettingsSection.Sources -> R.string.settings_sources
})

@Composable
private fun SettingsGroup(
    title: String,
    summary: String,
    selected: Boolean,
    onToggle: () -> Unit,
    icon: ImageVector,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (selected) {
            Text(
                summary,
                modifier = Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            if (selected) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) { content() }
            } else {
                SettingsRow(title, summary, onClick = onToggle, icon = icon)
            }
        }
    }
}

@Composable
private fun SettingsRow(
    title: String,
    summary: String? = null,
    onClick: () -> Unit,
    icon: ImageVector? = null,
) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = if (icon != null) 76.dp else 60.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = if (icon != null) 16.dp else 0.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            Surface(
                modifier = Modifier.size(44.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                contentColor = MaterialTheme.colorScheme.primary,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (icon != null) FontWeight.SemiBold else FontWeight.Medium,
            )
            if (summary != null) {
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SwitchRow(checked: Boolean, label: String, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun <T> ChoiceRow(
    label: String,
    options: List<T>,
    selected: T,
    render: @Composable (T) -> String,
    allowReselect: Boolean = false,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    SettingsRow(label, render(selected), onClick = { open = true })
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(label) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { option ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .selectable(selected = option == selected, role = Role.RadioButton) {
                                    open = false
                                    if (option != selected || allowReselect) onSelect(option)
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == selected, onClick = null)
                            Text(render(option), modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
internal fun SettingsScreen(
    state: AppState,
    vm: AppViewModel,
    currentLanguage: String = "system",
    onLanguageChanged: (String) -> Unit = {},
    section: SettingsSection?,
    onSectionChanged: (SettingsSection?) -> Unit,
) {
    val s = state.settings
    var confirmLocalHttp by remember(s.relayHttpsOnly) { mutableStateOf(false) }
    if (confirmLocalHttp && s.relayHttpsOnly) {
        AlertDialog(
            onDismissRequest = { confirmLocalHttp = false },
            title = { Text(stringResource(R.string.relay_http_confirm_title)) },
            text = { Text(stringResource(R.string.relay_http_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLocalHttp = false
                    vm.onRelayHttpsOnlyChanged(false)
                }) { Text(stringResource(R.string.relay_http_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLocalHttp = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    var bridge by remember { mutableStateOf(s.bridgeUrl) }
    // The validated relay URL is owned by state; if it changes
    // externally (reimport, mode switch) keep the field in sync.
    var submitted by remember { mutableStateOf(s.bridgeUrl) }
    LaunchedEffect(s.bridgeUrl) {
        if (bridge == submitted) bridge = s.bridgeUrl
        submitted = s.bridgeUrl
    }
    var blockingOpen by remember { mutableStateOf(false) }
    if (blockingOpen) {
        BlockedContentDialog(
            s.blockedTerms, s.blockedTags, s.blockedAuthors,
            vm::addBlockedTerm, vm::removeBlockedTerm, vm::removeBlockedMetadata,
        ) { blockingOpen = false }
    }
    BackHandler(enabled = section != null) { onSectionChanged(null) }
    val overviewListState = rememberLazyListState()
    key(section) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = if (section == null) overviewListState else rememberLazyListState(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (section == null) item(key = "intro") {
                Text(
                    stringResource(R.string.settings_overview_hint),
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (section == null || section == SettingsSection.Appearance) item(key = SettingsSection.Appearance.name) {
                SettingsGroup(
                    stringResource(R.string.appearance),
                    stringResource(R.string.settings_appearance_summary),
                    section == SettingsSection.Appearance,
                    { onSectionChanged(SettingsSection.Appearance) },
                    icon = Icons.Outlined.Palette,
                ) {
                    ChoiceRow(stringResource(R.string.theme), listOf("system", "light", "dark"), s.themeMode, { stringResource(when(it){"light"->R.string.theme_light;"dark"->R.string.theme_dark;else->R.string.theme_system}) }) {
                        vm.onThemeModeChanged(it)
                    }
                    ChoiceRow(stringResource(R.string.color_palette), PALETTE_OPTIONS, s.palette, {
                        stringResource(paletteLabel(it))
                    }, onSelect = vm::onPaletteChanged)
                    SwitchRow(s.eyeComfort, stringResource(R.string.eye_comfort), vm::onEyeComfortChanged)
                    SwitchRow(s.showImages, stringResource(R.string.show_thumbnails), vm::onShowImagesChanged)
                    ChoiceRow(
                        stringResource(R.string.card_density),
                        layoutDensities,
                        state.layoutDensity,
                        { stringResource(densityLabel(it)) },
                    ) { vm.onLayoutDensityChanged(it) }
                    Text(stringResource(R.string.card_density_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (section == null || section == SettingsSection.Blocking) item(key = SettingsSection.Blocking.name) {
                SettingsGroup(
                    stringResource(R.string.content_blocking),
                    stringResource(R.string.settings_blocking_summary),
                    section == SettingsSection.Blocking,
                    { onSectionChanged(SettingsSection.Blocking) },
                    icon = Icons.Outlined.Block,
                ) {
                    Text(stringResource(R.string.content_blocking_hint), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { blockingOpen = true }) {
                        Text(stringResource(R.string.block_keywords_count, s.blockedTerms.size, BlockedContent.MAX_TERMS))
                    }
                }
            }
            if (section == null || section == SettingsSection.Language) item(key = SettingsSection.Language.name) {
                SettingsGroup(
                    stringResource(R.string.language),
                    stringResource(R.string.settings_language_summary),
                    section == SettingsSection.Language,
                    { onSectionChanged(SettingsSection.Language) },
                    icon = Icons.Outlined.Language,
                ) {
                    val languages = listOf("system" to R.string.language_system, "en" to R.string.language_en, "zh" to R.string.language_zh)
                    ChoiceRow(stringResource(R.string.language), languages.map { it.first }, currentLanguage, { code ->
                        stringResource(languages.first { it.first == code }.second)
                    }, onSelect = onLanguageChanged)
                }
            }
            if (section == null || section == SettingsSection.Downloads) item(key = SettingsSection.Downloads.name) {
                SettingsGroup(
                    stringResource(R.string.settings_downloads),
                    stringResource(R.string.settings_downloads_summary),
                    section == SettingsSection.Downloads,
                    { onSectionChanged(SettingsSection.Downloads) },
                    icon = Icons.Outlined.Download,
                ) {
                    SettingsRow(stringResource(R.string.offline_library), onClick = { vm.onTab(Tab.Downloads) })
                }
            }
            if (section == null || section == SettingsSection.Storage) item(key = SettingsSection.Storage.name) {
                SettingsGroup(
                    stringResource(R.string.settings_storage),
                    stringResource(R.string.settings_storage_summary),
                    section == SettingsSection.Storage,
                    { onSectionChanged(SettingsSection.Storage) },
                    icon = Icons.Outlined.Security,
                ) {
                    SwitchRow(state.temporary,stringResource(R.string.temporary_window),vm::setTemporarySession)
                    Text(stringResource(R.string.temporary_hint),style=MaterialTheme.typography.bodySmall)
                    SwitchRow(state.documentCacheEnabled, stringResource(R.string.cache_enabled), vm::onDocumentCacheChanged)
                    Text(
                        stringResource(R.string.cache_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    SwitchRow(
                        state.relayCacheShared,
                        stringResource(R.string.relay_cache_shared),
                        vm::onRelayCacheSharedChanged,
                    )
                    Text(
                        stringResource(R.string.relay_cache_shared_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    TactileTonalButton(
                        onClick = vm::onClearDocumentCache,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.cache_clear)) }
                }
            }
            if (section == null || section == SettingsSection.Playback) item(key = SettingsSection.Playback.name) {
                SettingsGroup(
                    stringResource(R.string.playback_privacy),
                    stringResource(R.string.settings_playback_summary),
                    section == SettingsSection.Playback,
                    { onSectionChanged(SettingsSection.Playback) },
                    icon = Icons.Outlined.PlayCircle,
                ) {
                    SwitchRow(s.autoplay, stringResource(R.string.autoplay), vm::onAutoplayChanged)
                    SwitchRow(s.hideWatched, stringResource(R.string.hide_watched), vm::onHideWatchedChanged)
                    ChoiceRow(stringResource(R.string.preferred_quality), listOf(480, 720, 1080), s.quality, { "${it}p" }) {
                        vm.onQualityChanged(it)
                    }
                }
            }
            if (section == null || section == SettingsSection.Network) item(key = SettingsSection.Network.name) {
                SettingsGroup(
                    stringResource(R.string.connection),
                    stringResource(R.string.settings_network_summary),
                    section == SettingsSection.Network,
                    { onSectionChanged(SettingsSection.Network) },
                    icon = Icons.Outlined.Wifi,
                ) {
                    ChoiceRow(stringResource(R.string.mode), listOf("direct", "relay", "auto"), s.connectionMode, { stringResource(when(it){"direct"->R.string.mode_direct;"relay"->R.string.mode_relay;else->R.string.mode_auto}) }, allowReselect = true) {
                        vm.onConnectionModeChanged(it)
                    }
                    Text(
                        stringResource(R.string.auto_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    SwitchRow(s.relayHttpsOnly, stringResource(R.string.relay_https_only)) { enabled ->
                        if (enabled) vm.onRelayHttpsOnlyChanged(true) else confirmLocalHttp = true
                    }
                    if (s.relayHttpsOnly && s.bridgeUrl.startsWith("http:", ignoreCase = true)) {
                        Text(
                            stringResource(R.string.msg_relay_requires_https),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    OutlinedTextField(
                        value = bridge,
                        onValueChange = { bridge = it },
                        label = { Text(stringResource(R.string.relay_url)) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.relay_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Presets are limited to relays whose published terms do not restrict
                    // the content this client fetches. Others remain available by manual entry.
                    val relayPresets = listOf(
                        stringResource(R.string.open_relay) to "https://api.allorigins.win/raw?url=",
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        relayPresets.forEach { (label, url) ->
                            FilterChip(
                                selected = bridge == url,
                                onClick = { bridge = url },
                                label = { Text(label) },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TactileTonalButton(
                        onClick = { submitted = bridge; vm.onBridgeUrlChanged(bridge) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.save_relay)) }
                }
            }
            if (section == null || section == SettingsSection.Sources) item(key = SettingsSection.Sources.name) {
                SettingsGroup(
                    stringResource(R.string.settings_sources),
                    stringResource(R.string.settings_sources_summary),
                    section == SettingsSection.Sources,
                    { onSectionChanged(SettingsSection.Sources) },
                    icon = Icons.Outlined.Extension,
                ) {
                    SettingsRow(stringResource(R.string.nav_sources), onClick = { vm.onTab(Tab.Plugins) })
                    SettingsRow(stringResource(R.string.nav_subscriptions), onClick = { vm.onTab(Tab.Subscriptions) })
                }
            }
        }
    }
}

private fun paletteLabel(palette: String): Int = when (palette) {
    "indigo" -> R.string.palette_indigo
    "ocean" -> R.string.palette_ocean
    "forest" -> R.string.palette_forest
    "rose" -> R.string.palette_rose
    "amber" -> R.string.palette_amber
    "slate" -> R.string.palette_slate
    else -> R.string.palette_dynamic
}
