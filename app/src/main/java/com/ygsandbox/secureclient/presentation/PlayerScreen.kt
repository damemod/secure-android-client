package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.R

import androidx.compose.ui.res.stringResource

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.WindowManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.ygsandbox.secureclient.core.SecureDataSourceFactory

private val SPEEDS = listOf(1f, 1.25f, 1.5f, 2f, 0.75f)

/** Applies a continuous brightness override in [0.05, 1]. Negative values
 * clear the override and follow the system setting. Restored on dispose. */
private fun setBrightness(activity: Activity?, value: Float) {
    val win = activity?.window ?: return
    val lp = win.attributes
    lp.screenBrightness = if (value < 0f) {
        WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    } else {
        value.coerceIn(0.05f, 1f)
    }
    win.attributes = lp
}

/** Network player: the URL was already checked against the media host
 * allowlist by the native core, and no WebView or site JavaScript runs.
 * Playback controls belong to ExoPlayer's own controller; only the actions it
 * cannot own (back, orientation, speed, mute, brightness, lock) live in a
 * single top chrome so nothing floats as a detached second toolbar. */
@Composable
fun PlayerScreen(
    url: String,
    allowed: List<String>,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val player = remember(url, allowed, context) { buildPlayer(context, url, allowed, autoplay) }
    var playerView by remember { mutableStateOf<androidx.media3.ui.PlayerView?>(null) }
    var locked by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var brightness by remember { mutableStateOf(-1f) }
    val fullscreen = rememberFullscreenControl(activity)

    DisposableEffect(player) {
        onDispose {
            val win = activity?.window
            win?.attributes = win?.attributes?.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            player.release()
        }
    }
    // The controller is rebuilt on rotation, so keep its enabled state in sync
    // with the lock flag instead of only setting it at inflation time.
    LaunchedEffect(locked, playerView) {
        playerView?.useController = !locked
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = !locked
                    playerView = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        PlayerChrome(
            locked = locked,
            muted = muted,
            brightness = brightness,
            fullscreen = fullscreen,
            onBack = onBack,
            onSpeed = {
                val current = player.playbackParameters.speed
                val index = SPEEDS.indexOf(current)
                player.playbackParameters = PlaybackParameters(
                    SPEEDS[if (index < 0) 0 else (index + 1) % SPEEDS.size],
                )
            },
            onMute = {
                muted = !muted
                player.volume = if (muted) 0f else 1f
            },
            onBrightnessChange = { value ->
                brightness = value
                setBrightness(activity, value)
            },
            onLock = { locked = true },
            onUnlock = {
                locked = false
                playerView?.useController = true
            },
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
    val activity = context as? Activity
    val player = remember(path, context) { buildLocalPlayer(context, path, autoplay) }
    var playerView by remember { mutableStateOf<androidx.media3.ui.PlayerView?>(null) }
    var locked by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var brightness by remember { mutableStateOf(-1f) }
    val fullscreen = rememberFullscreenControl(activity)

    DisposableEffect(player) {
        onDispose {
            val win = activity?.window
            win?.attributes = win?.attributes?.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            player.release()
        }
    }
    LaunchedEffect(locked, playerView) {
        playerView?.useController = !locked
    }

    Box(modifier = modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = !locked
                    playerView = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        PlayerChrome(
            locked = locked,
            muted = muted,
            brightness = brightness,
            fullscreen = fullscreen,
            onBack = onBack,
            onSpeed = {
                val current = player.playbackParameters.speed
                val index = SPEEDS.indexOf(current)
                player.playbackParameters = PlaybackParameters(
                    SPEEDS[if (index < 0) 0 else (index + 1) % SPEEDS.size],
                )
            },
            onMute = {
                muted = !muted
                player.volume = if (muted) 0f else 1f
            },
            onBrightnessChange = { value ->
                brightness = value
                setBrightness(activity, value)
            },
            onLock = { locked = true },
            onUnlock = {
                locked = false
                playerView?.useController = true
            },
        )
    }
}

/** The only chrome layered over ExoPlayer: a back button and a compact options
 * menu on top, a lock toggle on the left edge, and a vertical-drag strip on the
 * left for brightness. When locked, the whole surface becomes an unlock target
 * with a visible glyph so it never looks like a frozen video. */
@Composable
private fun BoxScope.PlayerChrome(
    locked: Boolean,
    muted: Boolean,
    brightness: Float,
    fullscreen: FullscreenControl,
    onBack: () -> Unit,
    onSpeed: () -> Unit,
    onMute: () -> Unit,
    onBrightnessChange: (Float) -> Unit,
    onLock: () -> Unit,
    onUnlock: () -> Unit,
) {
    if (locked) {
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onUnlock,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    Icons.Filled.Lock,
                    contentDescription = stringResource(R.string.lock_controls),
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.tap_to_unlock),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                )
            }
        }
        return
    }
    Box(modifier = Modifier.align(Alignment.TopStart)) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
        }
    }
    Row(modifier = Modifier.align(Alignment.TopEnd)) {
        PlayerOptionsMenu(
            muted = muted,
            onSpeed = onSpeed,
            onMute = onMute,
        )
        FullscreenToggle(fullscreen)
    }
    // Left-edge strip: vertical drag maps to screen brightness, with the lock
    // button centred in the same strip. Drag detection ignores taps, so the
    // button still works. Keeping both in one strip avoids overlapping two
    // separately-aligned hit targets and leaves ExoPlayer's centre gestures free.
    var dragBase by remember { mutableFloatStateOf(-1f) }
    // pointerInput is keyed on Unit, so read the latest brightness via a
    // remembered state rather than capturing a stale composition value.
    val currentBrightness by rememberUpdatedState(brightness)
    Box(
        Modifier
            .align(Alignment.CenterStart)
            .width(48.dp)
            .fillMaxHeight(0.6f)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = {
                        dragBase = if (currentBrightness < 0f) 0.5f else currentBrightness
                    },
                    onVerticalDrag = { _, delta ->
                        dragBase = (dragBase - delta / 4000f).coerceIn(0.05f, 1f)
                        onBrightnessChange(dragBase)
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        IconButton(onClick = onLock) {
            Icon(
                Icons.Filled.Lock,
                contentDescription = stringResource(R.string.lock_controls),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
            )
        }
    }
}

/** Speed and mute only; brightness is a left-edge gesture and lock sits on the
 * left edge, so neither competes with ExoPlayer's own controller. */
@Composable
private fun PlayerOptionsMenu(
    muted: Boolean,
    onSpeed: () -> Unit,
    onMute: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.player_options),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.playback_speed)) },
                onClick = { onSpeed(); expanded = false },
            )
            DropdownMenuItem(
                text = { Text(stringResource(if (muted) R.string.unmute else R.string.mute)) },
                onClick = { onMute(); expanded = false },
            )
        }
    }
}

/** Switches between portrait and landscape without recreating the Activity.
 * configChanges in the manifest keeps the ExoPlayer instance alive across the
 * rotation; the previous orientation is restored when the player closes. */
private data class FullscreenControl(val landscape: Boolean, val toggle: () -> Unit)

@Composable
private fun rememberFullscreenControl(activity: Activity?): FullscreenControl {
    var landscape by remember(activity) { mutableStateOf(false) }
    DisposableEffect(activity) {
        val previousOrientation = activity?.requestedOrientation
        onDispose {
            if (previousOrientation != null) activity?.requestedOrientation = previousOrientation
        }
    }
    return FullscreenControl(landscape) {
        landscape = !landscape
        activity?.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_USER
        }
    }
}

@Composable
private fun FullscreenToggle(fullscreen: FullscreenControl) {
    val landscape = fullscreen.landscape
    IconButton(onClick = fullscreen.toggle) {
        Icon(
            imageVector = if (landscape) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
            contentDescription = stringResource(if (landscape) R.string.exit_fullscreen else R.string.fullscreen),
        )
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
