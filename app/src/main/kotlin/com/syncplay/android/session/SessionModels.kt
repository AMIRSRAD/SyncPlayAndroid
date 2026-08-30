package com.syncplay.android.session

import com.syncplay.android.files.Verification
import com.syncplay.core.protocol.Incoming
import com.syncplay.core.sync.SyncConfidence

enum class ConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    FAILED,
}

data class ChatEntry(
    val id: String,
    val sender: String,
    val text: String,
    val isMine: Boolean,
    val isSystem: Boolean = false,
)

data class PlaybackUiState(
    val hasSource: Boolean = false,
    val sourceName: String = "",
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val bufferedSeconds: Double = 0.0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val speed: Double = 1.0,
    /** Set when playback fails, so the screen can say why instead of going black. */
    val errorMessage: String? = null,
    /**
     * Position this file was resumed from, if any. Surfaced so playback restarting in the
     * middle is explained rather than surprising, and can be undone.
     */
    val resumedFrom: Double? = null,
)

data class SessionUiState(
    val connection: ConnectionState = ConnectionState.IDLE,
    val sessionCode: String = "",
    val serverUrl: String = "",
    val nickname: String = "",
    val errorMessage: String? = null,

    /** True when this device runs the relay and owns the authoritative playhead. */
    val isHosting: Boolean = false,

    val peers: List<String> = emptyList(),
    val bufferingPeers: Set<String> = emptySet(),
    val chat: List<ChatEntry> = emptyList(),
    val unreadChat: Int = 0,

    val confidence: SyncConfidence = SyncConfidence.IDLE,
    val driftSeconds: Double = 0.0,

    val hostFile: Incoming.FileInfo? = null,
    val verification: Verification = Verification.NoHostInfo,

    /** A shared stream URL awaiting the user's consent. */
    val pendingUrl: String? = null,
) {
    val isInSession: Boolean
        get() = connection != ConnectionState.IDLE && connection != ConnectionState.FAILED
}

/**
 * Finds `1:23:10` / `12:34` style timestamps in chat so they can be tapped to seek
 * everyone, matching the desktop build.
 */
object ChatTimestamps {

    data class Hit(val range: IntRange, val seconds: Double, val text: String)

    // Either H:MM:SS or M:SS. Bounded so "10:99" or a bare year is not treated as a time.
    private val REGEX = Regex("""(?<![\d:])(?:(\d{1,2}):)?([0-5]?\d):([0-5]\d)(?![\d:])""")

    fun find(text: String): List<Hit> = REGEX.findAll(text).mapNotNull { m ->
        val hours = m.groupValues[1].toIntOrNull() ?: 0
        val minutes = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        val seconds = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
        Hit(
            range = m.range,
            seconds = (hours * 3600 + minutes * 60 + seconds).toDouble(),
            text = m.value,
        )
    }.toList()
}

fun formatTime(seconds: Double): String {
    if (seconds.isNaN() || seconds < 0) return "0:00"
    val total = seconds.toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
