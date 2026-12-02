package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.flow.collectLatest

private data class NavItem(val tab: Tab, val label: String, val icon: ImageVector)

private data class PlayTarget(val url: String, val title: String, val allowed: List<String>)

@Composable
fun AppScreen(state: AppState, vm: AppViewModel, modifier: Modifier = Modifier) {
    val snackbar = remember { SnackbarHostState() }
    var playerTarget by remember { mutableStateOf<PlayTarget?>(null) }
    var favoriteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var watchedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(Unit) {
        vm.effects.collectLatest { effect ->
            when (effect) {
                is Effect.Toast -> snackbar.showSnackbar(effect.text)
                is Effect.OpenPlayer -> playerTarget = PlayTarget(effect.url, effect.title, effect.allowed)
            }
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    // Refresh the id sets whenever the screen state changes so card icons stay
    // in sync after favorites/watched toggles.
    LaunchedEffect(state.favorites, state.cards) {
        favoriteIds = state.favorites.map { it.id }.toSet()
        watchedIds = state.watchedIds
    }

    // The system back key would otherwise finish the activity and leave the
    // app; step out of the current overlay first, matching the on-screen Back.
    BackHandler(enabled = playerTarget != null) { playerTarget = null }
    BackHandler(enabled = playerTarget == null && state.detail != null) {
        vm.closeDetail()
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
        bottomBar = { BottomNav(state = state, onTab = vm::onTab) },
    ) { padding ->
        Box(modifier = Modifier.padding(padding)) {
            val detail = state.detail
            if (detail != null) {
                DetailScreen(
                    detail = detail,
                    isFavorite = detail.id in favoriteIds,
                    isWatched = detail.id in watchedIds,
                    onBack = vm::closeDetail,
                    onFavorite = { vm.onFavorite(detail.id) },
                    onWatched = { vm.onWatched(detail.id, it) },
                    onPlay = vm::playSource,
                )
            } else {
                when (state.tab) {
                    Tab.Home, Tab.Search -> ListingScreen(state = state, vm = vm)
                    Tab.Favorites -> FavoriteScreen(state = state, vm = vm)
                    Tab.History -> HistoryScreen(state = state, vm = vm)
                    Tab.Plugins -> PluginScreen(state = state, vm = vm)
                    Tab.Settings -> SettingsScreen(state = state, vm = vm)
                }
            }
        }
    }
}

@Composable
private fun BottomNav(state: AppState, onTab: (Tab) -> Unit) {
    val items = listOf(
        NavItem(Tab.Home, "Home", Icons.Filled.Home),
        NavItem(Tab.Search, "Search", Icons.Filled.Search),
        NavItem(Tab.Favorites, "Saved", Icons.Filled.Star),
        NavItem(Tab.History, "History", Icons.Filled.History),
        NavItem(Tab.Plugins, "Plugins", Icons.Filled.Settings),
        NavItem(Tab.Settings, "Settings", Icons.Filled.Settings),
    )
    NavigationBar {
        items.forEach { item ->
            NavigationBarItem(
                selected = state.tab == item.tab,
                onClick = { onTab(item.tab) },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label) },
            )
        }
    }
}
