package com.ygsandbox.secureclient.presentation

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner

private val a1 = WorkProfile("A1", "Author A", listOf("Documentary", "Nature"))
private val a2 = ProfileRecommendation(
    "a2",
    WorkProfile("A2", "Author B", listOf("Documentary", "Coastal conservation", "Underwater photography")),
)
private val ready = SameSourceProfileState.Ready(a1, listOf(a2))

/** A mock host. The playback request is recorded for inspection; no playback is authorized here. */
internal data class SameSourceProfileFixture(
    val state: SameSourceProfileState = SameSourceProfileState.Unopened,
    val route: SameSourceProfileRoute = SameSourceProfileRoute.Recommendations,
    val playbackRequests: List<String> = emptyList(),
) {
    fun dispatch(intent: SameSourceProfileIntent): SameSourceProfileFixture {
        val recommendation = (state as? SameSourceProfileState.Ready)?.recommendations?.singleOrNull()
        return when (intent) {
            SameSourceProfileIntent.Open ->
                if (state == SameSourceProfileState.Unopened) copy(state = ready) else this
            SameSourceProfileIntent.Retry ->
                if (state == SameSourceProfileState.Failed) copy(state = ready) else this
            is SameSourceProfileIntent.ViewDetails ->
                if (route == SameSourceProfileRoute.Recommendations && intent.id == recommendation?.id) {
                    copy(route = SameSourceProfileRoute.Details(intent.id))
                } else this
            SameSourceProfileIntent.Back -> copy(route = SameSourceProfileRoute.Recommendations)
            is SameSourceProfileIntent.Play ->
                if (route == SameSourceProfileRoute.Details(intent.id) && intent.id == recommendation?.id) {
                    copy(playbackRequests = playbackRequests + intent.id)
                } else this
        }
    }
}

class ProfileFixtureStates : PreviewParameterProvider<SameSourceProfileState> {
    override val values = sequenceOf(
        SameSourceProfileState.Unopened,
        SameSourceProfileState.Loading,
        ready,
        SameSourceProfileState.Empty(a1),
        SameSourceProfileState.Failed,
        SameSourceProfileState.Unavailable,
    )
}

/**
 * In Android Studio, start the interactive Unopened preview. Open the list,
 * inspect A2, and use Back or Dispatch Back: A1 stays selected with zero play requests. Reopen A2
 * and press Play to see one request for a2 while the mock host still shows A1.
 */
@Preview(name = "Compact", widthDp = 320, heightDp = 520, fontScale = 1.3f)
@Preview(name = "Wide", widthDp = 840, heightDp = 520)
@Composable
private fun SameSourceProfileFixturePreview(
    @PreviewParameter(ProfileFixtureStates::class) initialState: SameSourceProfileState,
) {
    var fixture by remember(initialState) { mutableStateOf(SameSourceProfileFixture(initialState)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val backOwner = remember(lifecycleOwner) {
        object : OnBackPressedDispatcherOwner {
            override val lifecycle = lifecycleOwner.lifecycle
            override val onBackPressedDispatcher = OnBackPressedDispatcher()
        }
    }
    CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides backOwner) {
        MaterialTheme {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    Text(
                        "Now playing (fixture): ${a1.title} · Play requests: ${fixture.playbackRequests}",
                        Modifier.padding(16.dp),
                    )
                    TextButton(onClick = { backOwner.onBackPressedDispatcher.onBackPressed() }) {
                        Text("Dispatch Back (fixture)")
                    }
                    SameSourceProfilePanel(
                        state = fixture.state,
                        route = fixture.route,
                        onIntent = { fixture = fixture.dispatch(it) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
