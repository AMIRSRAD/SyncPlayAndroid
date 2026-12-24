package com.syncplay.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HostSyncSessionTest {

    private class FakePlayer(
        var time: Double = 0.0,
        var playing: Boolean = false,
        var rate: Double = 1.0,
    ) : PlayerPort {
        override fun currentTime() = time
        override fun isPlaying() = playing
        override fun speed() = rate
        override fun play() { playing = true }
        override fun pause() { playing = false }
        override fun seek(seconds: Double) { time = seconds }
        override fun setSpeed(speed: Double) { rate = speed }
    }

    private data class SentState(
        val time: Double,
        val playing: Boolean,
        val speed: Double,
        val seq: Long,
        val lat: Double,
    )

    private class FakeTransport : HostTransport {
        val states = mutableListOf<SentState>()
        val files = mutableListOf<Triple<Long, Double, String>>()
        val urls = mutableListOf<String>()
        val repeats = mutableListOf<Boolean>()

        override fun sendState(time: Double, playing: Boolean, speed: Double, seq: Long, lat: Double) {
            states += SentState(time, playing, speed, seq, lat)
        }

        override fun sendFile(size: Long, duration: Double, hash: String) {
            files += Triple(size, duration, hash)
        }

        override fun sendOpenUrl(url: String, repeat: Boolean) {
            urls += url
            repeats += repeat
        }
    }

    private class FakeClock(var millis: Long = 0) : Clock {
        override fun nowMillis() = millis
    }

    private lateinit var player: FakePlayer
    private lateinit var transport: FakeTransport
    private lateinit var clock: FakeClock
    private lateinit var host: HostSyncSession

    private val file = HostFile(size = 1_000L, duration = 120.0, hash = "abc123")

    private fun setup(withAudience: Boolean = true) {
        player = FakePlayer(time = 10.0, playing = true)
        transport = FakeTransport()
        clock = FakeClock()
        host = HostSyncSession(player, transport, clock)
        host.transportReady = true
        host.setLocalFile(file)
        if (withAudience) host.onRosterUpdate(1, latencySeconds = 0.0)
        transport.states.clear()
        transport.files.clear()
        transport.urls.clear()
    }

    // ------------------------------------------------------------------ broadcasting

    @Test
    fun `state carries the live player values and an incrementing seq`() {
        setup()
        player.time = 42.5
        player.rate = 1.5
        host.sendStateNow(latencySeconds = 0.02)

        val sent = transport.states.single()
        assertEquals(42.5, sent.time)
        assertTrue(sent.playing)
        assertEquals(1.5, sent.speed)
        assertEquals(0.02, sent.lat)
        assertTrue(sent.seq > 0)
    }

    @Test
    fun `nothing is broadcast without an audience`() {
        setup(withAudience = false)
        host.sendStateNow(0.0)
        assertTrue(transport.states.isEmpty(), "a host with no guests must stay silent")
    }

    @Test
    fun `suppression aborts before the sequence number is consumed`() {
        setup()
        host.stateBroadcastSuppressed = true
        val before = host.currentSeq
        host.sendStateNow(0.0)
        assertEquals(before, host.currentSeq, "a suppressed interval must not burn a seq")
        assertTrue(transport.states.isEmpty())
    }

    @Test
    fun `the audience guard consumes a sequence number, leaving a gap`() {
        setup()
        host.sendStateNow(0.0)
        val afterSend = host.currentSeq

        // Everyone leaves; the send is dropped but the counter still advances, exactly as
        // upstream. This is why guests must accept any increase rather than expect +1.
        host.onRosterUpdate(0, 0.0)
        host.sendStateNow(0.0)
        assertEquals(afterSend + 1, host.currentSeq)
        assertEquals(1, transport.states.size, "the second send was dropped")
    }

    @Test
    fun `sequence numbers never repeat across many sends`() {
        setup()
        repeat(20) { host.sendStateNow(0.0) }
        val seqs = transport.states.map { it.seq }
        assertEquals(seqs.sorted(), seqs, "seq must be monotonically increasing")
        assertEquals(seqs.toSet().size, seqs.size, "seq must never repeat")
    }

    // ------------------------------------------------------------------------- tick

    @Test
    fun `periodic broadcast waits for the send interval`() {
        setup()
        clock.millis = 0
        host.tick(0.0)
        assertEquals(1, transport.states.size, "first tick sends immediately")

        clock.millis = 1_400
        host.tick(0.0)
        assertEquals(1, transport.states.size, "too soon")

        clock.millis = 1_500
        host.tick(0.0)
        assertEquals(2, transport.states.size, "1500 ms elapsed")
    }

    @Test
    fun `a paused host repeats its state every five seconds`() {
        setup()
        host.tick(0.0)
        player.playing = false
        transport.states.clear()
        for (t in 250L..15_000L step 250L) {
            clock.millis = t
            host.tick(0.0)
        }
        assertEquals(3, transport.states.size)
        assertTrue(transport.states.all { !it.playing && it.time == 10.0 })
        assertEquals(transport.states.map { it.seq }.distinct().sorted(), transport.states.map { it.seq })
    }

    @Test
    fun `a paused host with nothing loaded repeats nothing`() {
        setup()
        player.playing = false
        player.time = 0.0
        clock.millis = 10_000
        // A new source whose duration is not known yet, and no source at all.
        host.setLocalFile(HostFile(size = 1, duration = 0.0, hash = "url:x"))
        transport.states.clear()
        host.tick(0.0)
        host.setLocalFile(null)
        host.tick(0.0)
        assertTrue(transport.states.isEmpty())
    }

    @Test
    fun `a local action sends immediately without resetting the timer`() {
        setup()
        clock.millis = 0
        host.tick(0.0)                    // starts the interval
        clock.millis = 800
        host.notifyLocalAction(0.0)       // immediate, unthrottled
        assertEquals(2, transport.states.size)

        clock.millis = 1_500
        host.tick(0.0)
        assertEquals(3, transport.states.size, "the local action must not have delayed the tick")
    }

    // ------------------------------------------------------------------------ media

    @Test
    fun `file info is announced and re-announced when the duration settles`() {
        setup()
        // Duration is unknown until the player probes the media, so the corrected value
        // has to go out again or guests reject the match on the 0.5s rule.
        host.setLocalFile(HostFile(1_000L, 120.6, "abc123"))
        assertEquals(1, transport.files.size)
        assertEquals(120.6, transport.files.single().second)
    }

    @Test
    fun `an insignificant duration change is not re-announced`() {
        setup()
        host.setLocalFile(HostFile(1_000L, 120.2, "abc123"))
        assertTrue(transport.files.isEmpty(), "0.2s is inside the tolerance")
    }

    @Test
    fun `a file with no size or hash is rejected`() {
        setup()
        host.setLocalFile(HostFile(0L, 10.0, "abc"))
        host.setLocalFile(HostFile(10L, 10.0, ""))
        assertTrue(transport.files.isEmpty())
    }

    @Test
    fun `opening a local file forgets a previously shared url`() {
        setup()
        host.shareOpenUrl("http://example.com/stream.m3u8")
        transport.urls.clear()

        host.setLocalFile(HostFile(2_000L, 90.0, "localhash"))
        // A new guest must not be offered a stream the host has stopped playing.
        host.onRosterUpdate(2, 0.0)
        assertTrue(transport.urls.isEmpty(), "the stale share URL must have been cleared")
    }

    // ----------------------------------------------------------------------- roster

    @Test
    fun `a newly arrived guest is sent file, url and state`() {
        setup(withAudience = false)
        host.shareOpenUrl("http://example.com/s.m3u8")
        transport.urls.clear()

        host.onRosterUpdate(1, 0.0)

        assertEquals(1, transport.files.size, "the new guest needs the file identity")
        assertEquals(1, transport.urls.size, "and the stream it should open")
        assertEquals(1, transport.states.size, "and where playback currently is")
    }

    @Test
    fun `a departing guest does not trigger a resync push`() {
        setup()
        host.onRosterUpdate(2, 0.0)
        transport.files.clear(); transport.states.clear(); transport.urls.clear()

        host.onRosterUpdate(1, 0.0)
        assertEquals(1, transport.files.size, "file is refreshed")
        assertTrue(transport.states.isEmpty(), "but nobody arrived, so no catch-up state")
    }

    @Test
    fun `a reconnect re-announces file and state but not the shared url`() {
        setup()
        host.shareOpenUrl("http://example.com/s.m3u8")
        transport.urls.clear(); transport.files.clear(); transport.states.clear()

        host.onTransportReady(0.0)
        assertEquals(1, transport.files.size)
        assertEquals(1, transport.states.size)
        assertTrue(transport.urls.isEmpty(), "a reconnect must not re-prompt for consent")
    }

    @Test
    fun `only copies sent because somebody joined are marked as repeats`() {
        setup()
        host.shareOpenUrl("http://example.com/s.m3u8")
        host.onRosterUpdate(2, 0.0)
        host.shareOpenUrl("http://example.com/s.m3u8") // the host opening it again is a new choice
        assertEquals(listOf(false, true, false), transport.repeats)
    }

    @Test
    fun `a paused host's seek is broadcast with the new position`() {
        setup()
        player.playing = false
        player.seek(1_234.5)
        host.notifyLocalAction(0.0)
        assertEquals(1_234.5, transport.states.single().time)
        assertTrue(!transport.states.single().playing)

        // The same when a guest asked for it.
        host.onIntent("seek", 99.0, 0.0)
        assertEquals(99.0, transport.states.last().time)
    }

    @Test
    fun `reloading the same media does not announce an unknown duration`() {
        setup()
        host.setLocalFile(HostFile(1_000L, 0.0, "abc123"))
        assertTrue(transport.files.isEmpty())
        // But different media is announced at once, known duration or not.
        host.setLocalFile(HostFile(2_000L, 0.0, "other"))
        assertEquals(1, transport.files.size)
    }

    // ---------------------------------------------------------------------- intents

    @Test
    fun `guest requests are limited to what a player can do`() {
        setup()
        host.onIntent("speed", 100.0, 0.0)
        assertEquals(4.0, player.rate)
        host.onIntent("speed", -1.0, 0.0)
        assertEquals(0.25, player.rate)
        host.onIntent("seek", -5.0, 0.0)
        assertEquals(0.0, player.time)
        player.time = 3.0
        host.onIntent("seek_delta", -10.0, 0.0)
        assertEquals(0.0, player.time)
    }

    @Test
    fun `guest requests that are not numbers are ignored`() {
        setup()
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            for (action in listOf("seek", "seek_delta", "speed")) host.onIntent(action, bad, 0.0)
        }
        assertEquals(10.0, player.time)
        assertEquals(1.0, player.rate)
        assertTrue(transport.states.isEmpty())
    }

    @Test
    fun `guest intents drive the host player and rebroadcast`() {
        setup()
        host.onIntent("pause", 0.0, 0.0)
        assertTrue(!player.playing)
        assertEquals(1, transport.states.size, "the authoritative result is rebroadcast")

        host.onIntent("seek", 55.0, 0.0)
        assertEquals(55.0, player.time)

        host.onIntent("speed", 1.25, 0.0)
        assertEquals(1.25, player.rate)
    }

    @Test
    fun `seek_delta is relative to the host playhead`() {
        setup()
        player.time = 100.0
        // The requesting guest may be drifting; its own position is not authoritative.
        host.onIntent("seek_delta", -10.0, 0.0)
        assertEquals(90.0, player.time)
    }

    @Test
    fun `intent action matching tolerates case and padding`() {
        setup()
        host.onIntent("  PAUSE  ", 0.0, 0.0)
        assertTrue(!player.playing)
    }

    @Test
    fun `an unknown intent changes nothing and broadcasts nothing`() {
        setup()
        val wasPlaying = player.playing
        host.onIntent("self_destruct", 1.0, 0.0)
        assertEquals(wasPlaying, player.playing)
        assertTrue(transport.states.isEmpty())
    }

    @Test
    fun `intents are ignored when guest control is off`() {
        setup()
        host.allowGuestControl = false
        host.onIntent("pause", 0.0, 0.0)
        assertTrue(player.playing, "the host keeps sole control")
        assertTrue(transport.states.isEmpty())
    }

    @Test
    fun `intents are ignored before the host has media`() {
        player = FakePlayer(time = 0.0, playing = true)
        transport = FakeTransport()
        host = HostSyncSession(player, transport, FakeClock())
        host.transportReady = true
        host.onRosterUpdate(1, 0.0)

        host.onIntent("pause", 0.0, 0.0)
        assertTrue(player.playing, "nothing to control yet")
    }

    @Test
    fun `reset clears the session bookkeeping`() {
        setup()
        host.sendStateNow(0.0)
        host.reset()
        assertEquals(0L, host.currentSeq)
        assertEquals(0, host.guestCount)
    }
}
