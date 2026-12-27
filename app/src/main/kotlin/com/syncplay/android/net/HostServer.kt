package com.syncplay.android.net

import com.syncplay.core.protocol.Wire
import com.syncplay.core.sync.Clock
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.applicationEngineEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/**
 * The relay, reimplemented from `network/signaling_server.cpp`.
 *
 * It is deliberately dumb: it keeps a peer list and a room map, stamps `code` onto relayed
 * frames, and fans them out by sender role. It knows nothing about playback — even when
 * this device is hosting, the host participates by connecting to this server as an
 * ordinary WebSocket client, exactly as the desktop build does. That keeps one code path
 * for sync whichever side is in charge.
 *
 * Every map and queue is touched only under [lock], and nothing suspends while holding it:
 * routing a message just appends to each target's [PeerOutbox]. One writer coroutine per
 * peer does the sending, so messages to a peer stay in order and a slow or dead peer
 * delays nobody else.
 */
class HostServer(
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.SYSTEM,
    private val maxShareBacklog: Long = defaultShareBacklog(),
    /** Tests listen on loopback only, which needs no firewall permission. */
    private val bindAddress: String = "0.0.0.0",
) {

    /**
     * A room this device hosts.
     *
     * Not a data class on purpose: [hostKey] is a secret, and a generated `toString` would
     * print it. It must never be logged, shown, or put in a link.
     */
    class HostedRoom(val code: String, val hostKey: String)

    private var engine: ApplicationEngine? = null
    private var stopping: Job? = null

    private val lock = Any()
    private val peers = mutableSetOf<Peer>()

    /** Keyed by [Wire.codeKey]. Rooms exist from [createRoom] until [stop], even if empty. */
    private val rooms = mutableMapOf<String, Room>()

    /** Wrong codes per remote address. */
    private val wrongCodes = mutableMapOf<String, WrongCodes>()

    /** The port actually bound, or 0 when not running. */
    @Volatile
    var boundPort: Int = 0
        private set

    val isRunning: Boolean get() = boundPort > 0

    private inner class Peer(val socket: DefaultWebSocketServerSession, val address: String) {
        var room: Room? = null
        var role: String = ""
        var name: String = ""
        var sharePaused = false
        val outbox = PeerOutbox(maxShareBacklog)
        val wakeWriter = Channel<Unit>(Channel.CONFLATED)
    }

    private class Room(val key: String, val hostKey: String) {
        var host: Peer? = null
        val guests = mutableListOf<Peer>()
    }

    private class WrongCodes(var count: Int = 0, var lastAt: Long = 0)

    /**
     * Bind and start serving.
     *
     * [preferredPort] is tried first so the advertised URL matches what people expect to
     * type, then the desktop's fallback ports, then whatever is free. Links must use
     * [boundPort], which may differ from the one asked for.
     */
    suspend fun start(preferredPort: Int = Wire.DEFAULT_PORT): Boolean = withContext(Dispatchers.IO) {
        // Binding a socket and tearing down an engine both block; this is called from the
        // main thread, where a busy port would otherwise stall the UI.
        stop()
        // Until the previous run has let go of its port, binding it again would fail.
        stopping?.join()
        for (candidate in listOf(preferredPort) + FALLBACK_PORTS + 0) {
            val started = runCatching { launchEngine(candidate) }.getOrNull() ?: continue

            val actual = runCatching {
                started.resolvedConnectors().firstOrNull()?.port ?: 0
            }.getOrDefault(0)

            if (actual > 0) {
                engine = started
                boundPort = actual
                return@withContext true
            }
            runCatching { started.stop(0, 0) }
        }
        return@withContext false
    }

    /**
     * Deliberately outside any coroutine. Called from within one, `embeddedServer` resolves
     * to an overload that makes the server a child of it, and [start] would then wait for
     * the server to stop instead of returning.
     *
     * The engine binds in a coroutine of its own. When the port is taken it reports that to
     * us *and* fails there with nobody to catch it, which on Android ends the app. Hence the
     * handler; [start] learns of the failure the other way.
     */
    private fun launchEngine(port: Int): ApplicationEngine =
        embeddedServer(CIO, applicationEngineEnvironment {
            parentCoroutineContext = CoroutineExceptionHandler { _, e -> e.printStackTrace() }
            connector {
                this.port = port
                host = bindAddress
            }
            module {
                install(WebSockets) {
                    // Older desktops send 128 KiB chunks, base64-encoded inside JSON, so
                    // frames of roughly 176 KB are routine. The stock limit would sever a
                    // file transfer mid-stream.
                    maxFrameSize = MAX_FRAME_BYTES
                }
                routing {
                    // Any path: the desktop client dials the bare origin.
                    webSocket("/{...}") { serve(this) }
                }
            }
        }).also { it.start(wait = false) }

    /**
     * Open a room for this device to host. Codes the server did not create are refused, so
     * nobody can join before this is called.
     */
    fun createRoom(): HostedRoom = synchronized(lock) {
        var code: String
        do {
            // The code is the only thing keeping strangers out, so not a predictable one.
            code = Wire.generateCode(secureRandom.asKotlinRandom())
        } while (Wire.codeKey(code) in rooms)

        val secret = ByteArray(HOST_KEY_BYTES).also(secureRandom::nextBytes)
        val hostKey = secret.joinToString("") { "%02x".format(it) }
        rooms[Wire.codeKey(code)] = Room(Wire.codeKey(code), hostKey)
        HostedRoom(code, hostKey)
    }

    /**
     * Tear the relay down. State is gone when this returns; only releasing the port carries
     * on in the background, and [start] waits for that.
     */
    fun stop() {
        val running = engine ?: return
        engine = null
        boundPort = 0
        val connected = synchronized(lock) {
            rooms.clear()
            wrongCodes.clear()
            peers.toList().also { peers.clear() }
        }
        stopping = scope.launch(Dispatchers.IO) {
            connected.forEach { it.socket.cancel() }
            runCatching { running.stop(0, 500) }
        }
    }

    // ------------------------------------------------------------------ connection

    private suspend fun serve(socket: DefaultWebSocketServerSession) {
        val peer = Peer(socket, socket.call.request.origin.remoteAddress)
        synchronized(lock) { peers += peer }
        val writer = socket.launch(Dispatchers.IO) { writeTo(peer) }
        try {
            socket.incoming.consumeEach { frame ->
                // Only text frames carry meaning: the desktop registers no binary handler
                // at all, and bulk payloads travel base64-encoded inside JSON.
                if (frame is Frame.Text) {
                    val text = frame.readText()
                    if (text.isNotEmpty()) onText(peer, text)
                }
            }
        } catch (_: Throwable) {
            // A dropped connection is ordinary; the disconnect path below handles it.
        } finally {
            writer.cancel()
            onDisconnect(peer)
        }
    }

    /** The only place that writes to [peer]'s socket. */
    private suspend fun writeTo(peer: Peer) {
        try {
            while (true) {
                val item = synchronized(lock) { peer.outbox.next() }
                if (item == null) {
                    peer.wakeWriter.receive()
                    continue
                }
                peer.socket.send(Frame.Text(true, item.bytes))
                // The WebSocket layer has a queue of its own. Waiting for each share message
                // to leave it is what lets a pause overtake the rest of a transfer.
                if (item.isShare) peer.socket.flush()
                synchronized(lock) {
                    peer.outbox.written(item)
                    if (item.isShare) resumeSharesIfCaughtUp()
                }
            }
        } catch (_: Exception) {
            // Unblocks the reader too, if the connection broke without it noticing.
            peer.socket.cancel()
        }
    }

    private fun onText(peer: Peer, text: String) {
        val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        // A non-string `type` is treated as absent rather than trusted.
        val type = obj.str("type") ?: return

        synchronized(lock) {
            // Already displaced or shut down; the socket is only waiting to close.
            if (peer !in peers) return
            when (type) {
                // Answered before any join check, so a client can measure RTT before
                // joining. It carries no `code`, and every other field is echoed verbatim.
                Wire.Type.PING ->
                    send(peer, JsonObject(obj + ("type" to JsonPrimitive(Wire.Type.PONG))))
                Wire.Type.JOIN -> onJoin(peer, obj)
                else -> relay(peer, type, obj)
            }
        }
    }

    // ------------------------------------------------- joining (all under the lock)

    private fun onJoin(peer: Peer, obj: JsonObject) {
        val key = Wire.codeKey(obj.str("code") ?: "")
        val role = (obj.str("role") ?: "").trim().lowercase()
        if (key.isEmpty() || (role != Wire.ROLE_HOST && role != Wire.ROLE_GUEST)) return

        val room = rooms[key]
        val isOwnHost = role == Wire.ROLE_HOST && room != null &&
            sameSecret(obj.str("hostKey") ?: "", room.hostKey)

        // Refused even with the right code, or a guesser would still learn it. Somebody
        // already inside (renaming, say) is not guessing.
        if (peer.room == null && !isOwnHost && isBlocked(peer.address)) {
            return refuse(peer, Wire.JoinError.TOO_MANY_ATTEMPTS)
        }
        if (room == null) {
            recordWrongCode(peer.address)
            return refuse(peer, Wire.JoinError.UNKNOWN_CODE)
        }
        if (role == Wire.ROLE_HOST && !isOwnHost) return refuse(peer, Wire.JoinError.NOT_HOST)

        if (peer.room != null && (peer.room !== room || peer.role != role)) leaveRoom(peer)

        if (role == Wire.ROLE_HOST) {
            // The real host coming back before its old connection was noticed as dead.
            room.host?.takeIf { it !== peer }?.let(::disconnect)
            room.host = peer
        } else if (peer !in room.guests) {
            room.guests += peer
        }
        peer.room = room
        peer.role = role
        peer.name = Wire.truncateName(obj.str("name") ?: "")
        sendPeerUpdate(room)
    }

    private fun refuse(peer: Peer, reason: String) = send(
        peer,
        buildJsonObject {
            put("type", Wire.Type.JOIN_ERROR)
            put("reason", reason)
        },
    )

    private fun isBlocked(address: String): Boolean {
        val record = wrongCodes[address] ?: return false
        if (clock.nowMillis() - record.lastAt > WRONG_CODE_WINDOW_MS) {
            wrongCodes.remove(address)
            return false
        }
        return record.count >= MAX_WRONG_CODES
    }

    private fun recordWrongCode(address: String) {
        val now = clock.nowMillis()
        if (wrongCodes.size > 1024) {
            wrongCodes.values.removeAll { now - it.lastAt > WRONG_CODE_WINDOW_MS }
        }
        wrongCodes.getOrPut(address) { WrongCodes() }.apply {
            count++
            lastAt = now
        }
    }

    private fun onDisconnect(peer: Peer) = synchronized(lock) {
        if (!peers.remove(peer)) return@synchronized
        leaveRoom(peer)
        // It may have been the one everybody was waiting for.
        resumeSharesIfCaughtUp()
    }

    /**
     * The room itself stays, even when this empties it: unknown codes are refused, so
     * dropping it would lock the host out after a brief disconnect.
     */
    private fun leaveRoom(peer: Peer) {
        val room = peer.room ?: return
        peer.room = null
        if (room.host === peer) room.host = null
        room.guests.remove(peer)
        // The only signal of a departure is the roster shrinking; there is no leave message
        // and the update does not say who left.
        sendPeerUpdate(room)
    }

    /** Forget [peer] now and close its socket in the background. */
    private fun disconnect(peer: Peer) {
        peers.remove(peer)
        peer.room?.let { room ->
            if (room.host === peer) room.host = null
            room.guests.remove(peer)
        }
        peer.room = null
        scope.launch(Dispatchers.IO) {
            // A dead connection cannot take a goodbye, so don't wait long for it.
            withTimeoutOrNull(1_000) {
                runCatching { peer.socket.close(CloseReason(CloseReason.Codes.NORMAL, "replaced")) }
            }
            peer.socket.cancel()
        }
    }

    // --------------------------------------------------- routing (all under the lock)

    private fun relay(sender: Peer, type: String, obj: JsonObject) {
        val room = sender.room ?: return
        val fromHost = sender.role == Wire.ROLE_HOST
        val isShare = type in SHARE_TYPES

        val targets: List<Peer> = when (type) {
            // Guests only, and it goes to the host alone.
            Wire.Type.INTENT -> if (fromHost) return else listOfNotNull(room.host)

            // Host only, to every guest. Otherwise any guest could move everybody's playhead.
            Wire.Type.STATE, Wire.Type.FILE, Wire.Type.OPEN_URL ->
                if (fromHost) room.guests.toList() else return

            Wire.Type.CHAT, Wire.Type.REACTION, Wire.Type.BUFFERING,
            in SHARE_TYPES -> (listOfNotNull(room.host) + room.guests).filter { it !== sender }

            // Strictly point to point, and silently dropped with a second guest present.
            Wire.Type.RELAY_VOICE_START, Wire.Type.RELAY_VOICE_STOP, Wire.Type.RELAY_VOICE_FRAME -> {
                if (room.guests.size > 1) return
                if (fromHost) listOfNotNull(room.guests.firstOrNull()) else listOfNotNull(room.host)
            }

            else -> return
        }
        if (targets.isEmpty()) return

        // The server is the authority on `code`; whatever the client put there is replaced.
        val bytes = JsonObject(obj + ("code" to JsonPrimitive(room.key))).toString()
            .toByteArray(Charsets.UTF_8)
        if (!isShare) {
            targets.forEach { sendBytes(it, bytes) }
            return
        }
        targets.forEach {
            it.outbox.addShare(bytes)
            it.wakeWriter.trySend(Unit)
        }
        // A guest on a fast link would otherwise pile its whole file up in our memory for a
        // guest on a slow one.
        if (!fromHost && worstShareBacklog() > SHARE_PAUSE_BYTES) setSharePaused(sender, true)
    }

    private fun worstShareBacklog(): Long = peers.maxOfOrNull { it.outbox.shareBytes } ?: 0

    private fun resumeSharesIfCaughtUp() {
        if (worstShareBacklog() < SHARE_RESUME_BYTES) peers.toList().forEach { setSharePaused(it, false) }
    }

    private fun setSharePaused(sender: Peer, paused: Boolean) {
        if (sender.sharePaused == paused) return
        sender.sharePaused = paused
        send(
            sender,
            buildJsonObject {
                put("type", Wire.Type.SHARE_FLOW)
                put("paused", paused)
            },
        )
    }

    private fun sendPeerUpdate(room: Room) {
        val update = buildJsonObject {
            put("type", Wire.Type.PEER_UPDATE)
            put("host", room.host != null)
            put("guests", room.guests.size)
            put("names", buildJsonArray { room.guests.forEach { add(it.name) } })
            put("hostName", room.host?.name ?: "")
        }
        (listOfNotNull(room.host) + room.guests).forEach { send(it, update) }
    }

    private fun send(peer: Peer, message: JsonObject) =
        sendBytes(peer, message.toString().toByteArray(Charsets.UTF_8))

    private fun sendBytes(peer: Peer, bytes: ByteArray) {
        if (peer.outbox.addControl(bytes)) {
            peer.wakeWriter.trySend(Unit)
        } else {
            // Megabytes of small messages unread. Cutting the socket runs the ordinary
            // disconnect path, which tells the others.
            peer.socket.cancel()
        }
    }

    // ---------------------------------------------------------------------- helpers

    /** Null unless the field is present *and* a string — a wrong type is not a value. */
    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun sameSecret(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        /** Tried in order when the usual port is taken, matching the desktop. */
        val FALLBACK_PORTS = listOf(28252, 28253, 28254)

        const val MAX_WRONG_CODES = 10
        const val WRONG_CODE_WINDOW_MS = 5 * 60 * 1000L

        /** Ask a sending guest to wait above the first, and to carry on below the second. */
        const val SHARE_PAUSE_BYTES = 4L * 1024 * 1024
        const val SHARE_RESUME_BYTES = 1L * 1024 * 1024

        private const val HOST_KEY_BYTES = 16
        private const val MAX_FRAME_BYTES = 4L * 1024 * 1024
        private val SHARE_TYPES =
            setOf(Wire.Type.SHARE_META, Wire.Type.SHARE_CHUNK, Wire.Type.SHARE_DONE)

        private val secureRandom = SecureRandom()
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * 256 MB, as on the desktop, but never more than a quarter of the heap: many phones
         * give an app 256 MB in total, and running out would end the session for everyone.
         * Only senders that ignore `share_flow` ever get this far.
         */
        private fun defaultShareBacklog(): Long =
            minOf(256L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4)

        /**
         * The LAN address to advertise.
         *
         * Loopback and link-local are skipped, and a private address is preferred over a
         * routable one — the invite has to work for someone on the same Wi-Fi, and a
         * public address usually means a VPN or tunnel adapter that no peer can reach.
         */
        fun localIPv4(): String? {
            val candidates = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<java.net.Inet4Address>()
                    .map { it.hostAddress ?: "" }
                    .filter { it.isNotEmpty() && !it.startsWith("127.") && !it.startsWith("169.254.") }
            }.getOrDefault(emptyList())

            return candidates.firstOrNull { isPrivate(it) } ?: candidates.firstOrNull()
        }

        private fun isPrivate(ip: String): Boolean {
            val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4) return false
            return when {
                parts[0] == 10 -> true
                parts[0] == 172 && parts[1] in 16..31 -> true
                parts[0] == 192 && parts[1] == 168 -> true
                else -> false
            }
        }
    }
}
