package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.model.Card
import kotlinx.coroutines.flow.collectLatest

private data class NavItem(val tab: Tab, val label: String, val icon: ImageVector)

private data class PlayTarget(
    val url: String, val title: String, val allowed: List<String>, val identity: String,
    val related: List<Card>, val canSearch: Boolean, val sourceId: String,
)
private data class LocalTarget(val path: String, val title: String)

@Composable
fun AppScreen(
    state: AppState,
    vm: AppViewModel,
    onPickPluginFile: () -> Unit = {},
    currentLanguage: String = "system",
    onLanguageChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val snackbar = remember { SnackbarHostState() }
    val appContext = LocalContext.current
    var playerTarget by remember { mutableStateOf<PlayTarget?>(null) }
    var localTarget by remember { mutableStateOf<LocalTarget?>(null) }

    LaunchedEffect(Unit) {
        vm.effects.collectLatest { effect ->
            when (effect) {
                is Effect.Toast -> snackbar.showSnackbar(effect.text.resolve(appContext))
                is Effect.OpenPlayer -> {
                    playerTarget = PlayTarget(
                        effect.url, effect.title, effect.allowed, effect.playbackIdentity,
                        effect.related, effect.canSearch, effect.sourceId,
                    )
                }
                is Effect.OpenLocalPlayer -> localTarget = LocalTarget(effect.path, effect.title)
                Effect.PickPluginFile -> onPickPluginFile()
            }
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it.resolve(appContext))
            vm.consumeMessage()
        }
    }

    // The system back key would otherwise finish the activity and leave the
    // app; step out of the current overlay first, matching the on-screen Back.
    // The onboarding flow is also an overlay: back must skip it, not exit the app.
    BackHandler(enabled = state.showOnboarding) { vm.finishOnboarding() }
    BackHandler(enabled = !state.showOnboarding && localTarget != null) { localTarget = null }
    BackHandler(enabled = !state.showOnboarding && localTarget == null && playerTarget != null) {
        playerTarget = null
    }
    BackHandler(enabled = !state.showOnboarding && localTarget == null && playerTarget == null && state.detail != null) {
        vm.closeDetail()
    }

    BackHandler(
        enabled = !state.showOnboarding && localTarget == null && playerTarget == null &&
            state.detail == null && state.tab == Tab.Search,
    ) {
        vm.onTab(Tab.Home)
    }

    if (state.showOnboarding) {
        OnboardingScreen(onDone = vm::finishOnboarding, modifier = modifier)
        return
    }

    if (localTarget != null) {
        LocalPlayerScreen(
            path = localTarget!!.path,
            title = localTarget!!.title,
            autoplay = state.settings.autoplay,
            onBack = { localTarget = null },
            modifier = modifier,
        )
        return
    }
    if (playerTarget != null) {
        PlayerScreen(
            url = playerTarget!!.url,
            title = playerTarget!!.title,
            allowed = playerTarget!!.allowed,
            playbackIdentity = playerTarget!!.identity,
            related = playerTarget!!.related,
            canSearchRelated = playerTarget!!.canSearch,
            onSearchRelated = { title ->
                val sourceId = playerTarget?.sourceId.orEmpty()
                if (vm.searchMetadataForSource(sourceId, title)) playerTarget = null
            },
            autoplay = state.settings.autoplay,
            onBack = { playerTarget = null },
            modifier = modifier,
        )
        return
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = maxWidth >= 760.dp
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = { AppTopBar(state = state, vm = vm) },
            bottomBar = {
                if (!wide) PrimaryNavigation(state.tab, vm::onTab, wide = false)
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (wide) PrimaryNavigation(state.tab, vm::onTab, wide = true)
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    val detail = state.detail
                    val contentWidth = when {
                        detail != null -> 840.dp
                        state.tab in listOf(Tab.Plugins, Tab.Subscriptions, Tab.Settings, Tab.Downloads) -> 720.dp
                        else -> 1180.dp
                    }
                    Box(Modifier.widthIn(max = contentWidth).fillMaxSize()) {
                        if (detail != null) {
                            val visibleDetail = remember(detail, state.settings.blockedTerms, state.settings.blockedTags, state.settings.blockedAuthors) {
                                detail.copy(related = BlockedContent(state.settings).visible(detail.related))
                            }
                            val detailId = state.detailOriginId.ifBlank { detail.id }
                            val detailKey = com.ygsandbox.secureclient.domain.model.MediaIdentity.key(state.activePluginId, detailId)
                            DetailScreen(
                                detail = visibleDetail,
                                preferredQuality = state.settings.quality,
                                isFavorite = detailKey in state.favoriteIds,
                                isWatched = detailKey in state.watchedIds,
                                loading = state.detailLoading,
                                onFavorite = { vm.onFavorite(state.activePluginId, detailId) },
                                onWatched = { vm.onWatched(state.activePluginId, detailId, it) },
                                onPlay = vm::playSource,
                                onDownload = vm::downloadSource,
                                onSearchMetadata = vm::searchMetadata,
                                onSubscribe = vm::subscribe,
                                onBlockMetadata = vm::blockMetadata,
                                onUnsubscribe = vm::removeSubscription,
                                canSearchMetadata = state.activePlugin?.manifest?.site?.endpoints?.containsKey("search") == true,
                                subscriptions = state.settings.subscriptions,
                                sourceId = state.activePluginId,
                                blockedTags = state.settings.blockedTags,
                                blockedAuthors = state.settings.blockedAuthors,
                            )
                        } else {
                            // Dispose the previous screen before drawing the new
                            // destination. Both read a single app snapshot.
                            androidx.compose.runtime.key(state.tab) {
                                when (state.tab) {
                                    Tab.Home, Tab.Search -> ListingScreen(state, vm)
                                    Tab.Favorites -> FavoriteScreen(state, vm)
                                    Tab.History -> HistoryScreen(state, vm)
                                    Tab.Downloads -> DownloadScreen(state, vm)
                                    Tab.Plugins -> PluginScreen(state, vm)
                                    Tab.Subscriptions -> SubscriptionsScreen(state, vm)
                                    Tab.Settings -> SettingsScreen(state, vm, currentLanguage, onLanguageChanged)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppTopBar(state: AppState, vm: AppViewModel) {
    var expanded by remember { mutableStateOf(false) }
    var densityExpanded by remember { mutableStateOf(false) }
    val title = when {
        state.detail != null -> stringResource(R.string.nav_details)
        else -> when (state.tab) {
            Tab.Home -> stringResource(R.string.nav_home)
            Tab.Search -> stringResource(R.string.nav_search)
            Tab.Favorites -> stringResource(R.string.nav_saved)
            Tab.History -> stringResource(R.string.nav_history)
            Tab.Downloads -> stringResource(R.string.offline_library)
            Tab.Plugins -> stringResource(R.string.nav_sources)
            Tab.Subscriptions -> stringResource(R.string.nav_subscriptions)
            Tab.Settings -> stringResource(R.string.settings)
        }
    }
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            if (state.detail != null || state.tab == Tab.Search) {
                val isDetail = state.detail != null
                IconButton(onClick = { if (isDetail) vm.closeDetail() else vm.onTab(Tab.Home) }) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(if (isDetail) R.string.back else R.string.back_to_home),
                    )
                }
            }
        },
        actions = {
            val isHome = state.detail == null && state.tab == Tab.Home
            if (isHome) {
                FilledTonalIconButton(onClick = vm::openSearch) {
                    Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search))
                }
                IconButton(onClick = { vm.onTab(Tab.History) }) {
                    Icon(Icons.Filled.History, contentDescription = stringResource(R.string.nav_history))
                }
            }
            Box {
                IconButton(onClick = { expanded = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.nav_more))
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.nav_sources)) },
                        onClick = { expanded = false; vm.onTab(Tab.Plugins) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.nav_subscriptions)) },
                        onClick = { expanded = false; vm.onTab(Tab.Subscriptions) },
                    )
                    if (isHome) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.card_density)) },
                            leadingIcon = { Icon(Icons.Filled.GridView, contentDescription = null) },
                            onClick = { expanded = false; densityExpanded = true },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.nav_history)) },
                            onClick = { expanded = false; vm.onTab(Tab.History) },
                        )
                    }
                }
                if (isHome) {
                    DropdownMenu(expanded = densityExpanded, onDismissRequest = { densityExpanded = false }) {
                        listOf(
                            "compact" to R.string.density_compact,
                            "cozy" to R.string.density_cozy,
                            "roomy" to R.string.density_roomy,
                        ).forEach { (value, label) ->
                            DropdownMenuItem(
                                text = { Text(stringResource(label)) },
                                leadingIcon = {
                                    if (state.layoutDensity == value) Icon(Icons.Filled.Check, contentDescription = null)
                                },
                                onClick = { densityExpanded = false; vm.onLayoutDensityChanged(value) },
                            )
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun PrimaryNavigation(tab: Tab, onTab: (Tab) -> Unit, wide: Boolean) {
    val selectedTab = if (tab == Tab.Search) Tab.Home else tab
    val items = listOf(
        NavItem(Tab.Home, stringResource(R.string.nav_home), Icons.Filled.Home),
        NavItem(Tab.Favorites, stringResource(R.string.nav_saved), Icons.Filled.Star),
        NavItem(Tab.Downloads, stringResource(R.string.nav_offline), Icons.Filled.Download),
        NavItem(Tab.Settings, stringResource(R.string.settings), Icons.Filled.Settings),
    )
    if (wide) {
        NavigationRail(Modifier.fillMaxHeight()) {
            Column(Modifier.fillMaxHeight().verticalScroll(rememberScrollState())) {
                items.forEach { item ->
                    NavigationRailItem(
                        selected = selectedTab == item.tab,
                        onClick = { onTab(item.tab) },
                        icon = { NavigationIcon(item.icon, selectedTab == item.tab) },
                        label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
    } else {
        NavigationBar {
            items.forEach { item ->
                NavigationBarItem(
                    selected = selectedTab == item.tab,
                    onClick = { onTab(item.tab) },
                    icon = { NavigationIcon(item.icon, selectedTab == item.tab) },
                    label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

@Composable
private fun NavigationIcon(icon: ImageVector, selected: Boolean) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.12f else 1f,
        animationSpec = spring(),
        label = "tab-icon",
    )
    Icon(icon, contentDescription = null, modifier = Modifier.scale(scale))
}
