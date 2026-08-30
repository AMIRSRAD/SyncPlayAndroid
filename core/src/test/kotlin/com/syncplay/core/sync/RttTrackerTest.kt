package com.syncplay.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RttTrackerTest {

    @Test
    fun `first sample is taken raw`() {
        val t = RttTracker()
        t.onPong(sentMillis = 1000.0, nowMillis = 1200L)
        assertEquals(0.2, t.rttSeconds, 1e-9)
        assertEquals(0.1, t.halfRttSeconds(), 1e-9)
    }

    @Test
    fun `subsequent samples are smoothed 80-20`() {
        val t = RttTracker()
        t.onPong(1000.0, 1200L)          // 0.2
        t.onPong(2000.0, 2400L)          // 0.4 -> 0.2*0.8 + 0.4*0.2 = 0.24
        assertEquals(0.24, t.rttSeconds, 1e-9)
    }

    @Test
    fun `a single congested probe barely moves the estimate`() {
        val t = RttTracker()
        t.onPong(1000.0, 1100L)          // 0.1 baseline
        val before = t.rttSeconds
        t.onPong(2000.0, 6000L)          // 4.0s spike, still under the 5s cap
        assertTrue(t.rttSeconds < before + 0.8, "EMA must damp the spike")
    }

    @Test
    fun `implausibly large samples are discarded`() {
        val t = RttTracker()
        t.onPong(1000.0, 1200L)
        val before = t.rttSeconds
        t.onPong(2000.0, 9000L)          // 7s: a stall, not a latency measurement
        assertEquals(before, t.rttSeconds)
    }

    @Test
    fun `negative samples are discarded`() {
        val t = RttTracker()
        t.onPong(5000.0, 1000L)
        assertEquals(0.0, t.rttSeconds)
    }

    @Test
    fun `zero or missing timestamps are ignored`() {
        val t = RttTracker()
        t.onPong(0.0, 1000L)
        assertEquals(0.0, t.rttSeconds)
    }

    @Test
    fun `reset clears the estimate`() {
        val t = RttTracker()
        t.onPong(1000.0, 1200L)
        t.reset()
        assertEquals(0.0, t.rttSeconds)
    }
}
