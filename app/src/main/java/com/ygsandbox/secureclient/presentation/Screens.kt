package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.DownloadIdentity
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.usecase.Subscriptions
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts
import com.ygsandbox.secureclient.presentation.components.SkeletonGrid
import com.ygsandbox.secureclient.presentation.components.TactileButton
import com.ygsandbox.secureclient.presentation.components.TactileIconButton
import com.ygsandbox.secureclient.presentation.components.TactileTonalButton
import com.ygsandbox.secureclient.presentation.components.VideoCard
import com.ygsandbox.secureclient.presentation.theme.PALETTE_OPTIONS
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CardList(
    state: AppState,
    cards: List<Card>,
    favoriteIds: Set<String>,
    vm: AppViewModel,
    showPager: Boolean = true,
    showLoading: Boolean = true,
    showCategories: Boolean = false,
    showStatus: Boolean = false,
) {
    var statusCardId by remember { mutableStateOf<String?>(null) }
    var filtersOpen by remember { mutableStateOf(false) }
    var blockingOpen by remember { mutableStateOf(false) }
    var titleFilter by remember(state.activePluginId, state.page, state.query) { mutableStateOf("") }
    var order by remember(state.activePluginId) { mutableStateOf(ListingOrder.Original) }
    val loading = state.isLoading && showLoading
    // Grid density is a pure UI preference. Wider minSize means fewer, larger
    // cards; it never changes what data is fetched or authorized.
    val minCardWidth = when (state.layoutDensity) {
        "compact" -> 116.dp
        "roomy" -> 210.dp
        else -> 160.dp
    }
    val visible = remember(cards, state.settings.blockedTerms, state.settings.blockedTags, state.settings.blockedAuthors) {
        BlockedContent(state.settings).visible(cards)
    }
    val categories = remember(visible) { CardCategories.collect(visible) }
    val effectiveCategory = state.selectedCategory.takeIf { it in categories }.orEmpty()
    val durationOptions = remember(visible) { CardDurationFilter.collect(visible) }
    val effectiveDuration = state.selectedDuration.takeIf { selected -> durationOptions.any { it.id == selected } }
        ?: CardDurationFilter.ALL
    val shown = remember(visible, showCategories, effectiveCategory, effectiveDuration, titleFilter, order) {
        if (showCategories) filterListing(visible, effectiveCategory, effectiveDuration, titleFilter, order)
        else visible
    }
    val filterCount = listOf(
        effectiveCategory.isNotBlank(), effectiveDuration != CardDurationFilter.ALL,
        titleFilter.isNotBlank(), order != ListingOrder.Original,
    ).count { it }
    val clearFilters = {
        titleFilter = ""
        order = ListingOrder.Original
        vm.onCategorySelected("")
        vm.onDurationSelected(CardDurationFilter.ALL)
    }
    if (blockingOpen) {
        BlockedContentDialog(
            state.settings.blockedTerms, state.settings.blockedTags, state.settings.blockedAuthors,
            vm::addBlockedTerm, vm::removeBlockedTerm, vm::removeBlockedMetadata,
        ) {
            blockingOpen = false
        }
    }
    Column(Modifier.fillMaxSize()) {
    if (showCategories && cards.isNotEmpty()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.browse_result_count, shown.size),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilterChip(
                    selected = filterCount > 0,
                    onClick = { filtersOpen = true },
                    label = { Text(
                        if (filterCount == 0) stringResource(R.string.browse_filters)
                        else stringResource(R.string.browse_filters_count, filterCount),
                    ) },
                leadingIcon = { Icon(Icons.Filled.FilterList, contentDescription = null) },
            )
        }
    }
    if (showCategories && filtersOpen) {
        ModalBottomSheet(onDismissRequest = { filtersOpen = false }) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.browse_filters), style = MaterialTheme.typography.headlineSmall)
                OutlinedTextField(
                    value = titleFilter,
                    onValueChange = { titleFilter = it.take(128) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.filter_title_in_page)) },
                    singleLine = true,
                )
                Text(stringResource(R.string.filter_order), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ListingOrder.entries.forEach { choice ->
                        FilterChip(selected = order == choice, onClick = { order = choice },
                            label = { Text(stringResource(choice.label)) })
                    }
                }
                if (categories.isNotEmpty()) {
                    Text(stringResource(R.string.browse_category), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = effectiveCategory.isBlank(),
                            onClick = { vm.onCategorySelected("") },
                            label = { Text(stringResource(R.string.all_categories)) },
                        )
                        categories.forEach { category ->
                            FilterChip(
                                selected = effectiveCategory == category,
                                onClick = { vm.onCategorySelected(category) },
                                label = { Text(category) },
                            )
                        }
                    }
                }
                if (durationOptions.size > 1) {
                    Text(stringResource(R.string.browse_duration), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        durationOptions.forEach { option ->
                            FilterChip(
                                selected = effectiveDuration == option.id,
                                onClick = { vm.onDurationSelected(option.id) },
                                label = { Text(stringResource(option.label)) },
                            )
                        }
                    }
                }
                TextButton(onClick = { filtersOpen = false; blockingOpen = true }) {
                    Text(stringResource(R.string.content_blocking))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = clearFilters, enabled = filterCount > 0) {
                        Text(stringResource(R.string.clear_filters))
                    }
                    FilledTonalButton(onClick = { filtersOpen = false }) {
                        Text(stringResource(R.string.browse_filters_done))
                    }
                }
            }
        }
    }
    Box(Modifier.fillMaxSize().weight(1f)) {
        // A cold load with nothing to show gets a skeleton grid instead of a
        // bare spinner: the page keeps its shape and does not flash an empty
        // state that is immediately replaced by cards.
        if (shown.isEmpty() && loading) {
            SkeletonGrid(minCardWidth = minCardWidth)
        } else if (shown.isEmpty() && cards.isNotEmpty() && visible.isEmpty()) {
            EmptyState(
                onAddSource = { blockingOpen = true },
                title = R.string.content_blocked,
                body = R.string.content_blocked_list_hint,
                action = R.string.content_blocking,
            )
        } else if (shown.isEmpty()) {
            EmptyState(
                onAddSource = { vm.onTab(Tab.Plugins) },
                filtered = showCategories && visible.isNotEmpty() && filterCount > 0,
                onClearFilters = clearFilters,
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = minCardWidth),
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 12.dp, vertical = 8.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(shown, key = { MediaIdentity.key(it) }) { card ->
                    VideoCard(
                        card = card,
                        isFavorite = MediaIdentity.key(card) in favoriteIds,
                        thumbFile = thumbnailFile(state.thumbnails[MediaIdentity.key(card)]),
                        onOpen = { vm.openCard(card) },
                        onFavorite = { vm.onFavoriteCard(card) },
                        statusLabel = if (showStatus) {
                            val id = state.favoriteStatuses[MediaIdentity.key(card)].orEmpty()
                            if (id.isBlank()) stringResource(R.string.status_set)
                            else stringResource(
                                when (id) {
                                    FavoriteStatuses.WATCHING -> R.string.status_watching
                                    FavoriteStatuses.PLANNED -> R.string.status_planned
                                    FavoriteStatuses.FINISHED -> R.string.status_finished
                                    else -> R.string.status_shelved
                                },
                            )
                        } else null,
                        onStatusClick = if (showStatus) ({ statusCardId = MediaIdentity.key(card) }) else null,
                        opening = state.activePluginId == card.sourceId && state.openingCardId == card.id,
                    )
                }
                if (showPager) {
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        Pager(page = state.page, onPrev = vm::previousPage, onNext = vm::nextPage)
                    }
                }
            }
        }
        // A refresh keeps the previous cards visible and shows progress inline,
        // so switching tabs/pages no longer blanks the screen into a spinner.
        if (loading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter),
            )
        }
    }
    if (showPager && shown.isEmpty() && (cards.isNotEmpty() || state.page > 1)) {
        Pager(page = state.page, onPrev = vm::previousPage, onNext = vm::nextPage)
    }
    statusCardId?.let { id ->
        AlertDialog(
            onDismissRequest = { statusCardId = null },
            title = { Text(stringResource(R.string.status_set)) },
            text = {
                Column {
                    FavoriteStatuses.options.forEach { option ->
                        ListItem(
                            headlineContent = { Text(stringResource(option.label)) },
                            leadingContent = {
                                RadioButton(
                                    selected = (state.favoriteStatuses[id].orEmpty()) == option.id,
                                    onClick = {
                                        vm.onFavoriteStatusChanged(id, option.id)
                                        statusCardId = null
                                    },
                                )
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { statusCardId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    }
}

@Composable
private fun EmptyState(
    onAddSource: () -> Unit,
    filtered: Boolean = false,
    onClearFilters: () -> Unit = {},
    @androidx.annotation.StringRes title: Int = R.string.empty_title,
    @androidx.annotation.StringRes body: Int = R.string.empty_body,
    @androidx.annotation.StringRes action: Int = R.string.add_source,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(64.dp),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (filtered) Icons.Filled.FilterList else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(if (filtered) R.string.filtered_empty_title else title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(if (filtered) R.string.filtered_empty_body else body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(18.dp))
            // A filter-driven empty state offers a reset; a genuinely empty
            // source list offers the add-source action instead.
            if (filtered) {
                FilledTonalButton(onClick = onClearFilters) { Text(stringResource(R.string.clear_filters)) }
            } else {
                FilledTonalButton(onClick = onAddSource) { Text(stringResource(action)) }
            }
        }
    }
}

@Composable
private fun Pager(page: Int, onPrev: () -> Unit, onNext: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        FilledTonalButton(onClick = onPrev, enabled = page > 1) { Text(stringResource(R.string.previous)) }
        Spacer(Modifier.width(16.dp))
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) {
            Text(
                stringResource(R.string.page, page),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        Spacer(Modifier.width(16.dp))
        FilledTonalButton(onClick = onNext) { Text(stringResource(R.string.next)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListingScreen(state: AppState, vm: AppViewModel) {
    val favoriteIds = state.favoriteIds
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = { vm.refreshCurrent() },
        modifier = Modifier.fillMaxSize(),
    ) {
    Column(Modifier.fillMaxSize()) {
        if (state.tab == Tab.Search) {
            var text by remember(state.activePluginId) { mutableStateOf(state.query) }
            val requester = remember { FocusRequester() }
            val canSearch = state.activePlugin != null
            LaunchedEffect(canSearch) {
                if (canSearch && state.query.isBlank()) requester.requestFocus()
            }
            val submit: () -> Unit = {
                if (canSearch && text.isNotBlank()) {
                    focus.clearFocus()
                    vm.submitSearch(text, recordHistory = true)
                }
            }
            OutlinedTextField(
                value = text,
                enabled = canSearch,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.search_titles)) },
                leadingIcon = {
                    IconButton(onClick = submit, enabled = canSearch && text.isNotBlank()) {
                        Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search))
                    }
                },
                trailingIcon = if (text.isNotEmpty() || state.query.isNotEmpty()) {
                    {
                        IconButton(onClick = {
                            text = ""
                            vm.clearSearch()
                            requester.requestFocus()
                        }, enabled = canSearch) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.clear_search))
                        }
                    }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .focusRequester(requester),
            )
            if (canSearch && text.isBlank() && state.searchHistory.isNotEmpty()) {
                LazyRow(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        AssistChip(
                            onClick = vm::onClearSearchHistory,
                            label = { Text(stringResource(R.string.clear_search_history)) },
                            leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                        )
                    }
                    items(state.searchHistory, key = { it }) { recent ->
                        AssistChip(
                            onClick = {
                                text = recent
                                focus.clearFocus()
                                vm.submitSearch(recent)
                            },
                            label = { Text(recent) },
                            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        )
                    }
                }
            }
        }
        if (state.plugins.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                AssistChip(
                    onClick = { vm.onTab(Tab.Plugins) },
                    label = {
                        Text(
                            state.activePlugin?.manifest?.name?.let { stringResource(R.string.source_label, it) }
                                ?: stringResource(R.string.no_source_selected),
                        )
                    },
                )
            }
        }
        if (state.tab == Tab.Home) {
            val shortcuts = remember(state.plugins) { HomeShortcuts.collect(state.plugins) }
            if (shortcuts.isNotEmpty()) {
                val source = state.activePlugin
                val canSearch = HomeShortcuts.canSearch(source, state.settings.confirmedDomains)
                Text(
                    stringResource(R.string.home_shortcuts),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyRow(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shortcuts, key = { it.id }) { shortcut ->
                        AssistChip(
                            onClick = {
                                vm.openHomeShortcut(shortcut.id, shortcut.checksum,
                                    source?.manifest?.id.orEmpty(), source?.checksum.orEmpty())
                            },
                            enabled = canSearch,
                            modifier = Modifier.widthIn(max = 240.dp),
                            label = {
                                Column {
                                    Text(shortcut.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(stringResource(R.string.home_shortcut_query, shortcut.query),
                                        style = MaterialTheme.typography.labelSmall, maxLines = 2,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            },
                        )
                    }
                }
                if (!canSearch) {
                    Text(stringResource(R.string.home_shortcut_unavailable),
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (state.tab == Tab.Search && state.cards.isEmpty() && !state.isLoading && state.activePlugin != null) {
            val hint = if (state.query.isBlank()) R.string.search_start_hint else R.string.search_no_results
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            CardList(state, state.cards, favoriteIds, vm, showCategories = true)
        }
    }
    }
}

@Composable
fun FavoriteScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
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
        val favoritesForStatus = if (state.selectedStatus.isBlank()) state.favorites
        else state.favorites.filter { (state.favoriteStatuses[MediaIdentity.key(it)].orEmpty()) == state.selectedStatus }
        // Saved has its own status filter above; category/duration chips belong
        // to the listing screens and must not stack a second filter row here.
        CardList(
            state, favoritesForStatus, state.favoriteIds, vm,
            showPager = false, showLoading = false, showCategories = false, showStatus = true,
        )
    }
}

@Composable
fun HistoryScreen(state: AppState, vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        CardList(state, state.history, state.favoriteIds, vm, showPager = false, showLoading = false)
    }
}

@Composable
fun DownloadScreen(state: AppState, vm: AppViewModel) {
    // Search and sort are transient view state: resetting on tab recreation is
    // intentional and keeps them out of persisted app state.
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(DownloadPresentation.SORT_RECENT) }
    var removeRecord by remember { mutableStateOf<DownloadRecord?>(null) }
    removeRecord?.let { record ->
        AlertDialog(
            onDismissRequest = { removeRecord = null },
            title = { Text(stringResource(R.string.remove_offline)) },
            text = { Text(stringResource(R.string.offline_remove_confirmation, record.title)) },
            dismissButton = { TextButton(onClick = { removeRecord = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = { removeRecord = null; vm.removeDownload(DownloadIdentity.storedKey(record)) }) {
                    Text(stringResource(R.string.offline_remove_confirm))
                }
            },
        )
    }
    val visible = remember(state.downloads, state.settings.blockedTerms) {
        val rules = BlockedContent(state.settings)
        state.downloads.filterNot { rules.matches(it.title) }
    }
    val shown = remember(visible, query, sort) {
        DownloadPresentation.transform(visible, query, sort)
    }
    Column(Modifier.fillMaxSize()) {
        if (state.downloads.isEmpty()) {
            EmptyState(
                onAddSource = { vm.onTab(Tab.Home) },
                title = R.string.offline_no_downloads,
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
                                }
                                TactileIconButton(
                                    onClick = { vm.playDownloaded(record) },
                                    contentDescription = stringResource(R.string.play_offline),
                                ) {
                                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                }
                                TactileIconButton(
                                    onClick = { removeRecord = record },
                                    contentDescription = stringResource(R.string.remove_offline),
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = null)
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    detail: Detail,
    preferredQuality: Int,
    isFavorite: Boolean,
    isWatched: Boolean,
    loading: Boolean = false,
    onFavorite: () -> Unit,
    onWatched: (Boolean) -> Unit,
    onPlay: (String, String) -> Unit,
    onDownload: (String, String, Int) -> Unit,
    onSearchMetadata: (String) -> Unit,
    onSubscribe: (String, String) -> Unit,
    onBlockMetadata: (String, String) -> Unit,
    onUnsubscribe: (Subscription) -> Unit,
    subscriptions: List<Subscription>,
    sourceId: String,
    canSearchMetadata: Boolean,
    blockedTags: List<String>,
    blockedAuthors: List<String>,
) {
    var selectedMetadata by remember(detail.id) { mutableStateOf<Pair<String, String>?>(null) }
    selectedMetadata?.let { (kind, value) ->
        val subscribed = subscriptions.firstOrNull {
            it.sourceId == sourceId && it.kind == kind &&
                BlockedContent.metadataKey(it.name) == BlockedContent.metadataKey(value)
        }
        val maySubscribe = subscribed != null ||
            Subscriptions.add(subscriptions, sourceId, kind, value) != subscriptions
        val blocked = if (kind == "tag") blockedTags else blockedAuthors
        val mayBlock = BlockedContent.addMetadata(blocked, value) != blocked
        ModalBottomSheet(onDismissRequest = { selectedMetadata = null }) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(if (kind == "author") R.string.metadata_author_label else R.string.metadata_tag_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(value, style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.metadata_action_hint), style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(
                    onClick = { selectedMetadata = null; onSearchMetadata(value) },
                    enabled = canSearchMetadata,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.metadata_search)) }
                if (!canSearchMetadata) {
                    Text(stringResource(R.string.subscription_source_unavailable), style = MaterialTheme.typography.bodySmall)
                }
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        selectedMetadata = null
                        if (subscribed == null) onSubscribe(kind, value) else onUnsubscribe(subscribed)
                    },
                    enabled = maySubscribe,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (subscribed == null) R.string.subscribe else R.string.subscription_remove)) }
                if (!maySubscribe) {
                    Text(stringResource(R.string.subscription_limit_hint), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(
                    onClick = { selectedMetadata = null; onBlockMetadata(kind, value) },
                    enabled = mayBlock,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.metadata_block), color = if (mayBlock) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!mayBlock) {
                    Text(stringResource(R.string.block_limit_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    // Put the source closest to the user's preferred quality first, so the
    // first play button honors the setting; ties keep the original order.
    val sources = remember(detail.sources, preferredQuality) {
        detail.sources.sortedBy { kotlin.math.abs(it.quality - preferredQuality) }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            // Hero header with a soft branded gradient behind the title.
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.surface,
                            ),
                        ),
                    )
                    .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 20.dp),
            ) {
                Column {
                    Text(
                        detail.title,
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    // The optimistic placeholder is on screen immediately; a
                    // thin bar tells the user the full document is still loading.
                    if (loading) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (detail.description.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            detail.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (detail.author.isNotBlank() || detail.tags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        if (detail.author.isNotBlank()) {
                            AssistChip(
                                onClick = { selectedMetadata = "author" to detail.author },
                                label = { Text(stringResource(R.string.metadata_author_value, detail.author)) },
                            )
                        }
                        detail.tags.forEach { tag ->
                            AssistChip(
                                onClick = { selectedMetadata = "tag" to tag },
                                label = { Text(tag) },
                            )
                        }
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TactileButton(onClick = onFavorite) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Favorite
                            else Icons.Filled.FavoriteBorder,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (isFavorite) stringResource(R.string.saved) else stringResource(R.string.save))
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Switch(checked = isWatched, onCheckedChange = onWatched)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.watched), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
        item {
            Text(
                stringResource(R.string.nav_sources),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            )
        }
        items(sources, key = { it.url }) { source ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TactileTonalButton(
                        onClick = { onPlay(source.url, detail.title) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.source_quality, source.label, source.quality))
                    }
                    Spacer(Modifier.width(8.dp))
                    TactileIconButton(
                        onClick = { onDownload(source.url, detail.title, source.quality) },
                        contentDescription = stringResource(R.string.download),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                    }
                }
            }
        }
        item {
            Text(
                stringResource(R.string.related),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
            )
        }
        // While the optimistic placeholder is loading, "no related items" is
        // premature — the real detail has not arrived. Show a neutral cue instead
        // so the section does not flash an empty state before it is known.
        if (detail.related.isEmpty()) {
            item {
                Text(
                    stringResource(if (loading) R.string.loading else R.string.related_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        // Related entries contain titles only; their truncated display IDs
        // can collide and are not provider video IDs.
        items(detail.related) { card ->
            ListItem(
                headlineContent = { Text(card.title) },
                supportingContent = {
                    Text(stringResource(if (canSearchMetadata) R.string.player_related_search else R.string.subscription_source_unavailable))
                },
                leadingContent = {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                },
                modifier = Modifier.clickable(enabled = canSearchMetadata) { onSearchMetadata(card.title) },
            )
        }
    }
}

@Composable
fun PluginScreen(state: AppState, vm: AppViewModel) {
    var editorOpen by remember { mutableStateOf(state.pluginImportText.isNotBlank()) }
    var removal by remember { mutableStateOf<InstalledPlugin?>(null) }
    var consent by remember { mutableStateOf<InstalledPlugin?>(null) }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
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
        items(state.plugins, key = { it.manifest.id }) { plugin ->
            val isFeature = plugin.manifest.kind == com.ygsandbox.secureclient.domain.model.PluginKind.Feature
            val siteDomains = plugin.manifest.site?.domains.orEmpty()
            val mediaHosts = plugin.manifest.site?.mediaHosts.orEmpty()
            val selected = state.activePluginId == plugin.manifest.id
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected && !isFeature) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                ),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        plugin.manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (selected && !isFeature) MaterialTheme.colorScheme.onPrimaryContainer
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
                        else stringResource(R.string.source_kind),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    if (isFeature) {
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
                        val enabledLabel = stringResource(R.string.enabled)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(enabledLabel, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                            Switch(
                                checked = plugin.enabled,
                                onCheckedChange = { vm.toggleFeature(plugin.manifest.id) },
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
                        }
                    }
                    TextButton(
                        onClick = { removal = plugin },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(
                            stringResource(if (isFeature) R.string.remove_feature else R.string.remove_source),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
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
                    val current = state.plugins.firstOrNull { it.manifest.id == candidate.manifest.id }
                    if (current?.checksum == candidate.checksum) vm.confirmPluginDomain(candidate.manifest.id)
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
                TextButton(onClick = { removal = null; vm.removePlugin(candidate.manifest.id) }) {
                    Text(stringResource(R.string.offline_remove_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { removal = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    state.pendingReimport?.let { pending ->
        AlertDialog(
            onDismissRequest = vm::dismissReimport,
            title = { Text(stringResource(R.string.replace_title)) },
            text = {
                Text(stringResource(R.string.replace_body, pending.manifest.id))
            },
            confirmButton = {
                TextButton(onClick = vm::confirmReimport) { Text(stringResource(R.string.replace)) }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissReimport) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { content() }
        }
    }
}

@Composable
private fun SwitchRow(checked: Boolean, label: String, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceRow(
    label: String?,
    options: List<T>,
    selected: T,
    render: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    if (label != null) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            FilterChip(selected = option == selected, onClick = { onSelect(option) }, label = { Text(render(option)) })
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
fun SettingsScreen(
    state: AppState,
    vm: AppViewModel,
    currentLanguage: String = "system",
    onLanguageChanged: (String) -> Unit = {},
) {
    val s = state.settings
    var blockingOpen by remember { mutableStateOf(false) }
    if (blockingOpen) {
        BlockedContentDialog(
            s.blockedTerms, s.blockedTags, s.blockedAuthors,
            vm::addBlockedTerm, vm::removeBlockedTerm, vm::removeBlockedMetadata,
        ) { blockingOpen = false }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            SettingsGroup(stringResource(R.string.content_blocking)) {
                Text(stringResource(R.string.content_blocking_hint), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { blockingOpen = true }) {
                    Text(stringResource(R.string.block_keywords_count, s.blockedTerms.size, BlockedContent.MAX_TERMS))
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.language)) {
                val languages = listOf("system" to R.string.language_system, "en" to R.string.language_en, "zh" to R.string.language_zh)
                ChoiceRow(null, languages.map { it.first }, currentLanguage, { code ->
                    stringResource(languages.first { it.first == code }.second)
                }, onLanguageChanged)
            }
        }
        item {
            SettingsGroup(stringResource(R.string.appearance)) {
                ChoiceRow(stringResource(R.string.theme), listOf("system", "light", "dark"), s.themeMode, { stringResource(when(it){"light"->R.string.theme_light;"dark"->R.string.theme_dark;else->R.string.theme_system}) }) {
                    vm.onThemeModeChanged(it)
                }
                ChoiceRow(stringResource(R.string.color_palette), PALETTE_OPTIONS, s.palette, {
                    stringResource(paletteLabel(it))
                }, vm::onPaletteChanged)
                SwitchRow(s.eyeComfort, stringResource(R.string.eye_comfort), vm::onEyeComfortChanged)
                SwitchRow(s.showImages, stringResource(R.string.show_thumbnails), vm::onShowImagesChanged)
                ChoiceRow(
                    stringResource(R.string.card_density),
                    listOf("compact", "cozy", "roomy"),
                    state.layoutDensity,
                    { stringResource(when (it) { "compact" -> R.string.density_compact; "roomy" -> R.string.density_roomy; else -> R.string.density_cozy }) },
                ) { vm.onLayoutDensityChanged(it) }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.cache_group)) {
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
        item {
            SettingsGroup(stringResource(R.string.playback_privacy)) {
                SwitchRow(s.autoplay, stringResource(R.string.autoplay), vm::onAutoplayChanged)
                SwitchRow(s.hideWatched, stringResource(R.string.hide_watched), vm::onHideWatchedChanged)
                ChoiceRow(stringResource(R.string.preferred_quality), listOf(480, 720, 1080), s.quality, { "${it}p" }) {
                    vm.onQualityChanged(it)
                }
            }
        }
        item {
            SettingsGroup(stringResource(R.string.connection)) {
                ChoiceRow(stringResource(R.string.mode), listOf("direct", "relay", "auto"), s.connectionMode, { stringResource(when(it){"direct"->R.string.mode_direct;"relay"->R.string.mode_relay;else->R.string.mode_auto}) }) {
                    vm.onConnectionModeChanged(it)
                }
                Text(
                    stringResource(R.string.auto_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                var bridge by remember { mutableStateOf(s.bridgeUrl) }
                // The validated relay URL is owned by state; if it changes
                // externally (reimport, mode switch) keep the field in sync.
                LaunchedEffect(s.bridgeUrl) { bridge = s.bridgeUrl }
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
                    onClick = { vm.onBridgeUrlChanged(bridge) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.save_relay)) }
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
