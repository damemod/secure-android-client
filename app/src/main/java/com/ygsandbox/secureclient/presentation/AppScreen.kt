package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.History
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.ygsandbox.secureclient.R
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
    val appContext = LocalContext.current
    var playerTarget by remember { mutableStateOf<PlayTarget?>(null) }
    var localTarget by remember { mutableStateOf<LocalTarget?>(null) }

    LaunchedEffect(Unit) {
        vm.effects.collectLatest { effect ->
            when (effect) {
                is Effect.Toast -> snackbar.showSnackbar(effect.text.resolve(appContext))
                is Effect.OpenPlayer -> playerTarget = PlayTarget(effect.url, effect.title, effect.allowed)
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

    if (state.showOnboarding) {
        OnboardingScreen(onDone = vm::finishOnboarding, modifier = modifier)
        return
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
            // Animate the detail layer too: a card tap now reads as pushing into
            // a detail page rather than an instant swap. Keying on the boolean
            // (not the Detail instance) avoids replaying the animation when the
            // optimistic placeholder is replaced by the real document.
            AnimatedContent(
                targetState = detail != null,
                transitionSpec = {
                    (slideInHorizontally(animationSpec = tween(240)) { it / 12 } + fadeIn(tween(180))) togetherWith
                        (fadeOut(tween(120)))
                },
                label = "detail-layer",
            ) { showingDetail ->
                if (showingDetail && detail != null) {
                    DetailScreen(
                        detail = detail,
                        preferredQuality = state.settings.quality,
                        isFavorite = detail.id in state.favoriteIds,
                        isWatched = detail.id in state.watchedIds,
                        loading = state.detailLoading,
                        onFavorite = { vm.onFavorite(detail.id) },
                        onWatched = { vm.onWatched(detail.id, it) },
                        onPlay = vm::playSource,
                        onDownload = vm::downloadSource,
                        onOpenRelated = vm::openDetail,
                    )
                } else {
                    // Directional slide + fade: the new tab follows the direction
                    // of travel in the nav order, which reads as continuous motion
                    // rather than the flat cross-dissolve. A short 1/8-screen shift
                    // keeps it snappy and avoids fighting nested scrolling lists.
                    AnimatedContent(
                        targetState = state.tab,
                        transitionSpec = {
                            val forward = targetState.ordinal >= initialState.ordinal
                            (
                                slideInHorizontally(animationSpec = tween(260)) { full ->
                                    if (forward) full / 8 else -full / 8
                                } + fadeIn(animationSpec = tween(200))
                            ) togetherWith (
                                slideOutHorizontally(animationSpec = tween(260)) { full ->
                                    if (forward) -full / 8 else full / 8
                                } + fadeOut(animationSpec = tween(160))
                            )
                        },
                        label = "tab-content",
                    ) { tab ->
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
            Tab.Downloads -> stringResource(R.string.nav_offline)
            Tab.Plugins -> stringResource(R.string.nav_sources)
            Tab.Settings -> stringResource(R.string.settings)
        }
    }
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            if (state.detail != null) {
                IconButton(onClick = vm::closeDetail) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                }
            }
        },
        actions = {
            // History is a top-right shortcut on Home; it also lives in the
            // settings hub and overflow for every other destination.
            if (state.detail == null && state.tab == Tab.Home) {
                // Density shortcut lives at the top-right of Home so card layout
                // can be changed without a trip to Settings. The full control
                // stays in Settings too; both write the same preference.
                Box {
                    IconButton(onClick = { densityExpanded = true }) {
                        Icon(Icons.Filled.GridView, contentDescription = stringResource(R.string.card_density))
                    }
                    DropdownMenu(expanded = densityExpanded, onDismissRequest = { densityExpanded = false }) {
                        listOf("compact" to R.string.density_compact, "cozy" to R.string.density_cozy, "roomy" to R.string.density_roomy)
                            .forEach { (value, labelRes) ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(labelRes)) },
                                    leadingIcon = {
                                        if (state.layoutDensity == value) {
                                            Icon(Icons.Filled.Check, contentDescription = null)
                                        }
                                    },
                                    onClick = { densityExpanded = false; vm.onLayoutDensityChanged(value) },
                                )
                            }
                    }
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
                    // Home already exposes History as a top-right shortcut; a
                    // second copy here is a duplicate tap target. Other tabs
                    // have no such shortcut, so they keep this entry.
                    if (state.detail != null || state.tab != Tab.Home) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.nav_history)) },
                            onClick = { expanded = false; vm.onTab(Tab.History) },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.nav_offline)) },
                        onClick = { expanded = false; vm.onTab(Tab.Downloads) },
                    )
                    // Settings is a primary bottom-nav destination; repeating
                    // it in the overflow adds noise without adding reach.
                }
            }
        },
    )
}

@Composable
private fun BottomNav(state: AppState, onTab: (Tab) -> Unit) {
    // Four primary destinations following Material 3 guidance; Sources,
    // History and Offline are reachable from the top bar / settings hub.
    val items = listOf(
        NavItem(Tab.Home, stringResource(R.string.nav_home), Icons.Filled.Home),
        NavItem(Tab.Search, stringResource(R.string.nav_search), Icons.Filled.Search),
        NavItem(Tab.Favorites, stringResource(R.string.nav_saved), Icons.Filled.Star),
        NavItem(Tab.Settings, stringResource(R.string.settings), Icons.Filled.Settings),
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
