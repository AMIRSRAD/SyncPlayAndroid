package com.syncplay.android.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.content.pm.ActivityInfo
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AddReaction
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.StayCurrentLandscape
import androidx.compose.material.icons.filled.StayCurrentPortrait
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.syncplay.android.files.Verification
import com.syncplay.android.session.ConnectionState
import com.syncplay.android.session.PlaybackUiState
import com.syncplay.android.session.SessionController
import com.syncplay.android.session.SessionUiState
import com.syncplay.android.session.formatTime
import com.syncplay.android.ui.theme.PlayerScrim
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private const val CONTROLS_TIMEOUT_MS = 3_500L
private const val SEEK_STEP_SECONDS = 10.0

/**
 * Below this the rate difference is drift correction rather than a chosen speed, so the
 * badge stays hidden. The correction band is ±3%; this leaves a little headroom.
 */
private const val SPEED_BADGE_THRESHOLD = 0.05

/** What the transient centre HUD is currently reporting. */
private data class Hud(val icon: ImageVector, val label: String, val progress: Float?)

/**
 * Rotation, cycled by the rotate button.
 *
 * [AUTO] follows the device, which is what most watching wants. The two locks exist for
 * the case the sensor cannot help with: lying down, where the phone's idea of "up" and the
 * viewer's stop agreeing.
 */
private enum class ScreenOrientation(val label: String, val activityValue: Int) {
    AUTO("Auto-rotate", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
    LANDSCAPE("Landscape", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
    PORTRAIT("Portrait", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);

    fun next(): ScreenOrientation = entries[(ordinal + 1) % entries.size]
}

// Two different OptIn annotations are in play here: androidx.annotation.OptIn for
// Media3's @UnstableApi, and Kotlin's for Compose's experimental markers. The Kotlin one
// must be fully qualified because the AndroidX one is imported under the same name.
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    controller: SessionController,
    session: SessionUiState,
    playback: PlaybackUiState,
    isInPip: Boolean,
    canPip: Boolean,
    onEnterPip: () -> Unit,
    onBack: () -> Unit,
    onPickSubtitle: () -> Unit,
) {
    // In Picture-in-Picture the window is a thumbnail: any chrome would cover the film and
    // no control is large enough to hit. The system provides its own play/pause affordance.
    if (isInPip) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = controller.media.player
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                onRelease = { view -> view.player = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }

    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val audio = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var chatDocked by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showTracksSheet by remember { mutableStateOf(false) }
    var showPeers by remember { mutableStateOf(false) }
    var showReactions by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableStateOf<Float?>(null) }
    var showRemaining by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var hud by remember { mutableStateOf<Hud?>(null) }
    var seekFeedback by remember { mutableStateOf<Pair<Boolean, Int>?>(null) }
    var brightness by remember { mutableFloatStateOf(activity.currentBrightness()) }
    var orientation by remember { mutableStateOf(ScreenOrientation.AUTO) }

    // The lock is the player's, not the app's — leaving the screen must hand rotation back
    // to the system, or the whole app stays pinned to whatever was chosen here.
    DisposableEffect(activity) {
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    // Only a live connection routes actions through the host; otherwise the player is
    // ours to drive directly.
    val inSession = session.connection == ConnectionState.CONNECTED

    fun togglePlay() {
        controller.controlPlayPause()
    }

    fun seekBy(delta: Double) {
        // The controller decides host-versus-guest and reads the live position itself.
        // Deciding here would mean capturing session state in a gesture closure, which the
        // keyed pointerInput below can hold stale for the life of a session.
        controller.controlSeekBy(delta)
    }

    // Controls fade out during playback so they do not sit over the film. Scrubbing and
    // the lock screen both suppress it — nothing is more irritating than the bar vanishing
    // mid-drag.
    LaunchedEffect(controlsVisible, playback.isPlaying, scrubFraction, locked) {
        if (controlsVisible && playback.isPlaying && scrubFraction == null && !locked) {
            delay(CONTROLS_TIMEOUT_MS)
            controlsVisible = false
        }
    }

    LaunchedEffect(hud) {
        if (hud != null) {
            delay(700)
            hud = null
        }
    }

    LaunchedEffect(seekFeedback) {
        if (seekFeedback != null) {
            delay(600)
            seekFeedback = null
        }
    }

    DisposableEffect(chatDocked) {
        controller.setChatVisible(chatDocked)
        onDispose { controller.setChatVisible(false) }
    }

    // Brightness is a window attribute, so it must be handed back when the screen goes
    // away, or the whole app stays stuck at whatever the user dialled in here.
    DisposableEffect(activity) {
        onDispose { activity?.setBrightness(-1f) }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
    // Docked chat shrinks the video rather than covering it — the whole point is to watch
    // and talk at once. Landscape puts chat down the side, where a phone has width to
    // spare; portrait puts it underneath, the shape everyone already knows from YouTube.
    val landscape = maxWidth > maxHeight
    val docked = chatDocked && !locked
    val videoWidth = if (docked && landscape) maxWidth * 0.58f else maxWidth
    val videoHeight = if (docked && !landscape) maxHeight * 0.40f else maxHeight

    Box(
        Modifier
            .size(videoWidth, videoHeight)
            .align(Alignment.TopStart)
            // Keyed only on `locked` now: the transport callbacks route through the
            // controller, so there is no session state left in this closure to go stale.
            .pointerInput(locked) {
                if (locked) {
                    detectTapGestures { controlsVisible = !controlsVisible }
                    return@pointerInput
                }
                detectTapGestures(
                    onTap = { controlsVisible = !controlsVisible },
                    onDoubleTap = { offset ->
                        val third = size.width / 3f
                        when {
                            offset.x < third -> {
                                seekBy(-SEEK_STEP_SECONDS)
                                seekFeedback = false to SEEK_STEP_SECONDS.toInt()
                            }
                            offset.x > size.width - third -> {
                                seekBy(SEEK_STEP_SECONDS)
                                seekFeedback = true to SEEK_STEP_SECONDS.toInt()
                            }
                            else -> togglePlay()
                        }
                    },
                )
            }
            .pointerInput(locked) {
                if (locked) return@pointerInput
                var onLeftHalf = true
                detectVerticalDragGestures(
                    onDragStart = { offset -> onLeftHalf = offset.x < size.width / 2f },
                    onDragEnd = { },
                ) { change, dragAmount ->
                    change.consume()
                    // Dragging up should raise the value, so the sign is inverted; a full
                    // screen height is one whole sweep of the range.
                    val step = -dragAmount / size.height
                    if (onLeftHalf) {
                        brightness = (brightness + step).coerceIn(0.01f, 1f)
                        activity?.setBrightness(brightness)
                        hud = Hud(
                            Icons.Default.BrightnessHigh,
                            "${(brightness * 100).roundToInt()}%",
                            brightness,
                        )
                    } else if (audio != null) {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val target = (current + step * max).roundToInt().coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                        hud = Hud(
                            Icons.AutoMirrored.Filled.VolumeUp,
                            "${(target * 100f / max).roundToInt()}%",
                            target.toFloat() / max,
                        )
                    }
                }
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = controller.media.player
                    // Controls are drawn in Compose so guest actions can be routed as
                    // intents rather than moving this player directly.
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { view -> view.resizeMode = resizeMode },
            // The ExoPlayer instance outlives this screen, so it keeps a reference to any
            // PlayerView still attached to it. Detaching on dispose is what stops each
            // visit to the player leaking an Activity-scoped view.
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize(),
        )

        if (playback.isBuffering) {
            CircularProgressIndicator(
                Modifier.align(Alignment.Center).size(46.dp),
                color = Color.White,
                strokeWidth = 3.dp,
            )
        }

        DoubleTapFeedback(seekFeedback, Modifier.fillMaxSize())
        HudOverlay(hud, Modifier.align(Alignment.Center))

        // Above the video but below the chrome, and never intercepting touches — a
        // reaction must not swallow a tap meant for the controls.
        ReactionOverlay(
            controller.reactions,
            Modifier
                .fillMaxSize()
                .padding(bottom = 96.dp),
        )

        // ------------------------------------------------------------- chrome
        AnimatedVisibility(
            visible = controlsVisible && !locked,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize().background(PlayerScrim.CenterDim)) {
                TopBar(
                    session = session,
                    playback = playback,
                    onBack = onBack,
                    onTogglePeers = { showPeers = true },
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                CenterTransport(
                    isPlaying = playback.isPlaying,
                    onPlayPause = ::togglePlay,
                    onSeekDelta = ::seekBy,
                    modifier = Modifier.align(Alignment.Center),
                )

                BottomBar(
                    playback = playback,
                    session = session,
                    scrubFraction = scrubFraction,
                    showRemaining = showRemaining,
                    onToggleTimeDisplay = { showRemaining = !showRemaining },
                    onScrubStart = { scrubFraction = it },
                    onScrub = { scrubFraction = it },
                    onScrubEnd = {
                        val target = (scrubFraction ?: 0f) * playback.durationSeconds
                        scrubFraction = null
                        controller.controlSeek(target)
                    },
                    onLock = { locked = true; controlsVisible = false },
                    onResize = {
                        resizeMode = nextResizeMode(resizeMode)
                        hud = Hud(Icons.Default.AspectRatio, resizeLabel(resizeMode), null)
                    },
                    orientation = orientation,
                    onRotate = {
                        orientation = orientation.next()
                        activity?.requestedOrientation = orientation.activityValue
                        hud = Hud(Icons.Default.ScreenRotation, orientation.label, null)
                    },
                    canPip = canPip,
                    onPip = onEnterPip,
                    canReact = inSession,
                    onToggleReactions = { showReactions = !showReactions },
                    onChat = { chatDocked = !chatDocked },
                    onSpeed = { showSpeedSheet = true },
                    onTracks = { showTracksSheet = true },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }

        // A locked screen keeps one affordance, otherwise there is no way back out.
        AnimatedVisibility(
            visible = locked && controlsVisible,
            enter = scaleIn(tween(160)) + fadeIn(),
            exit = scaleOut(tween(160)) + fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 22.dp),
        ) {
            IconButton(
                onClick = { locked = false; controlsVisible = true },
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(PlayerScrim.Pill),
            ) {
                Icon(Icons.Default.LockOpen, "Unlock controls", tint = Color.White)
            }
        }

        AnimatedVisibility(
            visible = showReactions && controlsVisible && !locked,
            enter = fadeIn(tween(140)) + scaleIn(tween(140)),
            exit = fadeOut(tween(140)) + scaleOut(tween(140)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                    )
                )
                .padding(bottom = 118.dp),
        ) {
            ReactionPicker(onPick = { emoji ->
                controller.sendReaction(emoji)
                showReactions = false
            })
        }

        // Sits above the transport bar rather than in the banner slot: it is an offer, not
        // a problem, and it must not displace an error.
        playback.resumedFrom?.let { from ->
            ResumeNotice(
                fromSeconds = from,
                onStartOver = controller::restartFromBeginning,
                onDismiss = controller::dismissResumeNotice,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                        )
                    )
                    .padding(bottom = 118.dp),
            )
        }

        StatusBanner(
            playbackError = playback.errorMessage,
            verification = session.verification,
            bufferingPeers = session.bufferingPeers,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
                .padding(top = 62.dp),
        )

        // Chat you can follow without opening anything. Only when the panel is closed —
        // with it open the messages are already on screen, and showing them twice would
        // just cover the picture.
        if (!docked) {
            AmbientChat(
                messages = session.chat,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                        )
                    )
                    .padding(start = 14.dp, end = 14.dp, bottom = if (controlsVisible) 132.dp else 20.dp),
            )
        }
    }

    // The docked panel. Sized to whatever the video gave up, so the two exactly tile the
    // screen and nothing overlaps.
    if (docked) {
        Box(
            Modifier
                .align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter)
                .then(
                    if (landscape) Modifier.width(maxWidth - videoWidth).fillMaxHeight()
                    else Modifier.fillMaxWidth().height(maxHeight - videoHeight)
                )
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                    )
                )
        ) {
            ChatPanel(
                messages = session.chat,
                canSend = inSession,
                onSend = controller::sendChat,
                onSeekTo = { seconds -> controller.controlSeek(seconds) },
                onClose = { chatDocked = false },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    }

    // ---------------------------------------------------------------- overlays

    // The chat sheet used to be a modal covering the video, which meant reading chat and
    // watching were mutually exclusive. It is now the docked panel above: in portrait it
    // still rises from the bottom, but the video shrinks to sit above it rather than
    // being hidden behind it.

    if (showSpeedSheet) {
        SpeedSheet(
            current = playback.speed,
            onDismiss = { showSpeedSheet = false },
            onPick = { speed ->
                showSpeedSheet = false
                controller.controlSpeed(speed)
            },
        )
    }

    if (showTracksSheet) {
        TracksSheet(
            controller = controller,
            onDismiss = { showTracksSheet = false },
            onPickExternal = {
                showTracksSheet = false
                onPickSubtitle()
            },
        )
    }

    if (showPeers) {
        AlertDialog(
            onDismissRequest = { showPeers = false },
            confirmButton = { TextButton(onClick = { showPeers = false }) { Text("Close") } },
            title = { Text("In this session") },
            text = {
                Column {
                    if (session.peers.isEmpty()) {
                        Text("No other peers connected.")
                    } else {
                        session.peers.forEach { peer ->
                            val buffering = peer in session.bufferingPeers
                            Text(if (buffering) "$peer — buffering" else peer)
                        }
                    }
                }
            },
        )
    }

    session.pendingUrl?.let { url ->
        AlertDialog(
            onDismissRequest = controller::dismissPendingUrl,
            title = { Text("Watch together?") },
            text = {
                Column {
                    Text("The host is streaming:")
                    Spacer(Modifier.height(6.dp))
                    Text(url, style = MaterialTheme.typography.labelSmall, maxLines = 4)
                }
            },
            confirmButton = { TextButton(onClick = controller::acceptPendingUrl) { Text("Watch") } },
            dismissButton = { TextButton(onClick = controller::dismissPendingUrl) { Text("No thanks") } },
        )
    }
}

// -------------------------------------------------------------------- chrome

@Composable
private fun TopBar(
    session: SessionUiState,
    playback: PlaybackUiState,
    onBack: () -> Unit,
    onTogglePeers: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(PlayerScrim.Top)
            // Only the top and side insets: taking the bottom one here would push the bar
            // down by the height of the navigation bar.
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
        }
        Text(
            playback.sourceName,
            color = Color.White,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        SyncChip(session.confidence, session.driftSeconds)
        if (session.peers.isNotEmpty()) {
            IconButton(onClick = onTogglePeers) {
                BadgedBox(badge = { Badge { Text("${session.peers.size}") } }) {
                    Icon(Icons.Default.People, "Peers", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun CenterTransport(
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    onSeekDelta: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(34.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassButton(
            icon = Icons.Default.Replay10,
            description = "Back 10 seconds",
            size = 52.dp,
            iconSize = 28.dp,
            onClick = { onSeekDelta(-SEEK_STEP_SECONDS) },
        )
        // The primary action is deliberately the largest target on the screen.
        GlassButton(
            icon = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
            description = if (isPlaying) "Pause" else "Play",
            size = 76.dp,
            iconSize = 42.dp,
            emphasised = true,
            onClick = onPlayPause,
        )
        GlassButton(
            icon = Icons.Default.Forward10,
            description = "Forward 10 seconds",
            size = 52.dp,
            iconSize = 28.dp,
            onClick = { onSeekDelta(SEEK_STEP_SECONDS) },
        )
    }
}

@Composable
private fun GlassButton(
    icon: ImageVector,
    description: String,
    size: Dp,
    iconSize: Dp,
    emphasised: Boolean = false,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(
                if (emphasised) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.34f)
            ),
    ) {
        Icon(icon, description, tint = Color.White, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun BottomBar(
    playback: PlaybackUiState,
    session: SessionUiState,
    scrubFraction: Float?,
    showRemaining: Boolean,
    onToggleTimeDisplay: () -> Unit,
    onScrubStart: (Float) -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
    onLock: () -> Unit,
    onResize: () -> Unit,
    orientation: ScreenOrientation,
    onRotate: () -> Unit,
    canPip: Boolean,
    onPip: () -> Unit,
    canReact: Boolean,
    onToggleReactions: () -> Unit,
    onChat: () -> Unit,
    onSpeed: () -> Unit,
    onTracks: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val duration = playback.durationSeconds
    val liveFraction =
        if (duration > 0) (playback.positionSeconds / duration).toFloat().coerceIn(0f, 1f) else 0f
    val fraction = scrubFraction ?: liveFraction
    val bufferedFraction =
        if (duration > 0) (playback.bufferedSeconds / duration).toFloat().coerceIn(0f, 1f) else 0f
    val shownSeconds = fraction * duration

    Column(
        modifier
            .fillMaxWidth()
            .background(PlayerScrim.Bottom)
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                )
            )
            .padding(horizontal = 14.dp)
            .padding(top = 30.dp, bottom = 8.dp),
    ) {
        SeekBar(
            fraction = fraction,
            bufferedFraction = bufferedFraction,
            enabled = duration > 0,
            onScrubStart = onScrubStart,
            onScrub = onScrub,
            onScrubEnd = onScrubEnd,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatTime(shownSeconds),
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                " / ",
                color = Color.White.copy(alpha = 0.5f),
                style = MaterialTheme.typography.labelMedium,
            )
            // Tapping swaps total for remaining — the two things people actually want.
            Text(
                if (showRemaining) "-${formatTime((duration - shownSeconds).coerceAtLeast(0.0))}"
                else formatTime(duration),
                color = Color.White.copy(alpha = 0.72f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .pointerInput(Unit) { detectTapGestures { onToggleTimeDisplay() } }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )

            Spacer(Modifier.weight(1f))

            // Only a speed the *user* chose. The sync engine continuously nudges the rate
            // by up to ±3% to correct drift, so this value is almost never exactly 1.0
            // while synced — testing against 1.0 put a meaningless "1.0234567890123×" on
            // screen. Anything inside the correction band is machinery, not information.
            if (abs(playback.speed - 1.0) > SPEED_BADGE_THRESHOLD) {
                Text(
                    "${formatSpeed(playback.speed)}×",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            BarButton(Icons.Default.Lock, "Lock controls", onLock)
            BarButton(Icons.Default.AspectRatio, "Change video fit", onResize)
            BarButton(
                // The icon carries the state: a plain rotate arrow while following the
                // device, a pinned screen once locked to one way up.
                icon = when (orientation) {
                    ScreenOrientation.AUTO -> Icons.Default.ScreenRotation
                    ScreenOrientation.LANDSCAPE -> Icons.Default.StayCurrentLandscape
                    ScreenOrientation.PORTRAIT -> Icons.Default.StayCurrentPortrait
                },
                description = orientation.label,
                onClick = onRotate,
                tint = if (orientation == ScreenOrientation.AUTO) Color.White
                else MaterialTheme.colorScheme.primary,
            )
            if (canPip) {
                BarButton(Icons.Default.PictureInPictureAlt, "Picture in picture", onPip)
            }
            Spacer(Modifier.weight(1f))
            // Reactions only mean something with an audience.
            if (canReact) {
                BarButton(Icons.Default.AddReaction, "Send a reaction", onToggleReactions)
            }
            BarButton(Icons.Default.Speed, "Playback speed", onSpeed)
            BarButton(Icons.Default.ClosedCaption, "Subtitles and audio", onTracks)
            IconButton(onClick = onChat) {
                BadgedBox(badge = {
                    if (session.unreadChat > 0) Badge { Text("${session.unreadChat}") }
                }) {
                    Icon(Icons.AutoMirrored.Filled.Chat, "Chat", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun BarButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    tint: Color = Color.White,
) {
    IconButton(onClick = onClick) {
        Icon(icon, description, tint = tint)
    }
}

/**
 * Seek bar with a buffered-ahead track.
 *
 * Hand-built rather than a [androidx.compose.material3.Slider] because the buffered
 * indicator has to sit between the track and the progress fill, and because a media
 * scrubber wants a tap anywhere on the bar to seek there.
 */
@Composable
private fun SeekBar(
    fraction: Float,
    bufferedFraction: Float,
    enabled: Boolean,
    onScrubStart: (Float) -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
) {
    var widthPx by remember { mutableIntStateOf(1) }
    var dragging by remember { mutableStateOf(false) }
    val thumbSize by animateFloatAsState(if (dragging) 17f else 12f, tween(140), label = "thumb")

    Box(
        Modifier
            .fillMaxWidth()
            .height(26.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val f = (offset.x / size.width).coerceIn(0f, 1f)
                    onScrubStart(f)
                    onScrubEnd()
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragging = true
                        onScrubStart((offset.x / size.width).coerceIn(0f, 1f))
                    },
                    onDragEnd = { dragging = false; onScrubEnd() },
                    onDragCancel = { dragging = false; onScrubEnd() },
                ) { change, _ ->
                    change.consume()
                    onScrub((change.position.x / size.width).coerceIn(0f, 1f))
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.22f))
        )
        Box(
            Modifier
                .fillMaxWidth(bufferedFraction)
                .height(4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.34f))
        )
        Box(
            Modifier
                .fillMaxWidth(fraction)
                .height(4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        Box(
            Modifier
                .offset {
                    IntOffset((fraction * widthPx).roundToInt() - (thumbSize.dp.toPx() / 2).roundToInt(), 0)
                }
                .size(thumbSize.dp)
                .clip(CircleShape)
                .background(if (enabled) MaterialTheme.colorScheme.primary else Color.Transparent)
        )
    }
}

// ------------------------------------------------------------------ overlays

@Composable
private fun HudOverlay(hud: Hud?, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = hud != null,
        enter = fadeIn(tween(90)),
        exit = fadeOut(tween(220)),
        modifier = modifier,
    ) {
        if (hud == null) return@AnimatedVisibility
        Column(
            Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(PlayerScrim.Pill)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(hud.icon, null, tint = Color.White, modifier = Modifier.size(28.dp))
            Spacer(Modifier.height(8.dp))
            Text(hud.label, color = Color.White, style = MaterialTheme.typography.titleSmall)
            hud.progress?.let { p ->
                Spacer(Modifier.height(9.dp))
                Box(
                    Modifier
                        .width(90.dp)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.25f)),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(p.coerceIn(0f, 1f))
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                    )
                }
            }
        }
    }
}

/** The "+10s" flash after a double tap, so the gesture confirms itself. */
@Composable
private fun DoubleTapFeedback(feedback: Pair<Boolean, Int>?, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = feedback != null,
        enter = fadeIn(tween(80)),
        exit = fadeOut(tween(260)),
        modifier = modifier,
    ) {
        if (feedback == null) return@AnimatedVisibility
        val (forward, seconds) = feedback
        Box(
            Modifier.fillMaxSize(),
            contentAlignment = if (forward) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Column(
                Modifier
                    .padding(horizontal = 44.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    if (forward) Icons.Default.Forward10 else Icons.Default.Replay10,
                    null,
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "${if (forward) "+" else "-"}${seconds}s",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/** Explains an automatic resume, and offers the one-tap way out of it. */
@Composable
private fun ResumeNotice(
    fromSeconds: Double,
    onStartOver: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Auto-dismissing keeps it from becoming furniture if the user simply keeps watching.
    LaunchedEffect(fromSeconds) {
        delay(8_000)
        onDismiss()
    }

    Row(
        modifier
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(PlayerScrim.Pill)
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Resumed from ${formatTime(fromSeconds)}",
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
        )
        Spacer(Modifier.width(10.dp))
        TextButton(onClick = onStartOver) { Text("Start over") }
    }
}

/**
 * One banner slot, in priority order: a playback failure outranks a file mismatch, which
 * outranks someone else buffering. Only the most important thing is shown, so the video
 * is never covered by a stack of notices.
 */
@Composable
private fun StatusBanner(
    playbackError: String?,
    verification: Verification,
    bufferingPeers: Set<String>,
    modifier: Modifier = Modifier,
) {
    val isProblem = playbackError != null || verification is Verification.Mismatch
    val message = when {
        playbackError != null -> playbackError
        verification is Verification.Mismatch ->
            "Different file from the host: ${verification.reason}"
        bufferingPeers.isNotEmpty() ->
            "${bufferingPeers.joinToString(", ")} ${if (bufferingPeers.size == 1) "is" else "are"} buffering"
        else -> null
    } ?: return

    Box(
        modifier
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isProblem) MaterialTheme.colorScheme.error else PlayerScrim.Pill)
            .padding(horizontal = 13.dp, vertical = 9.dp)
    ) {
        Text(message, color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
}

// ------------------------------------------------------------------- helpers

/**
 * `1.5` rather than `1.50`, and never the raw float.
 *
 * Rounded to two decimals first: the live rate carries the drift correction, so a chosen
 * 1.25 arrives here as something like 1.2537891 and would otherwise be printed in full.
 */
private fun formatSpeed(speed: Double): String {
    val rounded = (speed * 100).roundToInt() / 100.0
    return if (rounded % 1.0 == 0.0) rounded.toInt().toString()
    else rounded.toString().trimEnd('0').trimEnd('.')
}

private fun nextResizeMode(current: Int): Int = when (current) {
    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
}

private fun resizeLabel(mode: Int): String = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
    else -> "Fit"
}

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** `-1` hands brightness control back to the system. */
private fun Activity.setBrightness(value: Float) {
    val params = window.attributes
    params.screenBrightness = value
    window.attributes = params
}

/**
 * The window override if one is set, otherwise the device's actual screen brightness.
 *
 * Defaulting to 0.5 made the first drag jump the screen to half brightness before moving,
 * which reads as a bug. Starting from the real system value means the first drag continues
 * from wherever the screen already was.
 */
private fun Activity?.currentBrightness(): Float {
    val override = this?.window?.attributes?.screenBrightness ?: -1f
    if (override >= 0f) return override

    val system = this?.let {
        runCatching {
            Settings.System.getInt(it.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        }.getOrNull()
    }
    return (system ?: 0.5f).coerceIn(0.01f, 1f)
}
