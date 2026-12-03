package com.ygsandbox.secureclient.presentation

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.ygsandbox.secureclient.core.SecureDataSourceFactory

/** Local player: the URL is one already checked against the media host
 * allowlist by the native core, and no WebView or site JavaScript runs. */
@Composable
fun PlayerScreen(
    url: String,
    allowed: List<String>,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(url, allowed, context) { buildPlayer(context, url, allowed, autoplay) }

    DisposableEffect(player) {
        onDispose { player.release() }
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        IconButton(
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
        }
        Box(modifier = Modifier.align(Alignment.TopEnd)) {
            FullscreenToggle()
        }
    }
}

/** Switches between portrait and landscape without recreating the Activity.
 * configChanges in the manifest keeps the ExoPlayer instance alive across the
 * rotation; the previous orientation is restored when the player closes. */
@Composable
private fun FullscreenToggle() {
    val activity = LocalContext.current as? Activity
    var landscape by remember { mutableStateOf(false) }
    DisposableEffect(activity) {
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER }
    }
    IconButton(onClick = {
        landscape = !landscape
        activity?.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_USER
        }
    }) {
        Icon(
            imageVector = if (landscape) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
            contentDescription = if (landscape) "Exit fullscreen" else "Fullscreen",
        )
    }
}

/** Offline player: reads an app-private file that the core already verified.
 * No network data source is attached, so no host is contacted at all. */
@Composable
fun LocalPlayerScreen(
    path: String,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(path, context) { buildLocalPlayer(context, path, autoplay) }

    DisposableEffect(player) {
        onDispose { player.release() }
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        IconButton(
            onClick = onBack,
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
        }
        Box(modifier = Modifier.align(Alignment.TopEnd)) {
            FullscreenToggle()
        }
    }
}

@OptIn(UnstableApi::class)
private fun buildPlayer(
    context: Context,
    url: String,
    allowed: List<String>,
    autoplay: Boolean,
): ExoPlayer = ExoPlayer.Builder(context).build().apply {
    setMediaSource(SecureDataSourceFactory(url, allowed).asMediaSource())
    playWhenReady = autoplay
    prepare()
}

@OptIn(UnstableApi::class)
private fun buildLocalPlayer(context: Context, path: String, autoplay: Boolean): ExoPlayer =
    ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context)))
        .build()
        .apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(java.io.File(path))))
            playWhenReady = autoplay
            prepare()
        }
