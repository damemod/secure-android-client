package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.usecase.HomeShortcut
import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListingScreen(
    state: AppState,
    vm: AppViewModel,
    catalogFilters: CatalogFilterMemory? = null,
    catalogStack: NamedPageStack? = null,
) {
    val source = state.activePlugin
    val plan = state.localHomePages()
    val identity = source?.bindingIdentity()
    if (source != null && plan != null && identity != null) {
        androidx.compose.runtime.key(identity) {
            LocalPageNavigator(
                plan = plan,
                retainedStack = catalogStack,
                sourceCurrent = {
                    vm.state.value.activePlugin === source &&
                        vm.state.value.localHomePages() === plan &&
                        vm.sourceRegistry.snapshots.value?.plugins?.any { it === source } == true
                },
            ) { links ->
                CatalogListingScreen(state, vm, localLinks = links, catalogFilters = catalogFilters)
            }
        }
    } else {
        CatalogListingScreen(state, vm, catalogFilters = catalogFilters)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CatalogListingScreen(
    state: AppState,
    vm: AppViewModel,
    localLinks: (@Composable () -> Unit)? = null,
    catalogFilters: CatalogFilterMemory? = null,
) {
    val favoriteIds = state.favoriteIds
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val homeRefresh = vm.homeRefreshIntent(state)
    val shortcuts = remember(state.tab, state.plugins) {
        if (state.tab == Tab.Home) HomeShortcuts.collect(state.plugins) else emptyList()
    }
    val announcements = remember(state.tab, state.homeAnnouncements, state.settings) {
        if (state.tab == Tab.Home) {
            val blocked = BlockedContent(state.settings)
            state.homeAnnouncements.filterNot { blocked.matches(it) }
        } else emptyList()
    }
    val header: (@Composable () -> Unit)? =
        if (localLinks == null && shortcuts.isEmpty() && announcements.isEmpty()) null else ({
            val source = state.activePlugin
            Column {
                localLinks?.invoke()
                HomeListingHeader(
                    shortcuts = shortcuts,
                    announcements = announcements,
                    canSearch = HomeShortcuts.canSearch(source),
                    onShortcut = { shortcut ->
                        vm.openHomeShortcut(shortcut.id, shortcut.checksum, source?.manifest?.id.orEmpty(), source?.checksum.orEmpty())
                    },
                )
            }
        })
    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = { vm.refreshCurrent(state.tab, homeRefresh) },
        modifier = Modifier.fillMaxSize(),
    ) {
    Column(Modifier.fillMaxSize()) {
        if (state.tab == Tab.Search) {
            var text by remember(state.activePluginId, state.activePlugin?.installationId, state.activePlugin?.checksum) { mutableStateOf(state.query) }
            val requester = remember { FocusRequester() }
            val canSearch = HomeShortcuts.canSearch(state.activePlugin)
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
            if (!state.temporary && canSearch && text.isBlank() && state.searchHistory.isNotEmpty()) {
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
        if (state.plugins.isNotEmpty() && state.tab != Tab.Home) {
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
        if (state.canLoadHomeContent) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.home_content_not_loaded))
                    AssistChip(onClick = { vm.loadHomeContent(homeRefresh) }, label = { Text(stringResource(R.string.home_load_content)) })
                }
                header?.invoke()
            }
            return@PullToRefreshBox
        }
        if (state.cards.isEmpty() && !state.isLoading &&
            ((state.tab == Tab.Home && state.listingAvailability != ListingAvailability.NotLoaded) ||
                (state.tab == Tab.Search && state.query.isNotBlank() && HomeShortcuts.canSearch(state.activePlugin)))) {
            AssistChip(
                onClick = { vm.refreshCurrent(state.tab, homeRefresh) },
                enabled = !state.isRefreshing,
                label = { Text(stringResource(R.string.refresh_listing)) },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        if (state.tab == Tab.Search && state.searchPage == 1 && !state.listingHadRows && state.cards.isEmpty() && !state.isLoading && state.activePlugin != null) {
            val hint = when {
                !HomeShortcuts.canSearch(state.activePlugin) -> R.string.home_shortcut_unavailable
                state.query.isBlank() -> R.string.search_start_hint
                state.searchOutcome == SearchOutcome.Failed -> R.string.msg_search_failed
                state.searchOutcome == SearchOutcome.Success -> R.string.search_no_results
                else -> null
            }
            if (hint != null) Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            if (state.tab == Tab.Search && (state.searchPage > 1 || state.listingHadRows) && state.cards.isEmpty() &&
                !state.isLoading && state.searchOutcome == SearchOutcome.Failed) {
                Text(stringResource(R.string.msg_search_failed), modifier = Modifier.padding(horizontal = 16.dp))
            }
            CardList(state, state.cards, favoriteIds, vm, showCategories = true, header = header, catalogFilters = catalogFilters)
        }
    }
    }
}

@Composable
internal fun HomeListingHeader(
    shortcuts: List<HomeShortcut>,
    announcements: List<String>,
    canSearch: Boolean,
    onShortcut: (HomeShortcut) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (shortcuts.isNotEmpty()) {
            Text(stringResource(R.string.home_shortcuts), style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shortcuts, key = { it.id }) { shortcut ->
                    AssistChip(
                        onClick = { onShortcut(shortcut) },
                        enabled = canSearch,
                        modifier = Modifier.widthIn(max = 240.dp),
                        label = {
                            Column {
                                Text(shortcut.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    stringResource(R.string.home_shortcut_query, shortcut.query),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                    )
                }
            }
            if (!canSearch) {
                Text(stringResource(R.string.home_shortcut_unavailable), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (announcements.isNotEmpty()) {
            Text(stringResource(R.string.home_announcements), style = MaterialTheme.typography.labelLarge)
            // Announcement input is already capped by the native parser. One scroll
            // owner keeps the whole header reachable without trapping vertical swipes.
            for (announcement in announcements) {
                Text(announcement, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
