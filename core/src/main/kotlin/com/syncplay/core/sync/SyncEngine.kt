package com.syncplay.core.sync

import kotlin.math.abs

/**
 * Drift correction — a literal port of `SyncManager` from the Windows build
 * (`sync/sync_manager.cpp`).
 *
 * The branch order below is load-bearing and matches the C++ exactly. Two subtleties
 * that are easy to get wrong when working from the prose docs alone:
 *
 *  - The **paused** branch is entered whenever the remote is paused, not only when the
 *    drift is large. Only the *seek* inside it is conditional; the correction reset and
 *    the exact-speed write happen either way.
 *  - The paused branch sits **before** the hard-seek check, so a paused remote never
 *    takes the hard-seek path.
 *
 * Do not retune these constants on one platform alone — both peers must agree, or they
 * will fight each other and never converge.
 */
class SyncEngine(private val player: PlayerPort) {

    /** Current rate offset applied on top of the host's speed. Exposed for diagnostics. */
    var speedCorrection: Double = 0.0
        private set

    /** Snapshot of local playback. `seq` is always 0 here; the sender stamps the real one. */
    fun captureState(): SyncState =
        SyncState(player.currentTime(), player.isPlaying(), player.speed(), 0L)

    fun reset() {
        speedCorrection = 0.0
    }

    /**
     * True when we are already paused about where [s] says.
     *
     * The desktop also checks whether a seek is still under way. A [PlayerPort] reports a
     * seek's target at once, so the position alone answers that here.
     */
    fun isPausedNear(s: SyncState): Boolean =
        !s.playing && !player.isPlaying() && abs(s.time - player.currentTime()) < HARD_SEEK

    /** Restore the host's exact speed without touching the position. */
    fun holdPaused(s: SyncState) = player.setSpeed(s.speed)

    fun applyState(s: SyncState, allowImmediateSeek: Boolean) {
        // 1. Reconcile transport state first, so the drift maths below measures a
        //    playhead that is already moving the way the host says it should be.
        if (s.playing && !player.isPlaying()) {
            player.play()
        } else if (!s.playing && player.isPlaying()) {
            player.pause()
        }

        val delta = s.time - player.currentTime()

        // 2. Snap window: the guest just seeked locally and armed an immediate apply,
        //    so the host's echoed position is authoritative and applied hard.
        if (allowImmediateSeek && abs(delta) > TINY_DRIFT) {
            player.seek(s.time)
            speedCorrection = 0.0
            player.setSpeed(s.speed)
            return
        }

        // 3. Remote paused: nothing is advancing, so rate nudging is meaningless.
        //    Seek only if we are actually off; always restore the exact speed.
        if (!s.playing) {
            if (abs(delta) > TINY_DRIFT) {
                player.seek(s.time)
            }
            speedCorrection = 0.0
            player.setSpeed(s.speed)
            return
        }

        // 4. Too far gone to nudge: jump.
        if (abs(delta) >= HARD_SEEK) {
            player.seek(s.time)
            speedCorrection = 0.0
            player.setSpeed(s.speed)
            return
        }

        // 5. Close enough to call it aligned.
        if (abs(delta) <= TINY_DRIFT) {
            speedCorrection = 0.0
            player.setSpeed(s.speed)
            return
        }

        // 6. Soft rate nudge: speed up or slow down by at most 3% and let the gap close
        //    smoothly. Inaudible, unlike a seek, which is why this band exists at all.
        val normalized = (delta / MODERATE_DRIFT).coerceIn(-1.0, 1.0)
        val target = normalized * MAX_RATE_ADJUST
        speedCorrection = (speedCorrection * 0.6) + (target * 0.4)
        if (abs(speedCorrection) < CORRECTION_DEAD_ZONE) {
            speedCorrection = 0.0
        }
        player.setSpeed(s.speed + speedCorrection)
    }

    companion object {
        /** Within this, treat as perfectly in sync. */
        const val TINY_DRIFT = 0.05

        /** Drift that maps to the full ±3% rate adjustment. */
        const val MODERATE_DRIFT = 0.25

        /** At or beyond this, nudging would take too long — seek instead. */
        const val HARD_SEEK = 1.0

        /** Maximum rate deviation, ±3%. Larger is audible. */
        const val MAX_RATE_ADJUST = 0.03

        /** Below this the correction is treated as zero, so it cannot creep. */
        const val CORRECTION_DEAD_ZONE = 0.001
    }
}
