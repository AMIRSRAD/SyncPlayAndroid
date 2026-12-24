package com.syncplay.core.sync

import kotlin.math.abs

/** What the host announces about its media, so guests can verify they match. */
data class HostFile(val size: Long, val duration: Double, val hash: String)

/** The three host-originated messages, kept behind an interface so this stays pure. */
interface HostTransport {
    fun sendState(time: Double, playing: Boolean, speed: Double, seq: Long, lat: Double)
    fun sendFile(size: Long, duration: Double, hash: String)

    /** @param repeat true when this copy is only for somebody who just joined */
    fun sendOpenUrl(url: String, repeat: Boolean)
}

/**
 * Host-side sync, ported from the host paths of `sync/sync_session.cpp`.
 *
 * The host is the authority: it broadcasts its own transport state on a timer and
 * immediately on every local action, and it executes guest `intent` messages against its
 * own player before rebroadcasting the result. It never follows anyone.
 *
 * Free of Android and transport types so the whole thing is unit-testable on the JVM,
 * matching [GuestSyncSession].
 */
class HostSyncSession(
    private val player: PlayerPort,
    private val transport: HostTransport,
    private val clock: Clock = Clock.SYSTEM,
) {

    /** Guests currently in the session, taken from the relay's `peer_update`. */
    var guestCount: Int = 0
        private set

    /** True once the socket is connected *and* the join has been sent. */
    var transportReady: Boolean = false

    /**
     * Set while the host's own source is reloading.
     *
     * A reloading player reports position 0, and broadcasting that as authoritative would
     * hard-seek every guest to the start and then snap them forward.
     */
    var stateBroadcastSuppressed: Boolean = false

    /** When false, guest `intent` messages are ignored — the host keeps sole control. */
    var allowGuestControl: Boolean = true

    private var localFile: HostFile? = null
    private var shareUrl: String? = null
    private var localStateSeq: Long = 0

    /** Null means "never sent", so the first tick after starting fires immediately. */
    private var lastSendAtMs: Long? = null

    /** Sequence numbers are strictly increasing but deliberately not gap-free. */
    val currentSeq: Long get() = localStateSeq

    fun reset() {
        guestCount = 0
        transportReady = false
        stateBroadcastSuppressed = false
        localFile = null
        shareUrl = null
        localStateSeq = 0
        lastSendAtMs = null
    }

    // ------------------------------------------------------------------ broadcasting

    /**
     * Broadcast authoritative state right now.
     *
     * The guard order is load-bearing and mirrors the reference: suppression aborts
     * *before* the sequence number is consumed, while the transport and audience checks
     * abort *after* it. That is why a guest must only ever require `seq > lastSeq` and
     * never `seq == lastSeq + 1`.
     */
    fun sendStateNow(latencySeconds: Double) {
        if (stateBroadcastSuppressed) return

        val time = player.currentTime()
        val playing = player.isPlaying()
        val speed = player.speed()
        val seq = ++localStateSeq

        if (!transportReady) return
        if (localFile == null || guestCount <= 0) return

        transport.sendState(time, playing, speed, seq, latencySeconds)
    }

    /**
     * Periodic broadcast. Repeated while paused too, more slowly, so a guest that missed
     * the pause cannot play on forever.
     *
     * Not while paused with nothing loaded: the player then reports 0:00, which would pull
     * every guest back to the start. A known duration is what says something is loaded.
     */
    fun tick(latencySeconds: Double) {
        if (guestCount <= 0) return
        val playing = player.isPlaying()
        if (!playing && (localFile?.duration ?: 0.0) <= 0.0) return
        val interval = if (playing) SEND_INTERVAL_MS else PAUSED_SEND_INTERVAL_MS
        val now = clock.nowMillis()
        val last = lastSendAtMs
        if (last != null && now - last < interval) return
        sendStateNow(latencySeconds)
        // Updated whether or not the send actually went out, and never touched by the
        // immediate local-action path — those must not reset the timer.
        lastSendAtMs = now
    }

    /** Call after any local play/pause/seek/speed change has been applied to the player. */
    fun notifyLocalAction(latencySeconds: Double) = sendStateNow(latencySeconds)

    // ------------------------------------------------------------------------ media

    /**
     * Announce the host's media identity.
     *
     * A local file supersedes a shared stream, so setting one clears the remembered URL —
     * otherwise a later roster change would re-offer a URL the host is no longer playing.
     */
    fun setLocalFile(file: HostFile?) {
        if (file != null && (file.size <= 0 || file.hash.isEmpty())) return
        val previous = localFile
        // Reloading the same media (a subtitle change, say) makes its duration briefly
        // unknown. Announcing that would fail every guest's match until it came back.
        if (file != null && previous != null && file.duration <= 0 && previous.duration > 0 &&
            file.size == previous.size && file.hash == previous.hash
        ) return
        localFile = file
        if (file != null && !file.hash.startsWith(URL_HASH_PREFIX)) shareUrl = null

        if (file != null && shouldResendFile(previous, file)) sendFileInfo()
    }

    /** Remember and announce a stream the host has opened, so guests can be offered it. */
    fun shareOpenUrl(url: String) {
        shareUrl = url
        if (transportReady && guestCount > 0) transport.sendOpenUrl(url, repeat = false)
    }

    fun clearShareUrl() {
        shareUrl = null
    }

    private fun shouldResendFile(previous: HostFile?, next: HostFile): Boolean =
        previous == null ||
            previous.size != next.size ||
            previous.hash != next.hash ||
            // Duration only becomes known once the player has probed the media, so the
            // first real value — and any later correction — has to be re-announced.
            abs(previous.duration - next.duration) > DURATION_RESEND_EPSILON

    fun sendFileInfo() {
        val file = localFile ?: return
        if (!transportReady || guestCount <= 0) return
        transport.sendFile(file.size, file.duration, file.hash)
    }

    // ----------------------------------------------------------------------- roster

    /**
     * Handle a roster change.
     *
     * A *newly arrived* guest gets the full picture — file, any shared URL, then current
     * state — because it has missed everything sent before it connected. A departure only
     * refreshes the file announcement.
     */
    fun onRosterUpdate(guests: Int, latencySeconds: Double) {
        val previous = guestCount
        guestCount = guests
        if (guests <= 0) return

        sendFileInfo()
        if (guests > previous) {
            // One guest cannot be addressed alone, so everybody gets this copy; the flag
            // lets those who were already asked ignore it.
            shareUrl?.let { transport.sendOpenUrl(it, repeat = true) }
            sendStateNow(latencySeconds)
        }
    }

    /** Re-announce after a reconnect. Deliberately does not re-offer the shared URL. */
    fun onTransportReady(latencySeconds: Double) {
        transportReady = true
        sendFileInfo()
        sendStateNow(latencySeconds)
    }

    // ---------------------------------------------------------------------- intents

    /**
     * Apply a guest's control request to the host's own player, then rebroadcast.
     *
     * `seek_delta` is relative to the **host's** playhead, not the requesting guest's —
     * the guest may be drifting, and its idea of "back ten seconds" is not authoritative.
     *
     * [value] comes straight off the network: NaN and infinity are ignored, and the rest is
     * limited to what a player can do.
     */
    fun onIntent(action: String, value: Double, latencySeconds: Double) {
        if (!allowGuestControl) return
        if (localFile == null) return

        when (action.trim().lowercase()) {
            INTENT_PLAY -> player.play()
            INTENT_PAUSE -> player.pause()
            INTENT_SEEK -> {
                if (!value.isFinite()) return
                player.seek(value.coerceAtLeast(0.0))
            }
            INTENT_SEEK_DELTA -> {
                if (!value.isFinite()) return
                player.seek((player.currentTime() + value).coerceAtLeast(0.0))
            }
            INTENT_SPEED -> {
                if (!value.isFinite()) return
                player.setSpeed(value.coerceIn(MIN_SPEED, MAX_SPEED))
            }
            else -> return
        }
        // The player reports a seek's target at once, so this already carries the new
        // position. The desktop has to wait for mpv's seek to land first.
        sendStateNow(latencySeconds)
    }

    companion object {
        const val SEND_INTERVAL_MS = 1_500L
        const val PAUSED_SEND_INTERVAL_MS = 5_000L
        const val DURATION_RESEND_EPSILON = 0.5
        const val URL_HASH_PREFIX = "url:"

        /** Speeds a guest may ask for, matching the desktop. */
        const val MIN_SPEED = 0.25
        const val MAX_SPEED = 4.0

        private const val INTENT_PLAY = "play"
        private const val INTENT_PAUSE = "pause"
        private const val INTENT_SEEK = "seek"
        private const val INTENT_SEEK_DELTA = "seek_delta"
        private const val INTENT_SPEED = "speed"
    }
}
