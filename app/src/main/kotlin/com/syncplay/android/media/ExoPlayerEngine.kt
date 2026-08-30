package com.syncplay.android.media

import android.os.Handler
import android.os.Looper
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.syncplay.core.sync.PlayerPort

/** A selectable subtitle or audio stream. */
data class TrackOption(
    val id: String,
    val label: String,
    val language: String?,
    val isSelected: Boolean,
    val groupIndex: Int,
    val trackIndex: Int,
)

/**
 * [PlayerPort] backed by Media3 ExoPlayer.
 *
 * Everything the sync algorithm sees is in **seconds**; ExoPlayer works in milliseconds,
 * so the conversion is confined to this class.
 */
@OptIn(UnstableApi::class)
class ExoPlayerEngine(context: Context) : PlayerPort {

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        // Duck and pause for calls and other apps, and stop when headphones are pulled.
        // Basic player manners; without these the audio keeps playing over a phone call
        // and blares out of the speaker the moment a headphone jack is removed.
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            // Frame-accurate seeking. The default snaps to the nearest sync sample, which
            // on a sparse-keyframe file can land seconds away - fatal for sync, where a
            // corrective seek must actually reach the requested position.
            setSeekParameters(SeekParameters.EXACT)
        }

    /** Fired when the buffer starves or refills, so the session can hold corrections. */
    var onBufferingChanged: ((Boolean) -> Unit)? = null

    /** Fired when tracks change, so the UI can refresh its subtitle and audio menus. */
    var onTracksChanged: (() -> Unit)? = null

    /** Fired on any transport change, to keep the UI in step. */
    var onPlaybackChanged: (() -> Unit)? = null

    /**
     * Fired when playback fails. Without this a decode failure, an unreachable stream or a
     * revoked content:// permission just leaves a black screen with no explanation.
     */
    var onPlayerError: ((String) -> Unit)? = null

    // ------------------------------------------------------------------ stalling
    //
    // The sync layer expects the same signal the desktop gets from mpv's
    // `paused-for-cache`: "playback wants to run but the cache is dry". ExoPlayer has no
    // direct equivalent — STATE_BUFFERING also covers the instant refill after any seek,
    // including on a local file, which mpv never flags.
    //
    // Reporting that difference as a stall is not cosmetic. A stall recovery triggers a
    // catch-up seek, that seek re-buffers, and the re-buffer is read as another stall:
    // the loop never ends and every peer sees "buffering" forever. Translating the signal
    // correctly here is what keeps the shared sync core identical to the reference.
    //
    // Two conditions separate the two cases. Playback must actually want to run — a
    // paused player is not starved, it is paused. And the state must persist: a seek
    // refill resolves in a few frames, a dry cache does not.

    private val handler = Handler(Looper.getMainLooper())

    /** A stall we have committed to and told the sync layer about. */
    private var stalled = false

    /** Buffering seen right now, before it has lasted long enough to count. */
    private var stallCandidate = false

    private val confirmStall = Runnable {
        if (!stalled) {
            stalled = true
            onBufferingChanged?.invoke(true)
        }
    }

    /**
     * True from the moment a seek is issued until the player is ready again.
     *
     * With [SeekParameters.EXACT] a seek is not a jump: the player lands on the preceding
     * keyframe and decodes forward to the requested frame, sitting in STATE_BUFFERING for
     * the whole of it. On HEVC that regularly outlasts any sensible timeout, so settle
     * time cannot be told from a stall by duration alone — it has to be tracked.
     */
    private var seekSettling = false

    private fun evaluateStall() {
        // A seek's settle is never a starved cache. Reporting it as one is what fed the
        // loop: stall -> catch-up seek -> settle -> "stall" again.
        val candidate = player.playbackState == Player.STATE_BUFFERING &&
            player.playWhenReady &&
            !seekSettling
        if (candidate == stallCandidate) return
        stallCandidate = candidate

        handler.removeCallbacks(confirmStall)
        if (candidate) {
            handler.postDelayed(confirmStall, STALL_SETTLE_MS)
        } else if (stalled) {
            stalled = false
            onBufferingChanged?.invoke(false)
        }
    }

    private val listener = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                seekSettling = true
                evaluateStall()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            // Anything other than buffering means the seek has finished decoding forward.
            // Cleared on every such state, not just READY, so ENDED or IDLE cannot leave
            // the flag stuck on and suppress genuine stalls for the rest of the session.
            if (state != Player.STATE_BUFFERING) seekSettling = false
            evaluateStall()
            onPlaybackChanged?.invoke()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            evaluateStall()
            onPlaybackChanged?.invoke()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            evaluateStall()
            onPlaybackChanged?.invoke()
        }

        override fun onTracksChanged(tracks: Tracks) {
            // Qualified explicitly: the listener's own method shares this name, so a bare
            // reference would resolve to the wrong thing.
            this@ExoPlayerEngine.onTracksChanged?.invoke()
        }

        override fun onPlayerError(error: PlaybackException) {
            this@ExoPlayerEngine.onPlayerError?.invoke(describe(error))
        }
    }

    /** Turns an ExoPlayer error code into something a person can act on. */
    private fun describe(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            "File not found. If you opened it from another app, try opening it from SyncPlay instead."
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
            "No permission to read this file. Re-open it with the picker to restore access."
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            "Could not reach the stream. Check the connection."
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "The server rejected the stream request."
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
            "This device cannot decode that format."
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            "Unsupported file or stream format."
        else -> error.localizedMessage ?: "Playback failed (${error.errorCodeName})."
    }

    init {
        player.addListener(listener)
    }

    // ------------------------------------------------------------------ PlayerPort

    override fun currentTime(): Double = player.currentPosition.coerceAtLeast(0L) / 1000.0

    /**
     * Reports the *intent* to play, not whether frames are currently moving.
     *
     * This matters: ExoPlayer's `isPlaying` goes false while buffering, which would make
     * the sync engine think the user paused and issue redundant play() calls. mpv's
     * `pause` property - which the Windows build reads - is an intent flag, and
     * `playWhenReady` is its direct analogue. Stalls are reported separately through
     * [onBufferingChanged].
     */
    override fun isPlaying(): Boolean = player.playWhenReady

    override fun speed(): Double = player.playbackParameters.speed.toDouble()

    override fun play() {
        player.playWhenReady = true
    }

    override fun pause() {
        player.playWhenReady = false
    }

    override fun seek(seconds: Double) {
        player.seekTo((seconds * 1000.0).toLong().coerceAtLeast(0L))
    }

    override fun setSpeed(speed: Double) {
        val clamped = speed.coerceIn(MIN_SPEED, MAX_SPEED).toFloat()
        if (kotlin.math.abs(clamped - player.playbackParameters.speed) < 1e-4f) return
        // Pitch is pinned at 1.0 so the ±3% sync correction does not detune the audio.
        player.playbackParameters = PlaybackParameters(clamped, 1.0f)
    }

    // ---------------------------------------------------------------------- sources

    /**
     * Load a video, optionally with a sidecar subtitle file.
     *
     * @param startPositionSeconds resume point, or null to start at the beginning
     */
    fun load(uri: Uri, subtitle: SubtitleSource? = null, startPositionSeconds: Double? = null) {
        val builder = MediaItem.Builder().setUri(uri)
        if (subtitle != null) {
            builder.setSubtitleConfigurations(listOf(subtitle.toConfiguration()))
        }
        player.setMediaItem(builder.build())
        player.prepare()
        startPositionSeconds?.let { seek(it) }
    }

    /** Re-load the current source with a different sidecar subtitle, preserving position. */
    fun reloadWithSubtitle(uri: Uri, subtitle: SubtitleSource?) {
        val position = player.currentPosition
        val wasPlaying = player.playWhenReady
        val builder = MediaItem.Builder().setUri(uri)
        if (subtitle != null) builder.setSubtitleConfigurations(listOf(subtitle.toConfiguration()))
        player.setMediaItem(builder.build(), false)
        player.prepare()
        player.seekTo(position)
        player.playWhenReady = wasPlaying
    }

    val durationSeconds: Double?
        get() {
            val d = player.duration
            return if (d == C.TIME_UNSET || d <= 0) null else d / 1000.0
        }

    /** True only for a confirmed stall, never for an ordinary seek refill. */
    val isBuffering: Boolean get() = stalled

    val bufferedPositionSeconds: Double get() = player.bufferedPosition.coerceAtLeast(0L) / 1000.0

    // ----------------------------------------------------------------------- tracks

    fun textTracks(): List<TrackOption> = tracksOfType(C.TRACK_TYPE_TEXT)

    fun audioTracks(): List<TrackOption> = tracksOfType(C.TRACK_TYPE_AUDIO)

    private fun tracksOfType(type: Int): List<TrackOption> {
        val out = mutableListOf<TrackOption>()
        player.currentTracks.groups.forEachIndexed { groupIndex, group ->
            if (group.type != type) return@forEachIndexed
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val language = format.language
                val label = format.label
                    ?: language?.let { displayLanguage(it) }
                    ?: "Track ${out.size + 1}"
                out += TrackOption(
                    id = "$groupIndex:$trackIndex",
                    label = label,
                    language = language,
                    isSelected = group.isTrackSelected(trackIndex),
                    groupIndex = groupIndex,
                    trackIndex = trackIndex,
                )
            }
        }
        return out
    }

    fun selectTrack(option: TrackOption) {
        val group = player.currentTracks.groups.getOrNull(option.groupIndex) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, option.trackIndex))
            .build()
    }

    fun disableTextTracks() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    fun release() {
        handler.removeCallbacks(confirmStall)
        player.removeListener(listener)
        player.release()
    }

    private fun displayLanguage(code: String): String =
        runCatching { java.util.Locale(code).displayLanguage }.getOrNull()?.takeIf { it.isNotBlank() } ?: code

    companion object {
        // ExoPlayer tolerates a wide range, but the UI never offers beyond this and a
        // corrupt `speed` from the wire must not make playback unusable.
        const val MIN_SPEED = 0.25
        const val MAX_SPEED = 4.0

        /**
         * How long buffering must persist before it counts as a starved cache rather than
         * a seek refill. A local seek settles far inside this; a dry network cache does
         * not. This is the whole of the mpv `paused-for-cache` translation.
         */
        const val STALL_SETTLE_MS = 400L
    }
}

/** A sidecar subtitle file chosen by the user. */
data class SubtitleSource(val uri: Uri, val displayName: String) {

    fun toConfiguration(): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mimeTypeFor(displayName))
            .setLanguage(null)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .setLabel(displayName)
            .build()

    companion object {
        /**
         * ExoPlayer needs the MIME type up front for a sidecar file; it will not sniff
         * one. Guessing from the extension is the only signal a content:// URI reliably
         * carries.
         */
        fun mimeTypeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ssa", "ass" -> MimeTypes.TEXT_SSA
            "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }

        val SUPPORTED_EXTENSIONS = listOf("srt", "vtt", "ass", "ssa", "ttml")
    }
}
