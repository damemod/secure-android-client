package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.Subscriptions
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Subscription

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubscriptionsScreen(state: AppState, vm: AppViewModel) {
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf("all") }
    var pendingBinding by remember { mutableStateOf<Pair<Subscription, InstalledPlugin>?>(null) }
    pendingBinding?.let { (subscription, candidate) ->
        AlertDialog(
            onDismissRequest = { pendingBinding = null },
            title = { Text(stringResource(R.string.subscription_rebind_title)) },
            text = {
                Text(stringResource(R.string.subscription_rebind_message,
                    candidate.manifest.name, candidate.manifest.site?.domains.orEmpty().joinToString(", ")))
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingBinding = null
                    vm.rebindSubscription(subscription, candidate)
                }) { Text(stringResource(R.string.subscription_rebind_confirm)) }
            },
            dismissButton = { TextButton(onClick = { pendingBinding = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val sourceNames = remember(state.plugins) { state.plugins.associate { it.manifest.id to it.manifest.name } }
    val filtered = remember(state.settings.subscriptions, sourceNames, query, kind) {
        Subscriptions.filter(state.settings.subscriptions, sourceNames, query, kind)
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(stringResource(R.string.subscriptions_hint), style = MaterialTheme.typography.bodyMedium)
        }
        if (state.settings.subscriptions.isNotEmpty()) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(128) },
                    label = { Text(stringResource(R.string.subscriptions_filter)) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = if (query.isNotEmpty()) {
                        { IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.clear_search))
                        } }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "all" to R.string.subscriptions_all,
                        "tag" to R.string.metadata_tag_label,
                        "author" to R.string.metadata_author_label,
                    ).forEach { (value, label) ->
                        FilterChip(selected = kind == value, onClick = { kind = value },
                            label = { Text(stringResource(label)) })
                    }
                }
            }
        }
        if (state.settings.subscriptions.isEmpty()) {
            item { Text(stringResource(R.string.subscriptions_empty)) }
        } else if (filtered.isEmpty()) {
            item { Text(stringResource(R.string.subscriptions_no_matches)) }
        }
        items(filtered) { item ->
            val sourceName = sourceNames[item.sourceId] ?: item.sourceId
            val available = Subscriptions.source(item, state.plugins) != null
            val candidate = Subscriptions.candidate(item, state.plugins)
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        stringResource(
                            if (item.kind == "author") R.string.subscription_author else R.string.subscription_tag,
                            sourceName,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!available) Text(stringResource(R.string.subscription_source_unavailable), style = MaterialTheme.typography.bodySmall)
                    if (!available && candidate != null) Text(stringResource(R.string.subscription_rebind_required), style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { vm.openSubscription(item) }, enabled = available) {
                            Text(stringResource(R.string.metadata_search))
                        }
                        if (!available && candidate != null) {
                            TextButton(onClick = { pendingBinding = item to candidate }) {
                                Text(stringResource(R.string.subscription_rebind_title))
                            }
                        }
                        TextButton(onClick = { vm.removeSubscription(item) }) {
                            Text(stringResource(R.string.subscription_remove))
                        }
                    }
                }
            }
        }
    }
}
