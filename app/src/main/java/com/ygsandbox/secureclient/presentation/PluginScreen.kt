package com.ygsandbox.secureclient.presentation

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.presentation.components.TactileButton
import com.ygsandbox.secureclient.presentation.components.TactileTonalButton

private enum class PluginFilter(val label: Int, val kind: PluginKind?) {
    All(R.string.plugin_filter_all, null),
    Site(R.string.plugin_filter_sites, PluginKind.Site),
    Feature(R.string.plugin_filter_features, PluginKind.Feature),
    Presentation(R.string.pack_layout, PluginKind.Presentation),
    Theme(R.string.pack_theme, PluginKind.Theme),
}

@Composable
fun PluginScreen(state: AppState, vm: AppViewModel) {
    val recoveryAvailable by vm.sourceRegistry.canRecover.collectAsStateWithLifecycle()
    val recoveryWarning by vm.sourceRegistry.recoveryWriteWarning.collectAsStateWithLifecycle()
    val migrationPending by vm.sourceRegistry.identityWritePending.collectAsStateWithLifecycle()
    var editorOpen by remember { mutableStateOf(state.pluginImportText.isNotBlank()) }
    var removal by remember { mutableStateOf<InstalledPlugin?>(null) }
    var consent by remember { mutableStateOf<InstalledPlugin?>(null) }
    val appContext = LocalContext.current
    var externalPage by remember { mutableStateOf<InstalledPlugin?>(null) }
    var handoffFailed by remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(PluginFilter.All) }
    val visiblePlugins = remember(state.pluginRevision, state.plugins, filter) {
        filter.kind?.let { kind -> state.plugins.filter { it.manifest.kind == kind } } ?: state.plugins
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (recoveryWarning) item { Text(stringResource(R.string.registry_recovery_readback_warning)) }
        migrationPending?.let { summary -> item { RegistryIdentityMigrationNotice(vm.sourceRegistry, summary) } }
        if (recoveryAvailable) item { RegistryRecoveryPanel(vm.sourceRegistry) }
        item {
            Text(
                stringResource(R.string.declarative_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Column(Modifier.padding(16.dp)) {
                    TactileButton(onClick = vm::pickPluginFile, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.choose_file))
                    }
                    TextButton(onClick = { editorOpen = !editorOpen }) {
                        Text(stringResource(if (editorOpen) R.string.import_hide_editor else R.string.import_paste_option))
                    }
                    if (editorOpen) {
                        OutlinedTextField(
                            value = state.pluginImportText,
                            onValueChange = vm::onPluginImportTextChanged,
                            label = { Text(stringResource(R.string.paste_manifest)) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 112.dp),
                            shape = RoundedCornerShape(12.dp),
                            minLines = 3,
                            maxLines = 6,
                        )
                        Spacer(Modifier.height(8.dp))
                        TactileTonalButton(
                            onClick = vm::importPluginFromText,
                            enabled = state.pluginImportText.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.import_source)) }
                    }
                }
            }
        }
        item {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PluginFilter.entries.forEach { option ->
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text(stringResource(option.label)) },
                    )
                }
            }
        }
        if (visiblePlugins.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.plugin_filter_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(visiblePlugins, key = { it.manifest.id }) { plugin ->
            val isFeature = plugin.manifest.kind == PluginKind.Feature
            val visual = plugin.visualPackage()
            val siteDomains = plugin.manifest.site?.domains.orEmpty()
            val mediaHosts = plugin.manifest.site?.mediaHosts.orEmpty()
            val selected = state.activePluginId == plugin.manifest.id
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected && !isFeature && !visual) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                ),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        plugin.manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (selected && !isFeature && !visual) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        plugin.manifest.id,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (isFeature) stringResource(R.string.feature_label, plugin.manifest.feature?.label.orEmpty())
                        else if (visual) stringResource(if (plugin.manifest.theme != null) R.string.pack_theme else R.string.pack_layout)
                        else stringResource(R.string.source_kind),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    if (visual) {
                        val enabledLabel = stringResource(R.string.enabled)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(enabledLabel, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                            Switch(checked = plugin.bindingIdentity() !in state.settings.pausedVisualPacks,
                                enabled = !state.temporary && plugin.bindingIdentity() != null,
                                onCheckedChange = { vm.pauseVisualPack(plugin, !it) },
                                modifier = Modifier.semantics { contentDescription = enabledLabel })
                        }
                        VisualChoice(plugin, state, vm)
                    } else if (isFeature) {
                        // Feature plugins have no domains; they are toggled on/off
                        // and applied on top of whatever cards the site source shows.
                        if (plugin.manifest.feature?.extensionPoint in setOf("sort", "filter", "duration_range")) {
                            Text(
                                stringResource(R.string.feature_local_scope),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        if (plugin.manifest.feature?.extensionPoint == "home_shortcut") {
                            Text(stringResource(R.string.home_shortcut_scope),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 6.dp))
                            Text(stringResource(R.string.home_shortcut_query, plugin.manifest.feature?.config?.get("query").orEmpty()),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (plugin.enabled && plugin.manifest.feature?.mount != null) {
                            VisualChoice(plugin, state, vm)
                        }
                        val enabledLabel = stringResource(R.string.enabled)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(enabledLabel, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                            Switch(
                                checked = plugin.enabled,
                                onCheckedChange = { vm.toggleFeature(plugin) },
                                modifier = Modifier.semantics { contentDescription = enabledLabel },
                            )
                        }
                    } else {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.sites, siteDomains.joinToString(", ").ifBlank { stringResource(R.string.common_none) }),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            stringResource(R.string.media, mediaHosts.joinToString(", ").ifBlank { stringResource(R.string.common_none) }),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Spacer(Modifier.height(12.dp))
                        if (!plugin.domainConfirmed) {
                            TactileTonalButton(
                                onClick = { consent = plugin },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.confirm_domains, siteDomains.size + mediaHosts.size))
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selected,
                                    onClick = { vm.onPluginSelected(plugin.manifest.id) },
                                )
                                Text(stringResource(R.string.use_source), style = MaterialTheme.typography.labelLarge)
                            }
                            if (ExternalSourcePage.destination(plugin, state.plugins, state.temporary) != null) {
                                TextButton(onClick = { externalPage = plugin }) {
                                    Text(stringResource(R.string.source_open_externally))
                                }
                            }
                        }
                    }
                    TextButton(
                        onClick = { removal = plugin },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(
                            stringResource(if (isFeature || visual) R.string.remove_feature else R.string.remove_source),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
    externalPage?.let { candidate ->
        val destination = ExternalSourcePage.destination(candidate, state.plugins, state.temporary)
        if (destination != null) AlertDialog(
            onDismissRequest = { externalPage = null },
            title = { Text(stringResource(R.string.source_open_externally)) },
            text = { Text(stringResource(R.string.source_open_externally_confirm, destination)) },
            confirmButton = {
                TextButton(onClick = {
                    externalPage = null
                    val current = ExternalSourcePage.destination(
                        candidate, vm.sourceRegistry.snapshots.value?.plugins, vm.state.value.temporary,
                    )
                    if (current == destination) {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(destination))
                            .addCategory(Intent.CATEGORY_BROWSABLE)
                        try {
                            appContext.startActivity(Intent.createChooser(intent, null))
                        } catch (_: ActivityNotFoundException) {
                            handoffFailed = true
                        } catch (_: SecurityException) {
                            handoffFailed = true
                        }
                    }
                }) { Text(stringResource(R.string.source_open_externally)) }
            },
            dismissButton = { TextButton(onClick = { externalPage = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (handoffFailed) AlertDialog(
        onDismissRequest = { handoffFailed = false },
        text = { Text(stringResource(R.string.source_external_unavailable)) },
        confirmButton = { TextButton(onClick = { handoffFailed = false }) { Text(stringResource(R.string.back)) } },
    )
    consent?.let { candidate ->
        AlertDialog(
            onDismissRequest = { consent = null },
            title = { Text(stringResource(R.string.source_review_access)) },
            text = {
                Column(
                    Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(candidate.manifest.name, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.source_access_explanation))
                    val site = candidate.manifest.site
                    val none = stringResource(R.string.common_none)
                    Text(stringResource(R.string.sites, site?.domains.orEmpty().joinToString(", ").ifBlank { none }))
                    Text(stringResource(R.string.media, site?.mediaHosts.orEmpty().joinToString(", ").ifBlank { none }))
                }
            },
            confirmButton = {
                FilledTonalButton(onClick = {
                    consent = null
                    vm.confirmPluginDomain(candidate)
                }) { Text(stringResource(R.string.source_allow_access)) }
            },
            dismissButton = { TextButton(onClick = { consent = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    removal?.let { candidate ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.source_remove_confirm_title)) },
            text = { Text(stringResource(R.string.source_remove_confirm_body, candidate.manifest.name)) },
            confirmButton = {
                TextButton(onClick = { removal = null; vm.removePlugin(candidate) }) {
                    Text(stringResource(R.string.offline_remove_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { removal = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    state.pendingReimport?.let { pending ->
        val originalIsCurrent = pending.isCurrent(state.plugins)
        AlertDialog(
            onDismissRequest = vm::dismissReimport,
            title = { Text(stringResource(R.string.replace_title)) },
            text = {
                val previous = pending.original.manifest
                val next = pending.candidate.manifest
                Column(
                    Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.replace_body, next.id))
                    if (!originalIsCurrent) Text(stringResource(R.string.msg_plugin_instance_changed))
                    Text(stringResource(R.string.replace_version_change, previous.version, next.version))
                    PluginHostChanges(
                        stringResource(R.string.replace_browsing_hosts),
                        previous.site?.domains.orEmpty(),
                        next.site?.domains.orEmpty(),
                    )
                    val oldDefault = previous.site?.domains?.firstOrNull()
                    val newDefault = next.site?.domains?.firstOrNull()
                    if (oldDefault != newDefault) {
                        Text(stringResource(R.string.replace_default_host_change, oldDefault ?: "—", newDefault ?: "—"))
                    }
                    PluginHostChanges(
                        stringResource(R.string.replace_media_hosts),
                        previous.site?.mediaHosts.orEmpty(),
                        next.site?.mediaHosts.orEmpty(),
                    )
                    if (previous.feature != next.feature) {
                        Text(stringResource(
                            R.string.replace_feature_change,
                            previous.feature?.extensionPoint ?: "—",
                            next.feature?.extensionPoint ?: "—",
                        ))
                        val oldConfig = previous.feature?.config.orEmpty()
                        val newConfig = next.feature?.config.orEmpty()
                        (oldConfig.keys + newConfig.keys).sorted().forEach { key ->
                            if (oldConfig[key] != newConfig[key]) {
                                Text(stringResource(R.string.replace_feature_config_change, key, oldConfig[key] ?: "—", newConfig[key] ?: "—"))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = originalIsCurrent, onClick = { vm.confirmReimport(pending) }) { Text(stringResource(R.string.replace)) }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissReimport) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun PluginHostChanges(label: String, previous: List<String>, next: List<String>) {
    val old = previous.toSet()
    val new = next.toSet()
    val added = (new - old).sorted()
    val removed = (old - new).sorted()
    if (added.isNotEmpty()) {
        Text(stringResource(R.string.replace_hosts_added, label, added.joinToString(", ")))
    }
    if (removed.isNotEmpty()) {
        Text(stringResource(R.string.replace_hosts_removed, label, removed.joinToString(", ")))
    }
}
