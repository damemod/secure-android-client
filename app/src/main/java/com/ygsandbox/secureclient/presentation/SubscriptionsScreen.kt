package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.Subscriptions

@Composable
internal fun SubscriptionsScreen(state: AppState, vm: AppViewModel) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(stringResource(R.string.subscriptions_hint), style = MaterialTheme.typography.bodyMedium)
        }
        if (state.settings.subscriptions.isEmpty()) {
            item { Text(stringResource(R.string.subscriptions_empty)) }
        }
        items(state.settings.subscriptions) { item ->
            val plugin = state.plugins.firstOrNull { it.manifest.id == item.sourceId }
            val available = Subscriptions.source(item, state.plugins) != null
            Column(Modifier.fillMaxWidth()) {
                Text(item.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(
                        if (item.kind == "author") R.string.subscription_author else R.string.subscription_tag,
                        plugin?.manifest?.name ?: item.sourceId,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!available) Text(stringResource(R.string.subscription_source_unavailable), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.openSubscription(item) }, enabled = available) {
                        Text(stringResource(R.string.metadata_search))
                    }
                    TextButton(onClick = { vm.removeSubscription(item) }) {
                        Text(stringResource(R.string.subscription_remove))
                    }
                }
            }
        }
    }
}
