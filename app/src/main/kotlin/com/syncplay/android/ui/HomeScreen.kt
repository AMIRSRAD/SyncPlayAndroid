package com.syncplay.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.syncplay.android.net.PublicIp
import com.syncplay.android.session.ConnectionState
import com.syncplay.android.session.SessionUiState
import com.syncplay.android.session.formatTime
import com.syncplay.android.ui.theme.SyncColors
import com.syncplay.core.protocol.Invite
import com.syncplay.core.protocol.Invites
import com.syncplay.core.protocol.Wire
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The entrance screen: a header and two cards, nothing else.
 *
 * Structured so every fact appears exactly once. Connection state and peer count live in
 * the header and nowhere else; opening a video is one button, not one per card; and
 * joining and hosting share a single card behind a mode switch, because you are only ever
 * doing one of them. The previous layout could show "connected" in three places and two
 * separate "Open video" buttons at the same time.
 */
@Composable
fun HomeScreen(
    session: SessionUiState,
    hasSource: Boolean,
    sourceName: String,
    onPickVideo: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onJoin: (url: String, code: String, nickname: String) -> Unit,
    onStartHosting: (nickname: String) -> Unit,
    onShareInvite: (String) -> Unit,
    onLeave: () -> Unit,
    onResume: () -> Unit,
    /** Code from a link that carried no host address; drops into the field on arrival. */
    prefillCode: String? = null,
    onPrefillConsumed: () -> Unit = {},
) {
    var nickname by remember { mutableStateOf(session.nickname) }
    var serverUrl by remember { mutableStateOf(session.serverUrl) }
    var code by remember { mutableStateOf(session.sessionCode) }
    var streamUrl by remember { mutableStateOf("") }
    var showStreamField by remember { mutableStateOf(false) }
    var hostMode by remember { mutableStateOf(false) }

    LaunchedEffect(prefillCode) {
        prefillCode?.let {
            code = it
            onPrefillConsumed()
        }
    }

    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(WindowInsets.statusBars.asPaddingValues())
                .padding(horizontal = 18.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header(session)

            WatchCard(
                session = session,
                hasSource = hasSource,
                sourceName = sourceName,
                streamUrl = streamUrl,
                showStreamField = showStreamField,
                onStreamUrlChange = { streamUrl = it },
                onToggleStreamField = { showStreamField = !showStreamField },
                onOpenUrl = onOpenUrl,
                onPickVideo = onPickVideo,
                onResume = onResume,
            )

            SessionCard(
                session = session,
                nickname = nickname,
                serverUrl = serverUrl,
                code = code,
                hostMode = hostMode,
                onNicknameChange = { nickname = it },
                onServerUrlChange = { serverUrl = it },
                onCodeChange = { code = it },
                onHostModeChange = { hostMode = it },
                onJoin = { onJoin(serverUrl, code, nickname) },
                onStartHosting = { onStartHosting(nickname) },
                onShareInvite = onShareInvite,
                onLeave = onLeave,
            )

            Text(
                "Sessions are unencrypted and protected only by the session code. " +
                    "Use them on networks you trust.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

// --------------------------------------------------------------------------- header

/** The only place connection state and peer count are reported. */
@Composable
private fun Header(session: SessionUiState) {
    val status = when {
        session.isHosting && session.peers.isEmpty() -> "Hosting · waiting for guests"
        session.isHosting -> "Hosting · ${session.peers.size} watching"
        session.connection == ConnectionState.CONNECTED && session.peers.isNotEmpty() ->
            "Connected · ${session.peers.size} watching"
        session.connection == ConnectionState.CONNECTED -> "Connected"
        session.connection == ConnectionState.CONNECTING -> "Connecting…"
        session.connection == ConnectionState.RECONNECTING -> "Reconnecting…"
        else -> "Watch together, in sync"
    }
    val live = session.connection == ConnectionState.CONNECTED

    Row(
        Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.PlayArrow,
                null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(25.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text("SyncPlay", style = MaterialTheme.typography.headlineSmall)
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = if (live) SyncColors.Synced else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------- watch card

/** Everything about *what* is playing. One card, one primary action at a time. */
@Composable
private fun WatchCard(
    session: SessionUiState,
    hasSource: Boolean,
    sourceName: String,
    streamUrl: String,
    showStreamField: Boolean,
    onStreamUrlChange: (String) -> Unit,
    onToggleStreamField: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onPickVideo: () -> Unit,
    onResume: () -> Unit,
) {
    val waitingForSource = session.connection == ConnectionState.CONNECTED && !hasSource

    Card(accent = if (waitingForSource) SyncColors.Synced else null) {
        if (hasSource) {
            Text(
                "PLAYING",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(sourceName, style = MaterialTheme.typography.titleMedium, maxLines = 2)
            Spacer(Modifier.height(14.dp))
            Row {
                Button(
                    onClick = onResume,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = RoundedCornerShape(13.dp),
                ) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(21.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("Play", style = MaterialTheme.typography.labelLarge)
                }
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = onPickVideo,
                    modifier = Modifier.height(48.dp),
                    shape = RoundedCornerShape(13.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Icon(Icons.Default.SwapHoriz, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("Change")
                }
            }
        } else {
            Text(
                if (waitingForSource) "Now open the video" else "Choose what to watch",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(5.dp))
            Text(
                if (waitingForSource) {
                    "Everyone plays their own copy, kept in step over the network."
                } else {
                    "Open a local video, or paste a stream link."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // The host's file, when known. No filename in the protocol — size and length
            // are what let someone pick the right copy out of a folder.
            session.hostFile?.takeIf { it.sourceUrl == null }?.let { file ->
                Spacer(Modifier.height(11.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Host is playing",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${formatFileSize(file.size)} · ${formatTime(file.duration)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onPickVideo,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Default.VideoFile, null, Modifier.size(19.dp))
                Spacer(Modifier.width(9.dp))
                Text("Open video", style = MaterialTheme.typography.labelLarge)
            }
        }

        // Streaming is the rarer path, so it stays folded away rather than occupying a
        // permanent text field on the entrance screen.
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onToggleStreamField) {
            Icon(Icons.Default.Link, null, Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(if (showStreamField) "Hide stream link" else "Use a stream link instead")
        }
        AnimatedVisibility(visible = showStreamField) {
            Field(
                value = streamUrl,
                onValueChange = onStreamUrlChange,
                label = "Stream URL",
                placeholder = "https://… .m3u8, .mpd, .mp4",
                trailing = {
                    if (streamUrl.isNotBlank()) {
                        TextButton(onClick = { onOpenUrl(streamUrl.trim()) }) { Text("Open") }
                    }
                },
            )
        }
    }
}

// -------------------------------------------------------------------- session card

/** Everything about *who* you are watching with. One card, four mutually exclusive states. */
@Composable
private fun SessionCard(
    session: SessionUiState,
    nickname: String,
    serverUrl: String,
    code: String,
    hostMode: Boolean,
    onNicknameChange: (String) -> Unit,
    onServerUrlChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onHostModeChange: (Boolean) -> Unit,
    onJoin: () -> Unit,
    onStartHosting: () -> Unit,
    onShareInvite: (String) -> Unit,
    onLeave: () -> Unit,
) {
    Card(accent = if (session.connection == ConnectionState.CONNECTED) SyncColors.Synced else null) {
        when {
            session.isHosting -> HostingContent(session, onShareInvite, onLeave)

            session.connection == ConnectionState.CONNECTED ->
                ConnectedContent(session, onLeave)

            session.connection == ConnectionState.CONNECTING ||
                session.connection == ConnectionState.RECONNECTING ->
                ConnectingContent(session, onLeave)

            else -> SetupContent(
                session = session,
                nickname = nickname,
                serverUrl = serverUrl,
                code = code,
                hostMode = hostMode,
                onNicknameChange = onNicknameChange,
                onServerUrlChange = onServerUrlChange,
                onCodeChange = onCodeChange,
                onHostModeChange = onHostModeChange,
                onJoin = onJoin,
                onStartHosting = onStartHosting,
            )
        }
    }
}

@Composable
private fun SetupContent(
    session: SessionUiState,
    nickname: String,
    serverUrl: String,
    code: String,
    hostMode: Boolean,
    onNicknameChange: (String) -> Unit,
    onServerUrlChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onHostModeChange: (Boolean) -> Unit,
    onJoin: () -> Unit,
    onStartHosting: () -> Unit,
) {
    // Advisory only. The relay accepts any non-empty code — the desktop supports aliases
    // alongside generated codes — so an unusual one gets a hint, not a block.
    val looksStandard = code.isEmpty() || Wire.isValidCode(Wire.normalizeCode(code))

    ModeToggle(hostMode = hostMode, onChange = onHostModeChange)
    Spacer(Modifier.height(16.dp))

    Field(
        value = nickname,
        onValueChange = onNicknameChange,
        label = "Your name",
        placeholder = "Shown to everyone",
    )

    if (hostMode) {
        Spacer(Modifier.height(11.dp))
        Text(
            "Everyone joins from this device over the same Wi-Fi. You keep control of " +
                "playback; guests can ask to play, pause and seek.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(15.dp))
        Button(
            onClick = onStartHosting,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp),
        ) { Text("Start hosting", style = MaterialTheme.typography.labelLarge) }
    } else {
        Spacer(Modifier.height(11.dp))
        // Most chat apps will not turn a `syncplay://` link into something tappable — an
        // unknown scheme arrives as plain text — so copy-then-paste is the realistic path.
        PasteInviteRow(
            onPasted = { invite ->
                if (invite.hasUrl) onServerUrlChange(invite.url)
                onCodeChange(invite.code)
            },
        )
        Spacer(Modifier.height(13.dp))
        Field(
            value = serverUrl,
            // Pasting a whole invite into the address box is an obvious thing to try, so
            // it is made to work rather than rejected as a bad address.
            onValueChange = { typed ->
                val invite = if (Invites.looksLikeInvite(typed)) Invites.parse(typed) else null
                when {
                    invite == null -> onServerUrlChange(typed)
                    invite.hasUrl -> {
                        onServerUrlChange(invite.url)
                        onCodeChange(invite.code)
                    }
                    else -> {
                        onServerUrlChange("")
                        onCodeChange(invite.code)
                    }
                }
            },
            label = "Host address",
            placeholder = "ws://192.168.1.25:${Wire.DEFAULT_PORT}",
            imeAction = ImeAction.Next,
        )
        Spacer(Modifier.height(11.dp))
        Field(
            // Case is preserved, not forced upper. The relay compares codes byte-for-byte
            // after trimming, and a session may carry an arbitrary alias as an extra code
            // — upper-casing would silently join a different one.
            value = code,
            onValueChange = onCodeChange,
            label = "Session code",
            placeholder = "ABC234",
            supporting = if (!looksStandard) {
                "Generated codes are 6 or 8 characters without 0, 1, O or I — you can still try this one"
            } else null,
            capitalization = KeyboardCapitalization.Characters,
            imeAction = ImeAction.Done,
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onJoin,
            enabled = serverUrl.isNotBlank() && code.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp),
        ) { Text("Join session", style = MaterialTheme.typography.labelLarge) }
    }

    session.errorMessage?.let { ErrorNote(it) }
}

@Composable
private fun HostingContent(
    session: SessionUiState,
    onShare: (String) -> Unit,
    onStop: () -> Unit,
) {
    val link = remember(session.sessionCode, session.serverUrl) {
        Wire.inviteLink(session.sessionCode, session.serverUrl)
    }

    Text(
        "SESSION CODE",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.Bold,
    )
    Spacer(Modifier.height(4.dp))
    Text(
        session.sessionCode,
        style = MaterialTheme.typography.displaySmall,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 6.sp,
        color = MaterialTheme.colorScheme.primary,
    )
    Spacer(Modifier.height(3.dp))
    Text(
        session.serverUrl,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    PeerList(session)

    Spacer(Modifier.height(16.dp))
    Row {
        Button(
            onClick = { onShare(link) },
            modifier = Modifier.weight(1f).height(48.dp),
            shape = RoundedCornerShape(13.dp),
        ) {
            Icon(Icons.Default.Share, null, Modifier.size(19.dp))
            Spacer(Modifier.width(8.dp))
            Text("Share invite")
        }
        Spacer(Modifier.width(10.dp))
        Button(
            onClick = onStop,
            modifier = Modifier.height(48.dp),
            shape = RoundedCornerShape(13.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) { Text("Stop") }
    }

    InternetLinkRow(session = session, onShare = onShare)
}

/**
 * The off-LAN invite, looked up only when asked for.
 *
 * Kept behind an explicit tap because finding the public address means telling a third
 * party this device's IP. Nothing here runs unless the user asks for it.
 */
@Composable
private fun InternetLinkRow(session: SessionUiState, onShare: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var looking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    Spacer(Modifier.height(4.dp))
    TextButton(
        onClick = {
            looking = true
            failed = false
            scope.launch {
                val address = PublicIp.lookup()
                looking = false
                if (address == null) {
                    failed = true
                } else {
                    onShare(
                        PublicIp.linkFor(session.sessionCode, address, session.serverUrl)
                    )
                }
            }
        },
        enabled = !looking,
    ) {
        if (looking) {
            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(9.dp))
            Text("Finding your address…")
        } else {
            Icon(Icons.Default.Public, null, Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text("Share a link for outside this network")
        }
    }
    Text(
        if (failed) {
            "Couldn't find your public address. Check the connection and try again."
        } else {
            "Uses your public IP, so your router must forward port " +
                "${session.serverUrl.substringAfterLast(':', "${Wire.DEFAULT_PORT}")}. " +
                "Looked up only when you tap this."
        },
        style = MaterialTheme.typography.labelSmall,
        color = if (failed) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 12.dp, end = 4.dp),
    )
}

@Composable
private fun ConnectedContent(session: SessionUiState, onLeave: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "IN SESSION",
                style = MaterialTheme.typography.labelSmall,
                color = SyncColors.Synced,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                session.sessionCode,
                style = MaterialTheme.typography.titleLarge,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 3.sp,
            )
        }
        TextButton(onClick = onLeave) { Text("Leave") }
    }
    PeerList(session)
    session.errorMessage?.let { ErrorNote(it) }
}

@Composable
private fun ConnectingContent(session: SessionUiState, onLeave: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            if (session.connection == ConnectionState.CONNECTING) "Connecting…" else "Reconnecting…",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onLeave) { Text("Cancel") }
    }
    session.errorMessage?.let { ErrorNote(it) }
}

/** The only place individual peers are listed. */
@Composable
private fun PeerList(session: SessionUiState) {
    if (session.peers.isEmpty()) return
    Spacer(Modifier.height(12.dp))
    session.peers.forEach { peer ->
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        if (peer in session.bufferingPeers) SyncColors.Drifting
                        else SyncColors.Synced
                    )
            )
            Spacer(Modifier.width(10.dp))
            Text(peer, style = MaterialTheme.typography.bodyMedium)
            if (peer in session.bufferingPeers) {
                Spacer(Modifier.weight(1f))
                Text(
                    "buffering",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ------------------------------------------------------------------------- pieces

/** Join or Host. They are alternatives, so only one set of fields is ever on screen. */
@Composable
private fun ModeToggle(hostMode: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(3.dp),
    ) {
        ModeTab("Join", selected = !hostMode, modifier = Modifier.weight(1f)) { onChange(false) }
        ModeTab("Host", selected = hostMode, modifier = Modifier.weight(1f)) { onChange(true) }
    }
}

@Composable
private fun ModeTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorNote(message: String) {
    Spacer(Modifier.height(12.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.14f))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/**
 * One-tap fill from an invite link on the clipboard.
 *
 * Reading the clipboard on a button press rather than on screen open is deliberate: from
 * Android 12 the system shows a "pasted from" toast on every read, and an app that quietly
 * inspects the clipboard is exactly what that warning exists for.
 */
@Composable
private fun PasteInviteRow(onPasted: (Invite) -> Unit) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var status by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf(false) }

    LaunchedEffect(status) {
        if (status != null) {
            delay(4_000)
            status = null
        }
    }

    Column {
        OutlinedButton(
            onClick = {
                val text = clipboard.getText()?.text.orEmpty()
                val invite = Invites.parse(text)
                when {
                    invite != null -> {
                        onPasted(invite)
                        ok = true
                        status = if (invite.hasUrl) "Filled in from the invite link."
                        else "Code filled in. That link had no host address, so add it below."
                    }
                    else -> {
                        ok = false
                        status = Invites.describeRejection(text)
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().height(46.dp),
            shape = RoundedCornerShape(13.dp),
        ) {
            Icon(Icons.Default.ContentPaste, null, Modifier.size(18.dp))
            Spacer(Modifier.width(9.dp))
            Text("Paste invite link")
        }
        status?.let {
            Spacer(Modifier.height(7.dp))
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = if (ok) SyncColors.Synced else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String? = null,
    supporting: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.None,
    imeAction: ImeAction = ImeAction.Default,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it, maxLines = 1) } },
        supportingText = supporting?.let { { Text(it) } },
        trailingIcon = trailing,
        singleLine = true,
        shape = RoundedCornerShape(13.dp),
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        keyboardOptions = KeyboardOptions(capitalization = capitalization, imeAction = imeAction),
    )
}

/** A plain surface. An [accent] tints the border when the card is the live one. */
@Composable
private fun Card(accent: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                1.dp,
                accent?.copy(alpha = 0.35f) ?: MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(18.dp),
            )
            .padding(16.dp)
    ) {
        Column(content = content)
    }
}

/** Sizes the way a file manager shows them, so they can be compared at a glance. */
private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0) return "unknown size"
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0 || value >= 100) "%.0f %s".format(value, units[unit])
    else "%.1f %s".format(value, units[unit])
}
