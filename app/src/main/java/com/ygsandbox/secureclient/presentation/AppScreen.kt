package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.flow.collectLatest

private data class NavItem(val tab: Tab, val label: String, val icon: ImageVector)

private data class PlayTarget(val url: String, val title: String, val allowed: List<String>)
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
    var playerTarget by remember { mutableStateOf<PlayTarget?>(null) }
    var localTarget by remember { mutableStateOf<LocalTarget?>(null) }

    LaunchedEffect(Unit) {
        vm.effects.collectLatest { effect ->
            when (effect) {
                is Effect.Toast -> snackbar.showSnackbar(effect.text)
                is Effect.OpenPlayer -> playerTarget = PlayTarget(effect.url, effect.title, effect.allowed)
                is Effect.OpenLocalPlayer -> localTarget = LocalTarget(effect.path, effect.title)
                Effect.PickPluginFile -> onPickPluginFile()
            }
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    // The system back key would otherwise finish the activity and leave the
    // app; step out of the current overlay first, matching the on-screen Back.
    BackHandler(enabled = localTarget != null) { localTarget = null }
    BackHandler(enabled = localTarget == null && playerTarget != null) { playerTarget = null }
    BackHandler(enabled = localTarget == null && playerTarget == null && state.detail != null) {
        vm.closeDetail()
    }

    if (localTarget != null) {
        LocalPlayerScreen(
            path = localTarget!!.path,
            autoplay = state.settings.autoplay,
            onBack = { localTarget = null },
            modifier = modifier,
        )
        return
    }
    if (playerTarget != null) {
        PlayerScreen(
            url = playerTarget!!.url,
            allowed = playerTarget!!.allowed,
            autoplay = state.settings.autoplay,
            onBack = { playerTarget = null },
            modifier = modifier,
        )
        return
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = { AppTopBar(state = state, vm = vm) },
        bottomBar = { BottomNav(state = state, onTab = vm::onTab) },
    ) { padding ->
        Box(modifier = Modifier.padding(padding)) {
            val detail = state.detail
            if (detail != null) {
                DetailScreen(
                    detail = detail,
                    preferredQuality = state.settings.quality,
                    isFavorite = detail.id in state.favoriteIds,
                    isWatched = detail.id in state.watchedIds,
                    onFavorite = { vm.onFavorite(detail.id) },
                    onWatched = { vm.onWatched(detail.id, it) },
                    onPlay = vm::playSource,
                    onDownload = vm::downloadSource,
                    onOpenRelated = vm::openDetail,
                )
            } else {
                // Crossfade between destinations so tab changes glide instead
                // of snapping. The detail overlay above stays outside so it is
                // not replayed on every tab switch.
                Crossfade(targetState = state.tab, label = "tab-content") { tab ->
                    when (tab) {
                        Tab.Home, Tab.Search -> ListingScreen(state = state, vm = vm)
                        Tab.Favorites -> FavoriteScreen(state = state, vm = vm)
                        Tab.History -> HistoryScreen(state = state, vm = vm)
                        Tab.Downloads -> DownloadScreen(state = state, vm = vm)
                        Tab.Plugins -> PluginScreen(state = state, vm = vm)
                        Tab.Settings -> SettingsScreen(
                            state = state,
                            vm = vm,
                            currentLanguage = currentLanguage,
                            onLanguageChanged = onLanguageChanged,
                        )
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
    val title = when {
        state.detail != null -> "Details"
        else -> when (state.tab) {
            Tab.Home -> "Home"
            Tab.Search -> "Search"
            Tab.Favorites -> "Saved"
            Tab.History -> "History"
            Tab.Downloads -> "Offline"
            Tab.Plugins -> "Sources"
            Tab.Settings -> "Settings"
        }
    }
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            if (state.detail != null) {
                IconButton(onClick = vm::closeDetail) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        },
        actions = {
            Box {
                IconButton(onClick = { expanded = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "More")
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Sources") },
                        onClick = { expanded = false; vm.onTab(Tab.Plugins) },
                    )
                    DropdownMenuItem(
                        text = { Text("Settings") },
                        onClick = { expanded = false; vm.onTab(Tab.Settings) },
                    )
                }
            }
        },
    )
}

@Composable
private fun BottomNav(state: AppState, onTab: (Tab) -> Unit) {
    // Five primary destinations; Sources and Settings live in the top-bar
    // overflow. M3 recommends 3-5 primary destinations and this keeps icons
    // distinct and touch targets uncramped on small screens.
    val items = listOf(
        NavItem(Tab.Home, "Home", Icons.Filled.Home),
        NavItem(Tab.Search, "Search", Icons.Filled.Search),
        NavItem(Tab.Favorites, "Saved", Icons.Filled.Star),
        NavItem(Tab.History, "History", Icons.Filled.History),
        NavItem(Tab.Downloads, "Offline", Icons.Filled.Download),
    )
    NavigationBar {
        items.forEach { item ->
            val selected = state.tab == item.tab
            // Spring-scale the icon when its tab becomes active — a small,
            // tactile cue that the tap registered and the tab changed.
            val iconScale by animateFloatAsState(
                targetValue = if (selected) 1.15f else 1f,
                animationSpec = spring(),
                label = "tab-icon",
            )
            NavigationBarItem(
                selected = selected,
                onClick = { onTab(item.tab) },
                icon = { Icon(item.icon, contentDescription = item.label, modifier = Modifier.scale(iconScale)) },
                label = { Text(item.label) },
            )
        }
    }
}
