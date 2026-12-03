package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.R

import androidx.compose.ui.res.stringResource

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
    var playerView by remember { mutableStateOf<androidx.media3.ui.PlayerView?>(null) }

    DisposableEffect(player) {
        onDispose {
            val win = (context as? Activity)?.window
            win?.attributes = win?.attributes?.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            player.release()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    playerView = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Box(modifier = Modifier.align(Alignment.TopStart)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
        }
        Box(modifier = Modifier.align(Alignment.TopEnd)) {
            FullscreenToggle()
        }
        playerView?.let { view ->
            PlayerControls(
                player = player,
                playerView = view,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
            )
        }
    }
}

/** Playback controls built only from ExoPlayer APIs and the host window — no
 * extra dependency and no WebView. Speed cycles through common rates, volume
 * and brightness toggle between two levels, and lock hides the controls. */
@Composable
private fun PlayerControls(
    player: ExoPlayer,
    playerView: androidx.media3.ui.PlayerView,
    modifier: Modifier = Modifier,
) {
    val activity = LocalContext.current as? Activity
    var speed by remember { mutableStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    val speeds = listOf(1f, 1.25f, 1.5f, 2f, 0.75f)

    fun applyBrightness(dim: Boolean) {
        val win = activity?.window ?: return
        val lp = win.attributes
        lp.screenBrightness = if (dim) 0.35f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        win.attributes = lp
    }

    if (locked) {
        Box(
            modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        locked = false
                        playerView.useController = true
                    },
                ),
        )
        return
    }

    Row(
        modifier
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = {
            speed = speeds[(speeds.indexOf(speed) + 1) % speeds.size]
            player.playbackParameters = androidx.media3.common.PlaybackParameters(speed)
        }) { Text(stringResource(R.string.speed, speed)) }
        IconButton(onClick = {
            muted = !muted
            player.volume = if (muted) 0f else 1f
        }) {
            Icon(
                if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                contentDescription = stringResource(if (muted) R.string.unmute else R.string.mute),
            )
        }
        IconButton(onClick = {
            dimmed = !dimmed
            applyBrightness(dimmed)
        }) {
            Icon(Icons.Filled.BrightnessMedium, contentDescription = stringResource(R.string.brightness))
        }
        IconButton(onClick = {
            locked = true
            playerView.useController = false
        }) {
            Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.lock_controls))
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
            contentDescription = stringResource(if (landscape) R.string.exit_fullscreen else R.string.fullscreen),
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
    var playerView by remember { mutableStateOf<androidx.media3.ui.PlayerView?>(null) }

    DisposableEffect(player) {
        onDispose {
            val win = (context as? Activity)?.window
            win?.attributes = win?.attributes?.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            player.release()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    playerView = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Box(modifier = Modifier.align(Alignment.TopStart)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
        }
        Box(modifier = Modifier.align(Alignment.TopEnd)) {
            FullscreenToggle()
        }
        playerView?.let { view ->
            PlayerControls(
                player = player,
                playerView = view,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
            )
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
