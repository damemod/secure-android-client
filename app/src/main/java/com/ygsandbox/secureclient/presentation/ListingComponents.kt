package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.HomeCategoryPlacement
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.model.PluginKind
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.presentation.components.SkeletonGrid
import com.ygsandbox.secureclient.presentation.components.VideoCard
import java.io.File

internal fun listingItemKeys(cards: List<Card>, shown: List<Card>): List<String> {
    val counts = mutableMapOf<String, Int>()
    val keysByCard = mutableMapOf<Card, ArrayDeque<String>>()
    for (card in cards) {
        val favoriteKey = MediaIdentity.favoriteKey(card)
        val occurrence = counts.getOrDefault(favoriteKey, 0)
        counts[favoriteKey] = occurrence + 1
        // Keep the existing key for the first row. Extra keys use a separate namespace
        // from the u: and s: prefixes in MediaIdentity, even when IDs contain colons.
        val key = if (occurrence == 0) favoriteKey else "listing:$occurrence:$favoriteKey"
        keysByCard.getOrPut(card) { ArrayDeque() }.addLast(key)
    }
    // Reuse each row's key when filters or sorting change. Equal rows are interchangeable.
    return shown.map { keysByCard.getValue(it).removeFirst() }
}

@Composable
internal fun thumbnailFile(relative: String?): File? {
    if (relative.isNullOrBlank()) return null
    val root = LocalContext.current.filesDir
    // canonicalPath touches the filesystem; remember both around recomposition
    // so scrolling does not re-resolve every card on every frame.
    val canonicalRoot = remember(root) { root.canonicalPath }
    val file = remember(relative, root) { File(root, relative.orEmpty()) }
    val canonical = remember(file) { runCatching { file.canonicalPath }.getOrNull() }
    return if (canonical != null && canonical.startsWith(canonicalRoot + File.separator)) file else null
}

internal class CatalogFilterMemory(
    val title: androidx.compose.runtime.MutableState<String>,
    val order: androidx.compose.runtime.MutableState<ListingOrder>,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun CardList(
    state: AppState,
    cards: List<Card>,
    favoriteIds: Set<String>,
    vm: AppViewModel,
    showPager: Boolean = true,
    showLoading: Boolean = true,
    showCategories: Boolean = false,
    showStatus: Boolean = false,
    emptyIcon: ImageVector = Icons.Filled.GridView,
    header: (@Composable () -> Unit)? = null,
    catalogFilters: CatalogFilterMemory? = null,
) {
    val presentation = if (showCategories) state.effectivePack(PluginKind.Presentation) else null
    val layout = presentation?.let { (pack, choice) ->
        pack.manifest.presentation?.onPage(if (state.tab == Tab.Search) "search" else "home")?.let {
            if (choice.option.isEmpty()) it else it.copy(layout = choice.option)
        }
    }
    val palette = if (showCategories) state.effectivePack(PluginKind.Theme)?.let { (pack, choice) ->
        choice.option.ifEmpty { pack.manifest.theme!!.palette }
    } else null
    var statusCardId by remember { mutableStateOf<String?>(null) }
    var filtersOpen by remember { mutableStateOf(false) }
    var blockingOpen by remember { mutableStateOf(false) }
    val localTitle = remember(state.activePluginId, state.activePlugin?.installationId, state.page, state.query) { mutableStateOf("") }
    val localOrder = remember(state.activePluginId, state.activePlugin?.installationId) { mutableStateOf(ListingOrder.Original) }
    val titleState: androidx.compose.runtime.MutableState<String> = catalogFilters?.title ?: localTitle
    val orderState: androidx.compose.runtime.MutableState<ListingOrder> = catalogFilters?.order ?: localOrder
    var titleFilter by titleState
    var order by orderState
    val loading = state.isLoading && showLoading
    val paged = showPager && state.canPaginateListing
    // Fixed list/table layouts keep their own spacing.
    val adaptiveGrid = layout == null || layout.layout == "grid"
    val compact = adaptiveGrid && state.layoutDensity == "compact"
    val minCardWidth = when (state.layoutDensity) {
        "compact" -> 116.dp
        "roomy" -> 210.dp
        else -> 160.dp
    }
    val columns = if (adaptiveGrid) GridCells.Adaptive(minCardWidth) else GridCells.Fixed(1)
    val cardGap = if (compact) 8.dp else 12.dp
    val visible = remember(cards, state.settings.blockedTerms, state.settings.blockedTags, state.settings.blockedAuthors) {
        BlockedContent(state.settings).visible(cards)
    }
    val names = remember(state.settings.packBindings, state.temporary, state.pluginRevision, state.activePluginId, state.tab, state.homeCategoryLabels) { state.categoryNames() }
    val categories = remember(visible,names) { CardCategories.collect(visible,names) }
    val effectiveCategory = state.selectedCategory.takeIf { it in categories }.orEmpty()
    val declaredPlacement = layout?.homeCategoryPlacement.takeIf { state.tab == Tab.Home }
    var placementOverride by remember(
        state.tab, state.activePlugin?.bindingIdentity(), presentation?.first?.bindingIdentity(), declaredPlacement,
    ) { mutableStateOf<HomeCategoryPlacement?>(null) }
    val categoryRecipe = state.activePlugin?.manifest?.site?.categories
    // Render through the same binding-aware helper the filters use, so a pack
    // rename shows on the chip without changing the underlying filter key.
    // Keep the source's own label recipe as the fallback before the raw id.
    val categoryLabel: (String) -> String = { id ->
        CardCategories.displayLabel(id, names).takeIf { it != id.trim() }
            ?: categoryRecipe?.labels?.get(id)
            ?: id.trim()
    }
    val durationOptions = remember(visible) { CardDurationFilter.collect(visible) }
    val effectiveDuration = state.selectedDuration.takeIf { selected -> durationOptions.any { it.id == selected } }
        ?: CardDurationFilter.ALL
    val shown = remember(visible, showCategories, effectiveCategory, effectiveDuration, titleFilter, order,names) {
        if (showCategories) filterListing(visible, effectiveCategory, effectiveDuration, titleFilter, order,names)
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
                                label = { Text(categoryLabel(category)) },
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
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        val emptyHeaderLimit = maxHeight / 3
        val fontScale = LocalDensity.current.fontScale
        val placement = listingCategoryPlacement(
            state.tab, placementOverride ?: declaredPlacement, showCategories, categories.size, maxWidth.value, fontScale,
        )
        val alternate = if (placement == ListingCategoryPlacement.Rail) HomeCategoryPlacement.Top else HomeCategoryPlacement.Rail
        val canSwitch = declaredPlacement != null && listingCategoryPlacement(
            state.tab, alternate, showCategories, categories.size, maxWidth.value, fontScale,
        ) != placement
        Column(Modifier.fillMaxSize()) {
            if (header != null && shown.isEmpty()) {
                Column(Modifier.fillMaxWidth().heightIn(max = emptyHeaderLimit).verticalScroll(rememberScrollState())) {
                    header()
                }
            }
            if (canSwitch) {
                TextButton(onClick = { placementOverride = alternate }, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(if (alternate == HomeCategoryPlacement.Rail)
                        R.string.listing_categories_to_rail else R.string.listing_categories_to_top))
                }
            }
            if (placement == ListingCategoryPlacement.Top) {
                ListingCategoryRow(categories, effectiveCategory, vm::onCategorySelected, categoryLabel)
            }
            Row(Modifier.fillMaxWidth().weight(1f)) {
                if (placement == ListingCategoryPlacement.Rail) {
                    ListingCategoryRail(categories, effectiveCategory, vm::onCategorySelected, categoryLabel)
                }
                Box(Modifier.weight(1f).fillMaxSize()) {
        // A cold load with nothing to show gets a skeleton grid instead of a
        // bare spinner: the page keeps its shape and does not flash an empty
        // state that is immediately replaced by cards.
        if (shown.isEmpty() && loading) {
            SkeletonGrid(columns = columns, gap = cardGap)
        } else if (shown.isEmpty() && cards.isNotEmpty() && visible.isEmpty()) {
            EmptyState(
                onAddSource = { blockingOpen = true },
                title = R.string.content_blocked,
                body = R.string.content_blocked_list_hint,
                action = R.string.content_blocking,
            )
        } else if (showPager && state.listingHadRows && cards.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.filtered_empty_body))
            }
        } else if (shown.isEmpty() && cards.isEmpty() && !state.listingHadRows && showCategories &&
            state.tab == Tab.Home && state.listingAvailability != ListingAvailability.NotLoaded) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.home_no_results))
            }
        } else if (shown.isEmpty()) {
            EmptyState(
                onAddSource = { vm.onTab(Tab.Plugins) },
                filtered = showCategories && visible.isNotEmpty() && filterCount > 0,
                onClearFilters = clearFilters,
                icon = emptyIcon,
            )
        } else {
            val itemKeys = remember(cards, shown) { listingItemKeys(cards, shown) }
            val gridState = if (showCategories) {
                key(state.tab, state.activePluginId, state.activePlugin?.installationId, state.page, state.query) {
                    rememberLazyGridState()
                }
            } else rememberLazyGridState()
            LazyVerticalGrid(
                state = gridState,
                columns = columns,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 12.dp, vertical = 8.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(cardGap),
            ) {
                if (header != null) {
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        header()
                    }
                }
                itemsIndexed(shown, key = { index, _ -> itemKeys[index] }) { _, card ->
                    val thumb = if (state.settings.showImages && !state.temporary) {
                        thumbnailFile(state.thumbnails[MediaIdentity.key(card)])
                    } else null
                    ContentPalette(palette, state.settings) {
                        Column {
                            if (layout != null) PresetCard(card, layout, { if (showCategories && state.tab == Tab.Home) vm.openCatalogCard(state, card) else vm.openCard(card) }, { vm.onFavoriteCard(card) },
                                MediaIdentity.favoriteKey(card) in favoriteIds, thumb, compact = compact)
                            else VideoCard(
                                card = card,
                                isFavorite = MediaIdentity.favoriteKey(card) in favoriteIds,
                                thumbFile = thumb,
                                onOpen = { if (showCategories && state.tab == Tab.Home) vm.openCatalogCard(state, card) else vm.openCard(card) },
                                onFavorite = { vm.onFavoriteCard(card) },
                                statusLabel = if (showStatus) {
                                    val id = state.favoriteStatuses[MediaIdentity.favoriteKey(card)].orEmpty()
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
                                onStatusClick = if (showStatus) ({ statusCardId = MediaIdentity.favoriteKey(card) }) else null,
                                compact = compact,
                                opening = state.activePluginId == card.sourceId && state.openingCardId == card.id,
                            )
                            if (showCategories && state.tab == Tab.Home && state.activePlugin?.manifest?.site?.catalogDetailV1?.directPlay == true) {
                                TextButton(onClick = { vm.playCatalogCard(state, card) }) {
                                    Text(stringResource(R.string.player_play))
                                }
                            }
                        }
                    }
                }
                if (paged) {
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                        Pager(page = state.page, loading = loading, onPrev = vm::previousPage, onNext = vm::nextPage)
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
            }
        }
    }
    if (paged && shown.isEmpty() && state.showEmptyPageNavigation) {
        Pager(page = state.page, loading = loading, onPrev = vm::previousPage, onNext = vm::nextPage)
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
private fun ListingCategoryRow(
    categories: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    label: (String) -> String,
) {
    LazyRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "") {
            FilterChip(
                selected = selected.isBlank(),
                onClick = { onSelect("") },
                modifier = Modifier.heightIn(min = 48.dp),
                label = { Text(stringResource(R.string.all_categories)) },
            )
        }
        items(categories, key = { it }) { category ->
            FilterChip(
                selected = selected == category,
                onClick = { onSelect(category) },
                modifier = Modifier.widthIn(max = 280.dp).heightIn(min = 48.dp),
                label = { Text(label(category), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

@Composable
private fun ListingCategoryRail(
    categories: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    label: (String) -> String,
) {
    LazyColumn(
        Modifier.width(168.dp).padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Text(
                stringResource(R.string.browse_category),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            FilterChip(
                selected = selected.isBlank(),
                onClick = { onSelect("") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                label = { Text(stringResource(R.string.all_categories)) },
            )
        }
        items(categories, key = { it }) { category ->
            FilterChip(
                selected = selected == category,
                onClick = { onSelect(category) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                label = { Text(label(category), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

@Composable
internal fun EmptyState(
    onAddSource: () -> Unit,
    filtered: Boolean = false,
    onClearFilters: () -> Unit = {},
    @androidx.annotation.StringRes title: Int = R.string.empty_title,
    @androidx.annotation.StringRes body: Int = R.string.empty_body,
    @androidx.annotation.StringRes action: Int = R.string.add_source,
    icon: ImageVector = Icons.Filled.GridView,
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
                        imageVector = if (filtered) Icons.Filled.FilterList else icon,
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
private fun Pager(page: Int, loading: Boolean, onPrev: () -> Unit, onNext: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        FilledTonalButton(onClick = onPrev, enabled = !loading && page > 1) { Text(stringResource(R.string.previous)) }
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
        FilledTonalButton(onClick = onNext, enabled = !loading && page < Int.MAX_VALUE) { Text(stringResource(R.string.next)) }
    }
}
