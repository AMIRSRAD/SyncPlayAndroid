package com.syncplay.android.net

import com.syncplay.core.protocol.Incoming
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
    data object Connected : RelayEvent
    data class Disconnected(val willRetry: Boolean) : RelayEvent
    data class Failed(val message: String) : RelayEvent
    data class Received(val message: Incoming) : RelayEvent
}

/**
 * WebSocket client for the SyncPlay relay.
 *
 * Ported behaviour from `SignalingClient` on the Windows build:
 *  - outbound frames are **queued** until the socket is connected, joined and has a code
 *  - a **generation counter** discards callbacks from a superseded socket after reconnect
 *  - reconnect backs off 1s, doubling, capped at 10s
 *  - `ping` is sent every 2s and never queued, because a replayed stale probe would
 *    corrupt the RTT estimate that latency compensation depends on
 *
 * OkHttp delivers callbacks on its own threads; every one is bounced onto [scope]
 * (a main-thread scope) so all state here and downstream is touched from one thread.
 */
class RelayClient(
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.SYSTEM,
) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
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
    private var reconnectJob: Job? = null
    private var backoffMs = INITIAL_BACKOFF_MS
    private var reconnectAttempts = 0

    private var url: String = ""
    private var code: String = ""
    private var role: String = Wire.ROLE_GUEST
    private var displayName: String = ""

    private val pending = ArrayDeque<String>()

    var isConnected: Boolean = false
        private set
    var isJoined: Boolean = false
        private set

    private var autoReconnect = false

    fun connect(rawUrl: String, sessionCode: String, name: String, asRole: String = Wire.ROLE_GUEST) {
        disconnect(notify = false)
        url = normalizeUrl(rawUrl)
        code = Wire.normalizeCode(sessionCode)
        displayName = name
        role = asRole
        autoReconnect = true
        backoffMs = INITIAL_BACKOFF_MS
        reconnectAttempts = 0
        openSocket()
    }

    fun disconnect(notify: Boolean = true) {
        autoReconnect = false
        reconnectJob?.cancel(); reconnectJob = null
        pingJob?.cancel(); pingJob = null
        generation++
        socket?.close(NORMAL_CLOSURE, null)
        socket = null
        isConnected = false
        isJoined = false
        pending.clear()
        rtt.reset()
        if (notify) listener?.invoke(RelayEvent.Disconnected(willRetry = false))
    }

    /** Queue or send. Ephemeral frames should use [sendEphemeral] instead. */
    fun send(payload: String) {
        if (!isConnected || !isJoined || code.isEmpty()) {
            pending.addLast(payload)
            return
        }
        socket?.send(payload)
    }

    /** Send only if live; drop otherwise. For frames a replay would corrupt. */
    fun sendEphemeral(payload: String) {
        if (isConnected && isJoined && code.isNotEmpty()) socket?.send(payload)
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
            autoReconnect = false
            listener?.invoke(RelayEvent.Failed("That host address is not valid: $url"))
            listener?.invoke(RelayEvent.Disconnected(willRetry = false))
            return
        }
        socket = http.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                post(myGeneration) {
                    isConnected = true
                    // A successful connection earns a fresh budget: only an unbroken run
                    // of failures should exhaust the retries.
                    backoffMs = INITIAL_BACKOFF_MS
                    reconnectAttempts = 0
                    sendJoin()
                    startPinging(myGeneration)
                    listener?.invoke(RelayEvent.Connected)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                post(myGeneration) {
                    val message = MessageCodec.decode(text) ?: return@post
                    // Pong is consumed here so the RTT estimate is always current, even
                    // if nothing upstream is listening yet.
                    if (message is Incoming.Pong) {
                        rtt.onPong(message.t, clock.nowMillis())
                        return@post
                    }
                    listener?.invoke(RelayEvent.Received(message))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                post(myGeneration) { handleDrop() }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                post(myGeneration) {
                    listener?.invoke(RelayEvent.Failed(t.message ?: "connection failed"))
                    handleDrop()
                }
            }
        })
    }

    /** Runs [block] on the owning thread, dropping callbacks from a superseded socket. */
    private fun post(myGeneration: Int, block: () -> Unit) {
        scope.launch {
            if (myGeneration != generation) return@launch
            block()
        }
    }

    private fun handleDrop() {
        isConnected = false
        isJoined = false
        pingJob?.cancel(); pingJob = null
        rtt.reset()

        if (!autoReconnect) {
            listener?.invoke(RelayEvent.Disconnected(willRetry = false))
            return
        }
        listener?.invoke(RelayEvent.Disconnected(willRetry = true))
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()

        // Give up eventually. Retrying forever keeps the session "active", which keeps the
        // foreground service and its partial wake lock alive — so a host that simply went
        // away would quietly drain the battery until the user noticed.
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            autoReconnect = false
            listener?.invoke(
                RelayEvent.Failed("Lost the session. The host may have closed it.")
            )
            listener?.invoke(RelayEvent.Disconnected(willRetry = false))
            return
        }

        reconnectAttempts++
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        reconnectJob = scope.launch {
            delay(wait)
            if (autoReconnect) openSocket()
        }
    }

    private fun sendJoin() {
        socket?.send(MessageCodec.join(code, role, Wire.MODE_RELAY, displayName))
        isJoined = true
        flushPending()
    }

    private fun flushPending() {
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            socket?.send(next)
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
        private const val NORMAL_CLOSURE = 1000
    }
}
