package com.syncplay.core.sync

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * Covers every branch of the ported drift correction, plus the convergence behaviour of
 * the soft rate loop.
 *
 * These assertions encode the Windows build's behaviour. A failure here means the two
 * platforms would disagree about what "in sync" means.
 */
class SyncEngineTest {

    private fun engine(player: FakePlayer) = SyncEngine(player)

    // ---------------------------------------------------------- transport reconcile

    @Test
    fun `starts playback when host is playing and we are paused`() {
        val p = FakePlayer(time = 10.0, playing = false)
        engine(p).applyState(SyncState(10.0, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(1, p.playCalls)
        assertTrue(p.playing)
    }

    @Test
    fun `pauses when host is paused and we are playing`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(10.0, playing = false, speed = 1.0, seq = 1), false)
        assertEquals(1, p.pauseCalls)
        assertFalse(p.playing)
    }

    @Test
    fun `does not re-issue play when already playing`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(10.0, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(0, p.playCalls)
        assertEquals(0, p.pauseCalls)
    }

    // ---------------------------------------------------------- branch: snap window

    @Test
    fun `immediate seek window hard-applies even a small drift`() {
        val p = FakePlayer(time = 10.0, playing = true)
        // 0.2s drift would normally be a soft nudge; the snap window overrides that.
        engine(p).applyState(SyncState(10.2, playing = true, speed = 1.0, seq = 1), true)
        assertEquals(10.2, p.lastSeek)
        assertEquals(1.0, p.lastSpeed)
    }

    @Test
    fun `immediate seek window ignores drift inside the tiny band`() {
        val p = FakePlayer(time = 10.0, playing = true)
        // 0.04 < tinyDrift, so even an armed window must not seek.
        engine(p).applyState(SyncState(10.04, playing = true, speed = 1.0, seq = 1), true)
        assertTrue(p.seeks.isEmpty())
    }

    // ---------------------------------------------------------- branch: remote paused

    @Test
    fun `paused remote seeks when drifted`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(25.0, playing = false, speed = 1.0, seq = 1), false)
        assertEquals(25.0, p.lastSeek)
        assertEquals(1.0, p.lastSpeed)
    }

    @Test
    fun `paused remote still restores exact speed when already aligned`() {
        // The paused branch is entered whenever the remote is paused - only the seek
        // inside it is conditional. This is the branch the prose docs simplify.
        val p = FakePlayer(time = 10.0, playing = false, rate = 1.03)
        engine(p).applyState(SyncState(10.0, playing = false, speed = 1.0, seq = 1), false)
        assertTrue(p.seeks.isEmpty(), "must not seek when already aligned")
        assertEquals(1.0, p.lastSpeed, "must still reset the rate")
    }

    @Test
    fun `paused remote takes precedence over hard seek threshold`() {
        // A paused remote 50s away must use the paused branch, not the hard-seek branch.
        // Both seek, so the observable difference is that this must never rate-nudge.
        val p = FakePlayer(time = 10.0, playing = false)
        val e = engine(p)
        e.applyState(SyncState(60.0, playing = false, speed = 1.0, seq = 1), false)
        assertEquals(60.0, p.lastSeek)
        assertEquals(0.0, e.speedCorrection)
    }

    // ---------------------------------------------------------- branch: hard seek

    @Test
    fun `hard seek at exactly one second`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(11.0, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(11.0, p.lastSeek, "hardSeek is inclusive: >= 1.0")
    }

    @Test
    fun `hard seek backwards`() {
        val p = FakePlayer(time = 60.0, playing = true)
        engine(p).applyState(SyncState(50.0, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(50.0, p.lastSeek)
    }

    @Test
    fun `just under one second does not hard seek`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(10.99, playing = true, speed = 1.0, seq = 1), false)
        assertTrue(p.seeks.isEmpty(), "0.99s must be nudged, not seeked")
    }

    // ---------------------------------------------------------- branch: in sync

    @Test
    fun `in-sync resets correction and restores exact speed`() {
        val p = FakePlayer(time = 10.0, playing = true)
        val e = engine(p)
        // Build a correction first.
        e.applyState(SyncState(10.2, playing = true, speed = 1.0, seq = 1), false)
        assertTrue(e.speedCorrection > 0.0)
        // Then land inside the tiny band.
        p.time = 10.0
        e.applyState(SyncState(10.01, playing = true, speed = 1.0, seq = 2), false)
        assertEquals(0.0, e.speedCorrection)
        assertEquals(1.0, p.lastSpeed)
    }

    // ---------------------------------------------------------- branch: soft nudge

    @Test
    fun `soft nudge speeds up when host is ahead`() {
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(10.3, playing = true, speed = 1.0, seq = 1), false)
        assertTrue(p.lastSpeed!! > 1.0, "must speed up to catch up")
        assertTrue(p.lastSpeed!! <= 1.0 + SyncEngine.MAX_RATE_ADJUST + 1e-9)
    }

    @Test
    fun `soft nudge slows down when host is behind`() {
        val p = FakePlayer(time = 10.3, playing = true)
        engine(p).applyState(SyncState(10.0, playing = true, speed = 1.0, seq = 1), false)
        assertTrue(p.lastSpeed!! < 1.0, "must slow down to let the host catch up")
        assertTrue(p.lastSpeed!! >= 1.0 - SyncEngine.MAX_RATE_ADJUST - 1e-9)
    }

    @Test
    fun `rate adjustment never exceeds three percent`() {
        val p = FakePlayer(time = 0.0, playing = true)
        val e = engine(p)
        // Hammer a large-but-sub-hardSeek drift repeatedly; the EMA must saturate at 3%.
        repeat(80) {
            p.time = 0.0
            e.applyState(SyncState(0.9, playing = true, speed = 1.0, seq = it + 1L), false)
        }
        assertTrue(
            abs(e.speedCorrection) <= SyncEngine.MAX_RATE_ADJUST + 1e-9,
            "correction ${e.speedCorrection} exceeded the 3% cap",
        )
    }

    @Test
    fun `soft nudge preserves the host playback rate`() {
        // At 2x the correction rides on top of 2.0, not 1.0.
        val p = FakePlayer(time = 10.0, playing = true)
        engine(p).applyState(SyncState(10.3, playing = true, speed = 2.0, seq = 1), false)
        assertTrue(p.lastSpeed!! > 2.0 && p.lastSpeed!! <= 2.0 + SyncEngine.MAX_RATE_ADJUST + 1e-9)
    }

    @Test
    fun `a single application can never land inside the dead zone`() {
        // Worth pinning down, because it is counter-intuitive. The soft branch is only
        // reached when |delta| > 0.05, so the smallest possible first correction is
        //   (0.05 / 0.25) * 0.03 * 0.4 = 0.0024
        // which is already above the 0.001 dead zone. The dead zone therefore exists for
        // the decay case below, not for small drifts.
        val p = FakePlayer(time = 10.0, playing = true)
        val e = engine(p)
        e.applyState(SyncState(10.0500001, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(0.0024, e.speedCorrection, 1e-6)
    }

    @Test
    fun `correction dead zone zeroes the residue when the drift changes sign`() {
        val p = FakePlayer(time = 10.0, playing = true)
        val e = engine(p)

        // Build a positive correction: delta = +0.15 -> 0.6 * 0.03 * 0.4 = 0.0072
        e.applyState(SyncState(10.15, playing = true, speed = 1.0, seq = 1), false)
        assertEquals(0.0072, e.speedCorrection, 1e-9)

        // Now overshoot the other way. The EMA crosses through near-zero:
        //   0.6 * 0.0072 + 0.4 * (-0.085 / 0.25 * 0.03) = 0.00432 - 0.00408 = 0.00024
        // which is inside the dead zone and must be flattened to exactly zero, so the
        // player is handed the host's exact rate rather than 1.00024.
        e.applyState(SyncState(9.915, playing = true, speed = 1.0, seq = 2), false)
        assertEquals(0.0, e.speedCorrection, "residue under 0.001 must be zeroed")
        assertEquals(1.0, p.lastSpeed, "exact host speed, with no leftover correction")
    }

    @Test
    fun `soft nudge converges toward alignment`() {
        // Simulate the loop actually closing a gap: the correction should trend down as
        // the drift shrinks, rather than oscillating or running away.
        val p = FakePlayer(time = 0.0, playing = true)
        val e = engine(p)
        var hostTime = 0.4
        var localTime = 0.0
        var firstCorrection = 0.0
        repeat(30) { i ->
            p.time = localTime
            e.applyState(SyncState(hostTime, playing = true, speed = 1.0, seq = i + 1L), false)
            if (i == 0) firstCorrection = e.speedCorrection
            // Advance both by 0.5s of wall time, local scaled by its corrected rate.
            localTime += 0.5 * p.rate
            hostTime += 0.5
        }
        val finalDrift = abs(hostTime - localTime)
        assertTrue(firstCorrection > 0.0, "should have started correcting")
        assertTrue(finalDrift < 0.4, "drift should shrink, got $finalDrift")
    }

    @Test
    fun `captureState always leaves seq zero`() {
        val p = FakePlayer(time = 42.5, playing = true, rate = 1.5)
        val s = engine(p).captureState()
        assertEquals(42.5, s.time)
        assertTrue(s.playing)
        assertEquals(1.5, s.speed)
        assertEquals(0L, s.seq, "the sender stamps seq, not captureState")
    }
}
