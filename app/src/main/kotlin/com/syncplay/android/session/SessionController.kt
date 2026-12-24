package com.syncplay.android.session

import android.content.Context
import android.net.Uri
import com.syncplay.android.files.FileIdentity
import com.syncplay.android.files.LocalSource
import com.syncplay.android.files.ResumeStore
import com.syncplay.android.files.Verification
import com.syncplay.android.media.ExoPlayerEngine
import com.syncplay.android.media.SubtitleSource
import com.syncplay.android.media.TrackOption
import com.syncplay.android.net.HostServer
import com.syncplay.android.net.RelayClient
import com.syncplay.android.net.RelayEvent
import com.syncplay.core.protocol.ChatFallback
import com.syncplay.core.protocol.Incoming
import com.syncplay.core.protocol.MessageCodec
import com.syncplay.core.protocol.Roster
import com.syncplay.core.protocol.StreamOffers
import com.syncplay.core.protocol.Wire
import com.syncplay.core.sync.GuestSyncSession
import com.syncplay.core.sync.HostFile
import com.syncplay.core.sync.HostSyncSession
import com.syncplay.core.sync.HostTransport
import com.syncplay.core.sync.SyncConfidence
import com.syncplay.core.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Owns a watch-party session: transport, player, and the sync loop between them.
 *
 * Works in both directions.
 *
 * **As a guest**, every control action becomes an `intent` sent to the host, which
 * executes it and rebroadcasts the authoritative result — a guest never drives its own
 * playhead directly, exactly as on the desktop build.
 *
 * **As a host**, this device runs the relay ([HostServer]) and then joins it as an
 * ordinary client with `role: host`, so there is one transport path either way. It drives
 * its own player and publishes the result; guest intents are applied here first.
 *
 * Must be used from the main thread. [RelayClient] already marshals its callbacks here.
 */
class SessionController(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    val media = ExoPlayerEngine(context)
    private val syncEngine = SyncEngine(media)
    private val relay = RelayClient(scope)
    private val guest = GuestSyncSession(syncEngine, relay.rtt)

    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    private val _playback = MutableStateFlow(PlaybackUiState())
    val playback: StateFlow<PlaybackUiState> = _playback.asStateFlow()

    /**
     * Incoming emoji reactions.
     *
     * A hot event stream rather than UI state: a reaction is a moment, not a value to
     * hold. Buffered so a burst of them from several peers cannot drop or suspend the
     * relay callback.
     */
    private val _reactions = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val reactions: SharedFlow<String> = _reactions.asSharedFlow()

    private var localSource: LocalSource? = null
    private var currentUri: Uri? = null
    private var currentSubtitle: SubtitleSource? = null
    private var tickerJob: Job? = null
    private var inspectJob: Job? = null

    private var chatVisible = false
    private var lastAnnouncedPlaying: Boolean? = null

    /** Set when the user accepts a shared URL, so verification can match on it. */
    private var activeStreamUrl: String? = null

    private val resumeStore = ResumeStore(context)

    /** Which stream links the user has already been asked about in this session. */
    private val streamOffers = StreamOffers()

    private val hostServer = HostServer(scope)
    private var isHosting = false

    /** Host-side sync. Drives broadcasts and executes guest intents. */
    private val hostSync = HostSyncSession(
        player = media,
        transport = object : HostTransport {
            override fun sendState(
                time: Double,
                playing: Boolean,
                speed: Double,
                seq: Long,
                lat: Double,
            ) {
                relay.send(
                    MessageCodec.state(_state.value.sessionCode, time, playing, speed, seq, lat)
                )
            }

            override fun sendFile(size: Long, duration: Double, hash: String) {
                relay.send(MessageCodec.file(_state.value.sessionCode, size, duration, hash))
            }

            override fun sendOpenUrl(url: String, repeat: Boolean) {
                relay.send(MessageCodec.openUrl(_state.value.sessionCode, url, repeat))
            }
        },
    )

    init {
        relay.listener = ::onRelayEvent

        // Already a confirmed stall by the time it arrives — ExoPlayerEngine does the
        // `paused-for-cache` translation, so this stays as thin as the desktop's.
        media.onBufferingChanged = { buffering ->
            guest.setLocalBuffering(buffering)
            refreshPlayback()
        }
        media.onPlaybackChanged = { refreshPlayback() }
        media.onTracksChanged = { refreshPlayback() }
        media.onPlayerError = { message ->
            // Surfaced rather than swallowed: a decode failure or a revoked content://
            // grant otherwise just shows a black screen with no explanation.
            _playback.update { it.copy(errorMessage = message) }
        }

        guest.onLocalBufferingChange = { active ->
            val code = _state.value.sessionCode
            val nick = effectiveNickname()
            if (code.isNotEmpty()) {
                // Ephemeral: a replayed "buffering" after reconnect would pin a stale
                // indicator on every peer's screen forever.
                relay.sendEphemeral(MessageCodec.buffering(code, nick, active))
            }
        }

        guest.onRemoteStateChange = { playing, _ ->
            // The callback also fires on speed changes, so gate on the transport actually
            // flipping — otherwise changing speed would post a bogus "resumed" notice.
            if (playing != lastAnnouncedPlaying) {
                lastAnnouncedPlaying = playing
                addSystemMessage(if (playing) "Host resumed playback" else "Host paused")
            }
        }

        startTicker()
    }

    // ------------------------------------------------------------------- session

    fun join(url: String, code: String, nickname: String) {
        // Joining while hosting would leave both machines running against one player: the
        // host loop broadcasting, the guest loop applying corrections, fighting each other.
        if (isHosting) stopHosting()
        val normalizedCode = Wire.normalizeCode(code)
        val nick = Wire.truncateName(nickname)
        streamOffers.forget()
        _state.update {
            it.copy(
                connection = ConnectionState.CONNECTING,
                serverUrl = url.trim(),
                sessionCode = normalizedCode,
                nickname = nick,
                errorMessage = null,
                chat = emptyList(),
                peers = emptyList(),
                bufferingPeers = emptySet(),
                hostFile = null,
                verification = Verification.NoHostInfo,
                pendingUrl = null,
            )
        }
        guest.sessionActive = true
        guest.reset()
        lastAnnouncedPlaying = null
        relay.connect(url.trim(), normalizedCode, nick, Wire.ROLE_GUEST)
    }

    /**
     * Host a session from this device.
     *
     * The relay is started locally, and then this device **connects to its own server as
     * an ordinary client** with `role: host` — exactly what the desktop build does. That
     * keeps one transport path regardless of which side is in charge, so the server stays
     * a dumb relay with no knowledge of playback.
     */
    fun startHosting(nickname: String) {
        scope.launch {
            _state.update { it.copy(connection = ConnectionState.CONNECTING, errorMessage = null) }

            if (!hostServer.start(Wire.DEFAULT_PORT)) {
                _state.update {
                    it.copy(
                        connection = ConnectionState.FAILED,
                        errorMessage = "Could not start the server. Another app may be using the port.",
                    )
                }
                return@launch
            }

            val address = HostServer.localIPv4()
            if (address == null) {
                hostServer.stop()
                _state.update {
                    it.copy(
                        connection = ConnectionState.FAILED,
                        errorMessage = "No network connection. Join the same Wi-Fi as the people watching with you.",
                    )
                }
                return@launch
            }

            val url = "ws://$address:${hostServer.boundPort}"
            val room = hostServer.createRoom()
            val code = room.code
            val nick = Wire.truncateName(nickname).ifEmpty { Wire.ANONYMOUS_HOST }

            isHosting = true
            hostSync.reset()
            guest.sessionActive = false
            guest.reset()

            _state.update {
                it.copy(
                    isHosting = true,
                    sessionCode = code,
                    serverUrl = url,
                    nickname = nick,
                    chat = emptyList(),
                    peers = emptyList(),
                    bufferingPeers = emptySet(),
                    hostFile = null,
                    // A host verifies nothing: it *is* the reference.
                    verification = Verification.NoHostInfo,
                )
            }
            announceLocalFileToGuests()
            // The reset above forgot it, but a stream opened earlier is still what new
            // guests need to open.
            activeStreamUrl?.let(hostSync::shareOpenUrl)
            // Over loopback, not the advertised address: our own link then survives Wi-Fi
            // dropping, and the host key never touches the network.
            relay.connect("ws://127.0.0.1:${hostServer.boundPort}", code, nick, Wire.ROLE_HOST, room.hostKey)
        }
    }

    fun stopHosting() {
        relay.disconnect()
        hostServer.stop()
        isHosting = false
        hostSync.reset()
        _state.update {
            it.copy(
                isHosting = false,
                connection = ConnectionState.IDLE,
                sessionCode = "",
                peers = emptyList(),
                bufferingPeers = emptySet(),
            )
        }
    }

    fun leave() {
        if (isHosting) {
            stopHosting()
            return
        }
        relay.disconnect()
        guest.sessionActive = false
        guest.transportConnected = false
        guest.reset()
        streamOffers.forget()
        // activeStreamUrl stays: it says what the player holds, not which session we are in.
        _state.update {
            it.copy(
                connection = ConnectionState.IDLE,
                peers = emptyList(),
                bufferingPeers = emptySet(),
                hostFile = null,
                verification = Verification.NoHostInfo,
                pendingUrl = null,
            )
        }
    }

    // -------------------------------------------------------------------- source

    fun openLocalFile(uri: Uri) {
        currentUri = uri
        activeStreamUrl = null
        currentSubtitle = null
        localSource = null
        // Only resume outside a session. In one, the host's next `state` frame decides
        // the position anyway, and starting somewhere else first would show a visible
        // jump before sync pulls it back.
        val resumeAt = if (_state.value.isInSession) null else resumeStore.positionFor(uri)
        media.load(uri, startPositionSeconds = resumeAt)
        // Marked as having a source straight away. Hashing 2 MB can take a noticeable
        // moment on a slow provider, and gating the player screen on it would strand the
        // user on the home screen watching nothing happen.
        _playback.update {
            it.copy(
                hasSource = true,
                sourceName = uri.lastPathSegment ?: "Video",
                errorMessage = null,
                resumedFrom = resumeAt,
            )
        }
        _state.update { it.copy(verification = Verification.Pending) }
        // Suppress broadcasts across the switch: a loading player reports position 0, and
        // publishing that as authoritative hard-seeks every guest to the start.
        hostSync.stateBroadcastSuppressed = true
        // Cancelling the previous inspect matters: two rapid file picks race, and the
        // slower one would otherwise finish last and publish the file the user abandoned.
        inspectJob?.cancel()
        inspectJob = scope.launch {
            val info = FileIdentity.inspect(context, uri)
            // The user may have moved on while the hash was computing.
            if (currentUri != uri) return@launch
            localSource = info
            if (info != null) {
                _playback.update { it.copy(sourceName = info.displayName) }
            }
            // Stays suppressed for a file that could not be read: guests would still have
            // the previous file, and be pulled to wherever this player happens to sit.
            hostSync.stateBroadcastSuppressed = info?.isValid != true
            announceLocalFileToGuests()
            revalidate()
        }
    }

    /**
     * Publish what this host is playing.
     *
     * A stream reports a sentinel size with a `url:` hash, because there is no content to
     * hash — guests match on the URL instead. Safe to call repeatedly: [HostSyncSession]
     * only re-announces when something guests care about has actually changed.
     */
    private fun announceLocalFileToGuests() {
        if (!isHosting) return
        val duration = media.durationSeconds ?: 0.0
        val stream = activeStreamUrl
        val local = localSource

        val file = when {
            stream != null ->
                HostFile(Wire.URL_SOURCE_SIZE, duration, Wire.URL_HASH_PREFIX + stream)
            local != null && local.isValid ->
                HostFile(local.sizeBytes, duration, local.sha1)
            else -> null
        } ?: return

        hostSync.setLocalFile(file)
    }

    /** Acknowledge the "resumed from…" notice without changing the position. */
    fun dismissResumeNotice() {
        _playback.update { it.copy(resumedFrom = null) }
    }

    /**
     * Undo an automatic resume. Also forgets the stored position, since the user has just
     * said this file should start from the beginning.
     */
    fun restartFromBeginning() {
        currentUri?.let { resumeStore.forget(it) }
        // requestSeek already routes a host to its own player.
        if (_state.value.connection == ConnectionState.CONNECTED) requestSeek(0.0) else localSeek(0.0)
        _playback.update { it.copy(resumedFrom = null) }
    }

    fun openStreamUrl(url: String) {
        // A file still being inspected no longer matters, and must not leave broadcasts
        // suppressed behind it.
        inspectJob?.cancel()
        hostSync.stateBroadcastSuppressed = false
        currentUri = Uri.parse(url)
        activeStreamUrl = url
        localSource = null
        currentSubtitle = null
        media.load(Uri.parse(url))
        _playback.update { it.copy(hasSource = true, sourceName = url, errorMessage = null) }

        if (isHosting) {
            // Announce the new source, then offer the link so guests can open it too.
            announceLocalFileToGuests()
            hostSync.shareOpenUrl(url)
        }
        revalidate()

        // Loading a stream starts at 0:00 while the host may be an hour in, and a paused
        // host repeats its state rarely (older ones never), so catch up straight away.
        if (!isHosting) scope.launch {
            delay(POST_LOAD_RESYNC_DELAY_MS)
            guest.resyncToLastKnownState()
        }
    }

    fun acceptPendingUrl() {
        val url = _state.value.pendingUrl ?: return
        _state.update { it.copy(pendingUrl = null) }
        openStreamUrl(url)
    }

    fun dismissPendingUrl() {
        _state.update { it.copy(pendingUrl = null) }
    }

    fun setSubtitle(source: SubtitleSource?) {
        val uri = currentUri ?: return
        currentSubtitle = source
        media.reloadWithSubtitle(uri, source)
    }

    fun textTracks(): List<TrackOption> = media.textTracks()
    fun audioTracks(): List<TrackOption> = media.audioTracks()
    fun selectTrack(option: TrackOption) = media.selectTrack(option)
    fun disableSubtitles() = media.disableTextTracks()

    // ------------------------------------------------------------ guest controls

    /**
     * Guest controls never touch the local player. They ask the host, which executes and
     * rebroadcasts — that rebroadcast is what actually moves our playhead.
     */
    fun requestPlayPause() {
        // A host is "in a session" too, but it must never ask itself: the relay drops a
        // host's own `intent`, so routing this as a request would make the host's own
        // controls silently do nothing. Mirrors the desktop's `!isHost` guard.
        if (isHosting) return localPlayPause()
        val action = if (guest.isRemotePlaying) Wire.Intent.PAUSE else Wire.Intent.PLAY
        sendIntent(action, 0.0)
    }

    fun requestSeek(seconds: Double) {
        if (isHosting) return localSeek(seconds)
        guest.armImmediateSeek()
        sendIntent(Wire.Intent.SEEK, seconds)
    }

    fun requestSeekDelta(deltaSeconds: Double) {
        if (isHosting) return localSeek(media.currentTime() + deltaSeconds)
        guest.armImmediateSeek()
        sendIntent(Wire.Intent.SEEK_DELTA, deltaSeconds)
    }

    fun requestSpeed(speed: Double) {
        if (isHosting) return localSpeed(speed)
        sendIntent(Wire.Intent.SPEED, speed)
    }

    private fun sendIntent(action: String, value: Double) {
        val code = _state.value.sessionCode
        if (code.isEmpty()) return
        relay.send(MessageCodec.intent(code, action, value))
    }

    // ------------------------------------------------------------------- controls
    //
    // The single entry point for a transport control, whatever the current mode. The UI
    // calls these and never decides host-versus-guest itself: that decision depends on
    // state which a gesture handler can easily capture stale, and getting it wrong routes
    // a seek to the wrong place. One place to be right.

    fun controlPlayPause() {
        if (isGuestOfSomeoneElse()) requestPlayPause() else localPlayPause()
    }

    fun controlSeek(seconds: Double) {
        if (isGuestOfSomeoneElse()) requestSeek(seconds) else localSeek(seconds)
    }

    fun controlSeekBy(deltaSeconds: Double) {
        if (isGuestOfSomeoneElse()) requestSeekDelta(deltaSeconds)
        else localSeek(media.currentTime() + deltaSeconds)
    }

    fun controlSpeed(speed: Double) {
        if (isGuestOfSomeoneElse()) requestSpeed(speed) else localSpeed(speed)
    }

    /** True only when another device owns the playhead and we must ask it. */
    private fun isGuestOfSomeoneElse(): Boolean =
        !isHosting && _state.value.connection == ConnectionState.CONNECTED

    /** Stop playback outright, for when the UI goes away and nothing should keep decoding. */
    fun pausePlayback() {
        if (media.isPlaying()) {
            media.pause()
            refreshPlayback()
            broadcastIfHosting()
        }
    }

    /** Playback control when not in a session — here the guest owns its own playhead. */
    fun localPlayPause() {
        if (media.isPlaying()) media.pause() else media.play()
        refreshPlayback()
        broadcastIfHosting()
    }

    fun localSeek(seconds: Double) {
        media.seek(seconds)
        refreshPlayback()
        broadcastIfHosting()
    }

    fun localSpeed(speed: Double) {
        media.setSpeed(speed)
        refreshPlayback()
        broadcastIfHosting()
    }

    /**
     * A host drives its own player directly and then publishes the result. Guests get the
     * authoritative position immediately rather than waiting for the next timer tick.
     */
    private fun broadcastIfHosting() {
        if (isHosting) hostSync.notifyLocalAction(relay.rtt.halfRttSeconds())
    }

    // ---------------------------------------------------------------------- chat

    fun sendChat(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val code = _state.value.sessionCode
        if (code.isEmpty()) return
        val id = UUID.randomUUID().toString()
        val nick = effectiveNickname()
        relay.send(MessageCodec.chat(code, trimmed, nick, id))
        _state.update {
            it.copy(chat = it.chat + ChatEntry(id = id, sender = nick, text = trimmed, isMine = true))
        }
    }

    /**
     * Send an ephemeral emoji reaction.
     *
     * The relay does not echo a sender's own messages back, so the local one is emitted
     * directly — otherwise tapping an emoji would appear to do nothing.
     */
    fun sendReaction(emoji: String) {
        val code = _state.value.sessionCode
        // Not queued while offline: old emoji must not replay after a reconnect.
        if (code.isNotEmpty()) relay.sendEphemeral(MessageCodec.reaction(code, emoji))
        _reactions.tryEmit(emoji)
    }

    fun setChatVisible(visible: Boolean) {
        chatVisible = visible
        if (visible) _state.update { it.copy(unreadChat = 0) }
    }

    // ------------------------------------------------------------------- events

    private fun onRelayEvent(event: RelayEvent) {
        when (event) {
            is RelayEvent.Connected -> {
                guest.transportConnected = true
                // A reconnected or restarted host begins its sequence again at 1; without
                // clearing ours, every new frame would look stale and sync would freeze.
                guest.reset()
                _state.update { it.copy(connection = ConnectionState.CONNECTED, errorMessage = null) }
                if (isHosting) {
                    announceLocalFileToGuests()
                    hostSync.onTransportReady(relay.rtt.halfRttSeconds())
                    addSystemMessage("Hosting session ${_state.value.sessionCode}")
                } else {
                    addSystemMessage("Connected to session ${_state.value.sessionCode}")
                }
            }

            is RelayEvent.Disconnected -> {
                val wasConnected = _state.value.connection == ConnectionState.CONNECTED
                guest.transportConnected = false
                // Latching this would let the host keep "sending" into a dead socket and
                // then replay a stale position the moment the connection returns.
                hostSync.transportReady = false
                _state.update {
                    it.copy(
                        connection = if (event.willRetry) ConnectionState.RECONNECTING else ConnectionState.IDLE,
                        peers = if (event.willRetry) it.peers else emptyList(),
                        bufferingPeers = emptySet(),
                    )
                }
                // Once per drop, not once per failed attempt.
                if (event.willRetry && wasConnected) addSystemMessage("Connection lost — reconnecting")
            }

            is RelayEvent.Ended -> {
                leave()
                _state.update {
                    it.copy(connection = ConnectionState.FAILED, errorMessage = event.message)
                }
                // The error shows on the home screen; this reaches somebody who is watching.
                addSystemMessage(event.message)
            }

            is RelayEvent.Received -> onMessage(event.message)
        }
    }

    private fun onMessage(message: Incoming) {
        when (message) {
            // The host is the authority and never follows a peer.
            is Incoming.State -> if (!isHosting) {
                guest.onRelayState(
                    time = message.time,
                    playing = message.playing,
                    speed = message.speed,
                    seq = message.seq,
                    hostLatency = message.lat,
                )
            }

            is Incoming.FileInfo -> if (!isHosting) {
                // A host verifies nothing: it is the reference the others check against.
                _state.update { it.copy(hostFile = message) }
                revalidate()
            }

            is Incoming.OpenUrl -> {
                if (!isHosting && streamOffers.shouldPrompt(message)) {
                    _state.update { it.copy(pendingUrl = message.url) }
                }
            }

            is Incoming.Chat -> {
                // Peers older than the structured identity change glue the author into
                // the text; recover it so mixed-version sessions still read correctly.
                val (sender, text) = if (message.sender.isNotEmpty()) {
                    message.sender to message.text
                } else {
                    ChatFallback.split(message.text)
                }
                val id = message.id.ifEmpty { UUID.randomUUID().toString() }
                _state.update { current ->
                    // The id is remote-supplied and keys the list. A repeat would crash
                    // the LazyColumn on duplicate keys, so drop rather than trust it.
                    if (current.chat.any { it.id == id }) return@update current
                    current.copy(
                        chat = current.chat + ChatEntry(id = id, sender = sender, text = text, isMine = false),
                        unreadChat = if (chatVisible) 0 else current.unreadChat + 1,
                    )
                }
            }

            is Incoming.Buffering -> _state.update {
                val peers = it.bufferingPeers.toMutableSet()
                if (message.active) peers += message.sender else peers -= message.sender
                it.copy(bufferingPeers = peers)
            }

            is Incoming.Intent -> {
                // Only ever delivered to a host. Applying it and rebroadcasting is what
                // makes a guest's tap authoritative for everyone.
                if (isHosting) hostSync.onIntent(message.action, message.value, relay.rtt.halfRttSeconds())
                refreshPlayback()
            }

            is Incoming.PeerUpdate -> {
                if (isHosting) {
                    hostSync.onRosterUpdate(message.guests, relay.rtt.halfRttSeconds())
                } else {
                    guest.onHostPresence(message.host)
                }
                val roster = Roster.others(message, effectiveNickname(), isHosting)
                val previous = _state.value.peers
                previous.filterNot { it in roster }.forEach { addSystemMessage("$it left") }
                roster.filterNot { it in previous }.forEach { addSystemMessage("$it joined") }
                _state.update {
                    it.copy(
                        peers = roster,
                        // A departed peer cannot retract its buffering flag, and the
                        // roster does not say who left, so clear rather than show a
                        // stale indicator forever.
                        bufferingPeers = if (roster.size < previous.size) emptySet() else it.bufferingPeers,
                    )
                }
            }

            is Incoming.Reaction -> {
                // Remote text, rendered straight onto the video. The cap exists so a peer
                // cannot push an essay — or a decompression-bomb grapheme cluster — into
                // the overlay. Anything oversized is dropped rather than truncated, since
                // half an emoji is not an emoji.
                val emoji = message.emoji
                if (emoji.isNotEmpty() &&
                    emoji.toByteArray(Charsets.UTF_8).size <= Wire.MAX_EMOJI_BYTES
                ) {
                    _reactions.tryEmit(emoji)
                }
            }

            // Pong and JoinError are dealt with by RelayClient.
            is Incoming.Pong, is Incoming.JoinError, is Incoming.Ignored -> Unit
        }
    }

    // ------------------------------------------------------------------ internals

    private fun revalidate() {
        val host = _state.value.hostFile
        val streamUrl = activeStreamUrl
        val result = when {
            // Both on the same shared URL: identity is the link, not the bytes.
            host != null && host.isUrlSource && streamUrl != null ->
                if (host.sourceUrl == streamUrl) Verification.Match
                else Verification.Mismatch("Host is streaming a different URL")

            else -> FileIdentity.verify(host, localSource, media.durationSeconds)
        }
        _state.update { it.copy(verification = result) }
    }

    private fun addSystemMessage(text: String) {
        _state.update {
            it.copy(
                chat = it.chat + ChatEntry(
                    id = UUID.randomUUID().toString(),
                    sender = "",
                    text = text,
                    isMine = false,
                    isSystem = true,
                )
            )
        }
    }

    private fun effectiveNickname(): String =
        _state.value.nickname.ifBlank { Wire.ANONYMOUS_PEER }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                // With no source and no session there is nothing to report, and this
                // controller lives as long as the process — a 250 ms poll would burn
                // battery indefinitely behind an idle home screen.
                if (!_playback.value.hasSource && !_state.value.isInSession) {
                    delay(IDLE_TICK_INTERVAL_MS)
                    continue
                }
                refreshPlayback()
                val position = media.currentTime()
                // Remember progress for local files. Streams are excluded: a live URL has
                // no stable identity to resume against, and a re-shared link is rarely the
                // same position in the same content.
                currentUri?.let { uri ->
                    // Not while a host is driving us: our position is theirs, so saving it
                    // would overwrite this device's own bookmark with someone else's — and
                    // a position inside the opening seconds erases the entry outright.
                    if (activeStreamUrl == null && (isHosting || !_state.value.isInSession)) {
                        resumeStore.save(uri, position, media.durationSeconds ?: 0.0)
                    }
                }
                if (isHosting) {
                    hostSync.tick(relay.rtt.halfRttSeconds())
                    // Duration arrives only after the player probes the media, and guests
                    // reject a file whose duration is more than 0.5 s out.
                    announceLocalFileToGuests()
                    _state.update {
                        it.copy(
                            confidence = if (it.peers.isEmpty()) SyncConfidence.WAITING_FOR_PEER
                            else SyncConfidence.SYNCED,
                            driftSeconds = 0.0,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            confidence = guest.confidence(position),
                            driftSeconds = guest.syncDriftSeconds(position),
                        )
                    }
                }
                // Duration only becomes known once the source is prepared, so keep
                // re-checking until verification can actually complete.
                if (_state.value.verification is Verification.Pending && media.durationSeconds != null) {
                    revalidate()
                }
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    private fun refreshPlayback() {
        _playback.update {
            it.copy(
                positionSeconds = media.currentTime(),
                durationSeconds = media.durationSeconds ?: 0.0,
                bufferedSeconds = media.bufferedPositionSeconds,
                isPlaying = media.isPlaying(),
                // Already debounced by the engine, so no spinner flash on a seek.
                isBuffering = media.isBuffering,
                speed = media.speed(),
            )
        }
    }

    fun release() {
        tickerJob?.cancel()
        inspectJob?.cancel()
        relay.disconnect(notify = false)
        // The relay holds a bound listening socket; leaving it up would keep the port
        // claimed and let peers connect to a session that no longer exists.
        hostServer.stop()
        isHosting = false
        hostSync.reset()
        media.release()
    }

    companion object {
        private const val TICK_INTERVAL_MS = 250L

        /** Slow poll used when there is neither a source nor a session. */
        private const val IDLE_TICK_INTERVAL_MS = 1_000L

        /** Grace period for a stream to prepare before the catch-up resync fires. */
        private const val POST_LOAD_RESYNC_DELAY_MS = 1_200L
    }
}
