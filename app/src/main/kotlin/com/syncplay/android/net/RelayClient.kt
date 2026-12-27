package com.syncplay.android.net

import com.syncplay.core.protocol.Incoming
import com.syncplay.core.protocol.JoinRefusal
import com.syncplay.core.protocol.MessageCodec
import com.syncplay.core.protocol.Wire
import com.syncplay.core.sync.Clock
import com.syncplay.core.sync.RttTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

sealed interface RelayEvent {
    /** The server accepted our join. Fired again after every successful reconnect. */
    data object Connected : RelayEvent

    /** The connection dropped or was closed. With [willRetry] it is being reopened. */
    data class Disconnected(val willRetry: Boolean) : RelayEvent

    /** It is over and nothing more will be tried. [message] is for the user. */
    data class Ended(val message: String) : RelayEvent

    data class Received(val message: Incoming) : RelayEvent
}

/**
 * WebSocket client for the SyncPlay relay.
 *
 * Ported behaviour from `SignalingClient` on the Windows build:
 *  - an open socket is **not** a joined session. The first `peer_update` is the proof that
 *    the server accepted us; until then nothing is announced and outbound frames are queued
 *  - somebody who never got in is told so and left alone; only people who were inside are
 *    reconnected, backing off 1s, doubling, capped at 10s
 *  - a **generation counter** discards callbacks from a superseded socket after reconnect
 *  - `ping` is sent every 2s and never queued, because a replayed stale probe would
 *    corrupt the RTT estimate that latency compensation depends on
 *
 * OkHttp delivers callbacks on its own threads; every one is bounced onto [scope]
 * (a main-thread scope) so all state here and downstream is touched from one thread.
 */
class RelayClient(
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.SYSTEM,
    private val joinTimeoutMs: Long = JOIN_TIMEOUT_MS,
    private val blockedRetryMs: Long = BLOCKED_RETRY_MS,
) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(joinTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        // The relay pushes state on its own cadence and may be quiet while paused, so a
        // read timeout would kill a perfectly healthy session.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val rtt = RttTracker()

    var listener: ((RelayEvent) -> Unit)? = null

    private var socket: WebSocket? = null
    private var generation = 0
    private var pingJob: Job? = null
    private var joinTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var backoffMs = INITIAL_BACKOFF_MS
    private var reconnectAttempts = 0
    private var blockedAttempts = 0

    private var url: String = ""
    private var code: String = ""
    private var role: String = Wire.ROLE_GUEST
    private var displayName: String = ""

    /** Our own relay's secret, when hosting. Never logged. */
    private var hostKey: String? = null

    private val pending = ArrayDeque<String>()

    /** True while the server has us in the session. */
    var isJoined: Boolean = false
        private set

    /** True once the server has accepted us at any point since [connect]. */
    private var everJoined = false

    private var autoReconnect = false

    fun connect(
        rawUrl: String,
        sessionCode: String,
        name: String,
        asRole: String = Wire.ROLE_GUEST,
        hostKey: String? = null,
    ) {
        disconnect(notify = false)
        url = normalizeUrl(rawUrl)
        code = Wire.normalizeCode(sessionCode)
        displayName = Wire.truncateName(name)
        role = asRole
        this.hostKey = hostKey
        everJoined = false
        autoReconnect = true
        backoffMs = INITIAL_BACKOFF_MS
        reconnectAttempts = 0
        blockedAttempts = 0
        openSocket()
    }

    fun disconnect(notify: Boolean = true) {
        autoReconnect = false
        reconnectJob?.cancel(); reconnectJob = null
        // Queued on the socket, so messages already sent still go out first.
        socket?.close(NORMAL_CLOSURE, null)
        abandonSocket()
        pending.clear()
        hostKey = null
        if (notify) listener?.invoke(RelayEvent.Disconnected(willRetry = false))
    }

    /** Queue or send. Ephemeral frames should use [sendEphemeral] instead. */
    fun send(payload: String) {
        if (!isJoined) {
            pending.addLast(payload)
            return
        }
        socket?.send(payload)
    }

    /** Send only if live; drop otherwise. For frames a replay would corrupt. */
    fun sendEphemeral(payload: String) {
        if (isJoined) socket?.send(payload)
    }

    // ------------------------------------------------------------------ internals

    private fun openSocket() {
        val myGeneration = ++generation
        // OkHttp throws IllegalArgumentException on a URL it cannot parse, and this runs
        // on whatever thread called connect() - so a typo in the host field would take the
        // app down rather than showing an error. Report it and stop instead.
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            end("That host address is not valid: $url")
            return
        }
        socket = http.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                post(myGeneration) {
                    webSocket.send(MessageCodec.join(code, role, Wire.MODE_RELAY, displayName, hostKey))
                    startPinging(myGeneration)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                post(myGeneration) { MessageCodec.decode(text)?.let(::onMessage) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // OkHttp reports nothing further until we answer the server's goodbye, so
                // without this a session closed politely would look alive forever.
                webSocket.close(NORMAL_CLOSURE, null)
                post(myGeneration) { handleDrop() }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                post(myGeneration) { handleDrop() }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                post(myGeneration) { handleDrop() }
            }
        })
        // Covers the whole way in, not just the TCP connection: something that accepts the
        // connection and then says nothing would otherwise leave the user waiting forever.
        joinTimeoutJob = scope.launch {
            delay(joinTimeoutMs)
            if (myGeneration == generation && !isJoined) handleDrop()
        }
    }

    private fun onMessage(message: Incoming) {
        when (message) {
            // Consumed here so the RTT estimate is always current, even if nothing
            // upstream is listening yet.
            is Incoming.Pong -> {
                rtt.onPong(message.t, clock.nowMillis())
                return
            }
            is Incoming.JoinError -> {
                if (message.reason == Wire.JoinError.TOO_MANY_ATTEMPTS && everJoined &&
                    blockedAttempts < MAX_BLOCKED_ATTEMPTS
                ) {
                    waitOutBlock()
                    return
                }
                end(JoinRefusal.message(message.reason, wasIn = everJoined))
                return
            }
            is Incoming.PeerUpdate -> if (!isJoined) onJoined()
            else -> Unit
        }
        listener?.invoke(RelayEvent.Received(message))
    }

    private fun onJoined() {
        joinTimeoutJob?.cancel(); joinTimeoutJob = null
        isJoined = true
        everJoined = true
        // Getting in earns a fresh budget: only an unbroken run of failures should exhaust
        // the retries.
        backoffMs = INITIAL_BACKOFF_MS
        reconnectAttempts = 0
        blockedAttempts = 0
        while (pending.isNotEmpty()) socket?.send(pending.removeFirst())
        listener?.invoke(RelayEvent.Connected)
    }

    /** Runs [block] on the owning thread, dropping callbacks from a superseded socket. */
    private fun post(myGeneration: Int, block: () -> Unit) {
        scope.launch {
            if (myGeneration != generation) return@launch
            block()
        }
    }

    /** Stop listening to the current socket, whatever becomes of it. */
    private fun abandonSocket() {
        generation++
        pingJob?.cancel(); pingJob = null
        joinTimeoutJob?.cancel(); joinTimeoutJob = null
        socket = null
        isJoined = false
        rtt.reset()
    }

    private fun handleDrop() {
        socket?.cancel()
        abandonSocket()

        when {
            !autoReconnect -> listener?.invoke(RelayEvent.Disconnected(willRetry = false))

            // Never got in: a wrong address or a session that is over. Retrying would only
            // hide that. Our own relay is on this device, so a host does retry.
            !everJoined && role == Wire.ROLE_GUEST -> end(JoinRefusal.UNREACHABLE)

            // Give up eventually. Retrying forever keeps the session "active", which keeps
            // the foreground service and its partial wake lock alive — so a host that simply
            // went away would quietly drain the battery until the user noticed.
            reconnectAttempts >= MAX_RECONNECT_ATTEMPTS ->
                end("Lost the session. The host may have closed it.")

            else -> {
                listener?.invoke(RelayEvent.Disconnected(willRetry = true))
                scheduleReconnect()
            }
        }
    }

    /**
     * Our code was good enough to get in before, so somebody else behind the same address has
     * been guessing. That passes; asking while it lasts does not prolong it.
     */
    private fun waitOutBlock() {
        socket?.cancel()
        abandonSocket()
        blockedAttempts++
        listener?.invoke(RelayEvent.Disconnected(willRetry = true))
        scheduleReconnect(blockedRetryMs)
    }

    private fun end(message: String) {
        disconnect(notify = false)
        listener?.invoke(RelayEvent.Ended(message))
    }

    private fun scheduleReconnect() {
        reconnectAttempts++
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        scheduleReconnect(wait)
    }

    private fun scheduleReconnect(wait: Long) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(wait)
            if (autoReconnect) openSocket()
        }
    }

    private fun startPinging(myGeneration: Int) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && myGeneration == generation) {
                // Sent directly rather than through send(): a ping works before join, and
                // must never be queued and replayed later with a stale timestamp.
                socket?.send(MessageCodec.ping(clock.nowMillis()))
                delay(PING_INTERVAL_MS)
            }
        }
    }

    /**
     * OkHttp resolves ws/wss itself, but normalising here keeps the behaviour explicit
     * and lets a user paste a bare `host:port` from the desktop app's session panel.
     */
    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("ws://", true) -> "http://" + trimmed.substring(5)
            trimmed.startsWith("wss://", true) -> "https://" + trimmed.substring(6)
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            else -> "http://$trimmed"
        }
    }

    companion object {
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 10_000L

        /**
         * Roughly two minutes of trying at the capped backoff before declaring the session
         * gone — long enough to ride out a lift or a Wi-Fi handover, short enough that a
         * closed session does not hold a wake lock all night.
         */
        const val MAX_RECONNECT_ATTEMPTS = 15
        const val PING_INTERVAL_MS = 2_000L

        /**
         * A block for wrong codes lasts five minutes. Checking every 45 s for up to nine
         * leaves room for the guesser to have carried on for a while.
         */
        const val BLOCKED_RETRY_MS = 45_000L
        const val MAX_BLOCKED_ATTEMPTS = 12

        /** How long one attempt may take to get into the session. */
        const val JOIN_TIMEOUT_MS = 12_000L
        private const val NORMAL_CLOSURE = 1000
    }
}
