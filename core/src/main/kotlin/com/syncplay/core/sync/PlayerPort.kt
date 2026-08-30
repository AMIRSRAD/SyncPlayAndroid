package com.syncplay.core.sync

/**
 * The slice of a media player the sync algorithm needs.
 *
 * Mirrors the Windows build's `PlaybackController` so [SyncEngine] can stay a literal
 * port. Deliberately free of Android types: the whole sync layer is unit-tested on a
 * plain JVM, which is where correctness is actually established.
 *
 * All times are **seconds**, matching the wire format.
 */
interface PlayerPort {
    fun currentTime(): Double
    fun isPlaying(): Boolean
    fun speed(): Double

    fun play()
    fun pause()
    fun seek(seconds: Double)
    fun setSpeed(speed: Double)
}

/** Monotonic clock, injectable so tests can drive time without sleeping. */
fun interface Clock {
    fun nowMillis(): Long

    companion object {
        /**
         * Uses [System.nanoTime] rather than wall time: the Windows build reads
         * `steady_clock`, and a wall-clock jump (NTP, timezone) must never be mistaken
         * for playback drift.
         */
        val SYSTEM = Clock { System.nanoTime() / 1_000_000L }
    }
}
