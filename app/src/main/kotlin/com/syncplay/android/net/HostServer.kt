package com.syncplay.android.net

import com.syncplay.core.protocol.Wire
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicLong

/**
 * The relay, reimplemented from `network/signaling_server.cpp`.
 *
 * It is deliberately dumb: it keeps a peer map and a session map, stamps `code` onto
 * relayed frames, and fans them out by sender role. It knows nothing about playback —
 * even when this device is hosting, the host participates by connecting to this server as
 * an ordinary WebSocket client, exactly as the desktop build does. That keeps one code
 * path for sync whichever side is in charge.
 *
 * All map mutation and fan-out happens under [lock], reproducing the single-threaded
 * event queue upstream. On a LAN with a handful of peers, holding the lock across the
 * sends costs nothing and buys the same global ordering the C++ relies on.
 */
class HostServer(private val scope: CoroutineScope) {

    private var engine: ApplicationEngine? = null
    private val lock = Mutex()
    private val peers = mutableMapOf<Long, Peer>()
    private val sessions = mutableMapOf<String, Room>()
    private val ids = AtomicLong(0)

    /** The port actually bound, or 0 when not running. */
    @Volatile
    var boundPort: Int = 0
        private set

    val isRunning: Boolean get() = boundPort > 0

    private class Peer(
        val id: Long,
        val socket: io.ktor.server.websocket.DefaultWebSocketServerSession,
        var code: String = "",
        var role: String = "",
        var name: String = "",
    )

    private class Room {
        var host: Peer? = null
        val guests = mutableListOf<Peer>()
        val codes = mutableListOf<String>()
    }

    /**
     * Bind and start serving.
     *
     * [preferredPort] is tried first so the advertised URL matches what people expect to
     * type; a busy port falls back to an OS-assigned one rather than failing outright,
     * since the port travels in the invite link anyway.
     */
    suspend fun start(preferredPort: Int = Wire.DEFAULT_PORT): Boolean = withContext(Dispatchers.IO) {
        // Binding a socket and tearing down an engine both block; this is called from the
        // main thread, where a busy port would otherwise stall the UI.
        stop()
        for (candidate in intArrayOf(preferredPort, 0)) {
            val started = runCatching {
                embeddedServer(CIO, port = candidate, host = BIND_ADDRESS) {
                    install(WebSockets) {
                        // A share_chunk is 128 KiB base64-encoded inside JSON, so frames
                        // of roughly 176 KB are routine. The stock limit would sever a
                        // file transfer mid-stream.
                        maxFrameSize = MAX_FRAME_BYTES
                    }
                    routing {
                        // Any path: the desktop client dials the bare origin.
                        webSocket("/{...}") { serve(this) }
                    }
                }.also { it.start(wait = false) }
            }.getOrNull() ?: continue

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
     * Tear the relay down.
     *
     * The maps are cleared under [lock] like every other mutation — clearing them from the
     * caller's thread while a Ktor handler is mid-fan-out is a data race on a plain
     * `mutableMapOf`, and the crash would land in an unrelated coroutine.
     */
    fun stop() {
        val running = engine ?: return
        engine = null
        boundPort = 0
        scope.launch {
            lock.withLock {
                peers.clear()
                sessions.clear()
            }
            withContext(Dispatchers.IO) { runCatching { running.stop(0, 500) } }
        }
    }

    // ------------------------------------------------------------------ connection

    private suspend fun serve(socket: io.ktor.server.websocket.DefaultWebSocketServerSession) {
        val peer = Peer(ids.incrementAndGet(), socket)
        lock.withLock { peers[peer.id] = peer }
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
            onDisconnect(peer)
        }
    }

    private suspend fun onText(peer: Peer, text: String) {
        val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        // A non-string `type` must be treated as absent rather than trusted. Upstream this
        // throws out of the event loop, which is a remote crash; here it is just ignored.
        val type = obj.str("type") ?: return

        // Answered before any join check, so a client can measure RTT before joining.
        // Note it carries no `code`, and the reply echoes every other field verbatim.
        if (type == Wire.Type.PING) {
            val pong = JsonObject(obj.toMutableMap().apply { put("type", JsonPrimitive(Wire.Type.PONG)) })
            peer.socket.trySendText(pong.toString())
            return
        }

        if (type == Wire.Type.JOIN) {
            onJoin(peer, obj)
            return
        }

        lock.withLock { relay(peer, type, obj) }
    }

    private suspend fun onJoin(peer: Peer, obj: JsonObject) {
        // Trim only. Codes are compared byte-for-byte and a session may be addressed by an
        // arbitrary alias, so case must survive.
        val code = (obj.str("code") ?: "").trim()
        val role = (obj.str("role") ?: "").trim().lowercase()
        val name = Wire.truncateName(obj.str("name") ?: "")

        if (code.isEmpty() || (role != Wire.ROLE_HOST && role != Wire.ROLE_GUEST)) return

        lock.withLock {
            val room = sessions.getOrPut(code) { Room().apply { codes += code } }

            if (role == Wire.ROLE_HOST) {
                val previous = room.host
                room.host = peer
                // Last writer wins, and the displaced host is closed. Its own close event
                // must not clear the slot — by then it no longer owns it.
                if (previous != null && previous.id != peer.id) previous.socket.tryClose()
            } else {
                if (room.guests.none { it.id == peer.id }) room.guests += peer
            }

            peer.code = code
            peer.role = role
            peer.name = name

            sendPeerUpdate(room)
        }
    }

    private suspend fun onDisconnect(peer: Peer) {
        lock.withLock {
            peers.remove(peer.id)
            if (peer.code.isEmpty()) return@withLock

            val room = sessions[peer.code] ?: return@withLock
            if (room.host?.id == peer.id) room.host = null
            room.guests.removeAll { it.id == peer.id }

            if (room.host == null && room.guests.isEmpty()) {
                // Drop every alias that addressed this room, not just the one used here.
                room.codes.forEach { sessions.remove(it) }
                return@withLock
            }
            // The only signal of a departure is the roster shrinking; there is no leave
            // message and the update does not say who left.
            sendPeerUpdate(room)
        }
    }

    // ---------------------------------------------------------------------- routing

    private suspend fun relay(sender: Peer, type: String, obj: JsonObject) {
        if (sender.code.isEmpty()) return
        val room = sessions[sender.code] ?: return

        // Authorisation follows the *declared* role, matching the reference, while fan-out
        // follows the host slot. They differ only in the pathological case of one socket
        // re-joining under a different role, and the reference resolves it this way.
        val declaredHost = sender.role == Wire.ROLE_HOST
        val isHost = room.host?.id == sender.id
        val targets: List<Peer> = when (type) {
            // Guests only, and it goes to the host alone.
            Wire.Type.INTENT ->
                if (declaredHost) return else listOfNotNull(room.host)

            // Host only, to every guest.
            Wire.Type.FILE, Wire.Type.OPEN_URL ->
                if (!declaredHost) return else room.guests.toList()

            // Unrestricted either way. `state` is deliberately not host-only: the C++
            // applies that check to `file` and `open_url` only.
            Wire.Type.STATE, Wire.Type.CHAT, Wire.Type.REACTION, Wire.Type.BUFFERING,
            Wire.Type.SHARE_META, Wire.Type.SHARE_CHUNK, Wire.Type.SHARE_DONE ->
                fanOut(room, sender, isHost)

            // Strictly point to point, and silently dropped with a second guest present.
            Wire.Type.RELAY_VOICE_START, Wire.Type.RELAY_VOICE_STOP, Wire.Type.RELAY_VOICE_FRAME -> {
                if (room.guests.size > 1) return
                if (isHost) listOfNotNull(room.guests.firstOrNull()) else listOfNotNull(room.host)
            }

            else -> return
        }

        if (targets.isEmpty()) return
        // The server is the authority on `code`; whatever the client put there is replaced.
        val payload = JsonObject(
            obj.toMutableMap().apply { put("code", JsonPrimitive(sender.code)) }
        ).toString()
        targets.forEach { it.socket.trySendText(payload) }
    }

    /** Host to all guests; guest to the host plus every other guest, never back to itself. */
    private fun fanOut(room: Room, sender: Peer, isHost: Boolean): List<Peer> =
        if (isHost) room.guests.toList()
        else listOfNotNull(room.host) + room.guests.filter { it.id != sender.id }

    private suspend fun sendPeerUpdate(room: Room) {
        val names = room.guests.map { it.name }
        val hostName = room.host?.name ?: ""

        // Two payloads: the host's copy hardcodes `host: true`, so a host can never learn
        // from the roster that it lost the slot. Reproduced rather than corrected, because
        // the desktop guest depends on the guest copy's meaning.
        room.host?.let { host ->
            host.socket.trySendText(peerUpdate(true, names, hostName))
        }
        if (room.guests.isNotEmpty()) {
            val forGuests = peerUpdate(room.host != null, names, hostName)
            room.guests.forEach { it.socket.trySendText(forGuests) }
        }
    }

    private fun peerUpdate(host: Boolean, names: List<String>, hostName: String): String =
        buildJsonObject {
            put("type", Wire.Type.PEER_UPDATE)
            put("host", host)
            put("guests", names.size)
            put("names", buildJsonArray { names.forEach { add(it) } })
            put("hostName", hostName)
        }.toString()

    // ---------------------------------------------------------------------- helpers

    /** Null unless the field is present *and* a string — a wrong type is not a value. */
    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    // The socket is bound to a local before launching: inside the builder `this` is the
    // CoroutineScope, so the extension receiver would otherwise be shadowed.
    private fun io.ktor.server.websocket.DefaultWebSocketServerSession.trySendText(text: String) {
        val socket = this
        // Fire-and-forget on IO: one unreachable peer must not stall the fan-out to the
        // others, and a socket write must never run on the main thread.
        scope.launch(Dispatchers.IO) { runCatching { socket.send(Frame.Text(text)) } }
    }

    private fun io.ktor.server.websocket.DefaultWebSocketServerSession.tryClose() {
        val socket = this
        scope.launch(Dispatchers.IO) {
            runCatching { socket.close(CloseReason(CloseReason.Codes.NORMAL, "replaced")) }
        }
    }

    companion object {
        const val BIND_ADDRESS = "0.0.0.0"
        private const val MAX_FRAME_BYTES = 4L * 1024 * 1024

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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
