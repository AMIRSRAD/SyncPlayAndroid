package com.syncplay.core.sync

import kotlin.math.abs

/** What the sync chip should say. Mirrors `syncConfidenceText()` on Windows. */
enum class SyncConfidence {
    IDLE,
    WAITING_FOR_PEER,
    WAITING_FOR_SYNC,
    PEER_PAUSED,
    SYNCED,
    DRIFTING,
    RESYNCING,
}

/**
 * Guest-side orchestration around [SyncEngine] — a port of the guest paths of
 * `SyncSession` (`sync/sync_session.cpp`).
 *
 * Owns the things the pure drift maths must not know about: sequence de-duplication,
 * latency compensation, the post-seek snap window, and the buffering hold.
 *
 * Single-threaded by contract. The Windows build funnels every socket callback onto the
 * UI thread through a task queue for exactly this reason; on Android, call this only
 * from the main thread.
 */
class GuestSyncSession(
    private val engine: SyncEngine,
    private val rtt: RttTracker,
    private val clock: Clock = Clock.SYSTEM,
) {

    var lastRemoteSeq: Long = 0L
        private set

    private var lastRemoteTime: Double = 0.0
    private var lastRemoteAtMillis: Long = 0L

    private var remotePlaying: Boolean = false
    private var remotePlayingKnown: Boolean = false
    private var remoteSpeed: Double = 1.0
    private var remoteSpeedKnown: Boolean = false

    private var localBuffering: Boolean = false
    private var allowImmediateSeekUntilMillis: Long = 0L
    private var hostOnline: Boolean = false

    /** Position of the paused state we last applied, or null if the last one was playing. */
    private var appliedPauseTime: Double? = null

    var sessionActive: Boolean = false
    var transportConnected: Boolean = false

    /** Fired when the host's play/pause or speed changes, for UI feedback. */
    var onRemoteStateChange: ((playing: Boolean, speed: Double) -> Unit)? = null

    /** Fired when our own buffering state flips, so the caller can send `buffering`. */
    var onLocalBufferingChange: ((active: Boolean) -> Unit)? = null

    val isBuffering: Boolean get() = localBuffering

    /**
     * Apply an authoritative `state` frame from the host.
     *
     * @param hostLatency the host's own one-way estimate, wire field `lat`
     */
    fun onRelayState(
        time: Double,
        playing: Boolean,
        speed: Double,
        seq: Long,
        hostLatency: Double,
    ) {
        // Ordering and de-duplication. There is deliberately no gap detection: a missed
        // frame is corrected by the next one, and the host resends on every local action.
        if (seq <= lastRemoteSeq) return
        // Not numbers a player can be given.
        if (!time.isFinite() || !speed.isFinite() || !hostLatency.isFinite()) return

        var target = time

        // Latency compensation. The host sampled `time` before the packet crossed
        // host -> relay -> us, so its playhead has already moved on. Aim at where it is
        // now, not where it was.
        //
        // Note the clamp lands on the *transit estimate*, before the speed multiply —
        // this matches the C++ exactly. At 2x playback the added offset can therefore
        // exceed one second, which is intended: the playhead really did move that far.
        if (playing) {
            val transit = (hostLatency + rtt.halfRttSeconds()).coerceIn(0.0, MAX_TRANSIT_SECONDS)
            target += transit * (if (speed > 0.0) speed else 1.0)
        }

        lastRemoteSeq = seq
        lastRemoteTime = target
        lastRemoteAtMillis = clock.nowMillis()

        notifyRemoteStateChange(playing, speed)

        // Buffering hold. Our cache is starved; a corrective seek would throw away what
        // little is buffered and trigger another rebuffer — a loop that sustains itself
        // for as long as the network stays poor. State is recorded above, and
        // setLocalBuffering(false) settles it in one clean seek once the cache refills.
        if (localBuffering) return

        val now = clock.nowMillis()
        val allowImmediate = allowImmediateSeekUntilMillis != 0L && now <= allowImmediateSeekUntilMillis

        val state = SyncState(target, playing, speed, seq)
        // A paused host repeats itself every few seconds. A seek can land slightly off
        // target, and seeking again on every repeat would never settle.
        val applied = appliedPauseTime
        if (!allowImmediate && applied != null && abs(target - applied) < REPEAT_EPSILON &&
            engine.isPausedNear(state)
        ) {
            engine.holdPaused(state)
            return
        }

        engine.applyState(state, allowImmediate)
        appliedPauseTime = if (playing) null else target

        // The snap window is one-shot: consume it so a later frame does not hard-seek.
        if (allowImmediate) allowImmediateSeekUntilMillis = 0L
    }

    /**
     * Note from `peer_update` whether a host is present.
     *
     * A host that (re)appears may be a fresh run counting `seq` from 1 again, while our own
     * connection never dropped. Keeping the old high-water mark would silently ignore
     * everything it sends.
     */
    fun onHostPresence(online: Boolean) {
        if (online && !hostOnline) lastRemoteSeq = 0L
        hostOnline = online
    }

    /**
     * Arm the snap window after a local seek request, so the host's echoed position is
     * applied hard instead of being eased into over several seconds.
     */
    fun armImmediateSeek() {
        allowImmediateSeekUntilMillis = clock.nowMillis() + IMMEDIATE_SEEK_WINDOW_MS
    }

    /**
     * Report the local player stalling or recovering. Idempotent.
     *
     * Recovery catches up unconditionally, exactly as `SyncSession::setLocalBuffering`
     * does in the reference — no drift threshold, no cooldown. Deciding whether a stall
     * is *real* is deliberately not this layer's job: on the desktop, mpv's
     * `paused-for-cache` already means "the cache ran dry", so by the time this is called
     * the question is settled. The equivalent judgement for ExoPlayer lives in
     * `ExoPlayerEngine`, which is the only place that knows the difference between a
     * starved cache and an ordinary seek refill.
     */
    fun setLocalBuffering(buffering: Boolean) {
        if (buffering == localBuffering) return
        localBuffering = buffering
        onLocalBufferingChange?.invoke(buffering)
        if (!buffering) resyncToLastKnownState()
    }

    /**
     * Jump to wherever the host is *now*, based on the newest state we hold.
     *
     * Used after a buffer refill and after loading a shared URL. Both leave the guest at
     * a position the host left long ago. A paused host repeats its state only every few
     * seconds, and not at all up to desktop 1.3.1, so without this the guest can sit at 0:00.
     */
    fun resyncToLastKnownState(): Boolean {
        if (!sessionActive) return false
        if (lastRemoteSeq == 0L) return false

        val playing = remotePlayingKnown && remotePlaying
        val speed = if (remoteSpeedKnown && remoteSpeed > 0.0) remoteSpeed else 1.0
        var time = lastRemoteTime

        if (playing && lastRemoteAtMillis != 0L) {
            // The host kept playing while we were loading; extrapolate. Capped so a very
            // long stall cannot fling the playhead somewhere absurd.
            val elapsed = (clock.nowMillis() - lastRemoteAtMillis) / 1000.0
            time += elapsed.coerceIn(0.0, MAX_EXTRAPOLATION_SECONDS) * speed
        }

        engine.applyState(SyncState(time, playing, speed, lastRemoteSeq), true)
        appliedPauseTime = if (playing) null else time
        return true
    }

    /**
     * Estimated live drift for the UI chip only, as local-minus-remote.
     *
     * Note this is the opposite sign from the `delta` used inside [SyncEngine]. It is a
     * display estimate that extrapolates between frames; the correction path always uses
     * the raw received position.
     */
    fun syncDriftSeconds(localTime: Double): Double {
        if (lastRemoteSeq == 0L) return 0.0
        var remoteTime = lastRemoteTime
        if (remotePlayingKnown && remotePlaying && lastRemoteAtMillis != 0L) {
            val elapsed = (clock.nowMillis() - lastRemoteAtMillis) / 1000.0
            remoteTime += elapsed * (if (remoteSpeedKnown) remoteSpeed else 1.0)
        }
        return localTime - remoteTime
    }

    fun confidence(localTime: Double): SyncConfidence {
        if (!sessionActive) return SyncConfidence.IDLE
        if (!transportConnected) return SyncConfidence.WAITING_FOR_PEER
        if (lastRemoteSeq == 0L) return SyncConfidence.WAITING_FOR_SYNC
        if (remotePlayingKnown && !remotePlaying) return SyncConfidence.PEER_PAUSED

        val absDrift = abs(syncDriftSeconds(localTime))
        return when {
            absDrift < SYNCED_THRESHOLD -> SyncConfidence.SYNCED
            absDrift < DRIFTING_THRESHOLD -> SyncConfidence.DRIFTING
            else -> SyncConfidence.RESYNCING
        }
    }

    /** True once the host has told us whether it is playing. */
    val hasRemoteState: Boolean get() = lastRemoteSeq != 0L
    val isRemotePlaying: Boolean get() = remotePlayingKnown && remotePlaying
    val currentRemoteSpeed: Double get() = if (remoteSpeedKnown) remoteSpeed else 1.0

    /**
     * Clear per-connection state. Called on disconnect so a reconnect does not reject
     * the new host's frames: a fresh host restarts `seq` at 1, which would otherwise
     * fail the `seq <= lastRemoteSeq` check and leave the guest permanently frozen.
     */
    fun reset() {
        lastRemoteSeq = 0L
        lastRemoteTime = 0.0
        lastRemoteAtMillis = 0L
        remotePlaying = false
        remotePlayingKnown = false
        remoteSpeed = 1.0
        remoteSpeedKnown = false
        allowImmediateSeekUntilMillis = 0L
        localBuffering = false
        hostOnline = false
        appliedPauseTime = null
        engine.reset()
    }

    private fun notifyRemoteStateChange(playing: Boolean, speed: Double) {
        // The first frame of a session only *latches*: the host has not changed anything,
        // it has merely told us where it already stands. Announcing it would post a
        // spurious "Host resumed playback" on every join. This mirrors
        // notifyRemoteStateChange() in sync/sync_session.cpp, whose unknown-value branches
        // latch without dispatching an action.
        val playingChanged = remotePlayingKnown && remotePlaying != playing
        // Compared with a tolerance, matching the C++. The wire carries a double, and
        // exact inequality would fire on float noise that no listener cares about.
        val speedChanged = remoteSpeedKnown && abs(remoteSpeed - speed) > SPEED_EPSILON
        remotePlaying = playing
        remotePlayingKnown = true
        remoteSpeed = speed
        remoteSpeedKnown = true
        if (playingChanged || speedChanged) onRemoteStateChange?.invoke(playing, speed)
    }

    companion object {
        /** Guest snap-seek window after a local seek request. */
        const val IMMEDIATE_SEEK_WINDOW_MS = 1500L

        /** Host state broadcast period while playing. */
        const val SEND_INTERVAL_MS = 1500L

        /** RTT probe cadence. */
        const val PING_INTERVAL_MS = 2000L

        /** Upper bound on the transit estimate used for latency compensation. */
        const val MAX_TRANSIT_SECONDS = 1.0

        /** Upper bound on post-stall extrapolation. */
        const val MAX_EXTRAPOLATION_SECONDS = 120.0

        /** Two paused positions this close are the same state sent again. */
        const val REPEAT_EPSILON = 0.001

        const val SYNCED_THRESHOLD = 0.12
        const val DRIFTING_THRESHOLD = 0.75

        /** Speed tolerance for change detection, matching the C++ reference. */
        const val SPEED_EPSILON = 0.001
    }
}
