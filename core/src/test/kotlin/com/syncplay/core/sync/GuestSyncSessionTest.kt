package com.syncplay.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GuestSyncSessionTest {

    private lateinit var player: FakePlayer
    private lateinit var clock: TestClock
    private lateinit var rtt: RttTracker
    private lateinit var session: GuestSyncSession

    private fun setup(localTime: Double = 0.0, playing: Boolean = true) {
        player = FakePlayer(time = localTime, playing = playing)
        clock = TestClock(1_000_000L)
        rtt = RttTracker()
        session = GuestSyncSession(SyncEngine(player), rtt, clock).apply {
            sessionActive = true
            transportConnected = true
        }
    }

    // ------------------------------------------------------------------ ordering

    @Test
    fun `applies the first state`() {
        setup(localTime = 0.0)
        session.onRelayState(time = 30.0, playing = true, speed = 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(30.0, player.lastSeek)
        assertEquals(1L, session.lastRemoteSeq)
    }

    @Test
    fun `drops an out-of-order sequence`() {
        setup(localTime = 0.0)
        session.onRelayState(30.0, true, 1.0, seq = 5, hostLatency = 0.0)
        player.clear()
        session.onRelayState(90.0, true, 1.0, seq = 3, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty(), "stale frame must be ignored entirely")
        assertEquals(5L, session.lastRemoteSeq)
    }

    @Test
    fun `drops a duplicate sequence`() {
        setup(localTime = 0.0)
        session.onRelayState(30.0, true, 1.0, seq = 5, hostLatency = 0.0)
        player.clear()
        session.onRelayState(30.0, true, 1.0, seq = 5, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun `a restarted host is followed even though our connection never dropped`() {
        setup(localTime = 0.0)
        session.onHostPresence(true)
        session.onRelayState(300.0, true, 1.0, seq = 200, hostLatency = 0.0)

        session.onHostPresence(false)
        session.onHostPresence(true)
        session.onRelayState(3_000.0, true, 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(3_000.0, player.lastSeek)
    }

    @Test
    fun `roster changes with the host still there do not reset ordering`() {
        setup(localTime = 0.0)
        session.onHostPresence(true)
        session.onRelayState(300.0, true, 1.0, seq = 200, hostLatency = 0.0)
        session.onHostPresence(true)
        session.onRelayState(10.0, true, 1.0, seq = 3, hostLatency = 0.0)
        assertEquals(300.0, player.lastSeek)
    }

    @Test
    fun `state that is not a number is ignored`() {
        setup(localTime = 5.0)
        session.onRelayState(Double.NaN, true, 1.0, seq = 1, hostLatency = 0.0)
        session.onRelayState(10.0, true, Double.POSITIVE_INFINITY, seq = 2, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty())
    }

    // ----------------------------------------------------------- stall recovery
    //
    // Recovery catches up unconditionally, matching SyncSession::setLocalBuffering in the
    // reference — no drift threshold, no cooldown. Whether a stall was real is settled
    // before this point: on the desktop by mpv's `paused-for-cache`, on Android by
    // ExoPlayerEngine, which tells a starved cache apart from an ordinary seek refill.
    //
    // That boundary matters. Adding a threshold here instead would diverge from the
    // desktop behaviour that already works PC-to-PC.

    @Test
    fun `recovering from a stall catches up to where the host is now`() {
        setup(localTime = 100.0)
        session.onRelayState(100.0, playing = true, speed = 1.0, seq = 1, hostLatency = 0.0)
        session.setLocalBuffering(true)
        clock.advance(10_000)
        player.clear()

        session.setLocalBuffering(false)

        assertEquals(1, player.seeks.size, "recovery always catches up")
        assertTrue(player.seeks.first() > 109.0, "catch-up extrapolates across the stall")
    }

    @Test
    fun `recovery catches up even after a brief stall`() {
        // Deliberately unconditional, mirroring the reference: a short stall still ends
        // with one clean seek rather than being left to the soft correction.
        setup(localTime = 100.0)
        session.onRelayState(100.0, playing = true, speed = 1.0, seq = 1, hostLatency = 0.0)
        session.setLocalBuffering(true)
        clock.advance(300)
        player.clear()

        session.setLocalBuffering(false)

        assertEquals(1, player.seeks.size)
    }

    // ------------------------------------------------------ latency compensation

    @Test
    fun `adds host latency and own half-rtt while playing`() {
        setup(localTime = 0.0)
        rtt.onPong(sentMillis = 1_000_000.0, nowMillis = 1_000_200L) // 200ms rtt -> 100ms one-way
        // host one-way 0.15 + our 0.10 = 0.25s of transit
        session.onRelayState(time = 30.0, playing = true, speed = 1.0, seq = 1, hostLatency = 0.15)
        assertEquals(30.25, player.lastSeek!!, 1e-9)
    }

    @Test
    fun `does not compensate while the host is paused`() {
        setup(localTime = 0.0, playing = false)
        rtt.onPong(1_000_000.0, 1_000_400L)
        session.onRelayState(time = 30.0, playing = false, speed = 1.0, seq = 1, hostLatency = 0.5)
        assertEquals(30.0, player.lastSeek!!, 1e-9, "a paused playhead has not advanced")
    }

    @Test
    fun `clamps a wild latency estimate`() {
        setup(localTime = 0.0)
        // A 10s claimed latency must not inject a 10s jump.
        session.onRelayState(time = 30.0, playing = true, speed = 1.0, seq = 1, hostLatency = 10.0)
        assertEquals(31.0, player.lastSeek!!, 1e-9, "transit clamps to 1.0s")
    }

    @Test
    fun `scales the transit estimate by playback speed`() {
        setup(localTime = 0.0)
        // The clamp lands on transit BEFORE the speed multiply, so at 2x the added
        // offset is 2.0s, not 1.0s. This mirrors the C++ exactly.
        session.onRelayState(time = 30.0, playing = true, speed = 2.0, seq = 1, hostLatency = 10.0)
        assertEquals(32.0, player.lastSeek!!, 1e-9)
    }

    @Test
    fun `treats a non-positive speed as 1x for compensation`() {
        setup(localTime = 0.0)
        session.onRelayState(time = 30.0, playing = true, speed = 0.0, seq = 1, hostLatency = 0.5)
        assertEquals(30.5, player.lastSeek!!, 1e-9)
    }

    // -------------------------------------------------------------- snap window

    @Test
    fun `armed window hard-applies a small drift then disarms`() {
        setup(localTime = 10.0)
        session.armImmediateSeek()
        session.onRelayState(10.2, true, 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(10.2, player.lastSeek!!, 1e-9)

        // Second frame with a small drift must now be nudged, not seeked.
        player.clear()
        player.time = 10.2
        session.onRelayState(10.35, true, 1.0, seq = 2, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty(), "snap window is one-shot")
    }

    @Test
    fun `snap window expires after 1500ms`() {
        setup(localTime = 10.0)
        session.armImmediateSeek()
        clock.advance(GuestSyncSession.IMMEDIATE_SEEK_WINDOW_MS + 1)
        session.onRelayState(10.2, true, 1.0, seq = 1, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty(), "expired window must fall through to nudging")
    }

    // ---------------------------------------------------------------- buffering

    @Test
    fun `buffering guest records state but does not act on it`() {
        setup(localTime = 10.0)
        session.setLocalBuffering(true)
        player.clear()
        session.onRelayState(120.0, true, 1.0, seq = 1, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty(), "seeking a starved buffer causes a rebuffer loop")
        assertEquals(1L, session.lastRemoteSeq, "but the state must still be recorded")
    }

    @Test
    fun `recovery performs one catch-up seek extrapolated forward`() {
        setup(localTime = 10.0)
        session.setLocalBuffering(true)
        session.onRelayState(100.0, true, 1.0, seq = 1, hostLatency = 0.0)
        player.clear()

        clock.advance(4_000) // stalled 4s while the host kept playing
        session.setLocalBuffering(false)

        assertEquals(1, player.seeks.size, "exactly one catch-up seek")
        assertEquals(104.0, player.lastSeek!!, 1e-9, "100 + 4s of host playback")
    }

    @Test
    fun `recovery does not extrapolate a paused host`() {
        setup(localTime = 10.0, playing = false)
        session.setLocalBuffering(true)
        session.onRelayState(100.0, playing = false, speed = 1.0, seq = 1, hostLatency = 0.0)
        player.clear()
        clock.advance(4_000)
        session.setLocalBuffering(false)
        assertEquals(100.0, player.lastSeek!!, 1e-9)
    }

    @Test
    fun `extrapolation is capped for very long stalls`() {
        setup(localTime = 10.0)
        session.setLocalBuffering(true)
        session.onRelayState(100.0, true, 1.0, seq = 1, hostLatency = 0.0)
        clock.advance(600_000) // 10 minutes
        session.setLocalBuffering(false)
        assertEquals(
            100.0 + GuestSyncSession.MAX_EXTRAPOLATION_SECONDS,
            player.lastSeek!!,
            1e-9,
        )
    }

    @Test
    fun `buffering transitions fire exactly once each`() {
        setup()
        val events = mutableListOf<Boolean>()
        session.onLocalBufferingChange = { events += it }
        session.setLocalBuffering(true)
        session.setLocalBuffering(true)
        session.setLocalBuffering(false)
        session.setLocalBuffering(false)
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun `resync is a no-op before any state arrives`() {
        setup()
        assertFalse(session.resyncToLastKnownState())
        assertTrue(player.seeks.isEmpty())
    }

    // ------------------------------------------------------------------- reset

    @Test
    fun `reset allows a reconnected host to restart its sequence`() {
        setup(localTime = 0.0)
        session.onRelayState(30.0, true, 1.0, seq = 99, hostLatency = 0.0)
        session.reset()
        player.clear()
        // A fresh host process starts at seq 1; without reset this would be dropped
        // forever and the guest would silently stop syncing.
        session.onRelayState(50.0, true, 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(50.0, player.lastSeek)
    }

    // -------------------------------------------------------------- confidence

    @Test
    fun `confidence reports idle when no session`() {
        setup()
        session.sessionActive = false
        assertEquals(SyncConfidence.IDLE, session.confidence(0.0))
    }

    @Test
    fun `confidence waits for peer when transport is down`() {
        setup()
        session.transportConnected = false
        assertEquals(SyncConfidence.WAITING_FOR_PEER, session.confidence(0.0))
    }

    @Test
    fun `confidence waits for sync before the first state`() {
        setup()
        assertEquals(SyncConfidence.WAITING_FOR_SYNC, session.confidence(0.0))
    }

    @Test
    fun `confidence reports peer paused`() {
        setup(playing = false)
        session.onRelayState(30.0, playing = false, speed = 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(SyncConfidence.PEER_PAUSED, session.confidence(30.0))
    }

    @Test
    fun `confidence grades drift`() {
        setup(localTime = 30.0)
        session.onRelayState(30.0, true, 1.0, seq = 1, hostLatency = 0.0)
        assertEquals(SyncConfidence.SYNCED, session.confidence(30.0))
        assertEquals(SyncConfidence.DRIFTING, session.confidence(30.5))
        assertEquals(SyncConfidence.RESYNCING, session.confidence(32.0))
    }

    @Test
    fun `drift estimate advances with the host playhead`() {
        setup(localTime = 30.0)
        session.onRelayState(30.0, true, 1.0, seq = 1, hostLatency = 0.0)
        clock.advance(2_000)
        // Host has moved on 2s; a local player stuck at 30.0 is 2s behind.
        assertEquals(-2.0, session.syncDriftSeconds(30.0), 1e-9)
    }

    @Test
    fun `remote state change fires on play pause transitions`() {
        setup()
        val changes = mutableListOf<Pair<Boolean, Double>>()
        session.onRemoteStateChange = { playing, speed -> changes += playing to speed }
        session.onRelayState(10.0, true, 1.0, seq = 1, hostLatency = 0.0)  // first: latches
        session.onRelayState(11.0, true, 1.0, seq = 2, hostLatency = 0.0)  // no change
        session.onRelayState(12.0, false, 1.0, seq = 3, hostLatency = 0.0) // pause
        session.onRelayState(12.0, false, 1.5, seq = 4, hostLatency = 0.0) // speed change
        assertEquals(listOf(false to 1.0, false to 1.5), changes)
    }

    @Test
    fun `the first state frame latches silently`() {
        // The host has not changed anything by telling us where it is, so announcing it
        // would post a spurious play/pause notice on every single join. The C++ reference
        // latches the first value without dispatching.
        setup()
        val changes = mutableListOf<Pair<Boolean, Double>>()
        session.onRemoteStateChange = { playing, speed -> changes += playing to speed }
        session.onRelayState(10.0, playing = true, speed = 1.0, seq = 1, hostLatency = 0.0)
        assertTrue(changes.isEmpty(), "first frame must not announce a change")
    }

    @Test
    fun `speed noise below the epsilon does not fire a change`() {
        setup()
        val changes = mutableListOf<Pair<Boolean, Double>>()
        session.onRelayState(10.0, true, 1.0, seq = 1, hostLatency = 0.0)
        session.onRemoteStateChange = { playing, speed -> changes += playing to speed }
        // Float noise on the wire must not be reported as the host changing speed.
        session.onRelayState(11.0, true, 1.0000001, seq = 2, hostLatency = 0.0)
        assertTrue(changes.isEmpty(), "sub-epsilon speed drift is not a change")
        session.onRelayState(12.0, true, 1.5, seq = 3, hostLatency = 0.0)
        assertEquals(listOf(true to 1.5), changes)
    }

    // ------------------------------------------------------------ paused repeats

    @Test
    fun `a repeated pause does not seek again when the first seek landed off target`() {
        setup(playing = false)
        session.onRelayState(100.0, false, 1.0, seq = 1, hostLatency = 0.0)
        player.time = 100.4
        player.clear()
        for (seq in 2L..5L) session.onRelayState(100.0, false, 1.0, seq, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty())
        assertEquals(5L, session.lastRemoteSeq, "still recorded")
    }

    @Test
    fun `a repeat stops a guest that missed the pause`() {
        setup(playing = false)
        session.onRelayState(100.0, false, 1.0, seq = 1, hostLatency = 0.0)
        player.playing = true
        player.time = 100.5
        session.onRelayState(100.0, false, 1.0, seq = 2, hostLatency = 0.0)
        assertFalse(player.playing)
        assertEquals(100.0, player.time)
    }

    @Test
    fun `a repeat still corrects a guest that is far off`() {
        setup(playing = false)
        session.onRelayState(100.0, false, 1.0, seq = 1, hostLatency = 0.0)
        player.time = 0.0 // it opened its own copy of the file
        session.onRelayState(100.0, false, 1.0, seq = 2, hostLatency = 0.0)
        assertEquals(100.0, player.time)
    }

    @Test
    fun `a small seek by the paused host is not mistaken for a repeat`() {
        setup(playing = false)
        session.onRelayState(100.0, false, 1.0, seq = 1, hostLatency = 0.0)
        session.onRelayState(100.5, false, 1.0, seq = 2, hostLatency = 0.0)
        assertEquals(100.5, player.time)
    }

    @Test
    fun `repeats while buffering are recorded and settle in one seek`() {
        setup(localTime = 90.0)
        session.onRelayState(90.0, true, 1.0, seq = 1, hostLatency = 0.0)
        session.setLocalBuffering(true)
        player.clear()
        for (seq in 2L..4L) session.onRelayState(100.0, false, 1.0, seq, hostLatency = 0.0)
        assertTrue(player.seeks.isEmpty())
        session.setLocalBuffering(false)
        assertEquals(listOf(100.0), player.seeks)
        player.time = 100.3
        session.onRelayState(100.0, false, 1.0, seq = 5, hostLatency = 0.0)
        assertEquals(listOf(100.0), player.seeks, "the catch-up counts as applied")
    }

    @Test
    fun `repeats announce nothing`() {
        setup()
        val changes = mutableListOf<Boolean>()
        session.onRemoteStateChange = { playing, _ -> changes += playing }
        session.onRelayState(99.0, true, 1.0, seq = 1, hostLatency = 0.0)
        for (seq in 2L..5L) session.onRelayState(100.0, false, 1.0, seq, hostLatency = 0.0)
        assertEquals(listOf(false), changes)
    }
}
