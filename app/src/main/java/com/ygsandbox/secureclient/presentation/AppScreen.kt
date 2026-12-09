package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.HomeShortcuts
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.model.PluginKind

import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import android.app.Activity
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.domain.usecase.ReferenceKind
import com.ygsandbox.secureclient.domain.usecase.EpisodeSelection
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.view.WindowCompat

private data class NavItem(val tab: Tab, val label: String, val icon: ImageVector)

private data class PlayTarget(
    val url: String, val title: String, val authorization: DownloadAuthorization, val identity: String,
    val related: List<Card>, val source: InstalledPlugin, val sourceId: String, val detailOriginId: String,
)
private data class LocalTarget(val record: com.ygsandbox.secureclient.domain.model.DownloadRecord)

// On Android 15 the target-35 window draws under transparent system bars.
// That path needs protection drawn behind the insets, not a legacy window color.
@Suppress("DEPRECATION")
@Composable
private fun FittedSystemBars(playing: Boolean) {
    if (Build.VERSION.SDK_INT >= 35) return
    val window = (LocalContext.current as? Activity)?.window ?: return
    val background = if (playing) Color.Black else MaterialTheme.colorScheme.surface
    LaunchedEffect(window, background) {
        window.statusBarColor = background.toArgb()
        window.navigationBarColor = background.toArgb()
        // Choose whichever of black/white has higher contrast on the opaque surface.
        val l = background.luminance() + 0.05f
        val darkIcons = l / 0.05f > 1.05f / l
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = darkIcons
            isAppearanceLightNavigationBars = darkIcons
        }
    }
}

@Composable
fun AppScreen(
    state: AppState,
    vm: AppViewModel,
    onPickPluginFile: () -> Unit = {},
    currentLanguage: String = "system",
    onLanguageChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (state.startup != Startup.Ready) {
        FittedSystemBars(playing = false)
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (state.startup == Startup.Loading) CircularProgressIndicator()
            else Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val recoveryAvailable by vm.sourceRegistry.canRecover.collectAsStateWithLifecycle()
                Text(stringResource(R.string.startup_read_failed))
                FilledTonalButton(onClick = vm::retryStartup) { Text(stringResource(R.string.startup_retry)) }
                RegistryRecoveryNotice(vm.sourceRegistry)
                if (recoveryAvailable) RegistryRecoveryPanel(vm.sourceRegistry)
            }
        }
        return
    }
    val catalogPage = state.activePlugin?.manifest?.site?.catalogDetailV1
    val catalogStateHolder = androidx.compose.runtime.key(state.activePlugin?.bindingIdentity(), catalogPage?.id, state.sessionEpoch) {
        if (state.tab == Tab.Home && catalogPage != null) androidx.compose.runtime.saveable.rememberSaveableStateHolder() else null
    }
    // The catalog composition is absent while detail or playback is shown.
    // Keep the local visit history in this window, scoped to the active installation and session.
    val catalogLocalPlan = state.localHomePages()
    val catalogStack = if (catalogStateHolder != null && catalogLocalPlan != null) {
        remember(state.activePlugin?.bindingIdentity(), state.sessionEpoch, catalogLocalPlan) {
            catalogLocalPlan.createNavigationStack()
        }
    } else null
    val catalogFilters = if (catalogStateHolder != null) {
        val key = state.activePlugin?.bindingIdentity()
        val title = remember(key, catalogPage?.id, state.sessionEpoch, state.homePage) { mutableStateOf("") }
        val order = remember(key, catalogPage?.id, state.sessionEpoch) { mutableStateOf<ListingOrder>(ListingOrder.Original) }
        remember(title, order) { CatalogFilterMemory(title, order) }
    } else null
    val snackbar = remember { SnackbarHostState() }
    val notices = rememberCoroutineScope()
    val appContext = LocalContext.current
    var playerTarget by remember { mutableStateOf<PlayTarget?>(null) }
    var localTarget by remember { mutableStateOf<LocalTarget?>(null) }
    var settingsSection by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    LaunchedEffect(state.tab, state.detail) {
        if (state.tab != Tab.Settings || state.detail != null) settingsSection = null
    }
    FittedSystemBars(playing = !state.showOnboarding && (localTarget != null || playerTarget != null))

    LaunchedEffect(Unit) {
        vm.effects.collectLatest { effect ->
            when (effect) {
                is Effect.Toast -> snackbar.showSnackbar(effect.text.resolve(appContext))
                is Effect.OpenLocalPlayer -> localTarget = LocalTarget(effect.record)
                Effect.PickPluginFile -> onPickPluginFile()
            }
        }
    }

    LaunchedEffect(state.pendingPlayer, state.detail) {
        val request = state.pendingPlayer ?: return@LaunchedEffect
        if (vm.consumePlayer(request)) playerTarget = PlayTarget(
            request.url, request.title, request.authorization, request.playbackIdentity,
            request.related, request.source, request.sourceId, request.detailOriginId,
        )
    }

    // A catalog-card playback consumes pendingPlayer and lives only in this
    // composition's playerTarget. If the Activity is recreated while the ViewModel
    // survives, there is no playerTarget to restore: leave no half state where the
    // list is shown but the detail toolbar claims a catalog playback. Ordinary
    // detail rebuilds (catalogPlayback == false) are untouched.
    LaunchedEffect(playerTarget, state.pendingPlayer, state.catalogPlayback) {
        if (playerTarget == null && state.pendingPlayer == null && state.catalogPlayback) {
            vm.closeDetail()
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
    BackHandler(enabled = !state.showOnboarding && localTarget == null && playerTarget == null && state.detail != null) {
        vm.backFromDetail()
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

    val progressPermission = remember(vm, state.temporary, state.sessionEpoch) {
        playbackProgressPermission(state.sessionEpoch.takeUnless { state.temporary }) {
            val latest = vm.state.value
            latest.sessionEpoch.takeUnless { latest.temporary }
        }
    }
    if (localTarget != null) {
        val local = requireNotNull(localTarget)
        var held by remember(local) { mutableStateOf<com.ygsandbox.secureclient.domain.model.LocalMediaSession?>(null) }
        LaunchedEffect(local) {
            vm.useDownload(local.record) { session ->
                held = session
                kotlinx.coroutines.awaitCancellation()
            }
            if (localTarget == local) localTarget = null
        }
        val session = held
        if (session == null) {
            BackHandler { localTarget = null }
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return
        }
        LocalPlayerScreen(
            session = session,
            allowProgress = !state.temporary,
            isProgressAllowed = progressPermission,
            title = local.record.title,
            playbackIdentity = PlaybackProgressPolicy.localIdentity(local.record),
            autoplay = state.settings.autoplay,
            onBack = { localTarget = null },
            modifier = modifier,
        )
        return
    }
    val detail = state.detail
    val plugin = state.activePlugin
    val episodes = remember(state.pluginRevision, plugin, detail, state.settings, state.detailOriginId) {
        detail?.let { EpisodeSelection.visible(plugin, it, state.settings, originId = state.detailOriginId) }.orEmpty()
    }
    var illustrated by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val recommendations = remember(state.pluginRevision, plugin, detail, state.settings, state.detailOriginId) {
        detail?.let { item -> EpisodeSelection.visible(plugin, item, state.settings,
            com.ygsandbox.secureclient.domain.usecase.ReferenceKind.Recommendation, state.detailOriginId).filterNot { it.id == state.detailOriginId } }.orEmpty()
    }
    val target = playerTarget
    val attached = remember(target) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val requestedImages = remember(target) { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(target) {
        attached.set(target != null)
        onDispose { attached.set(false); requestedImages.set(false) }
    }
    fun playerAction(): PlayerPlaybackAction? = target?.let { original ->
        PlayerPlaybackAction(original.source, original.detailOriginId, original.authorization) {
            attached.get() && playerTarget === original && localTarget == null
        }
    }
    val currentPlayer = target != null && target.authorization.isCurrent &&
        target.sourceId == state.activePluginId && target.detailOriginId == state.detailOriginId
    val scope = target?.authorization?.revoked
    var queue by remember(scope) { mutableStateOf(PlaybackQueue()) }
    var playRequested by remember(scope) { mutableStateOf<String?>(null) }
    val episodeRefs = remember(episodes) { episodes.map { QueueRef(it.id,it.title,ReferenceKind.Episode) } }
    val relatedRefs = remember(recommendations) { recommendations.map { QueueRef(it.id,it.title,ReferenceKind.Recommendation) } }
    fun clearQueue() {
        playRequested = null
        queue = queue.choose(ContinueMode.Stop)
    }
    fun stopQueue() {
        if (detail == null || playerAction()?.isCurrent(vm.state.value, detail) != true) return
        clearQueue()
        vm.cancelEpisodeSelection()
    }
    fun metadataActions(
        item: Detail,
        beforeOpen: () -> Unit = {},
        relatedGrant: DownloadAuthorization? = null,
    ): MetadataWorksActions? {
        val source = plugin ?: return null
        val site = source.manifest.site ?: return null
        if (!source.enabled || !source.domainConfirmed) return null
        return MetadataWorksActions(
            PackIdentity(source.manifest.id, source.installationId, source.checksum),
            state.detailOriginId, site.endpoints.containsKey("detail"), BlockedContent(state.settings),
            supports = { it.resolve(site, item) != null },
            load = { lookup, requests, result -> vm.loadMetadataWorks(source, item, lookup, requests, result) },
            open = { card -> vm.openMetadataWork(source, item, card, beforeOpen) },
            searchRelated = relatedGrant?.takeIf { HomeShortcuts.canSearch(source) }?.let { grant ->
                { title ->
                    val submitted = vm.searchPlaybackRelated(source, grant, state.detailOriginId, title)
                    if (submitted) {
                        // The search already dismissed the detail and cancelled its requests.
                        clearQueue()
                        playerTarget = null
                    }
                    submitted
                }
            },
        )
    }
    val missingReferenceText = stringResource(R.string.queue_reference_missing)
    fun advance(manual: Boolean) {
        if (!currentPlayer || detail == null || vm.state.value.episodeLoading || (!manual && queue.mode == ContinueMode.Stop)) return
        val action = playerAction() ?: return
        if (!action.isCurrent(vm.state.value, detail)) return
        val current = state.detailOriginId
        val row = queue.next(current, episodeRefs, relatedRefs, manual)
        if (row == null) {
            val missing = queue.referenceMissing(current, episodeRefs, relatedRefs, manual)
            stopQueue()
            if (missing) notices.launch { snackbar.showSnackbar(missingReferenceText) }
            return
        }
        vm.selectPlayerReference(detail, row.id, row.kind, action, onAccepted = { playRequested = row.id }) { success ->
            if (success) queue = queue.advanced(current, row, manual)
            else { playRequested = null; queue = queue.choose(ContinueMode.Stop) }
        }
    }
    val rows: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
        if (detail != null && (target == null || currentPlayer)) recommendationRows(
            "${state.pluginRevision}:${state.activePluginId}:${state.detailOriginId}", recommendations, illustrated && !state.temporary && state.settings.showImages, !state.temporary && state.settings.showImages,
            enabled = !state.episodeLoading, toggle = { illustrated = !illustrated },
            image = { vm.recommendationImage(detail, it) },
            select = { if (target != null) stopQueue(); vm.selectEpisode(detail, it, target != null, com.ygsandbox.secureclient.domain.usecase.ReferenceKind.Recommendation) },
        )
    }
    if (target != null) {
        val episodePicker: (@Composable ((Boolean) -> Unit) -> Unit)? =
            if (detail != null && target.authorization.isCurrent &&
                target.sourceId == state.activePluginId && target.detailOriginId == state.detailOriginId
            ) {
                { onOpen ->
                    EpisodePicker(
                        episodes = episodes,
                        currentId = state.detailOriginId,
                        loading = state.episodeLoading,
                        onSelect = { id ->
                            playerAction()?.let { action ->
                                vm.selectPlayerReference(detail, id, ReferenceKind.Episode, action, onAccepted = ::clearQueue)
                            }
                        },
                        iconOnly = true,
                        onOpenChanged = onOpen,
                    )
                    QueueControls(queue, episodeRefs, relatedRefs, state.detailOriginId, !state.episodeLoading,
                        binding = if (state.temporary) null else SavedQueue.binding(plugin),
                        change = { next ->
                            if (playerAction()?.isCurrent(vm.state.value, detail) == true) {
                                if (next.mode == ContinueMode.Stop && queue.mode != ContinueMode.Stop) stopQueue()
                                queue = next
                            }
                        }, publishLocal = { publish ->
                            val epoch = state.sessionEpoch
                            playerAction()?.publishIfCurrent({ vm.state.value }, detail) {
                                val now = vm.state.value
                                if (!now.temporary && now.sessionEpoch == epoch) publish()
                            } == true
                        }, next = { advance(true) }, onOpenChanged = onOpen)
                }
            } else null
        val panelDetail = remember(currentPlayer, detail, state.settings) {
            detail?.takeIf { currentPlayer && !BlockedContent(state.settings).matches(it.title, it.tags, it.author) }
        }
        Box(modifier.fillMaxSize()) {
            PlayerScreen(
                url = target.url,
                title = target.title,
                authorization = target.authorization,
                allowProgress = !state.temporary,
                isProgressAllowed = progressPermission,
                playbackIdentity = target.identity,
                related = if (currentPlayer && plugin?.manifest?.site?.recommendations == null && plugin?.manifest?.site?.detailSections == null) BlockedContent(state.settings).visible(target.related) else emptyList(),
                detailDescription = panelDetail?.description.orEmpty(),
                detailTags = panelDetail?.tags.orEmpty(),
                detailAuthor = panelDetail?.author.orEmpty(),
                metadataWorks = panelDetail?.takeIf { target.source === plugin }?.let { item ->
                    metadataActions(
                        item,
                        beforeOpen = { stopQueue(); playerTarget = null },
                        relatedGrant = target.authorization,
                    )
                },
                isFavorite = com.ygsandbox.secureclient.domain.model.MediaIdentity
                    .favoriteKey(target.sourceId, target.detailOriginId) in state.favoriteIds,
                onFavorite = panelDetail?.let { playable ->
                    {
                        val snapshot = vm.state.value
                        if (playerAction()?.isCurrent(snapshot, playable) == true) {
                            vm.onFavorite(target.sourceId, target.detailOriginId)
                        }
                    }
                },
                recommendations = if (panelDetail != null) recommendations else emptyList(),
                recommendationEnabled = currentPlayer && !state.episodeLoading,
                recommendationImagesAllowed = !state.temporary && state.settings.showImages,
                onRecommendationImagesVisible = { requestedImages.set(it) },
                onRecommendationImagePreference = { illustrated = it },
                recommendationImage = { id ->
                    if (panelDetail == null) null else vm.recommendationImage(panelDetail, id) {
                        attached.get() && requestedImages.get() && target.authorization.isCurrent
                    }
                },
                onRecommendation = { id ->
                    if (panelDetail != null) {
                        playerAction()?.let { action ->
                            vm.selectPlayerReference(panelDetail, id, ReferenceKind.Recommendation, action, onAccepted = ::clearQueue)
                        }
                    }
                },
                sourceProfiles = if (panelDetail != null && target.source === plugin &&
                    target.source.manifest.site?.endpoints?.containsKey("related") == true &&
                    com.ygsandbox.secureclient.domain.model.isRelatedWorkIdentity(target.detailOriginId)
                ) {
                    {
                        androidx.compose.runtime.key(target, state.sessionEpoch, panelDetail) {
                            val boundAction = playerAction()
                            if (boundAction != null) PlayerRelatedProfiles(
                                vm, target.source, target.detailOriginId, panelDetail, boundAction,
                                state.settings, state.sessionEpoch, ::clearQueue,
                            )
                        }
                    }
                } else null,
                autoplay = state.settings.autoplay || playRequested == target.detailOriginId,
                onEnded = { advance(false) },
                onBackground = ::stopQueue,
                episodePicker = episodePicker,
                episodeSection = if (currentPlayer && panelDetail != null && episodes.isNotEmpty()) {
                    {
                        EpisodeRail(episodes, state.detailOriginId, state.episodeLoading) { id ->
                            playerAction()?.let { action ->
                                vm.selectPlayerReference(panelDetail, id, ReferenceKind.Episode, action, onAccepted = ::clearQueue)
                            }
                        }
                    }
                } else null,
                onBack = {
                    vm.cancelEpisodeSelection()
                    if (vm.state.value.catalogPlayback) vm.closeDetail()
                    playerTarget = null
                },
            )
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
        return
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = maxWidth >= 760.dp
        val navigatePrimary: (Tab) -> Unit = { tab ->
            if (tab == Tab.Settings && state.tab == Tab.Settings) settingsSection = null
            vm.onTab(tab)
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = { AppTopBar(state = state, vm = vm, settingsSection = settingsSection, onSettingsBack = { settingsSection = null }) },
            bottomBar = {
                if (!wide) PrimaryNavigation(state.tab, navigatePrimary, wide = false)
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (wide) PrimaryNavigation(state.tab, navigatePrimary, wide = true)
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    val contentWidth = when {
                        detail != null -> 840.dp
                        state.tab in listOf(Tab.Plugins, Tab.Subscriptions, Tab.Settings, Tab.Downloads) -> 720.dp
                        else -> 1180.dp
                    }
                    Box(Modifier.widthIn(max = contentWidth).fillMaxSize()) {
                        if (detail != null && !state.catalogPlayback) {
                            val visibleDetail = remember(detail, state.settings.blockedTerms, state.settings.blockedTags, state.settings.blockedAuthors) {
                                detail.copy(related = BlockedContent(state.settings).visible(detail.related))
                            }
                            val detailId = state.detailOriginId.ifBlank { detail.id }
                            val detailKey = com.ygsandbox.secureclient.domain.model.MediaIdentity.favoriteKey(state.activePluginId, detailId)
                            val presentation = state.effectivePack(PluginKind.Presentation)?.first?.manifest?.presentation
                            DetailScreen(
                                detail = visibleDetail,
                                catalogPageTitle = state.catalogDetailPage?.title,
                                detailFields = presentation?.detailFields,
                                detailLayout = presentation?.detailLayout,
                                detailMetadataSlot = presentation?.detailMetadataSlotV1,
                                poster = if (state.settings.showImages && !state.temporary && detail.poster.isNotBlank()) {
                                    {
                                        androidx.compose.runtime.key(detail, detailId, plugin?.installationId) {
                                            val path by androidx.compose.runtime.produceState<String?>(null) { value = vm.detailPoster(detail) }
                                            thumbnailFile(path)
                                        }
                                    }
                                } else null,
                                detailIdentity = detailId,
                                sourceInstallationId = plugin?.installationId.orEmpty(),
                                structuredRecommendations = plugin?.manifest?.site?.let { it.recommendations != null || it.detailSections != null } == true,
                                recommendationRows = rows,
                                preferredQuality = state.settings.quality,
                                isFavorite = com.ygsandbox.secureclient.domain.model.MediaIdentity.favoriteKey(state.activePluginId, detailId) in state.favoriteIds,
                                isWatched = detailKey in state.watchedIds,
                                loading = state.detailLoading,
                                failure = state.detailFailure?.message?.resolve(appContext),
                                onRetry = state.detailFailure?.takeIf { it.retryTarget != null }?.let { failure ->
                                    { vm.retryDetail(failure) }
                                },
                                episodePicker = {
                                    EpisodePicker(
                                        episodes = episodes,
                                        currentId = state.detailOriginId,
                                        loading = state.episodeLoading,
                                        onSelect = { vm.selectEpisode(detail, it, fromPlayer = false) },
                                    )
                                },
                                onFavorite = { vm.onFavorite(state.activePluginId, detailId) },
                                onWatched = { vm.onWatched(state.activePluginId, detailId, it) },
                                onPlay = vm::playSource,
                                onDownload = vm::downloadSource,
                                metadataWorks = metadataActions(detail),
                                onSubscribe = vm::subscribe,
                                onBlockMetadata = vm::blockMetadata,
                                onUnsubscribe = vm::removeSubscription,
                                subscriptions = state.settings.subscriptions,
                                sourceId = state.activePluginId,
                                source = plugin,
                                blockedTags = state.settings.blockedTags,
                                blockedAuthors = state.settings.blockedAuthors,
                            )
                        } else {
                            // Dispose the previous screen before drawing the new
                            // destination. Both read a single app snapshot.
                            androidx.compose.runtime.key(state.tab) {
                                when (state.tab) {
                                    Tab.Home -> if (catalogStateHolder != null) {
                                        catalogStateHolder.SaveableStateProvider("home_catalog") { ListingScreen(state, vm, catalogFilters, catalogStack) }
                                    } else ListingScreen(state, vm)
                                    Tab.Search -> ListingScreen(state, vm)
                                    Tab.Favorites -> FavoriteScreen(state, vm)
                                    Tab.History -> HistoryScreen(state, vm)
                                    Tab.Downloads -> DownloadScreen(state, vm)
                                    Tab.Plugins -> PluginScreen(state, vm)
                                    Tab.Subscriptions -> SubscriptionsScreen(state, vm)
                                    Tab.Settings -> SettingsScreen(state, vm, currentLanguage, onLanguageChanged, settingsSection) { settingsSection = it }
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
private fun AppTopBar(state: AppState, vm: AppViewModel, settingsSection: SettingsSection?, onSettingsBack: () -> Unit) {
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
            Tab.Settings -> settingsSection?.let { settingsSectionTitle(it) } ?: stringResource(R.string.settings)
        }
    }
    TopAppBar(
        title = {
            if (state.detail == null && state.tab == Tab.Home && state.plugins.isNotEmpty()) {
                Row(
                    Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { vm.onTab(Tab.Plugins) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(
                            state.activePlugin?.manifest?.name ?: stringResource(R.string.no_source_selected),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(stringResource(R.string.nav_sources), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            } else Text(title)
        },
        navigationIcon = {
            if (state.detail != null || state.tab == Tab.Search || (state.tab == Tab.Settings && settingsSection != null)) {
                val isDetail = state.detail != null
                val isSettingsPage = !isDetail && state.tab == Tab.Settings && settingsSection != null
                IconButton(onClick = { if (isDetail) vm.backFromDetail() else if (isSettingsPage) onSettingsBack() else vm.onTab(Tab.Home) }) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(if (isDetail || isSettingsPage) R.string.back else R.string.back_to_home),
                    )
                }
            }
        },
        actions = {
            val isHome = state.detail == null && state.tab == Tab.Home
            if (isHome) {
                HomeDensityMenu(state.layoutDensity, vm::onLayoutDensityChanged)
                IconButton(onClick = vm::openSearch) {
                    Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search), modifier = Modifier.size(28.dp))
                }
                IconButton(onClick = { vm.onTab(Tab.History) }) {
                    Icon(Icons.Filled.History, contentDescription = stringResource(R.string.nav_history), modifier = Modifier.size(28.dp))
                }
            }
        },
    )
}

@Composable
private fun HomeDensityMenu(density: String, onDensity: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.GridView,
                contentDescription = stringResource(R.string.home_density_action, stringResource(densityLabel(density))),
                modifier = Modifier.size(28.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(stringResource(R.string.card_density), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.titleSmall)
            layoutDensities.forEach { value ->
                DropdownMenuItem(
                    text = { Text(stringResource(densityLabel(value))) },
                    leadingIcon = { androidx.compose.material3.RadioButton(selected = density == value, onClick = null) },
                    onClick = { open = false; if (density != value) onDensity(value) },
                )
            }
        }
    }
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
