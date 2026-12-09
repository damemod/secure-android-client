package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryPreview
import com.ygsandbox.secureclient.domain.model.FavoriteRecoveryScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MarkKind
import com.ygsandbox.secureclient.domain.model.FavoriteResolution
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.DownloadIdentity
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.presentation.components.TactileIconButton

/** Empty scope means all local records, including records with no recorded source. */
@Composable
private fun libraryScope(activeId: String): Pair<String, () -> Unit> {
    var currentOnly by rememberSaveable(activeId) { mutableStateOf(activeId.isNotEmpty()) }
    if (activeId.isEmpty()) return "" to {}
    FilterChip(selected = currentOnly, onClick = { currentOnly = !currentOnly },
        label = { Text(stringResource(if (currentOnly) R.string.library_current_source else R.string.library_all_sources)) },
        modifier = Modifier.padding(horizontal = 16.dp))
    return (if (currentOnly) activeId else "") to { currentOnly = false }
}

private fun AppState.hasBrowsableSource() = plugins.any {
    it.enabled && it.domainConfirmed && it.manifest.kind == com.ygsandbox.secureclient.domain.model.PluginKind.Site
}

@Composable
private fun LibraryReadError(store: LibraryStore, vm: AppViewModel) {
    val label = when (store) {
        LibraryStore.Favorites -> R.string.nav_saved
        LibraryStore.Watched -> R.string.library_watched_marks
        LibraryStore.Status -> R.string.library_collection_status
        LibraryStore.History -> R.string.nav_history
        LibraryStore.Downloads -> R.string.offline_library
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.library_read_error, stringResource(label)), Modifier.weight(1f))
        TextButton(onClick = { vm.retryLibrary(store) }) { Text(stringResource(R.string.library_read_retry)) }
    }
}

@Composable
fun FavoriteScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        for (store in listOf(LibraryStore.Favorites, LibraryStore.Watched, LibraryStore.Status)) {
            if (store in state.unavailableLibraries) LibraryReadError(store, vm)
        }
        // Status filter mirrors a collection tracker: all / watching / planned /
        // finished / shelved. These are local-only labels on saved cards.
        androidx.compose.foundation.lazy.LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        ) {
            items(FavoriteStatuses.options, key = { it.id }) { option ->
                FilterChip(
                    selected = state.selectedStatus == option.id,
                    onClick = { vm.onStatusFilterSelected(option.id) },
                    label = { Text(stringResource(option.label)) },
                )
            }
        }
        val (scope, clearScope) = libraryScope(state.activePluginId)
        val missing = remember(state.favoriteIds, state.favorites) {
            state.favoriteIds - state.favorites.map { MediaIdentity.favoriteKey(it) }.toSet()
        }
        for (kind in MarkKind.entries) {
            val unresolved = if (kind == MarkKind.Watched) state.unresolvedWatched else state.unresolvedStatuses
            if (unresolved.isNotEmpty()) {
                val title = stringResource(if (kind == MarkKind.Watched) R.string.unresolved_watched else R.string.unresolved_statuses, unresolved.size)
                var manage by rememberSaveable(kind) { mutableStateOf(false) }
                TextButton(onClick = { manage = true }) { Text(title) }
                if (manage) AlertDialog(
                    onDismissRequest = { manage = false }, title = { Text(title) },
                    text = { LazyColumn {
                        item { Text(stringResource(R.string.legacy_mark_explanation)) }
                        items(unresolved.keys.toList(), key = { it }) { key ->
                            Column {
                                Text(key)
                                if (kind == MarkKind.Status) Text(unresolved[key].orEmpty())
                                TextButton(onClick = { vm.resolveMark(kind,key,FavoriteResolution.UseSource) }) { Text(stringResource(R.string.legacy_favorite_scoped)) }
                                TextButton(onClick = { vm.resolveMark(kind,key,FavoriteResolution.UseUnbound) }) { Text(stringResource(R.string.legacy_favorite_unbound)) }
                                TextButton(onClick = { vm.resolveMark(kind,key,FavoriteResolution.RemoveLegacy) }) { Text(stringResource(R.string.delete_legacy_mark)) }
                            }
                        }
                    } },
                    confirmButton = { TextButton(onClick = { manage = false }) { Text(stringResource(android.R.string.ok)) } },
                )
            }
        }
        if (missing.isNotEmpty() || state.unresolvedFavorites.isNotEmpty()) {
            UnavailableFavoriteRecovery(missing, state.unresolvedFavorites, vm::removeUnavailableFavorites)
            if (missing.size + state.unresolvedFavorites.size > 200 &&
                LibraryStore.Favorites !in state.unavailableLibraries
            ) {
                BulkFavoriteRecovery(missing, state.unresolvedFavorites, vm)
            }
        }
        if (state.unresolvedFavorites.isNotEmpty()) {
            var showLegacy by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { showLegacy = true }) {
                Text(stringResource(R.string.legacy_favorite_count, state.unresolvedFavorites.size))
            }
            if (showLegacy) AlertDialog(
                onDismissRequest = { showLegacy = false },
                title = { Text(stringResource(R.string.legacy_favorite_count, state.unresolvedFavorites.size)) },
                text = { LazyColumn {
                    item { Text(stringResource(R.string.legacy_favorite_explanation)) }
                    items(state.unresolvedFavorites.toList(), key = { it }) { key ->
                        Column {
                            Text(key)
                            TextButton(onClick = { vm.resolveFavorite(key, FavoriteResolution.UseSource) }) {
                                Text(stringResource(R.string.legacy_favorite_scoped))
                            }
                            TextButton(onClick = { vm.resolveFavorite(key, FavoriteResolution.UseUnbound) }) {
                                Text(stringResource(R.string.legacy_favorite_unbound))
                            }
                            TextButton(onClick = { vm.resolveFavorite(key, FavoriteResolution.RemoveLegacy) }) {
                                Text(stringResource(R.string.remove_favorite))
                            }
                        }
                    }
                } },
                confirmButton = { TextButton(onClick = { showLegacy = false }) { Text(stringResource(android.R.string.ok)) } },
            )
        }
        if (missing.isNotEmpty()) {
            var manage by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { manage = true }) {
                Text(stringResource(R.string.missing_favorites, missing.size))
            }
            if (manage) AlertDialog(
                onDismissRequest = { manage = false },
                title = { Text(stringResource(R.string.missing_favorites, missing.size)) },
                text = { LazyColumn {
                    items(missing.toList(), key = { it }) { key ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(key, modifier = Modifier.weight(1f))
                            IconButton(onClick = { vm.resolveFavorite(key, FavoriteResolution.RemoveMissing) }) {
                                Icon(Icons.Default.Delete, stringResource(R.string.remove_favorite))
                            }
                        }
                    }
                } },
                confirmButton = { TextButton(onClick = { manage = false }) {
                    Text(stringResource(android.R.string.ok))
                } },
            )
        }
        val scoped = state.favorites.filter { scope.isEmpty() || it.sourceId == scope }
        val favoritesForStatus = if (state.selectedStatus.isBlank()) scoped
        else scoped.filter { (state.favoriteStatuses[MediaIdentity.favoriteKey(it)].orEmpty()) == state.selectedStatus }
        // Saved has its own status filter above; category/duration chips belong
        // to the listing screens and must not stack a second filter row here.
        if (state.favorites.isEmpty() && LibraryStore.Favorites in state.unavailableLibraries) return@Column
        if (favoritesForStatus.isEmpty() && state.favorites.isNotEmpty()) {
            EmptyState(onAddSource = {}, filtered = true, onClearFilters = {
                clearScope()
                vm.onStatusFilterSelected("")
            })
        } else if (state.favorites.isEmpty() && state.hasBrowsableSource()) {
            EmptyState(onAddSource = { vm.onTab(Tab.Home) }, title = R.string.empty_favorites_title, icon = Icons.Filled.Star,
                body = R.string.empty_favorites_hint, action = R.string.nav_home)
        } else CardList(
            state, favoritesForStatus, state.favoriteIds, vm,
            showPager = false, showLoading = false, showCategories = false, showStatus = true,
            emptyIcon = Icons.Filled.Star,
        )
    }
}

@Composable
fun HistoryScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        if (LibraryStore.History in state.unavailableLibraries) {
            LibraryReadError(LibraryStore.History, vm)
            if (state.history.isEmpty()) return@Column
        }
        val (scope, clearScope) = libraryScope(state.activePluginId)
        val scoped = state.history.filter { scope.isEmpty() || it.sourceId == scope }
        if (scoped.isEmpty() && state.history.isNotEmpty()) {
            EmptyState(onAddSource = {}, filtered = true, onClearFilters = clearScope)
        } else if (state.history.isEmpty() && state.hasBrowsableSource()) {
            EmptyState(onAddSource = { vm.onTab(Tab.Home) }, title = R.string.empty_history_title,
                body = R.string.empty_history_hint, action = R.string.nav_home)
        } else CardList(state, scoped, state.favoriteIds, vm, showPager = false, showLoading = false)
    }
}

@Composable
fun DownloadScreen(state: AppState, vm: AppViewModel) {
    // Search and sort are transient view state: resetting on tab recreation is
    // intentional and keeps them out of persisted app state.
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(DownloadPresentation.SORT_RECENT) }
    var removeRecord by remember { mutableStateOf<DownloadRecord?>(null) }
    val removing by DownloadRemovals.process.pending.collectAsState()
    var confirmDiscard by remember { mutableStateOf(false) }
    val canDiscard = !state.temporary && LibraryStore.Downloads !in state.unavailableLibraries
    if (confirmDiscard && canDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.discard_unfinished_downloads)) },
            text = { Text(stringResource(R.string.discard_unfinished_downloads_explainer)) },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; vm.discardUnfinishedDownloads() }) {
                    Text(stringResource(R.string.offline_remove_confirm))
                }
            },
        )
    }
    removeRecord?.let { record ->
        AlertDialog(
            onDismissRequest = { removeRecord = null },
            title = { Text(stringResource(R.string.remove_offline)) },
            text = { Text(stringResource(R.string.offline_remove_confirmation, record.title)) },
            dismissButton = { TextButton(onClick = { removeRecord = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(
                    enabled = DownloadIdentity.storedKey(record) !in removing,
                    onClick = { removeRecord = null; vm.removeDownload(record) },
                ) {
                    Text(stringResource(R.string.offline_remove_confirm))
                }
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
    if (canDiscard) {
        TextButton(onClick = { confirmDiscard = true }, modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(stringResource(R.string.discard_unfinished_downloads))
        }
    }
    if (LibraryStore.Downloads in state.unavailableLibraries) {
        LibraryReadError(LibraryStore.Downloads, vm)
        if (state.downloads.isEmpty()) return@Column
    }
    val (scope, _) = libraryScope(state.activePluginId)
    val scoped = remember(state.downloads, scope) { state.downloads.filter { scope.isEmpty() || it.sourceId == scope } }
    val visible = remember(scoped, state.settings.blockedTerms) {
        val rules = BlockedContent(state.settings)
        scoped.filterNot { rules.matches(it.title) }
    }
    val shown = remember(visible, query, sort) {
        DownloadPresentation.transform(visible, query, sort)
    }
        if (scoped.isEmpty() && state.downloads.isNotEmpty()) {
            Text(stringResource(R.string.library_scope_empty), Modifier.padding(16.dp))
        } else if (state.downloads.isEmpty()) {
            EmptyState(
                onAddSource = { vm.onTab(Tab.Home) },
                title = R.string.offline_no_downloads,
                icon = Icons.Filled.Download,
                body = R.string.offline_no_downloads_hint,
                action = R.string.nav_home,
            )
        } else if (visible.isEmpty()) {
            EmptyState(
                onAddSource = { vm.onTab(Tab.Settings) },
                title = R.string.content_blocked,
                body = R.string.content_blocked_list_hint,
                action = R.string.settings,
            )
        } else {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.offline_search_hint)) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = if (query.isEmpty()) null else {
                    {
                        IconButton(onClick = { query = "" }) {
                            // An action icon needs a name; only decorative
                            // icons may use null contentDescription.
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.clear_search),
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            )
            LazyRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(DownloadPresentation.sortOptions, key = { it.id }) { option ->
                    FilterChip(
                        selected = sort == option.id,
                        onClick = { sort = option.id },
                        label = { Text(stringResource(option.label)) },
                        leadingIcon = if (sort == option.id) {
                            { Icon(Icons.Filled.Check, contentDescription = null) }
                        } else null,
                    )
                }
            }
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.offline_empty_search), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                    items(shown, key = { DownloadIdentity.storedKey(it) }) { record ->
                        val removalPending = DownloadIdentity.storedKey(record) in removing
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(46.dp),
                                ) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(22.dp))
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(record.title, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                                    Text(
                                        stringResource(R.string.quality_size, record.quality, formatBytes(record.total)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (removalPending) {
                                        Text(stringResource(R.string.offline_removal_pending),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                TactileIconButton(
                                    onClick = { vm.playDownloaded(record) },
                                    contentDescription = stringResource(R.string.play_offline),
                                ) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                }
                                TactileIconButton(
                                    onClick = { removeRecord = record },
                                    enabled = !removalPending,
                                    contentDescription = stringResource(if (removalPending) R.string.offline_removal_pending else R.string.remove_offline),
                                ) {
                                    if (removalPending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    else Icon(Icons.Filled.Delete, contentDescription = null)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun formatBytes(total: Long): String = when {
    total <= 0 -> stringResource(R.string.unknown_size)
    total < 1024 -> stringResource(R.string.size_b, total)
    total < 1024 * 1024 -> stringResource(R.string.size_kb, total / 1024)
    else -> stringResource(R.string.size_mb, total / (1024 * 1024))
}


@Composable
private fun BulkFavoriteRecovery(missing: Set<String>, unresolved: Set<String>, vm: AppViewModel) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.favorite_bulk_review)) }
    if (!open) return

    var scope by remember { mutableStateOf<FavoriteRecoveryScope?>(null) }
    val selected = scope
    var plan by remember(selected, missing, unresolved) { mutableStateOf<FavoriteRecoveryPreview?>(null) }
    var failed by remember(selected, missing, unresolved) { mutableStateOf(false) }
    LaunchedEffect(selected, missing, unresolved) {
        if (selected != null) {
            val preview = vm.previewFavoriteBulkRecovery(selected)
            plan = preview
            failed = preview == null
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.favorite_bulk_review)) },
        text = {
            Column {
                Text(stringResource(R.string.favorite_bulk_scope))
                if (missing.isNotEmpty()) FilterChip(
                    selected = scope == FavoriteRecoveryScope.Missing,
                    onClick = { scope = FavoriteRecoveryScope.Missing },
                    label = { Text(stringResource(R.string.favorite_bulk_missing)) },
                )
                if (unresolved.isNotEmpty()) FilterChip(
                    selected = scope == FavoriteRecoveryScope.Unresolved,
                    onClick = { scope = FavoriteRecoveryScope.Unresolved },
                    label = { Text(stringResource(R.string.favorite_bulk_unresolved)) },
                )
                if (missing.isNotEmpty() && unresolved.isNotEmpty()) FilterChip(
                    selected = scope == FavoriteRecoveryScope.Both,
                    onClick = { scope = FavoriteRecoveryScope.Both },
                    label = { Text(stringResource(R.string.favorite_bulk_both)) },
                )
                when {
                    failed -> Text(stringResource(R.string.favorite_bulk_changed))
                    plan != null -> plan?.let {
                        Text(stringResource(R.string.favorite_bulk_count, it.missing, it.unresolved))
                    }
                    selected != null -> CircularProgressIndicator(Modifier.size(24.dp))
                    else -> Unit
                }
            }
        },
        confirmButton = {
            val shown = plan
            TextButton(
                enabled = selected != null && shown != null && shown.missing + shown.unresolved > 0,
                onClick = {
                    if (selected != null && shown != null) vm.applyFavoriteBulkRecovery(selected, shown.snapshot)
                    open = false
                },
            ) { Text(stringResource(R.string.favorite_bulk_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun UnavailableFavoriteRecovery(
    missing: Set<String>,
    unresolved: Set<String>,
    remove: (List<String>, List<String>) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.favorite_recovery_select)) }
    if (!open) return

    var selected by remember(missing, unresolved) { mutableStateOf(emptySet<Pair<Boolean, String>>()) }
    val entries = remember(missing, unresolved) {
        missing.map { false to it } + unresolved.map { true to it }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.favorite_recovery_select)) },
        text = {
            LazyColumn {
                item { Text(stringResource(R.string.favorite_recovery_explanation)) }
                items(entries) { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = item in selected,
                            enabled = selected.size < 200 || item in selected,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + item else selected - item
                            },
                        )
                        Column {
                            Text(stringResource(if (item.first) R.string.favorite_recovery_unresolved else R.string.favorite_recovery_missing))
                            Text(item.second.take(160), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = {
                val (legacy, absent) = selected.partition { it.first }
                remove(absent.map { it.second }, legacy.map { it.second })
                open = false
            }) { Text(stringResource(R.string.favorite_recovery_remove, selected.size)) }
        },
        dismissButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
