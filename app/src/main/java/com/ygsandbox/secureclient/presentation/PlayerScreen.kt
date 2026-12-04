package com.ygsandbox.secureclient.presentation

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.core.SecureDataSourceFactory
import com.ygsandbox.secureclient.domain.model.Card
import java.io.File
import java.text.NumberFormat
import kotlinx.coroutines.delay

private val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    url: String,
    allowed: List<String>,
    title: String,
    playbackIdentity: String,
    related: List<Card>,
    canSearchRelated: Boolean,
    onSearchRelated: (String) -> Unit,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(context, url, allowed) {
        newPlayer(context).apply {
            setMediaSource(SecureDataSourceFactory(url, allowed).asMediaSource())
        }
    }
    key(player) {
        PlayerSession(player, title, autoplay, playbackIdentity, related, canSearchRelated, onSearchRelated, onBack, modifier)
    }
}

@OptIn(UnstableApi::class)
@Composable
fun LocalPlayerScreen(
    path: String,
    title: String,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(context, path) {
        newPlayer(context).apply {
            // Even if a parser asks to read something else, this engine has no
            // HTTP or content-provider transport. The app owns the file path.
            setMediaSource(
                ProgressiveMediaSource.Factory(FileDataSource.Factory())
                    .createMediaSource(MediaItem.fromUri(Uri.fromFile(File(path)))),
            )
        }
    }
    key(player) {
        PlayerSession(player, title, autoplay, "local:" + title, emptyList(), false, {}, onBack, modifier)
    }
}

@OptIn(UnstableApi::class)
private fun newPlayer(context: Context): ExoPlayer = ExoPlayer.Builder(context).build().apply {
    setAudioAttributes(
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        true,
    )
    setHandleAudioBecomingNoisy(true)
}

private enum class PlaybackPhase { Preparing, Ready, Failed }
private data class PlaybackUi(val phase: PlaybackPhase, val speed: Float, val muted: Boolean)

private fun Player.playbackUi() = PlaybackUi(
    phase = when {
        playerError != null -> PlaybackPhase.Failed
        playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_IDLE -> PlaybackPhase.Preparing
        else -> PlaybackPhase.Ready
    },
    speed = playbackParameters.speed,
    muted = volume == 0f,
)

@OptIn(UnstableApi::class)
@Composable
private fun PlayerSession(
    player: ExoPlayer,
    title: String,
    autoplay: Boolean,
    playbackIdentity: String,
    related: List<Card>,
    canSearchRelated: Boolean,
    onSearchRelated: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val progressStore = remember(context) { PlaybackProgressStore(context) }
    var resumeEnabled by remember { mutableStateOf(progressStore.enabled()) }
    var resumeHandled by remember(player) { mutableStateOf(false) }
    var progressSuppressed by remember(player) { mutableStateOf(false) }
    var sleepDeadline by remember(player) { mutableStateOf<Long?>(null) }
    var sleepMinutes by remember(player) { mutableStateOf(0) }
    val saveProgress = {
        if (resumeHandled && resumeEnabled && !progressSuppressed && player.playerError == null) {
            progressStore.save(playbackIdentity, PlaybackProgressPolicy.resumable(
                player.currentPosition, player.duration, player.isCurrentMediaItemSeekable, player.isCurrentMediaItemLive,
            ))
        }
    }
    val expireTimer = {
        val deadline = sleepDeadline
        if (deadline != null && PlaybackSleepTimer.remaining(deadline, SystemClock.elapsedRealtime()) == 0L) {
            player.pause()
            sleepDeadline = null
            sleepMinutes = 0
        }
    }
    val currentExpireTimer by rememberUpdatedState(expireTimer)
    LaunchedEffect(player, sleepDeadline) {
        val deadline = sleepDeadline ?: return@LaunchedEffect
        delay(PlaybackSleepTimer.remaining(deadline, SystemClock.elapsedRealtime()))
        expireTimer()
    }
    LaunchedEffect(player, resumeEnabled) {
        while (resumeEnabled) {
            delay(5_000)
            if (player.isPlaying) {
                progressSuppressed = false
                saveProgress()
            }
        }
    }
    val activity = LocalContext.current as? Activity
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var ui by remember { mutableStateOf(player.playbackUi()) }
    var locked by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var brightnessOverride by remember { mutableFloatStateOf(-1f) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!resumeHandled && player.playbackState == Player.STATE_READY &&
                    player.duration > 0 && (player.isCurrentMediaItemSeekable || player.isCurrentMediaItemLive)
                ) {
                    resumeHandled = true
                    if (resumeEnabled) {
                        val saved = progressStore.load(playbackIdentity)
                        val position = saved?.let {
                            PlaybackProgressPolicy.resumable(it, player.duration, player.isCurrentMediaItemSeekable, player.isCurrentMediaItemLive)
                        }
                        if (position != null) player.seekTo(position)
                    }
                }
                if (player.playbackState == Player.STATE_ENDED && resumeEnabled && resumeHandled) {
                    progressStore.save(playbackIdentity, null)
                }
                ui = player.playbackUi()
            }
        }
        player.addListener(listener)
        player.playWhenReady = autoplay && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        player.prepare()
        onDispose {
            saveProgress()
            player.removeListener(listener)
            player.release()
        }
    }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                saveProgress()
                player.pause()
            } else if (event == Lifecycle.Event.ON_START) {
                currentExpireTimer()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val originalOrientation = remember(activity) { activity?.requestedOrientation }
    val originalBrightness = remember(activity) { activity?.window?.attributes?.screenBrightness }
    DisposableEffect(activity) {
        onDispose {
            if (originalOrientation != null) activity?.requestedOrientation = originalOrientation
            if (originalBrightness != null) updateBrightness(activity, originalBrightness)
        }
    }

    DisposableEffect(activity, fullscreen) {
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (fullscreen) {
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (fullscreen) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            }
        }
    }

    val portraitRecommendations = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT &&
        !fullscreen && !locked && related.isNotEmpty()
    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Box(
            if (portraitRecommendations) Modifier.fillMaxWidth().aspectRatio(16f / 9f).heightIn(min = 200.dp).background(Color.Black)
            else Modifier.fillMaxWidth().weight(1f).background(Color.Black),
        ) {
        AndroidView(
            factory = { PlayerView(it).apply { setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER) } },
            update = { view ->
                if (view.player !== player) view.player = player
                val useController = !locked && ui.phase != PlaybackPhase.Failed
                if (view.useController != useController) {
                    view.useController = useController
                    if (useController) view.showController()
                }
            },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        )
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            if (locked && ui.phase != PlaybackPhase.Failed) {
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    shape = RoundedCornerShape(24.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    contentColor = Color.White,
                ) {
                    IconButton(onClick = { locked = false }) {
                        Icon(Icons.Filled.LockOpen, stringResource(R.string.player_unlock))
                    }
                }
            } else {
                PlayerToolbar(
                    title = title,
                    ui = ui,
                    fullscreen = fullscreen,
                    canSetOrientation = activity != null,
                    onBack = onBack,
                    onSpeed = { player.setPlaybackSpeed(it) },
                    resumeEnabled = resumeEnabled,
                    onResumeEnabled = { enabled ->
                        progressStore.setEnabled(enabled)
                        progressSuppressed = false
                        resumeEnabled = enabled
                        if (enabled) saveProgress()
                    },
                    onClearProgress = {
                        progressStore.clear()
                        progressSuppressed = true
                        Toast.makeText(context, context.getString(R.string.progress_cleared), Toast.LENGTH_SHORT).show()
                    },
                    sleepMinutes = sleepMinutes,
                    onSleepTimer = { minutes ->
                        sleepMinutes = minutes
                        sleepDeadline = PlaybackSleepTimer.deadline(SystemClock.elapsedRealtime(), minutes)
                    },
                    onMute = { player.volume = if (ui.muted) 1f else 0f },
                    onResetBrightness = if (brightnessOverride >= 0f) {
                        {
                            brightnessOverride = -1f
                            updateBrightness(activity, originalBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                        }
                    } else null,
                    onLock = { locked = true },
                    onFullscreen = {
                        fullscreen = !fullscreen
                        activity?.requestedOrientation = if (fullscreen) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        } else {
                            originalOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    },
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                if (ui.phase != PlaybackPhase.Failed && activity != null) {
                    BrightnessGesture(
                        current = brightnessOverride,
                        onChange = {
                            brightnessOverride = it
                            updateBrightness(activity, it)
                        },
                        modifier = Modifier.align(Alignment.CenterStart).width(40.dp).fillMaxHeight(.56f),
                    )
                }
            }
            when (ui.phase) {
                PlaybackPhase.Preparing -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).padding(12.dp),
                    color = Color.White,
                )
                PlaybackPhase.Failed -> PlaybackErrorCard(
                    onRetry = { locked = false; player.prepare() },
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                )
                PlaybackPhase.Ready -> Unit
            }
        }
        }
        if (portraitRecommendations) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(stringResource(R.string.player_related), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.player_related_hint), style = MaterialTheme.typography.bodySmall)
                    }
                }
                items(related) { card ->
                    ListItem(
                        headlineContent = { Text(card.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(stringResource(if (canSearchRelated) R.string.player_related_search else R.string.subscription_source_unavailable)) },
                        modifier = if (canSearchRelated) Modifier.clickable { onSearchRelated(card.title) } else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerToolbar(
    title: String,
    ui: PlaybackUi,
    fullscreen: Boolean,
    canSetOrientation: Boolean,
    onBack: () -> Unit,
    onSpeed: (Float) -> Unit,
    resumeEnabled: Boolean,
    onResumeEnabled: (Boolean) -> Unit,
    onClearProgress: () -> Unit,
    sleepMinutes: Int,
    onSleepTimer: (Int) -> Unit,
    onMute: () -> Unit,
    onResetBrightness: (() -> Unit)?,
    onLock: () -> Unit,
    onFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = Color.Black.copy(alpha = 0.7f),
        contentColor = Color.White,
    ) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
            }
            Text(
                title, Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (ui.phase != PlaybackPhase.Failed) {
                PlayerOptionsMenu(ui, onSpeed, onMute, onResetBrightness, resumeEnabled, onResumeEnabled, onClearProgress, sleepMinutes, onSleepTimer)
                if (canSetOrientation) {
                    IconButton(onClick = onFullscreen) {
                        Icon(
                            if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                            stringResource(if (fullscreen) R.string.exit_fullscreen else R.string.fullscreen),
                        )
                    }
                }
                IconButton(onClick = onLock) {
                    Icon(Icons.Filled.Lock, stringResource(R.string.lock_controls))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PlayerOptionsMenu(
    ui: PlaybackUi,
    onSpeed: (Float) -> Unit,
    onMute: () -> Unit,
    onResetBrightness: (() -> Unit)?,
    resumeEnabled: Boolean,
    onResumeEnabled: (Boolean) -> Unit,
    onClearProgress: () -> Unit,
    sleepMinutes: Int,
    onSleepTimer: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val number = remember { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 } }
    IconButton(onClick = { open = true }) {
        Icon(Icons.Filled.MoreVert, stringResource(
            if (sleepMinutes == 0) R.string.player_options else R.string.player_options_timer_on,
        ))
    }
    if (open) {
        ModalBottomSheet(onDismissRequest = { open = false }) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.player_options), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.playback_speed), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    speeds.forEach { rate ->
                        FilterChip(
                            selected = rate == ui.speed,
                            onClick = { onSpeed(rate) },
                            label = { Text(stringResource(R.string.speed, number.format(rate))) },
                        )
                    }
                }
                Text(stringResource(R.string.sleep_timer), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = sleepMinutes == 0,
                        onClick = { onSleepTimer(0) },
                        label = { Text(stringResource(R.string.sleep_off)) },
                    )
                    listOf(15, 30, 60).forEach { minutes ->
                        FilterChip(
                            selected = sleepMinutes == minutes,
                            onClick = { onSleepTimer(minutes) },
                            label = { Text(stringResource(R.string.sleep_short_minutes, minutes)) },
                        )
                    }
                }
                val progressLabel = stringResource(R.string.progress_label)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(progressLabel, style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.progress_privacy_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = resumeEnabled,
                        onCheckedChange = onResumeEnabled,
                        modifier = Modifier.semantics { contentDescription = progressLabel },
                    )
                }
                if (resumeEnabled) {
                    TextButton(onClick = onClearProgress) { Text(stringResource(R.string.progress_clear)) }
                }
                TextButton(onClick = onMute) {
                    Text(stringResource(if (ui.muted) R.string.unmute else R.string.mute))
                }
                if (onResetBrightness != null) {
                    TextButton(onClick = onResetBrightness) { Text(stringResource(R.string.player_reset_brightness)) }
                }
                FilledTonalButton(onClick = { open = false }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.browse_filters_done))
                }
            }
        }
    }
}

@Composable
private fun PlaybackErrorCard(onRetry: () -> Unit, modifier: Modifier) {
    Surface(
        modifier.widthIn(max = 320.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.player_failed), style = MaterialTheme.typography.titleMedium)
            FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.player_retry)) }
        }
    }
}

@Composable
private fun BrightnessGesture(current: Float, onChange: (Float) -> Unit, modifier: Modifier) {
    val brightness by rememberUpdatedState(current)
    val change by rememberUpdatedState(onChange)
    Box(modifier.pointerInput(Unit) {
        var base = 0.5f
        detectVerticalDragGestures(
            onDragStart = { base = if (brightness < 0f) 0.5f else brightness },
            onVerticalDrag = { event, dy ->
                event.consume()
                base = (base - dy / (size.height * 1.5f).coerceAtLeast(1f)).coerceIn(0.05f, 1f)
                change(base)
            },
        )
    })
}

private fun updateBrightness(activity: Activity?, value: Float) {
    val window = activity?.window ?: return
    window.attributes = window.attributes.apply { screenBrightness = value }
}
