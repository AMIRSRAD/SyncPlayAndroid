package com.syncplay.android

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Rational
import android.view.WindowManager
import kotlin.math.roundToInt
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.syncplay.core.protocol.Invite
import com.syncplay.core.protocol.Invites
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.syncplay.android.media.SubtitleSource
import com.syncplay.android.service.PlaybackService
import com.syncplay.android.session.ConnectionState
import com.syncplay.android.session.SessionController
import com.syncplay.android.ui.HomeScreen
import com.syncplay.android.ui.PlayerScreen
import com.syncplay.android.ui.theme.SyncPlayTheme

class MainActivity : ComponentActivity() {

    private lateinit var controller: SessionController
    private var pendingInvite by mutableStateOf<Invite?>(null)
    private var inviteError by mutableStateOf<String?>(null)

    /** Code recovered from a link that carried no host address, for the join form. */
    private var prefillCode by mutableStateOf<String?>(null)
    private var pendingVideo by mutableStateOf<Uri?>(null)

    // Activity-level rather than local to the composable: onUserLeaveHint needs to know
    // whether the player is on screen, and it runs outside composition.
    private var showPlayer by mutableStateOf(false)
    private var isInPip by mutableStateOf(false)
    private var autoOpenedPlayer by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        controller = (application as SyncPlayApp).controller

        handleIntent(intent)
        requestNotificationPermissionIfNeeded()

        // Survives an Activity recreation that happens while the window is already a PiP
        // thumbnail — otherwise the full chrome would be drawn into it.
        isInPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

        ContextCompat.registerReceiver(
            this,
            pipReceiver,
            IntentFilter(ACTION_PIP_TOGGLE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        setContent {
            SyncPlayTheme {
                AppRoot()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /**
     * Pressing Home while watching should shrink the video, not stop it — the behaviour
     * people expect from every other video app.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (showPlayer && controller.playback.value.isPlaying) enterPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPip = isInPictureInPictureMode
    }

    /**
     * Stop playback when the user genuinely leaves.
     *
     * Closing the PiP window finishes the Activity, but the player lives in the
     * Application — without this it keeps decoding audio with no window and no way to
     * stop it. A live session is the exception: the foreground service is holding
     * playback up on purpose.
     */
    override fun onDestroy() {
        if (isFinishing && !controller.state.value.isInSession) {
            controller.pausePlayback()
        }
        runCatching { unregisterReceiver(pipReceiver) }
        super.onDestroy()
    }

    /**
     * Hand the invite to the system share sheet.
     *
     * The link goes out as plain text rather than a typed URI so it survives whichever
     * messenger the user picks — several rewrite or strip unknown schemes in a URI extra.
     */
    private fun shareInvite(link: String) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Watch with me on SyncPlay: $link")
        }
        runCatching { startActivity(Intent.createChooser(share, "Share invite")) }
    }

    private fun supportsPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun enterPip() {
        if (!supportsPip()) return
        runCatching { enterPictureInPictureMode(pipParams()) }
    }

    /**
     * Aspect ratio plus the transport control.
     *
     * A PiP window has **no** built-in play/pause — the system only shows actions the app
     * supplies, so without this the video can be shrunk but not stopped.
     */
    private fun pipParams(): PictureInPictureParams {
        val playing = controller.playback.value.isPlaying
        val action = RemoteAction(
            Icon.createWithResource(
                this,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            ),
            if (playing) "Pause" else "Play",
            if (playing) "Pause" else "Play",
            PendingIntent.getBroadcast(
                this,
                REQUEST_TOGGLE_PLAY,
                Intent(ACTION_PIP_TOGGLE).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        return PictureInPictureParams.Builder()
            .setAspectRatio(pipAspectRatio())
            .setActions(listOf(action))
            .build()
    }

    /**
     * Android rejects anything outside roughly 1:2.39 … 2.39:1 — and rejecting means the
     * window never opens. The bounds are shrunk slightly before rounding to a [Rational],
     * because truncating at the limit lands just *outside* it and a very tall video would
     * silently fail to enter PiP.
     */
    private fun pipAspectRatio(): Rational {
        val video = controller.media.player.videoSize
        val raw = if (video.width > 0 && video.height > 0) {
            video.width.toDouble() / video.height.toDouble()
        } else {
            16.0 / 9.0
        }
        val clamped = raw.coerceIn(MIN_PIP_RATIO, MAX_PIP_RATIO)
        return Rational((clamped * 1000).roundToInt(), 1000)
    }

    /** Keep the PiP button showing the right icon as playback changes. */
    private fun refreshPipActions() {
        if (!supportsPip() || !isInPip) return
        runCatching { setPictureInPictureParams(pipParams()) }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE) controller.controlPlayPause()
        }
    }

    @androidx.compose.runtime.Composable
    private fun AppRoot() {
        val session by controller.state.collectAsStateWithLifecycle()
        val playback by controller.playback.collectAsStateWithLifecycle()

        val videoPicker = androidx.activity.compose.rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                persist(uri)
                controller.openLocalFile(uri)
                showPlayer = true
            }
        }

        val subtitlePicker = androidx.activity.compose.rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                persist(uri)
                controller.setSubtitle(SubtitleSource(uri, displayNameOf(uri)))
            }
        }

        LaunchedEffect(pendingVideo) {
            pendingVideo?.let { uri ->
                controller.openLocalFile(uri)
                pendingVideo = null
                showPlayer = true
            }
        }

        // Joining with a video already open should land in the player. Staying on the
        // setup screen after a successful join is what makes it look like nothing
        // happened. Latched per session so pressing Back does not bounce straight in
        // again, and armed once the connection drops.
        LaunchedEffect(session.connection) {
            if (session.connection != ConnectionState.CONNECTED) autoOpenedPlayer = false
        }
        LaunchedEffect(session.connection, playback.hasSource) {
            if (session.connection == ConnectionState.CONNECTED &&
                playback.hasSource &&
                !autoOpenedPlayer
            ) {
                autoOpenedPlayer = true
                showPlayer = true
            }
        }

        // The foreground service exists only while a session is live; without it Doze
        // kills the socket the moment the screen goes off.
        LaunchedEffect(session.isInSession) {
            if (session.isInSession) PlaybackService.start(this@MainActivity)
            else PlaybackService.stop(this@MainActivity)
        }

        LaunchedEffect(playback.isPlaying) {
            if (playback.isPlaying) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            refreshPipActions()
        }

        if (showPlayer && playback.hasSource) {
            PlayerScreen(
                controller = controller,
                session = session,
                playback = playback,
                isInPip = isInPip,
                canPip = supportsPip(),
                onEnterPip = { enterPip() },
                onBack = { showPlayer = false },
                onPickSubtitle = { subtitlePicker.launch(SUBTITLE_MIME_TYPES) },
            )
        } else {
            HomeScreen(
                session = session,
                hasSource = playback.hasSource,
                sourceName = playback.sourceName,
                onPickVideo = { videoPicker.launch(VIDEO_MIME_TYPES) },
                onOpenUrl = { url ->
                    controller.openStreamUrl(url)
                    showPlayer = true
                },
                onJoin = { url, code, nickname -> controller.join(url, code, nickname) },
                onStartHosting = { nickname -> controller.startHosting(nickname) },
                onShareInvite = { link -> shareInvite(link) },
                onLeave = { controller.leave() },
                onResume = { showPlayer = true },
                prefillCode = prefillCode,
                onPrefillConsumed = { prefillCode = null },
            )
        }

        // An invite link is untrusted input: the intent-filter is BROWSABLE, so any web
        // page, message or QR code can fire one. Joining hands the sender authority over
        // this device's playback and reveals the nickname, so it needs the same explicit
        // consent the app already requires for a host-shared stream URL.
        pendingInvite?.let { invite ->
            AlertDialog(
                onDismissRequest = { pendingInvite = null },
                title = { Text("Join this session?") },
                text = {
                    Column {
                        Text("Host: ${invite.url}")
                        Text("Code: ${invite.code}")
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Whoever hosts this session controls playback on your device " +
                                "and can see your name. Only join invites you trust.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                        // Accepting tears down whatever is running. The desktop drops a
                        // live session silently on this path; saying so is the difference
                        // between a choice and a surprise.
                        if (session.isInSession) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                if (session.isHosting) {
                                    "You are currently hosting. Joining will end your " +
                                        "session and disconnect your guests."
                                } else {
                                    "You are already in session ${session.sessionCode}. " +
                                        "Joining will disconnect you from it."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val target = invite
                        pendingInvite = null
                        controller.join(
                            target.url,
                            target.code,
                            session.nickname.ifBlank { defaultNickname() },
                        )
                        showPlayer = true
                    }) { Text("Join") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingInvite = null }) { Text("Cancel") }
                },
            )
        }

        inviteError?.let { message ->
            AlertDialog(
                onDismissRequest = { inviteError = null },
                title = { Text("Can't use that link") },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = { inviteError = null }) { Text("OK") }
                },
            )
        }
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        when {
            data.scheme.equals(Invites.SCHEME, ignoreCase = true) -> {
                // Parsed from the raw text rather than Uri's query accessors: the desktop
                // builds these by hand, and a link it considers valid must not be lost to
                // a stricter reading here.
                val invite = Invites.parse(data.toString())
                when {
                    invite == null ->
                        // Opening to an ordinary home screen after a tapped link looks
                        // broken. Saying why turns a dead end into something actionable.
                        inviteError = "That invite link isn't valid. Ask for a new one, " +
                            "or enter the host address and code by hand."

                    // A code-only link, which the desktop produces when the machine that
                    // copied it is not itself hosting. Reuse the address already entered
                    // here, mirroring the desktop's own fallback.
                    !invite.hasUrl -> {
                        val known = controller.state.value.serverUrl.trim()
                        if (known.isNotEmpty()) {
                            pendingInvite = invite.copy(url = known)
                        } else {
                            inviteError = "That link carries the session code " +
                                "(${invite.code}) but no host address — the sender wasn't " +
                                "hosting when they copied it. Enter the host's address " +
                                "below and the code will be filled in."
                            prefillCode = invite.code
                        }
                    }

                    else -> pendingInvite = invite
                }
            }
            intent.action == Intent.ACTION_VIEW -> {
                pendingVideo = data
            }
        }
    }

    /**
     * Real filename for a content:// URI.
     *
     * The last path segment is frequently an opaque provider id (`msf:1234`), and the
     * subtitle format is inferred from the extension — so guessing from the URI would
     * hand ExoPlayer the wrong MIME type and the subtitles would silently never appear.
     */
    private fun displayNameOf(uri: Uri): String {
        val fromProvider = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
        }.getOrNull()
        return fromProvider ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Subtitles"
    }

    /**
     * Persist read access so a remembered source survives a restart. Not every provider
     * offers a persistable grant, so failure here is non-fatal.
     */
    private fun persist(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Registered unconditionally as a field: [registerForActivityResult] must run before
     * the Activity reaches STARTED, so it cannot sit behind a version check.
     */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        // Only the foreground-service notification depends on this; a refusal degrades
        // background reliability but never blocks playback.
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun defaultNickname(): String = Build.MODEL ?: "Android"

    companion object {
        private val VIDEO_MIME_TYPES = arrayOf("video/*")

        /**
         * Subtitle files are frequently served as `application/octet-stream`, or with no
         * type at all, so the picker cannot filter reliably by MIME type. Accepting every
         * type is what keeps real subtitle files selectable.
         */
        private val SUBTITLE_MIME_TYPES = arrayOf("*/*")

        private const val ACTION_PIP_TOGGLE = "com.syncplay.android.PIP_TOGGLE"
        private const val REQUEST_TOGGLE_PLAY = 1

        /**
         * Slightly inside Android's documented 1:2.39 … 2.39:1 limits. Sitting exactly on
         * the boundary rounds to a value just outside it, and the PiP request is rejected.
         */
        private const val MIN_PIP_RATIO = 0.42
        private const val MAX_PIP_RATIO = 2.38
    }
}
