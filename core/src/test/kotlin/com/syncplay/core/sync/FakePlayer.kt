package com.syncplay.core.sync

/** Scriptable [PlayerPort] that records what the sync layer did to it. */
class FakePlayer(
    var time: Double = 0.0,
    var playing: Boolean = false,
    var rate: Double = 1.0,
) : PlayerPort {

    val seeks = mutableListOf<Double>()
    val speeds = mutableListOf<Double>()
    var playCalls = 0
    var pauseCalls = 0

    override fun currentTime(): Double = time
    override fun isPlaying(): Boolean = playing
    override fun speed(): Double = rate

    override fun play() {
        playing = true
        playCalls++
    }

    override fun pause() {
        playing = false
        pauseCalls++
    }

    override fun seek(seconds: Double) {
        time = seconds
        seeks += seconds
    }

    override fun setSpeed(speed: Double) {
        rate = speed
        speeds += speed
    }

    val lastSeek: Double? get() = seeks.lastOrNull()
    val lastSpeed: Double? get() = speeds.lastOrNull()
    fun clear() {
        seeks.clear(); speeds.clear(); playCalls = 0; pauseCalls = 0
    }
}

/** Manually advanced clock, so tests never sleep. */
class TestClock(private var now: Long = 0L) : Clock {
    override fun nowMillis(): Long = now
    fun advance(millis: Long) {
        now += millis
    }

    fun set(millis: Long) {
        now = millis
    }
}
