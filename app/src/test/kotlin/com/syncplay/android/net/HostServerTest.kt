package com.syncplay.android.net

import com.syncplay.android.net.TestPeer.Companion.text
import com.syncplay.android.net.TestPeer.Companion.type
import com.syncplay.core.sync.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** The relay over real sockets on this machine. */
class HostServerTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(40)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_000_000L
    private val server = HostServer(scope, Clock { now }, bindAddress = "127.0.0.1")
    private lateinit var room: HostServer.HostedRoom

    private fun start() = runBlocking {
        assertTrue(server.start(preferredPort = 0))
        room = server.createRoom()
    }

    private fun peer() = TestPeer(server.boundPort)
    private fun host() = peer().apply { join(room.code, "host", "Host", room.hostKey); expect("peer_update") }
    private fun guest(name: String = "G") = peer().apply { join(room.code, name = name); expect("peer_update") }

    @After
    fun tearDown() {
        server.stop()
        scope.cancel()
    }

    // ---------------------------------------------------------------------- joining

    @Test
    fun `an unknown code is refused and no room appears`() {
        start()
        val a = peer().apply { join("WRNG22") }
        assertEquals("unknown_code", a.expect("join_error").text("reason"))
        // Trying again must not find a room the first attempt left behind.
        val b = peer().apply { join("WRNG22") }
        assertEquals("unknown_code", b.expect("join_error").text("reason"))
    }

    @Test
    fun `only the host key gets in as host, and the host is not disturbed`() {
        start()
        val host = host()
        val evil = peer()
        evil.join(room.code, "host", "Evil")
        assertEquals("not_host", evil.expect("join_error").text("reason"))
        evil.join(room.code, "host", "Evil", hostKey = "0".repeat(32))
        assertEquals("not_host", evil.expect("join_error").text("reason"))

        assertEquals("Host", guest().run { drain(); host.drain().last { it.type == "peer_update" } }.text("hostName"))
        assertEquals(1L, host.closed.count)
    }

    @Test
    fun `the host key is 32 hex characters, new each time, and never sent to anyone`() {
        start()
        assertTrue(room.hostKey.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals(room.hostKey, server.createRoom().hostKey)
        assertFalse(room.toString().contains(room.hostKey))
        val host = host()
        val guest = guest()
        host.send("type" to "chat", "text" to "hi")
        assertFalse((host.drain() + guest.drain()).toString().contains(room.hostKey))
    }

    @Test
    fun `a desktop 2 guest says hello and pings before joining`() {
        start()
        host()
        val guest = peer()
        guest.send("type" to "hello", "v" to 2, "sid" to "AAAAAAAAAAAAAAAAAAAAAA==", "pub" to "AAAA")
        guest.send("type" to "ping", "t" to 1234.5)
        val first = guest.received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("pong", first.type)
        assertEquals("1234.5", first.text("t"))
        guest.send(
            "type" to "join", "code" to room.code, "role" to "guest", "name" to "Two",
            "pid" to "0123456789abcdef", "caps" to "v2",
        )
        assertEquals("1", guest.expect("peer_update").text("guests"))
        assertEquals(1L, guest.closed.count)
    }

    @Test
    fun `codes ignore letter case and surrounding space`() {
        start()
        peer().apply { join(" ${room.code.lowercase()} ") }.expect("peer_update")
    }

    @Test
    fun `the eleventh guess is blocked even when right, then allowed after five minutes`() {
        start()
        host()
        val inside = guest("Inside")
        val guesser = peer()
        repeat(10) {
            guesser.join("BAD$it")
            assertEquals("unknown_code", guesser.expect("join_error").text("reason"))
        }
        val again = peer()
        again.join(room.code)
        assertEquals("too_many_attempts", again.expect("join_error").text("reason"))

        // Same address, but neither of these is guessing.
        inside.join(room.code, name = "Renamed")
        assertTrue(inside.expect("peer_update").toString().contains("Renamed"))
        host()

        now += HostServer.WRONG_CODE_WINDOW_MS + 1
        again.join(room.code)
        again.expect("peer_update")
    }

    @Test
    fun `the host can come back to an empty room`() {
        start()
        host().close()
        // A guest arriving in between finds the room, and it says nobody is hosting.
        val guest = peer().apply { join(room.code) }
        while (guest.expect("peer_update").text("host") != "false") Unit
        guest.close()
        host()
    }

    @Test
    fun `a returning host replaces its old connection`() {
        start()
        val old = host()
        val new = host()
        assertTrue(old.closed.await(5, TimeUnit.SECONDS))
        val guest = guest()
        new.send("type" to "state", "seq" to 1)
        guest.expect("state")
    }

    @Test
    fun `joining another room or role leaves the first`() {
        start()
        val host = host()
        val mover = guest("Mover")
        assertEquals("1", host.drain().last().text("guests"))
        val second = server.createRoom()
        mover.join(second.code)
        assertEquals("0", host.expect("peer_update").text("guests"))

        // And from guest to host of the same room: no longer counted as a guest.
        mover.join(second.code, "host", "Mover", second.hostKey)
        assertEquals("0", mover.drain().last().text("guests"))
    }

    // ---------------------------------------------------------------------- routing

    @Test
    fun `guests cannot send state, file or open_url`() {
        start()
        val host = host()
        val a = guest("A")
        val b = guest("B")
        for (type in listOf("state", "file", "open_url")) a.send("type" to type, "url" to "x", "seq" to 9)
        a.send("type" to "chat", "text" to "marker")
        assertEquals("marker", b.expect("chat").text("text"))
        assertEquals("marker", host.expect("chat").text("text"))
        // Everything before the marker was already skipped over, so look at it explicitly.
        a.send("type" to "state", "seq" to 10)
        a.drain()
        assertFalse((host.drain() + b.drain()).any { it.type == "state" })
    }

    @Test
    fun `messages to one peer keep their order`() {
        start()
        val host = host()
        val guest = guest()
        repeat(2_000) { host.send("type" to "state", "seq" to it) }
        repeat(2_000) { assertEquals(it.toString(), guest.expect("state").text("seq")) }
    }

    @Test
    fun `broken messages are ignored`() {
        start()
        val guest = guest()
        guest.send("type" to 5)
        guest.send("nothing" to "here")
        guest.send("type" to "join", "code" to 7, "role" to true)
        guest.send("type" to "from_the_future", "x" to 1)
        assertTrue(guest.drain().isEmpty())
    }

    // ------------------------------------------------------------ slow and dead peers

    @Test
    fun `a peer that stops reading holds nobody else up, and shares are paused for it`() {
        start()
        val host = host()
        val sender = guest("Sender")
        StalledGuest(server.boundPort, room.code).use { stalled ->
            while (host.expect("peer_update").text("guests") != "2") Unit

            val chunk = "x".repeat(100_000)
            var sent = 0
            while (sender.received.none { it.type == "share_flow" }) {
                sender.send("type" to "share_chunk", "id" to "f", "index" to sent++, "data" to chunk)
                assertTrue("never asked to wait", sent < 400)
                Thread.sleep(2)
            }
            assertEquals("true", sender.expect("share_flow").text("paused"))

            // The healthy peers still get everything, promptly.
            host.send("type" to "state", "seq" to 1)
            assertEquals("1", sender.expect("state").text("seq"))
            repeat(sent) { assertEquals(it.toString(), host.expect("share_chunk").text("index")) }

            stalled.close()
            assertEquals("false", sender.expect("share_flow", 15_000).text("paused"))
        }
    }

    @Test
    fun `peers that vanish without a goodbye do not break delivery`() {
        start()
        val host = host()
        val survivor = guest("Survivor")
        val dead = List(5) { StalledGuest(server.boundPort, room.code) }
        while (host.expect("peer_update").text("guests") != "6") Unit
        dead.forEach { it.close() }
        repeat(50) { host.send("type" to "state", "seq" to it) }
        repeat(50) { assertEquals(it.toString(), survivor.expect("state").text("seq")) }
        while (host.expect("peer_update").text("guests") != "1") Unit
    }

    // ------------------------------------------------------------------------ ports

    @Test
    fun `a busy port falls back without an uncaught error`() = runBlocking {
        // On a phone, one of these on any thread ends the app.
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            fallsBackFromBusyPort()
            Thread.sleep(300)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    private suspend fun fallsBackFromBusyPort() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { taken ->
            assertTrue(server.start(preferredPort = taken.localPort))
            assertNotEquals(taken.localPort, server.boundPort)
            assertTrue(server.boundPort in HostServer.FALLBACK_PORTS)
            room = server.createRoom()
            host()
        }
        Unit
    }

    @Test
    fun `restarting takes the same port and starts with fresh rooms`() = runBlocking {
        start()
        val port = server.boundPort
        val oldRoom = room
        host()
        repeat(3) {
            server.stop()
            assertFalse(server.isRunning)
            assertTrue(server.start(port))
            assertEquals(port, server.boundPort)
        }
        room = server.createRoom()
        val late = peer().apply { join(oldRoom.code) }
        assertEquals("unknown_code", late.expect("join_error").text("reason"))
        host()
        Unit
    }

    /** Joins, then never reads another byte. A tiny receive buffer makes that felt quickly. */
    private class StalledGuest(port: Int, code: String) : AutoCloseable {
        private val socket = Socket().apply {
            receiveBufferSize = 4096
            connect(java.net.InetSocketAddress("127.0.0.1", port))
        }

        init {
            val out = socket.getOutputStream()
            out.write(
                ("GET / HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(),
            )
            readHeaders(socket.getInputStream())
            val body = """{"type":"join","role":"guest","code":"$code","name":"Stalled"}""".toByteArray()
            // A client frame: text, masked with an all-zero key.
            out.write(byteArrayOf(0x81.toByte(), (0x80 or body.size).toByte(), 0, 0, 0, 0) + body)
            out.flush()
        }

        private fun readHeaders(input: InputStream) {
            var tail = ""
            while (!tail.endsWith("\r\n\r\n")) tail = (tail + input.read().toChar()).takeLast(4)
        }

        override fun close() {
            if (socket.isClosed) return
            socket.setSoLinger(true, 0) // a reset, not a goodbye
            socket.close()
        }
    }
}
