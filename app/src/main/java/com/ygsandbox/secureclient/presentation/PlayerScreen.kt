package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization
import com.ygsandbox.secureclient.core.RangePlaybackUnsupported
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface as AndroidSurface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.MetadataKind
import com.ygsandbox.secureclient.domain.model.MetadataLookup
import com.ygsandbox.secureclient.core.SecureDataSourceFactory
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.ContentReference
import java.text.NumberFormat
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private val playerControlTint = Color(0xB43B4659)

@Composable
private fun PlayerControlFade(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(200)),
    ) { content() }
}

private val playerPanelColors = darkColorScheme(
    primary = Color(0xFFD4DEEE),
    onPrimary = Color(0xFF212834),
    secondaryContainer = Color(0xFF404B5D),
    onSecondaryContainer = Color(0xFFF2F3F7),
)

private val speeds = PlayerDisplayPolicy.speeds
private val playerToolbarHeight = 52.dp

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    url: String,
    authorization: DownloadAuthorization,
    title: String,
    playbackIdentity: String,
    related: List<Card>,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    episodePicker: (@Composable ((Boolean) -> Unit) -> Unit)? = null,
    allowProgress: Boolean = true,
    onEnded: () -> Unit = {},
    onBackground: () -> Unit = {},
    detailDescription: String = "",
    detailTags: List<String> = emptyList(),
    detailAuthor: String = "",
    metadataWorks: MetadataWorksActions? = null,
    recommendations: List<ContentReference> = emptyList(),
    recommendationEnabled: Boolean = false,
    recommendationImagesAllowed: Boolean = false,
    onRecommendationImagesVisible: (Boolean) -> Unit = {},
    onRecommendationImagePreference: (Boolean) -> Unit = {},
    recommendationImage: suspend (String) -> String? = { null },
    onRecommendation: (String) -> Unit = {},
    isFavorite: Boolean = false,
    onFavorite: (() -> Unit)? = null,
    episodeSection: (@Composable () -> Unit)? = null,
    sourceProfiles: (@Composable () -> Unit)? = null,
    isProgressAllowed: () -> Boolean = { true },
) {
    val context = LocalContext.current
    val player = remember(context, url, authorization, playbackIdentity) {
        newPlayer(context).apply {
            setMediaSource(SecureDataSourceFactory(url, authorization).asMediaSource())
        }
    }
    // The controller and window belong to the screen. The player and its
    // progress identity belong to the selected episode.
    PlayerSession(
        player, title, autoplay, playbackIdentity, related, onBack, modifier, authorization, episodePicker, allowProgress, onEnded, onBackground,
        detailDescription, detailTags, detailAuthor, metadataWorks, recommendations, recommendationEnabled, recommendationImagesAllowed,
        onRecommendationImagesVisible, onRecommendationImagePreference, recommendationImage, onRecommendation,
        isFavorite = isFavorite, onFavorite = onFavorite, episodeSection = episodeSection, sourceProfiles = sourceProfiles,
        isProgressAllowed = isProgressAllowed,
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun LocalPlayerScreen(
    session: com.ygsandbox.secureclient.domain.model.LocalMediaSession,
    allowProgress: Boolean = true,
    title: String,
    playbackIdentity: String,
    autoplay: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isProgressAllowed: () -> Boolean = { true },
) {
    val context = LocalContext.current
    val player = remember(context, session) {
        newPlayer(context).apply {
            // Even if a parser asks to read something else, this engine has no
            // HTTP or content-provider transport. The app owns the read session.
            setMediaSource(
                ProgressiveMediaSource.Factory(com.ygsandbox.secureclient.core.LocalMediaDataSourceFactory(session))
                    .createMediaSource(MediaItem.fromUri("local-media://session")),
            )
        }
    }
    key(player) {
        PlayerSession(player, title, autoplay, playbackIdentity, emptyList(), onBack, modifier,
            allowProgress = allowProgress, isProgressAllowed = isProgressAllowed)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun newPlayer(context: Context): ExoPlayer = ExoPlayer.Builder(context).build().apply {
    setAudioAttributes(
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        true,
    )
    setHandleAudioBecomingNoisy(true)
}

private data class SeekPreview(val start: Long, val target: Long)

private enum class PlaybackPhase { Preparing, Ready, Failed }
private data class PlaybackUi(
    val phase: PlaybackPhase,
    val speed: Float,
    val videoAspectRatio: Double,
    val keepScreenOn: Boolean,
    val playing: Boolean,
    val durationMs: Long,
)

private val PlayerFrameMode.label: Int
    get() = when (this) {
        PlayerFrameMode.Fit -> R.string.player_frame_fit
        PlayerFrameMode.AutoCrop -> R.string.player_frame_auto_crop
        PlayerFrameMode.Crop -> R.string.player_frame_crop
        PlayerFrameMode.Stretch -> R.string.player_frame_stretch
    }

private fun Player.playbackUi() = PlaybackUi(
    phase = when {
        playerError != null -> PlaybackPhase.Failed
        playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_IDLE -> PlaybackPhase.Preparing
        else -> PlaybackPhase.Ready
    },
    speed = playbackParameters.speed,
    playing = isPlaying,
    durationMs = duration.coerceAtLeast(0L),
    keepScreenOn = PlayerDisplayPolicy.keepScreenOn(
        state = playbackState,
        playWhenReady = playWhenReady,
        suppressed = playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
        failed = playerError != null,
    ),
    videoAspectRatio = videoSize.let { size ->
        if (size.height == 0) 0.0 else size.width.toDouble() * size.pixelWidthHeightRatio / size.height
    },
)

@OptIn(ExperimentalFoundationApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlayerSession(
    player: ExoPlayer,
    title: String,
    autoplay: Boolean,
    playbackIdentity: String,
    related: List<Card>,
    onBack: () -> Unit,
    modifier: Modifier,
    authorization: DownloadAuthorization? = null,
    episodePicker: (@Composable ((Boolean) -> Unit) -> Unit)? = null,
    allowProgress: Boolean = true,
    onEnded: () -> Unit = {},
    onBackground: () -> Unit = {},
    detailDescription: String = "",
    detailTags: List<String> = emptyList(),
    detailAuthor: String = "",
    metadataWorks: MetadataWorksActions? = null,
    recommendations: List<ContentReference> = emptyList(),
    recommendationEnabled: Boolean = false,
    recommendationImagesAllowed: Boolean = false,
    onRecommendationImagesVisible: (Boolean) -> Unit = {},
    onRecommendationImagePreference: (Boolean) -> Unit = {},
    recommendationImage: suspend (String) -> String? = { null },
    onRecommendation: (String) -> Unit = {},
    isFavorite: Boolean = false,
    onFavorite: (() -> Unit)? = null,
    episodeSection: (@Composable () -> Unit)? = null,
    sourceProfiles: (@Composable () -> Unit)? = null,
    isProgressAllowed: () -> Boolean = { true },
) {
    val context = LocalContext.current
    val progressStore = remember(context) { PlaybackProgressStore(context) }
    var resumeEnabled by remember(progressStore) { mutableStateOf(progressStore.enabled()) }
    // Player listeners outlive a recomposition: always consult the current
    // session permission as well as the user's saved resume preference.
    // The permission closure is bound to the privacy epoch in which this
    // player was admitted, and reads live state. Old disposal callbacks
    // must never inherit the permission of the replacement player.
    val ownerPermission = remember(player) { isProgressAllowed }
    val showResume = allowProgress && ownerPermission()
    val canUseProgress by key(player) { rememberUpdatedState(showResume && resumeEnabled) }
    fun progressPermitted() = canUseProgress && ownerPermission()
    var resumeHandled by remember(player) { mutableStateOf(false) }
    var progressSuppressed by remember(player) { mutableStateOf(false) }
    var sleepDeadline by remember { mutableStateOf<Long?>(null) }
    var sleepMinutes by remember { mutableStateOf(0) }
    var pausedByTimer by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var gain by remember { mutableFloatStateOf(1f) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    val saveProgress = {
        if (resumeHandled && progressPermitted() && !progressSuppressed && player.playerError == null) {
            progressStore.save(playbackIdentity, PlaybackProgressPolicy.resumable(
                player.currentPosition, player.duration, player.isCurrentMediaItemSeekable, player.isCurrentMediaItemLive,
            ))
        }
    }
    val expireTimer = {
        val deadline = sleepDeadline
        if (deadline != null && PlaybackSleepTimer.remaining(deadline, SystemClock.elapsedRealtime()) == 0L) {
            pausedByTimer = true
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
    LaunchedEffect(player, canUseProgress) {
        while (canUseProgress) {
            delay(5_000)
            if (player.isPlaying) {
                progressSuppressed = false
                saveProgress()
            }
        }
    }
    val activity = LocalContext.current as? Activity
    val originalBrightness = remember(activity) { activity?.window?.attributes?.screenBrightness }
    DisposableEffect(activity) {
        onDispose {
            if (activity != null && originalBrightness != null) {
                val attrs = activity.window.attributes
                attrs.screenBrightness = originalBrightness
                activity.window.attributes = attrs
            }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var ui by remember(player) { mutableStateOf(player.playbackUi()) }
    var locked by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var portraitRequested by remember { mutableStateOf(false) }
    var frameMode by remember { mutableStateOf(PlayerFrameMode.Fit) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var controlsVisible by remember(player) { mutableStateOf(false) }
    var keyboardReveal by remember(player) { mutableStateOf(false) }
    val keyboardInput = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    var interaction by remember(player) { mutableLongStateOf(0L) }
    var scrubActive by remember(player) { mutableStateOf(false) }
    var frameOpen by remember(player) { mutableStateOf(false) }
    var selectionOpen by remember(player) { mutableStateOf(false) }
    var optionsOpen by remember(player) { mutableStateOf(false) }
    var quickPage by remember(player) { mutableStateOf(QuickPage.Menu) }
    val playerUiPreferences = remember(context) {
        context.applicationContext.getSharedPreferences("player_ui", Context.MODE_PRIVATE)
    }
    var wideOptions by remember(playerUiPreferences) {
        mutableStateOf(playerUiPreferences.getBoolean("wide_options", false))
    }
    var gesturePosition by remember(player) { mutableStateOf<SeekPreview?>(null) }
    var brightnessFeedback by remember(player) { mutableStateOf<Int?>(null) }
    var volumeFeedback by remember(player) { mutableStateOf<Int?>(null) }
    var speedFeedback by remember(player) { mutableStateOf<Float?>(null) }
    var speedHoldActive by remember(player) { mutableStateOf(false) }
    var speedHoldLeft by remember(player) { mutableStateOf(false) }
    var speedHoldStartY by remember(player) { mutableFloatStateOf(0f) }
    var speedHoldOriginal by remember(player) { mutableFloatStateOf(1f) }
    var speedHoldAdjusted by remember(player) { mutableStateOf(false) }
    var volumeDragging by remember(player) { mutableStateOf(false) }
    var seekFeedback by remember(player) { mutableStateOf<SeekPreview?>(null) }
    var feedbackEvent by remember(player) { mutableLongStateOf(0L) }
    val seekingByGesture = gesturePosition != null
    val accessibility = LocalAccessibilityManager.current
    val keepKeyboardControls = keyboardInput && keyboardReveal
    LaunchedEffect(keyboardInput) {
        if (!keyboardInput) keyboardReveal = false
    }
    LaunchedEffect(controlsVisible, keepKeyboardControls, ui.playing, scrubActive, frameOpen, optionsOpen, selectionOpen, volumeDragging, seekingByGesture, interaction, accessibility) {
        if (controlsVisible && !keepKeyboardControls && ui.playing && !scrubActive && !frameOpen && !optionsOpen && !selectionOpen && !volumeDragging && !seekingByGesture) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(3_000, containsIcons = true, containsControls = true) ?: 3_000)
            controlsVisible = false
        }
    }
    LaunchedEffect(locked, frameOpen, optionsOpen, authorization) {
        gesturePosition = null
        volumeDragging = false
    }
    LaunchedEffect(ui.phase) {
        if (ui.phase == PlaybackPhase.Failed) {
            optionsOpen = false
            frameOpen = false
            gesturePosition = null
            seekFeedback = null
            volumeFeedback = null
            brightnessFeedback = null
            speedFeedback = null
        }
    }
    LaunchedEffect(feedbackEvent, volumeDragging, speedHoldActive) {
        if (!volumeDragging && !speedHoldActive && (seekFeedback != null || volumeFeedback != null || brightnessFeedback != null || speedFeedback != null)) {
            delay(850)
            seekFeedback = null
            volumeFeedback = null
            brightnessFeedback = null
            speedFeedback = null
        }
    }

    val ended by rememberUpdatedState(onEnded)
    val background by rememberUpdatedState(onBackground)
    DisposableEffect(player) {
        var endHandled = false
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    pausedByTimer = false
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (!resumeHandled && player.playbackState == Player.STATE_READY &&
                    player.duration > 0 && (player.isCurrentMediaItemSeekable || player.isCurrentMediaItemLive)
                ) {
                    resumeHandled = true
                    if (progressPermitted()) {
                        val saved = progressStore.load(playbackIdentity)
                        val position = saved?.let {
                            PlaybackProgressPolicy.resumable(it, player.duration, player.isCurrentMediaItemSeekable, player.isCurrentMediaItemLive)
                        }
                        if (position != null) player.seekTo(position)
                    }
                }
                if (player.playbackState == Player.STATE_ENDED && progressPermitted() && resumeHandled) {
                    progressStore.save(playbackIdentity, null)
                }
                ui = player.playbackUi()
                if (player.playbackState != Player.STATE_ENDED) endHandled = false
                if (!endHandled && player.playbackState == Player.STATE_ENDED) {
                    endHandled = true
                    currentExpireTimer()
                    if (!pausedByTimer && player.playWhenReady && authorization?.isCurrent == true &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ended()
                }
            }
        }
        player.addListener(listener)
        player.volume = if (muted) 0f else gain
        player.setPlaybackSpeed(playbackSpeed)
        expireTimer()
        player.playWhenReady = autoplay && !pausedByTimer && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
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
                background()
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
    DisposableEffect(activity) {
        onDispose {
            if (originalOrientation != null) activity?.requestedOrientation = originalOrientation
        }
    }

    val orientation = LocalConfiguration.current.orientation
    val landscape = orientation == Configuration.ORIENTATION_LANDSCAPE
    val immersive = fullscreen || (landscape && !portraitRequested)
    LaunchedEffect(immersive, landscape) {
        if (!immersive || !landscape) locked = false
    }
    DisposableEffect(activity) {
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val originalBehavior = controller?.systemBarsBehavior
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (originalBehavior != null) controller?.systemBarsBehavior = originalBehavior
        }
    }
    DisposableEffect(activity, immersive, landscape, portraitRequested) {
        val decor = activity?.window?.decorView
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        // Wait for the portrait configuration before showing navigation again.
        val hideNavigation = immersive || (portraitRequested && landscape)
        fun updateSystemBars() {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.statusBars())
            if (hideNavigation) controller?.hide(WindowInsetsCompat.Type.navigationBars())
            else controller?.show(WindowInsetsCompat.Type.navigationBars())
        }
        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) updateSystemBars()
        }
        updateSystemBars()
        decor?.viewTreeObserver?.addOnWindowFocusChangeListener(focusListener)
        onDispose {
            decor?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        }
    }

    // Keep the portrait request until the device itself returns to portrait;
    // otherwise restoring the sensor immediately can bounce back to landscape.
    var physicalOrientation by remember(activity, portraitRequested) {
        mutableIntStateOf(OrientationEventListener.ORIENTATION_UNKNOWN)
    }
    var physicalPortraitSeen by remember(activity, portraitRequested) { mutableStateOf(false) }
    var orientationSensorAvailable by remember(activity, portraitRequested) { mutableStateOf(true) }
    DisposableEffect(activity, portraitRequested) {
        val listener = if (activity != null && portraitRequested) {
            object : OrientationEventListener(activity) {
                override fun onOrientationChanged(orientation: Int) {
                    physicalOrientation = orientation
                }
            }.also {
                orientationSensorAvailable = it.canDetectOrientation()
                if (orientationSensorAvailable) it.enable()
            }
        } else null
        onDispose { listener?.disable() }
    }
    LaunchedEffect(activity, portraitRequested, landscape, physicalOrientation, orientationSensorAvailable) {
        if (activity != null && portraitRequested && !landscape) {
            // In portrait, a 90/270 degree display rotation means the device's
            // natural orientation is landscape (as on some tablets).
            val rotation = activity.display?.rotation
            val naturalLandscape = rotation == AndroidSurface.ROTATION_90 || rotation == AndroidSurface.ROTATION_270
            val physical = PlayerDisplayPolicy.physicalOrientation(physicalOrientation, naturalLandscape)
            // Restoring while the system's previous sensor orientation is
            // landscape can cause a landscape/portrait bounce. Keep portrait
            // until the next deliberate turn toward landscape.
            when (PlayerDisplayPolicy.rotationRecovery(physicalPortraitSeen, physical, orientationSensorAvailable)) {
                RotationRecovery.AwaitPortrait -> Unit
                RotationRecovery.AwaitLandscape -> physicalPortraitSeen = true
                RotationRecovery.Restore -> {
                    activity.requestedOrientation = originalOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    portraitRequested = false
                }
            }
        }
    }
    fun showPortrait() {
        fullscreen = false
        locked = false
        portraitRequested = true
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    fun stepBack() {
        if (activity != null && PlayerDisplayPolicy.returnToPortrait(fullscreen, landscape, portraitRequested)) {
            showPortrait()
        } else {
            onBack()
        }
    }
    // Registered inside AppScreen's player overlay so system Back follows the
    // same path as the toolbar. Modal sheets keep their own Back handling.
    BackHandler {
        when {
            frameOpen -> frameOpen = false
            optionsOpen && !immersive && quickPage != QuickPage.Menu -> quickPage = QuickPage.Menu
            optionsOpen -> optionsOpen = false
            else -> stepBack()
        }
    }
    val resizeMode = when (
        PlayerDisplayPolicy.scale(frameMode, ui.videoAspectRatio, viewport.width, viewport.height)
    ) {
        VideoScale.Fit -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoScale.Crop -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoScale.Stretch -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    // Keep tab state below the session boundary: changing tabs never owns or
    // replaces the player, surface, playback effects or toolbar.
    var showRecommendations by remember(player) { mutableStateOf(false) }
    val inlineVideo = orientation == Configuration.ORIENTATION_PORTRAIT && !fullscreen
    val toggleControls = { keyboardReveal = false; controlsVisible = !controlsVisible; interaction++ }
    val controlsLabel = stringResource(R.string.player_toggle_controls)
    val hasControls = controlsVisible || (ui.phase == PlaybackPhase.Ready && !player.playWhenReady) ||
        player.playbackState == Player.STATE_ENDED
    fun canSeek() = player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive &&
        player.duration > 0 && player.playerError == null && authorization?.isCurrent != false
    fun seekTo(position: Long, origin: Long? = null) {
        if (!canSeek()) return
        val target = position.coerceIn(0L, player.duration)
        player.seekTo(target)
        interaction++
        if (origin != null) {
            val feedbackOrigin = PlayerDisplayPolicy.seekFeedbackOrigin(seekFeedback?.start, seekFeedback?.target, origin)
            seekFeedback = if (target != feedbackOrigin) SeekPreview(feedbackOrigin, target) else null
            feedbackEvent++
        }
    }
    val toggleMute: () -> Unit = {
        muted = !muted
        player.volume = if (muted) 0f else gain
        interaction++
    }
    val seek: (Long) -> Unit = { seekTo(player.currentPosition + it) }
    val latestCanSeek by rememberUpdatedState(::canSeek)
    val latestSeekTo by rememberUpdatedState(::seekTo)
    val openPanel = when {
        ui.phase == PlaybackPhase.Failed -> null
        frameOpen -> PlayerPanel.Frame
        optionsOpen -> PlayerPanel.Options
        else -> null
    }
    val panelEntry = remember { FocusRequester() }
    val optionsOpener = remember { FocusRequester() }
    val frameOpener = remember { FocusRequester() }
    var returnFocusTo by remember(player) { mutableStateOf<PlayerPanel?>(null) }
    LaunchedEffect(openPanel, quickPage, wideOptions, keyboardInput, showResume) {
        if (!keyboardInput) {
            returnFocusTo = null
        } else if (openPanel != null) {
            returnFocusTo = openPanel
            if (openPanel == PlayerPanel.Options && quickPage == QuickPage.Resume && !showResume) {
                // The Resume switch may disappear if privacy changes while the panel is open.
                quickPage = QuickPage.Menu
            } else {
                panelEntry.requestFocus()
            }
        } else {
            val opener = returnFocusTo
            returnFocusTo = null
            if (opener != null && hasControls && ui.phase != PlaybackPhase.Failed && !locked) {
                when (opener) {
                    PlayerPanel.Frame -> frameOpener.requestFocus()
                    PlayerPanel.Options -> optionsOpener.requestFocus()
                }
            }
        }
    }
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()
            .focusProperties { onEnter = { if (openPanel != null) cancelFocusChange() } }
            .focusGroup()
            .background(MaterialTheme.colorScheme.surface)) {
            Box(
                if (inlineVideo) Modifier.fillMaxWidth().heightIn(min = 224.dp, max = 400.dp).aspectRatio(16f / 9f).background(Color.Black)
                else Modifier.fillMaxWidth().weight(1f).background(Color.Black),
            ) {
                AndroidView(
                    factory = { PlayerView(it).apply { useController = false; setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER) } },
                    update = { view ->
                        if (view.player !== player) view.player = player
                        if (view.keepScreenOn != ui.keepScreenOn) view.keepScreenOn = ui.keepScreenOn
                        if (view.resizeMode != resizeMode) view.resizeMode = resizeMode

                    },
                    onRelease = {
                        it.keepScreenOn = false
                        it.player = null
                    },
                    modifier = Modifier.fillMaxSize()
                        .onSizeChanged { viewport = it },
                )
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    if (locked && immersive && ui.phase != PlaybackPhase.Failed) {
                        Surface(
                            modifier = Modifier.align(Alignment.CenterEnd).padding(8.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = Color.Black.copy(alpha = 0.65f),
                            contentColor = Color.White,
                        ) {
                            IconButton(onClick = { locked = false; controlsVisible = true; interaction++ }) {
                                Icon(Icons.Filled.Lock, stringResource(R.string.player_unlock))
                            }
                        }
                    } else if (!frameOpen) {
                        if (ui.phase != PlaybackPhase.Failed) {
                            var surfaceFocused by remember { mutableStateOf(false) }
                            Box(Modifier.fillMaxSize()
                                .then(if (surfaceFocused && !hasControls) Modifier.border(2.dp, Color.White) else Modifier)
                                .onFocusChanged { surfaceFocused = it.isFocused }
                                .onKeyEvent { event ->
                                    if (optionsOpen || selectionOpen || event.key !in setOf(
                                            Key.Enter, Key.NumPadEnter, Key.DirectionCenter,
                                        )
                                    ) return@onKeyEvent false
                                    when (event.type) {
                                        KeyEventType.KeyDown -> true
                                        KeyEventType.KeyUp -> {
                                            toggleControls()
                                            keyboardReveal = controlsVisible
                                            true
                                        }
                                        else -> false
                                    }
                                }
                                .focusable(enabled = !optionsOpen && !selectionOpen)
                                .semantics { onClick(label = controlsLabel) { toggleControls(); true } }
                                .pointerInput(player, authorization) {
                                    detectTapGestures(
                                        onPress = {
                                            var released = false
                                            try {
                                                released = tryAwaitRelease()
                                            } finally {
                                                if (speedHoldActive) {
                                                    if (!released || !speedHoldAdjusted) playbackSpeed = speedHoldOriginal
                                                    player.setPlaybackSpeed(playbackSpeed)
                                                    speedHoldActive = false
                                                    speedFeedback = if (released && speedHoldAdjusted) playbackSpeed else null
                                                    feedbackEvent++
                                                }
                                            }
                                        },
                                        onLongPress = { offset ->
                                            if (authorization?.isCurrent != false && player.playerError == null) {
                                                speedHoldOriginal = playbackSpeed
                                                speedHoldStartY = offset.y
                                                speedHoldLeft = PlayerDisplayPolicy.speedAdjustmentSide(offset.x, size.width)
                                                speedHoldAdjusted = false
                                                speedHoldActive = true
                                                brightnessFeedback = null
                                                volumeFeedback = null
                                                seekFeedback = null
                                                val initialSpeed = PlayerDisplayPolicy.speedAtHoldStart(speedHoldOriginal, speedHoldLeft)
                                                speedFeedback = initialSpeed
                                                if (!speedHoldLeft) player.setPlaybackSpeed(initialSpeed)
                                            }
                                        },
                                        onTap = { toggleControls() },
                                        onDoubleTap = { tap ->
                                            if (authorization?.isCurrent != false && player.playerError == null) {
                                                val origin = player.currentPosition
                                                when {
                                                    tap.x < size.width * 0.15f -> latestSeekTo(origin - 10_000L, origin)
                                                    tap.x >= size.width * 0.85f -> latestSeekTo(origin + 10_000L, origin)
                                                    else -> {
                                                        player.togglePlayPause()
                                                        controlsVisible = true
                                                        interaction++
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                                .pointerInput(player, authorization, activity) {
                                    var start = 0L
                                    var feedbackOrigin = 0L
                                    var startVolume = 0f
                                    var startBrightness: Float? = null
                                    var brightnessSide = false
                                    var distance = 0f
                                    var horizontal: Boolean? = null
                                    detectDragGestures(
                                        orientationLock = null,
                                        onDragStart = { down, _, _ ->
                                            start = player.currentPosition
                                            feedbackOrigin = PlayerDisplayPolicy.seekFeedbackOrigin(seekFeedback?.start, seekFeedback?.target, start)
                                            startVolume = player.volume
                                            // Fix the control target from the raw down position, not the
                                            // post-slop position (which drifts across the midpoint).
                                            brightnessSide = PlayerDisplayPolicy.brightnessSide(down.position.x, size.width)
                                            startBrightness = if (brightnessSide && activity != null) {
                                                activity.window.attributes.screenBrightness.takeIf { it in 0f..1f }
                                                    ?: runCatching {
                                                        Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                                                            .coerceIn(0, 255) / 255f
                                                    }.getOrNull()
                                            } else null
                                            distance = 0f
                                            horizontal = null
                                            seekFeedback = null
                                            feedbackEvent++
                                            volumeFeedback = null
                                            brightnessFeedback = null
                                        },
                                        onDrag = { change, delta ->
                                            change.consume()
                                            val seekAxis = horizontal ?: (abs(delta.x) >= abs(delta.y)).also {
                                                horizontal = it
                                            }
                                            if (speedHoldActive) {
                                                return@detectDragGestures
                                            } else if (seekAxis && latestCanSeek()) {
                                                distance += delta.x
                                                val target = (start + (distance / size.width.coerceAtLeast(1) *
                                                    minOf(player.duration, 120_000L)).toLong()).coerceIn(0L, player.duration)
                                                gesturePosition = SeekPreview(feedbackOrigin, target)
                                            } else if (!seekAxis && player.playerError == null && authorization?.isCurrent != false) {
                                                volumeDragging = true
                                                distance -= delta.y
                                                if (brightnessSide) {
                                                    val brightness = startBrightness?.let {
                                                        PlayerDisplayPolicy.brightnessAfterDrag(it, distance, size.height)
                                                    }
                                                    if (brightness != null && activity != null) {
                                                        val attrs = activity.window.attributes
                                                        attrs.screenBrightness = brightness
                                                        activity.window.attributes = attrs
                                                        brightnessFeedback = (brightness * 100).roundToInt()
                                                    }
                                                } else {
                                                    val next = (startVolume + distance / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                                    muted = next == 0f
                                                    if (next > 0f) gain = next
                                                    player.volume = next
                                                    volumeFeedback = (next * 100).roundToInt()
                                                }
                                            }
                                        },
                                        onDragCancel = {
                                            gesturePosition = null
                                            volumeDragging = false
                                        },
                                        onDragEnd = {
                                            gesturePosition?.let { if (it.target != start) latestSeekTo(it.target, feedbackOrigin) }
                                            gesturePosition = null
                                            volumeDragging = false
                                        },
                                    )
                                }
                                .pointerInput(player, authorization) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        do {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (change.pressed && speedHoldActive && speedHoldLeft) {
                                                val distance = speedHoldStartY - change.position.y
                                                val step = minOf(24.dp.toPx(), size.height / 20f).coerceAtLeast(1f)
                                                if (speedHoldAdjusted || abs(distance) >= step / 2f) {
                                                    PlayerDisplayPolicy.speedAfterHoldDrag(speedHoldOriginal, distance, step)?.let {
                                                        speedHoldAdjusted = true
                                                        playbackSpeed = it
                                                        speedFeedback = it
                                                        player.setPlaybackSpeed(it)
                                                    }
                                                }
                                            }
                                        } while (change.pressed)
                                    }
                                })
                        }
                        PlayerControlFade(
                            visible = hasControls || ui.phase == PlaybackPhase.Failed,
                            modifier = Modifier.align(Alignment.TopCenter),
                        ) {
                            PlayerToolbar(
                                title = title,
                                showOptions = ui.phase != PlaybackPhase.Failed,
                                timerOn = sleepMinutes != 0,
                                onBack = ::stepBack,
                                episodePicker = episodePicker,
                                onSelectionOpen = { selectionOpen = it },
                                isFavorite = isFavorite,
                                onFavorite = onFavorite.takeIf { authorization?.isCurrent != false },
                                onSkip = if (canSeek()) ({ seekTo(player.currentPosition + 60_000L, player.currentPosition) }) else null,
                                optionsFocus = Modifier.focusRequester(optionsOpener),
                                onOptions = {
                                    if (keyboardInput) { controlsVisible = true; keyboardReveal = true }
                                    quickPage = QuickPage.Menu
                                    optionsOpen = true
                                },
                            )
                        }
                        if (hasControls && ui.phase != PlaybackPhase.Failed) {
                            if (immersive && landscape) IconButton(
                                onClick = { locked = true; controlsVisible = false },
                                modifier = Modifier.align(Alignment.CenterEnd).background(Color.Black.copy(alpha = 0.48f), RoundedCornerShape(24.dp)),
                            ) {
                                Icon(Icons.Filled.LockOpen, stringResource(R.string.lock_controls), tint = Color.White)
                            }
                        }
                        PlayerControlFade(
                            visible = hasControls && ui.phase != PlaybackPhase.Failed,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        ) {
                            PlaybackControls(
                                player = player,
                                seek = seek,
                                enabled = authorization?.isCurrent != false,
                                fullscreen = immersive,
                                onFullscreen = if (activity != null) ({
                                    if (immersive) showPortrait() else {
                                        portraitRequested = false
                                        fullscreen = true
                                        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                    }
                                }) else null,
                                onScrubbing = { active ->
                                    scrubActive = active
                                    if (active) { seekFeedback = null; feedbackEvent++ }
                                },
                                frameFocus = Modifier.focusRequester(frameOpener),
                                onFrameOpen = {
                                    if (keyboardInput) { controlsVisible = true; keyboardReveal = true }
                                    frameOpen = true
                                },
                                onPlayInteraction = { controlsVisible = true; interaction++ },
                                frameMode = frameMode,
                                muted = muted,
                                onMute = if (landscape && immersive && authorization?.isCurrent != false) toggleMute else null,
                            )
                        }
                    }
                    speedFeedback?.takeIf { !locked && !frameOpen && !optionsOpen &&
                        ui.phase != PlaybackPhase.Failed }?.let { rate ->
                        Surface(
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 54.dp),
                            shape = RoundedCornerShape(24.dp), color = Color(0xDE242832), contentColor = Color.White,
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.FastForward, null)
                                Text(stringResource(R.string.playback_speed) + " " +
                                    stringResource(R.string.speed, NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(rate)),
                                    style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    brightnessFeedback?.takeIf { !locked && !frameOpen && !optionsOpen &&
                        ui.phase != PlaybackPhase.Failed }?.let { percent ->
                        Surface(
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 54.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = Color(0xDE242832),
                            contentColor = Color.White,
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Brightness6, null)
                                Text(stringResource(R.string.player_brightness_feedback, percent),
                                    style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    volumeFeedback?.takeIf { !locked && !frameOpen && !optionsOpen &&
                        ui.phase != PlaybackPhase.Failed }?.let { percent ->
                        Surface(
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 54.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = Color(0xDE242832),
                            contentColor = Color.White,
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.VolumeUp, null)
                                Text(stringResource(R.string.player_volume_feedback, percent),
                                    style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    val feedback = gesturePosition ?: seekFeedback
                    if (feedback != null && feedback.start != feedback.target && !locked && !frameOpen && !optionsOpen && ui.phase != PlaybackPhase.Failed) {
                        Surface(
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 54.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = Color(0xDE242832),
                            contentColor = Color.White,
                        ) {
                            val forward = feedback.target > feedback.start
                            val amount = if (forward) feedback.target - feedback.start else feedback.start - feedback.target
                            Row(
                                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(if (forward) Icons.Filled.FastForward else Icons.Filled.FastRewind,
                                    stringResource(if (forward) R.string.player_seek_forward else R.string.player_seek_backward))
                                Column {
                                    Text((if (forward) "+" else "−") + formatPlaybackTime(amount),
                                        style = MaterialTheme.typography.labelLarge)
                                    Text(formatPlaybackTime(feedback.target) + " / " + formatPlaybackTime(player.duration.coerceAtLeast(0L)),
                                        style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    when (ui.phase) {
                        PlaybackPhase.Preparing -> if (!frameOpen && !optionsOpen) CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center).padding(12.dp),
                            color = Color.White,
                        )
                        PlaybackPhase.Failed -> {
                            val revoked = authorization?.isCurrent == false
                            val unsupported = generateSequence<Throwable>(player.playerError) { it.cause }
                                .take(8).any { it is RangePlaybackUnsupported }
                            val message = when {
                                revoked -> R.string.player_authorization_ended
                                unsupported -> R.string.player_range_required
                                else -> R.string.player_failed
                            }
                            if (revoked || unsupported) {
                                PlaybackTerminalHint(message, Modifier.align(Alignment.BottomCenter))
                            } else {
                                PlaybackTerminalHint(message, Modifier.align(Alignment.BottomCenter))
                                val retryLabel = stringResource(R.string.player_retry)
                                IconButton(
                                    onClick = {
                                        if (authorization?.isCurrent == false) onBack() else {
                                            locked = false
                                            player.prepare()
                                        }
                                    },
                                    modifier = Modifier.align(Alignment.Center).size(60.dp)
                                        .background(playerControlTint, CircleShape),
                                ) {
                                    Icon(Icons.Filled.Replay, retryLabel, tint = Color.White, modifier = Modifier.size(30.dp))
                                }
                            }
                        }
                        PlaybackPhase.Ready -> Unit
                    }
                }
            }
            if (inlineVideo && !locked) {
                key(player) {
                    PlayerInfoTabs(
                        title, detailDescription, detailTags, ui.durationMs, recommendations, related, recommendationEnabled,
                        recommendationImagesAllowed, onRecommendationImagesVisible, onRecommendationImagePreference,
                        recommendationImage, onRecommendation, showRecommendations, { showRecommendations = it }, episodeSection,
                        Modifier.fillMaxWidth().weight(1f), detailAuthor, metadataWorks, sourceProfiles,
                    )
                }
            }
        }
        if (openPanel != null) {
            val closePanel = { frameOpen = false; optionsOpen = false }
            Box(Modifier.matchParentSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = if (inlineVideo && !frameOpen) 0.08f else 0.42f))
                    .focusProperties { canFocus = false }
                    .clickable(onClickLabel = stringResource(R.string.player_close_panel), onClick = closePanel))
                MaterialTheme(colorScheme = playerPanelColors) {
                    Surface(
                        modifier = Modifier.align(
                                if (frameOpen && !inlineVideo) Alignment.BottomEnd else Alignment.TopEnd,
                            )
                            .padding(
                                end = if (frameOpen && !inlineVideo) 8.dp else 0.dp,
                                top = if (frameOpen && !inlineVideo) 8.dp else playerToolbarHeight,
                                bottom = if (frameOpen && !inlineVideo) 64.dp else 0.dp,
                            )
                            .widthIn(max = if (!frameOpen && quickPage == QuickPage.Menu && !wideOptions) 64.dp else 240.dp)
                            .heightIn(max = if (inlineVideo) 568.dp else 344.dp)
                            .fillMaxWidth()
                            .focusProperties { onExit = { cancelFocusChange() } }
                            .focusGroup(),
                        shape = RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp, bottomEnd = 0.dp, bottomStart = 12.dp),
                        color = Color(0xFF1B2029),
                        shadowElevation = 0.dp,
                        contentColor = Color(0xFFF2F3F7),
                    ) {
                        val changeResume: (Boolean) -> Unit = { enabled ->
                            progressStore.setEnabled(enabled)
                            progressSuppressed = false
                            resumeEnabled = enabled
                            if (enabled) saveProgress()
                        }
                        val clearResume = {
                            progressStore.clear()
                            progressSuppressed = true
                            Toast.makeText(context, R.string.progress_cleared, Toast.LENGTH_SHORT).show()
                        }
                        if (frameOpen) PlayerFrameChoices(frameMode, entryFocus = Modifier.focusRequester(panelEntry), onFrameMode = {
                            frameMode = it
                            closePanel()
                        })
                        else PlayerQuickOptions(
                            page = quickPage,
                            entryFocus = Modifier.focusRequester(panelEntry),
                            wide = wideOptions,
                            onToggleWidth = {
                                wideOptions = !wideOptions
                                playerUiPreferences.edit().putBoolean("wide_options", wideOptions).apply()
                            },
                            onPage = { quickPage = it },
                            speed = ui.speed,
                            sleepMinutes = sleepMinutes,
                            onSpeed = { playbackSpeed = it; player.setPlaybackSpeed(it); closePanel() },
                            onSleepTimer = { minutes ->
                                sleepMinutes = minutes
                                sleepDeadline = PlaybackSleepTimer.deadline(SystemClock.elapsedRealtime(), minutes)
                                closePanel()
                            },
                            allowProgress = showResume,
                            resumeEnabled = resumeEnabled,
                            onResumeEnabled = { changeResume(it); closePanel() },
                            onClearProgress = { clearResume(); closePanel() },
                            muted = muted,
                            onMute = { toggleMute(); closePanel() },
                        )
                    }
                }
            }
        }
        BackHandler(enabled = openPanel != null) {
            val closePanel = { frameOpen = false; optionsOpen = false }
            when {
                frameOpen -> frameOpen = false
                optionsOpen && !immersive && quickPage != QuickPage.Menu -> quickPage = QuickPage.Menu
                optionsOpen -> closePanel()
                else -> closePanel()
            }
        }
    }
}

private fun Player.togglePlayPause() {
    if (playWhenReady && playbackState != Player.STATE_ENDED) pause()
    else {
        if (playbackState == Player.STATE_ENDED) seekToDefaultPosition()
        play()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaybackControls(
    player: Player,
    seek: (Long) -> Unit,
    enabled: Boolean,
    fullscreen: Boolean,
    onFullscreen: (() -> Unit)?,
    onScrubbing: (Boolean) -> Unit,
    onFrameOpen: () -> Unit,
    frameFocus: Modifier,
    onPlayInteraction: () -> Unit,
    frameMode: PlayerFrameMode,
    muted: Boolean,
    onMute: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var position by remember(player) { mutableLongStateOf(player.currentPosition) }
    var scrub by remember(player) { mutableStateOf<Float?>(null) }
    var duration by remember(player) { mutableLongStateOf(player.duration.coerceAtLeast(0L)) }
    var playing by remember(player) { mutableStateOf(player.playWhenReady && player.playbackState != Player.STATE_ENDED) }
    val finishScrubbing by rememberUpdatedState(onScrubbing)
    DisposableEffect(player) { onDispose { finishScrubbing(false) } }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.coerceAtLeast(0L)
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            delay(250L)
        }
    }
    val seekable = enabled && duration > 0 && player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive
    val fraction = scrub ?: if (duration == 0L) 0f else (position.toDouble() / duration).toFloat().coerceIn(0f, 1f)
    val progressLabel = stringResource(R.string.player_seek)
    Surface(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, playerControlTint))),
        color = Color.Transparent,
        contentColor = Color.White,
    ) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(formatPlaybackTime(if (scrub == null) position else (fraction.toDouble() * duration).toLong()),
                    style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = fraction,
                    onValueChange = { scrub = it; onScrubbing(true) },
                    onValueChangeFinished = {
                        scrub?.let { if (seekable) seek((it.toDouble() * duration).toLong() - player.currentPosition) }
                        scrub = null
                        onScrubbing(false)
                    },
                    enabled = seekable,
                    thumb = {
                        Box(Modifier.size(12.dp)
                            .background(Color(0xFFE8EDF6).copy(alpha = if (seekable) 1f else 0.5f), CircleShape))
                    },
                    track = {
                        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                            val corners = CornerRadius(size.height / 2)
                            drawRoundRect(Color.White.copy(alpha = 0.28f), cornerRadius = corners)
                            val used = size.width * fraction
                            if (used > 0f) drawRoundRect(
                                Color(0xFFE8EDF6).copy(alpha = if (seekable) 1f else 0.5f),
                                topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - used else 0f, 0f),
                                size = Size(used, size.height),
                                cornerRadius = corners,
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).semantics { contentDescription = progressLabel },
                )
                Text(formatPlaybackTime(duration), style = MaterialTheme.typography.labelMedium, color = Color(0xFFD6DFEF))
            }
            BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 60.dp)) {
                val showMuteShortcut = maxWidth >= 382.dp
                Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { seek(-10_000) }, enabled = seekable, modifier = Modifier.size(54.dp)) {
                        Icon(Icons.Filled.Replay10, stringResource(R.string.player_rewind_ten), modifier = Modifier.size(28.dp))
                    }
                    IconButton(onClick = { seek(10_000) }, enabled = seekable, modifier = Modifier.size(54.dp)) {
                        Icon(Icons.Filled.Forward10, stringResource(R.string.player_forward_ten), modifier = Modifier.size(28.dp))
                    }
                }
                FilledIconButton(
                    onClick = {
                        player.togglePlayPause()
                        playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                        onPlayInteraction()
                    },
                    enabled = enabled,
                    modifier = Modifier.align(Alignment.Center).size(58.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black,
                    ),
                ) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        stringResource(if (playing) R.string.player_pause else R.string.player_play), modifier = Modifier.size(30.dp))
                }
                Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                    if (onMute != null && showMuteShortcut) {
                        IconButton(onClick = onMute, modifier = Modifier.size(54.dp)) {
                            Icon(if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                                stringResource(if (muted) R.string.unmute else R.string.mute), modifier = Modifier.size(28.dp))
                        }
                    }
                    val frameLabel = stringResource(R.string.player_frame_mode)
                    val selectedFrameLabel = stringResource(frameMode.label)
                    IconButton(onClick = onFrameOpen, modifier = frameFocus.size(54.dp)) {
                        Icon(Icons.Filled.AspectRatio, "$frameLabel: $selectedFrameLabel", modifier = Modifier.size(28.dp))
                    }
                    if (onFullscreen != null) IconButton(onClick = onFullscreen, modifier = Modifier.size(54.dp)) {
                        Icon(if (fullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                            stringResource(if (fullscreen) R.string.exit_fullscreen else R.string.fullscreen),
                            modifier = Modifier.size(28.dp))
                    }
                }
            }
        }
    }
}

private val panelSelection = Color(0xFFD4E1F5)
private val panelSecondary = Color(0xFFABB7C8)

@Composable
private fun PlayerFrameChoices(frameMode: PlayerFrameMode, entryFocus: Modifier, onFrameMode: (PlayerFrameMode) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.player_frame_mode), Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
            style = MaterialTheme.typography.titleMedium, color = Color(0xFFF3F5F9))
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                .selectableGroup().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PlayerFrameMode.entries.forEach { mode ->
                val selected = frameMode == mode
                Surface(
                    modifier = (if (selected) entryFocus else Modifier).fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = selected, role = Role.RadioButton) { onFrameMode(mode) },
                    color = if (selected) Color(0xFF334052) else Color.Transparent,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(mode.label), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge, color = Color(0xFFF0F3F8))
                        if (selected) Icon(Icons.Filled.Check, null, tint = panelSelection, modifier = Modifier.size(22.dp))
                    }
                }
            }
            if (frameMode == PlayerFrameMode.AutoCrop) {
                Text(stringResource(R.string.player_frame_auto_hint),
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    color = panelSecondary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun formatPlaybackTime(position: Long): String {
    val seconds = position / 1_000
    val hours = seconds / 3_600
    val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:$minutes:$remainder" else "$minutes:$remainder"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PlayerInfoTabs(
    title: String,
    description: String,
    tags: List<String>,
    durationMs: Long,
    recommendations: List<ContentReference>,
    related: List<Card>,
    recommendationEnabled: Boolean,
    imagesAllowed: Boolean,
    onImagesVisible: (Boolean) -> Unit,
    onImagePreference: (Boolean) -> Unit,
    image: suspend (String) -> String?,
    onRecommendation: (String) -> Unit,
    showRecommendations: Boolean,
    onTabSelected: (Boolean) -> Unit,
    episodeSection: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    author: String = "",
    metadataWorks: MetadataWorksActions? = null,
    sourceProfiles: (@Composable () -> Unit)? = null,
) {
    var showSourceProfiles by remember(sourceProfiles != null) { mutableStateOf(false) }
    val detailsScroll = rememberLazyListState()
    val relatedScroll = rememberLazyListState()
    var discovery by remember(metadataWorks?.sourceIdentity, metadataWorks?.originId, title, tags, author) { mutableStateOf<MetadataLookup?>(null) }
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        val lookup = discovery
        if (lookup != null && metadataWorks?.supports?.invoke(lookup) == true) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                MetadataWorks(lookup, metadataWorks) { discovery = null }
            }
            return@Surface
        }
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val hasRelated = recommendations.isNotEmpty() || related.isNotEmpty()
            if (hasRelated || sourceProfiles != null) PrimaryTabRow(
                selectedTabIndex = when {
                    showSourceProfiles && sourceProfiles != null -> if (hasRelated) 2 else 1
                    showRecommendations && hasRelated -> 1
                    else -> 0
                },
            ) {
                Tab(
                    selected = !showSourceProfiles && (!showRecommendations || !hasRelated),
                    onClick = { showSourceProfiles = false; onTabSelected(false) },
                    text = { Text(stringResource(R.string.nav_details)) },
                )
                if (hasRelated) Tab(
                    selected = !showSourceProfiles && showRecommendations,
                    onClick = { showSourceProfiles = false; onTabSelected(true) },
                    text = { Text(stringResource(R.string.related)) },
                )
                if (sourceProfiles != null) Tab(
                    selected = showSourceProfiles,
                    onClick = { showSourceProfiles = true },
                    text = { Text(stringResource(R.string.profile_heading)) },
                )
            }
            if (showSourceProfiles && sourceProfiles != null) {
                sourceProfiles()
            } else if (showRecommendations && hasRelated) {
                // Each entry requires an explicit image choice. Leaving this tab
                // retires the request eligibility before its content is disposed.
                var imagesVisible by remember { mutableStateOf(false) }
                val effectiveVisible = imagesAllowed && imagesVisible
                val latestVisibility by rememberUpdatedState(onImagesVisible)
                DisposableEffect(Unit) { onDispose { latestVisibility(false) } }
                LaunchedEffect(imagesAllowed) { if (!imagesAllowed) imagesVisible = false }
                LaunchedEffect(effectiveVisible) { onImagesVisible(effectiveVisible) }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = relatedScroll) {
                    if (recommendations.isEmpty()) {
                        item {
                            Text(stringResource(R.string.related_title_only), Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(related) { card ->
                            when (val searchRelated = metadataWorks?.searchRelated) {
                                null -> Text(card.title, Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodyMedium)
                                else -> TextButton(
                                    onClick = { searchRelated(card.title) },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                ) { Text(card.title, style = MaterialTheme.typography.bodyMedium) }
                            }
                        }
                    } else recommendationRows(
                        scope = "player", rows = recommendations, illustrated = effectiveVisible,
                        imagesAllowed = imagesAllowed, enabled = recommendationEnabled,
                        toggle = {
                            val next = !effectiveVisible
                            onImagesVisible(next)
                            imagesVisible = next
                            onImagePreference(next)
                        }, image = image, select = onRecommendation,
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = detailsScroll) {
                    item {
                        var expanded by remember(description) { mutableStateOf(false) }
                        var canExpand by remember(description) { mutableStateOf(false) }
                        Column(
                            Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(title, style = MaterialTheme.typography.titleLarge)
                            if (durationMs > 0) Text(
                                stringResource(R.string.browse_duration) + " · " + formatPlaybackTime(durationMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (tags.isNotEmpty() || author.isNotBlank()) FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val fields = listOfNotNull(
                                    author.takeIf(String::isNotBlank)?.let { MetadataLookup(MetadataKind.Author, it) },
                                ) + tags.map { MetadataLookup(MetadataKind.Tag, it) }
                                fields.forEach { field ->
                                    val label = if (field.kind == MetadataKind.Author)
                                        stringResource(R.string.metadata_author_value, field.value) else field.value
                                    if (metadataWorks?.supports?.invoke(field) == true) {
                                        androidx.compose.material3.AssistChip(
                                            onClick = { discovery = field }, label = { Text(label) },
                                        )
                                    } else {
                                        Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                            Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                            episodeSection?.invoke()
                            if (description.isNotBlank()) {
                                Text(
                                    description,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = if (expanded) Int.MAX_VALUE else 5,
                                    overflow = TextOverflow.Ellipsis,
                                    onTextLayout = { if (!expanded) canExpand = it.hasVisualOverflow },
                                )
                                if (canExpand || expanded) TextButton(onClick = { expanded = !expanded }) {
                                    Text(stringResource(if (expanded) R.string.player_description_less else R.string.player_description_more))
                                }
                            }
                        }
                    }
                    if (recommendations.isNotEmpty() || related.isNotEmpty()) {
                        item {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.related), Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleMedium)
                                TextButton(onClick = { onTabSelected(true) }) {
                                    Text(stringResource(R.string.player_related_more))
                                }
                            }
                        }
                        if (recommendations.isNotEmpty()) {
                            items(recommendations.take(3)) { row ->
                                RecommendationRow(row.title, row.group,
                                    onClick = { onRecommendation(row.id) }.takeIf { recommendationEnabled })
                            }
                        } else {
                            // Legacy titles have no verified target; search them in this source when allowed.
                            items(related.take(3)) { card ->
                                val searchRelated = metadataWorks?.searchRelated
                                RecommendationRow(
                                    card.title,
                                    onClick = searchRelated?.let { search -> { search(card.title) } },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerToolbar(
    title: String,
    showOptions: Boolean,
    timerOn: Boolean,
    onBack: () -> Unit,
    episodePicker: (@Composable ((Boolean) -> Unit) -> Unit)?,
    onSelectionOpen: (Boolean) -> Unit,
    isFavorite: Boolean,
    onFavorite: (() -> Unit)?,
    onSkip: (() -> Unit)?,
    onOptions: () -> Unit,
    optionsFocus: Modifier,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(playerControlTint, Color.Transparent))),
        color = Color.Transparent,
        contentColor = Color.White,
    ) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(playerToolbarHeight)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), modifier = Modifier.size(28.dp))
            }
            Text(
                title, Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            episodePicker?.invoke(onSelectionOpen)
            if (onFavorite != null) IconButton(onClick = onFavorite, modifier = Modifier.size(playerToolbarHeight)) {
                Icon(
                    if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = stringResource(if (isFavorite) R.string.player_remove_favorite else R.string.save),
                    modifier = Modifier.size(28.dp),
                    tint = if (isFavorite) Color(0xFFF0C4D0) else Color.White,
                )
            }
            if (onSkip != null) IconButton(onClick = onSkip, modifier = Modifier.size(playerToolbarHeight)) {
                val skipLabel = stringResource(R.string.player_skip_sixty)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.semantics { contentDescription = skipLabel },
                ) {
                    Icon(Icons.Filled.FastForward, null, modifier = Modifier.size(20.dp))
                    Text("60", style = MaterialTheme.typography.labelSmall)
                }
            }
            if (showOptions) IconButton(onClick = onOptions, modifier = optionsFocus.size(playerToolbarHeight)) {
                Icon(Icons.Filled.Settings, stringResource(
                    if (timerOn) R.string.player_options_timer_on else R.string.player_options,
                ), modifier = Modifier.size(28.dp))
            }
        }
    }
}

private enum class PlayerPanel { Options, Frame }

private enum class QuickPage { Menu, Speed, Timer, Resume }

@Composable
private fun PlayerQuickOptions(
    page: QuickPage,
    entryFocus: Modifier,
    wide: Boolean,
    onToggleWidth: () -> Unit,
    onPage: (QuickPage) -> Unit,
    speed: Float,
    sleepMinutes: Int,
    onSpeed: (Float) -> Unit,
    onSleepTimer: (Int) -> Unit,
    allowProgress: Boolean,
    resumeEnabled: Boolean,
    onResumeEnabled: (Boolean) -> Unit,
    onClearProgress: () -> Unit,
    muted: Boolean,
    onMute: () -> Unit,
) {
    val number = remember { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 } }
    val timers = listOf(0, 15, 30, 60)
    val timerLabel: @Composable (Int) -> String = { minutes ->
        if (minutes == 0) stringResource(R.string.sleep_off)
        else stringResource(R.string.sleep_short_minutes, minutes)
    }
    val pageLabel = stringResource(when (page) {
        QuickPage.Speed -> R.string.playback_speed
        QuickPage.Timer -> R.string.sleep_timer
        QuickPage.Resume -> R.string.progress_label
        QuickPage.Menu -> R.string.player_options
    })
    Column(Modifier.fillMaxWidth().semantics { contentDescription = pageLabel }) {
        key(page) {
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                when (page) {
                    QuickPage.Menu -> {
                        PlayerOptionIcon(Icons.Filled.Speed, stringResource(R.string.playback_speed),
                            stringResource(R.string.speed, number.format(speed)), wide, modifier = entryFocus) { onPage(QuickPage.Speed) }
                        PlayerOptionIcon(Icons.Filled.Timer, stringResource(R.string.sleep_timer),
                            timerLabel(sleepMinutes).takeIf { wide || sleepMinutes > 0 }, wide) { onPage(QuickPage.Timer) }
                        PlayerOptionIcon(if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                            stringResource(if (muted) R.string.unmute else R.string.mute), null, wide, onClick = onMute)
                        if (allowProgress) PlayerOptionIcon(Icons.Filled.History,
                            stringResource(R.string.progress_label), null, wide) { onPage(QuickPage.Resume) }
                        PlayerOptionIcon(Icons.Filled.ViewAgenda,
                            stringResource(if (wide) R.string.player_settings_compact else R.string.player_settings_expand),
                            null, wide, onClick = onToggleWidth)
                    }
                    QuickPage.Speed, QuickPage.Timer -> Column(Modifier.selectableGroup()) {
                        Text(pageLabel, Modifier.padding(start = 10.dp, top = 8.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.titleSmall)
                        val labels = if (page == QuickPage.Speed) speeds.map { stringResource(R.string.speed, number.format(it)) }
                            else timers.map { timerLabel(it) }
                        val selected = if (page == QuickPage.Speed) speeds.indexOf(speed) else timers.indexOf(sleepMinutes)
                        labels.indices.chunked(if (page == QuickPage.Speed) 2 else 1).forEach { indices ->
                            Row(Modifier.fillMaxWidth()) {
                                indices.forEach { index ->
                                    val active = index == selected
                                    Surface(
                                        modifier = (if (index == 0) entryFocus else Modifier).weight(1f).heightIn(min = 48.dp)
                                            .selectable(selected = active, role = Role.RadioButton) {
                                                if (page == QuickPage.Speed) onSpeed(speeds[index]) else onSleepTimer(timers[index])
                                            },
                                        color = if (active) Color(0xFF334052) else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp),
                                    ) {
                                        Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(labels[index], Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                            if (active) Icon(Icons.Filled.Check, null, tint = panelSelection, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                                if (page == QuickPage.Speed && indices.size == 1) Box(Modifier.weight(1f))
                            }
                        }
                    }
                    QuickPage.Resume -> if (allowProgress) {
                        PlayerResumeOptions(resumeEnabled, onResumeEnabled, onClearProgress, Modifier.padding(horizontal = 8.dp), entryFocus)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerOptionIcon(
    icon: ImageVector, label: String, value: String?, wide: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    if (wide) {
        Row(
            modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = panelSelection)
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (value != null) Text(value, style = MaterialTheme.typography.labelMedium, color = panelSecondary)
        }
        return
    }
    IconButton(onClick = onClick, modifier = modifier.fillMaxWidth().height(48.dp)) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.clearAndSetSemantics {
                contentDescription = if (value == null) label else "$label, $value"
            },
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = panelSelection)
            if (value != null) Text(
                value,
                style = MaterialTheme.typography.labelSmall,
                color = panelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlayerResumeOptions(
    enabled: Boolean,
    onEnabled: (Boolean) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    entryFocus: Modifier = Modifier,
) {
    Column(modifier) {
        val label = stringResource(R.string.progress_label)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.progress_privacy_hint), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = onEnabled,
                modifier = entryFocus.semantics { contentDescription = label })
        }
        if (enabled) TextButton(onClick = onClear) { Text(stringResource(R.string.progress_clear)) }
    }
}

@Composable
private fun PlaybackTerminalHint(message: Int, modifier: Modifier) {
    Surface(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, playerControlTint))),
        color = Color.Transparent,
        contentColor = Color(0xFFF2F3F7),
    ) {
        Text(
            stringResource(message), Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
