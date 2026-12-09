package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MetadataLookup
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import kotlinx.coroutines.Job

class MetadataWorksActions internal constructor(
    internal val sourceIdentity: PackIdentity,
    internal val originId: String,
    internal val canOpen: Boolean,
    internal val blocked: BlockedContent,
    internal val supports: (MetadataLookup) -> Boolean,
    internal val load: (MetadataLookup, WindowRequest, (List<Card>?) -> Unit) -> Job?,
    internal val open: (Card) -> Unit,
    internal val searchRelated: ((String) -> Boolean)? = null,
)

@Composable
internal fun MetadataWorks(lookup: MetadataLookup, actions: MetadataWorksActions, onBack: () -> Unit) {
    var rows by remember(actions.sourceIdentity, actions.originId, lookup) { mutableStateOf<List<Card>?>(null) }
    var loading by remember(actions.sourceIdentity, actions.originId, lookup) { mutableStateOf(true) }
    var attempt by remember(actions.sourceIdentity, actions.originId, lookup) { mutableIntStateOf(0) }
    val currentActions by rememberUpdatedState(actions)
    val requests = remember(actions.sourceIdentity, actions.originId, lookup) { WindowRequest() }
    DisposableEffect(actions.sourceIdentity, actions.originId, lookup, attempt) {
        val job = currentActions.load(lookup, requests) { result ->
            rows = result
            loading = false
        }
        if (job == null) loading = false
        onDispose { requests.invalidate(); job?.cancel() }
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.metadata_works_back)) }
            Text(lookup.value, style = MaterialTheme.typography.titleLarge)
        }
        val visible = rows?.filterNot { actions.blocked.matches(it.title, it.badges, it.author) }
        when {
            loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            visible == null -> {
                Text(stringResource(R.string.msg_search_failed))
                TextButton(onClick = { loading = true; attempt++ }) { Text(stringResource(R.string.detail_retry)) }
            }
            visible.isEmpty() -> Text(stringResource(R.string.home_no_results), Modifier.padding(vertical = 16.dp))
            else -> LazyColumn {
                items(visible) { card ->
                    val open = actions.open
                    RecommendationRow(card.title, card.author,
                        onClick = { open(card) }.takeIf { actions.canOpen && card.id != actions.originId })
                }
            }
        }
    }
}
