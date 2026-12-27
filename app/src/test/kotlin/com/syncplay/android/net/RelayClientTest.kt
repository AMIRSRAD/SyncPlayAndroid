package com.syncplay.android.net

import com.syncplay.android.net.TestPeer.Companion.text
import com.syncplay.android.net.TestPeer.Companion.type
import com.syncplay.core.protocol.Incoming
import com.syncplay.core.protocol.MessageCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The client against the real relay, on one thread as in the app. */
class RelayClientTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(40)

    private val now = AtomicLong(1_000_000)
    private val executor = Executors.newSingleThreadExecutor()
    private val main = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val server = HostServer(scope, { now.get() }, bindAddress = "127.0.0.1")
    private val client = RelayClient(scope, joinTimeoutMs = 1_500, blockedRetryMs = 300)
    private val events = LinkedBlockingQueue<RelayEvent>()

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(main) { block() } }

    private fun startServer(port: Int = 0): HostServer.HostedRoom = runBlocking {
        assertTrue(server.start(port))
        server.createRoom()
    }

    private fun connect(code: String, port: Int = server.boundPort) = onMain {
        client.listener = { events += it }
        client.connect("ws://127.0.0.1:$port", code, "Me")
    }

    private fun next(timeoutMs: Long = 6_000): RelayEvent? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

    private inline fun <reified T : RelayEvent> expect(timeoutMs: Long = 6_000): T {
        val seen = mutableListOf<RelayEvent>()
        while (true) {
            val event = next(timeoutMs) ?: throw AssertionError("no ${T::class.simpleName}; got $seen")
            if (event is T) return event
            seen += event
        }
    }

    @After
    fun tearDown() {
        onMain { client.disconnect(notify = false) }
        server.stop()
        scope.cancel()
        executor.shutdown()
    }

    @Test
    fun `a wrong code ends it with an explanation, without ever claiming to be connected`() {
        startServer()
        connect("WRNG22")
        assertEquals(
            RelayEvent.Ended("No session with that code. Check the code with the host."), next(),
        )
        assertNull("nothing may be retried", next(1_500))
    }

    @Test
    fun `too many wrong codes says so`() {
        val room = startServer()
        repeat(10) { TestPeer(server.boundPort).apply { join("BAD$it"); expect("join_error") } }
        connect(room.code)
        assertEquals(RelayEvent.Ended("Too many wrong codes. Try again in 5 minutes."), next())
    }

    @Test
    fun `connected means the server accepted us, and comes before the roster`() {
        val room = startServer()
        connect(room.code)
        assertEquals(RelayEvent.Connected, next())
        val roster = next() as RelayEvent.Received
        assertEquals(listOf("Me"), (roster.message as Incoming.PeerUpdate).names)
    }

    @Test
    fun `nobody listening ends it with an explanation`() {
        val free = ServerSocket(0).use { it.localPort }
        connect("ABCDEF", free)
        assertEquals(UNREACHABLE, next())
        assertNull(next(1_500))
    }

    @Test
    fun `a server that accepts the connection and then says nothing also ends it`() {
        ServerSocket(0).use { silent ->
            connect("ABCDEF", silent.localPort)
            assertEquals(UNREACHABLE, next())
        }
    }

    @Test
    fun `somebody who was inside is reconnected, and told if the session was replaced`() {
        val room = startServer()
        val port = server.boundPort
        connect(room.code)
        expect<RelayEvent.Connected>()

        server.stop()
        assertEquals(RelayEvent.Disconnected(willRetry = true), expect<RelayEvent.Disconnected>())

        startServer(port) // a new session, so a new code
        assertEquals(
            "This code no longer works. Ask the host for the new code or link.",
            expect<RelayEvent.Ended>(15_000).message,
        )
    }

    @Test
    fun `somebody who was inside waits out a block caused by others`() {
        FakeRelay().use { relay ->
            relay.replies += listOf(FakeRelay.WELCOME, FakeRelay.BLOCKED, FakeRelay.BLOCKED, FakeRelay.WELCOME)
            connect("ABC234", relay.port)
            expect<RelayEvent.Connected>()
            relay.dropAll()
            repeat(3) { assertEquals(RelayEvent.Disconnected(willRetry = true), expect<RelayEvent.Disconnected>()) }
            expect<RelayEvent.Connected>()
        }
    }

    @Test
    fun `a host that closes the session ends it at once`() {
        FakeRelay().use { relay ->
            relay.replies += FakeRelay.WELCOME
            connect("ABC234", relay.port)
            expect<RelayEvent.Connected>()
            relay.sayAndClose("""{"type":"join_error","reason":"closed"}""")
            assertEquals(RelayEvent.Received::class, next()!!::class) // the roster
            assertEquals(RelayEvent.Ended("The host closed the session."), next())
            assertNull("nothing may be retried", next(1_500))
        }
    }

    @Test
    fun `chat written while away is delivered, reactions are not`() {
        val room = startServer()
        val other = TestPeer(server.boundPort).apply { join(room.code, name = "Other") }
        other.expect("peer_update")
        connect(room.code)
        onMain {
            // Not in yet: the join has not even been sent.
            client.sendEphemeral(MessageCodec.reaction(room.code, "x"))
            client.send(MessageCodec.chat(room.code, "hello", "Me", "1"))
        }
        assertEquals("hello", other.expect("chat").text("text"))
        onMain { client.sendEphemeral(MessageCodec.reaction(room.code, "y")) }
        assertEquals("y", other.expect("reaction").text("emoji"))
        assertTrue(other.drain().none { it.type == "reaction" })
    }

    private companion object {
        val UNREACHABLE =
            RelayEvent.Ended("Could not reach the host. Check the address, or ask for a new link.")
    }
}
