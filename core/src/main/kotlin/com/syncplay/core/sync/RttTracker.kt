package com.syncplay.core.sync

/**
 * Smoothed round-trip time to the relay, ported from `SignalingClient`'s pong handler.
 *
 * The guest adds half of this to the host's own one-way estimate to work out how stale
 * an arriving `state` is. Because that feeds a seek decision, a single congested probe
 * must not be allowed to swing it — hence the EMA and the sanity window.
 */
class RttTracker {

    /** Smoothed round-trip time in seconds. 0.0 until the first accepted sample. */
    var rttSeconds: Double = 0.0
        private set

    /** One-way estimate: half the round trip. */
    fun halfRttSeconds(): Double = rttSeconds * 0.5

    /**
     * @param sentMillis the `t` value echoed back by the server
     * @param nowMillis  monotonic now, same clock that produced [sentMillis]
     */
    fun onPong(sentMillis: Double, nowMillis: Long) {
        if (sentMillis <= 0.0) return
        val rtt = (nowMillis - sentMillis) / 1000.0
        // Discard nonsense: a negative sample means the clock moved, and anything at or
        // beyond 5 s is a stall rather than a latency measurement worth smoothing in.
        if (rtt < 0.0 || rtt >= MAX_PLAUSIBLE_RTT) return
        rttSeconds = if (rttSeconds <= 0.0) rtt else (rttSeconds * 0.8) + (rtt * 0.2)
    }

    fun reset() {
        rttSeconds = 0.0
    }

    companion object {
        const val MAX_PLAUSIBLE_RTT = 5.0
    }
}
