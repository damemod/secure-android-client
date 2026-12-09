package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R

data class WorkProfile(
    val title: String,
    val author: String? = null,
    val tags: List<String> = emptyList(),
)

/** An opaque host identity, stable and unique within this panel's recommendations. */
data class ProfileRecommendation(val id: String, val profile: WorkProfile)

sealed interface SameSourceProfileState {
    data object Unopened : SameSourceProfileState
    data object Loading : SameSourceProfileState
    data class Ready(
        val current: WorkProfile,
        val recommendations: List<ProfileRecommendation>,
    ) : SameSourceProfileState
    data class Empty(val current: WorkProfile? = null) : SameSourceProfileState
    data object Failed : SameSourceProfileState
    data object Unavailable : SameSourceProfileState
}

sealed interface SameSourceProfileRoute {
    data object Recommendations : SameSourceProfileRoute
    data class Details(val id: String) : SameSourceProfileRoute
}

sealed interface SameSourceProfileIntent {
    data object Open : SameSourceProfileIntent
    data object Retry : SameSourceProfileIntent
    data class ViewDetails(val id: String) : SameSourceProfileIntent
    data object Back : SameSourceProfileIntent
    data class Play(val id: String) : SameSourceProfileIntent
}

/**
 * Place in a slot with bounded height, below the host's system Back handler in
 * composition order. Keep the player mounted and scope this panel to the current
 * playback identity (e.g. with key) so its scroll and focus are reset on a switch.
 *
 * The host supplies metadata and route, handles intent callbacks, and independently
 * authorizes every Play request before switching playback. Compose/restore emits no
 * intents. Only Details consumes system Back; root Back stays with the host.
 */
@Composable
fun SameSourceProfilePanel(
    state: SameSourceProfileState,
    route: SameSourceProfileRoute,
    onIntent: (SameSourceProfileIntent) -> Unit,
    modifier: Modifier = Modifier,
    detailsLoading: Boolean = false,
) {
    val details = route as? SameSourceProfileRoute.Details
    BackHandler(enabled = details != null) { onIntent(SameSourceProfileIntent.Back) }

    val listState = rememberLazyListState()
    val listStartFocus = remember { FocusRequester() }
    val returnFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    var returnId by remember { mutableStateOf<String?>(null) }
    var restoreOnReturn by remember { mutableStateOf(false) }
    val recommendations = (state as? SameSourceProfileState.Ready)?.recommendations.orEmpty()
    val returnIndex = if (details == null && restoreOnReturn) {
        recommendations.indexOfFirst { it.id == returnId }
    } else -1
    val unopened = state == SameSourceProfileState.Unopened
    LaunchedEffect(route, restoreOnReturn, returnIndex, unopened) {
        if (details == null && restoreOnReturn && !unopened) {
            listState.scrollToItem(if (returnIndex >= 0) returnIndex + 1 else 0)
        }
    }

    var focusAfterOpen by remember { mutableStateOf(false) }

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val content = Modifier.widthIn(max = 680.dp).fillMaxWidth()
        when {
            details != null -> key(details.id) {
                val profile = recommendations.firstOrNull { it.id == details.id }?.profile
                LaunchedEffect(Unit) {
                    returnId = details.id
                    restoreOnReturn = true
                    backFocus.requestFocus()
                }
                Column(
                    content.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier.focusRequester(backFocus),
                        onClick = { onIntent(SameSourceProfileIntent.Back) },
                    ) { Text(stringResource(R.string.back)) }
                    if (detailsLoading) {
                        Text(stringResource(R.string.loading))
                    } else if (profile == null) {
                        Text(stringResource(R.string.profile_details_unavailable))
                    } else {
                        ProfileMetadata(profile)
                        Button(onClick = { onIntent(SameSourceProfileIntent.Play(details.id)) }) {
                            Text(stringResource(R.string.profile_play))
                        }
                    }
                }
            }
            state == SameSourceProfileState.Unopened -> {
                OutlinedButton(
                    modifier = Modifier.focusRequester(listStartFocus),
                    onClick = {
                        focusAfterOpen = true
                        onIntent(SameSourceProfileIntent.Open)
                    },
                ) { Text(stringResource(R.string.profile_open)) }
            }
            else -> LazyColumn(
                modifier = content,
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    LaunchedEffect(focusAfterOpen, restoreOnReturn, returnIndex) {
                        if (focusAfterOpen || (restoreOnReturn && returnIndex < 0)) {
                            listStartFocus.requestFocus()
                            focusAfterOpen = false
                            restoreOnReturn = false
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.profile_heading),
                            Modifier.semantics { heading() }.focusRequester(listStartFocus).focusable(),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        when (state) {
                            SameSourceProfileState.Loading -> Text(stringResource(R.string.loading))
                            is SameSourceProfileState.Ready -> {
                                ProfileMetadata(state.current, current = true)
                                if (recommendations.isEmpty()) {
                                    Text(stringResource(R.string.profile_empty))
                                }
                            }
                            is SameSourceProfileState.Empty -> {
                                state.current?.let { ProfileMetadata(it, current = true) }
                                Text(stringResource(R.string.profile_empty))
                            }
                            SameSourceProfileState.Failed -> {
                                Text(stringResource(R.string.profile_failed))
                                OutlinedButton(onClick = {
                                    listStartFocus.requestFocus()
                                    onIntent(SameSourceProfileIntent.Retry)
                                }) {
                                    Text(stringResource(R.string.profile_retry))
                                }
                            }
                            SameSourceProfileState.Unavailable -> Text(stringResource(R.string.profile_unavailable))
                            SameSourceProfileState.Unopened -> Unit
                        }
                    }
                }
                items(recommendations, key = { it.id }) { recommendation ->
                    // Lazy rows attach their focus target only once composed.
                    LaunchedEffect(restoreOnReturn, recommendation.id == returnId) {
                        if (restoreOnReturn && recommendation.id == returnId) {
                            if (!returnFocus.requestFocus()) {
                                returnId = null // Scroll back to the heading and focus it.
                            } else {
                                restoreOnReturn = false
                            }
                        }
                    }
                    val focus = if (recommendation.id == returnId) Modifier.focusRequester(returnFocus) else Modifier
                    OutlinedButton(
                        modifier = focus.fillMaxWidth(),
                        onClick = { onIntent(SameSourceProfileIntent.ViewDetails(recommendation.id)) },
                    ) {
                        Text(stringResource(R.string.profile_view_details, recommendation.profile.title))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileMetadata(profile: WorkProfile, current: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (current) stringResource(R.string.profile_current, profile.title) else profile.title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(stringResource(R.string.profile_author, profile.author ?: stringResource(R.string.profile_unknown)))
        Text(stringResource(R.string.profile_tags))
        if (profile.tags.isEmpty()) {
            Text(stringResource(R.string.profile_unknown))
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                profile.tags.forEach { tag ->
                    Text(tag, Modifier.padding(vertical = 2.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
