package com.ygsandbox.secureclient.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.usecase.BlockedContent

@Composable
internal fun PlayerRelatedProfiles(
    vm: AppViewModel,
    source: InstalledPlugin,
    originId: String,
    parent: Detail,
    action: PlayerPlaybackAction,
    settings: Settings,
    sessionEpoch: Long,
    onPlayAccepted: () -> Unit,
) {
    val requests = remember { WindowRequest() }
    DisposableEffect(requests) { onDispose { requests.invalidate() } }
    var status by remember { mutableStateOf<SameSourceProfileState>(SameSourceProfileState.Unopened) }
    var cards by remember { mutableStateOf(emptyList<Card>()) }
    var route by remember { mutableStateOf<SameSourceProfileRoute>(SameSourceProfileRoute.Recommendations) }
    var picked by remember { mutableStateOf<Detail?>(null) }
    var loadingDetail by remember { mutableStateOf(false) }
    fun current() = vm.state.value.let { live ->
        action.isCurrent(live, parent) && live.sessionEpoch == sessionEpoch
    }
    fun allowed(card: Card, policy: Settings) = !BlockedContent(policy).matches(card.title, card.badges, card.author)
    fun allowed(detail: Detail, policy: Settings) = !BlockedContent(policy).matches(detail.title, detail.tags, detail.author)
    // The displayed list is derived once per settings change; interaction and async
    // eligibility still read live settings so a mid-flight policy change takes effect.
    val visibleCards = remember(cards, settings.blockedTerms, settings.blockedTags, settings.blockedAuthors) {
        BlockedContent(settings).visible(cards)
    }
    val currentProfile = WorkProfile(parent.title, parent.author, parent.tags)
    val display = if (status is SameSourceProfileState.Ready) {
        if (visibleCards.isEmpty()) SameSourceProfileState.Empty(currentProfile)
        else SameSourceProfileState.Ready(currentProfile, visibleCards.map {
            ProfileRecommendation(it.id, WorkProfile(it.title, it.author, it.badges))
        })
    } else status
    val selected = (route as? SameSourceProfileRoute.Details)?.id
    val selectedDetail = picked?.takeIf { allowed(it, settings) }
    val panelState = if (selected != null && display is SameSourceProfileState.Ready) {
        display.copy(recommendations = display.recommendations.mapNotNull {
            if (it.id != selected) it
            else selectedDetail?.let { detail ->
                it.copy(profile = WorkProfile(detail.title, detail.author, detail.tags))
            }
        })
    } else display

    SameSourceProfilePanel(panelState, route, modifier = Modifier.fillMaxSize(), detailsLoading = loadingDetail,
        onIntent = { intent ->
            if (!current()) return@SameSourceProfilePanel
            when (intent) {
                SameSourceProfileIntent.Open, SameSourceProfileIntent.Retry -> {
                    if (status != SameSourceProfileState.Unopened && status != SameSourceProfileState.Failed)
                        return@SameSourceProfilePanel
                    status = SameSourceProfileState.Loading
                    val started = vm.loadRelatedProfile(source, parent, action, requests,
                        { options -> vm.relatedListing(source, originId, options) },
                        { result ->
                            cards = result.orEmpty().distinctBy(Card::id)
                            status = if (result == null) SameSourceProfileState.Failed
                                else SameSourceProfileState.Ready(currentProfile, emptyList())
                        })
                    if (!started) status = SameSourceProfileState.Unavailable
                }
                is SameSourceProfileIntent.ViewDetails -> {
                    if (route != SameSourceProfileRoute.Recommendations) return@SameSourceProfilePanel
                    val card = cards.firstOrNull { it.id == intent.id && allowed(it, vm.state.value.settings) }
                        ?: return@SameSourceProfilePanel
                    route = SameSourceProfileRoute.Details(card.id)
                    picked = null
                    loadingDetail = true
                    val started = vm.loadRelatedProfile(source, parent, action, requests,
                        { options -> vm.relatedDetail(source, card.id, options) },
                        { result -> picked = result; loadingDetail = false })
                    if (!started) loadingDetail = false
                }
                SameSourceProfileIntent.Back -> {
                    requests.invalidate()
                    route = SameSourceProfileRoute.Recommendations
                    picked = null
                    loadingDetail = false
                }
                is SameSourceProfileIntent.Play -> {
                    val result = selectedDetail ?: return@SameSourceProfilePanel
                    val card = visibleCards.firstOrNull { it.id == selected && selected == intent.id }
                        ?: return@SameSourceProfilePanel
                    val generation = requests.generation
                    vm.playRelatedWork(source, parent, card, action, eligible = {
                        requests.isCurrent(generation) && current() && allowed(result, vm.state.value.settings)
                    }, onAccepted = onPlayAccepted)
                }
            }
        },
    )
}
