package com.syncplay.core.protocol

/** Constants shared with the Windows relay. Changing any of these breaks interop. */
object Wire {
    const val DEFAULT_PORT = 49152

    const val MODE_RELAY = "relay"
    const val ROLE_HOST = "host"
    const val ROLE_GUEST = "guest"

    /** Session-code alphabet. Excludes 0/O/1/I so codes survive being read aloud. */
    const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val CODE_LENGTH = 6

    const val MAX_EMOJI_BYTES = 16
    const val MAX_URL_LENGTH = 2048

    /** Fallback label for peers that predate `join.name`. */
    const val ANONYMOUS_PEER = "Guest"
    const val ANONYMOUS_HOST = "Host"

    object Type {
        const val JOIN = "join"
        const val STATE = "state"
        const val FILE = "file"
        const val OPEN_URL = "open_url"
        const val CHAT = "chat"
        const val REACTION = "reaction"
        const val BUFFERING = "buffering"
        const val INTENT = "intent"
        const val PING = "ping"
        const val PONG = "pong"
        const val PEER_UPDATE = "peer_update"
        const val SHARE_META = "share_meta"
        const val SHARE_CHUNK = "share_chunk"
        const val SHARE_DONE = "share_done"
        const val RELAY_VOICE_START = "relay_voice_start"
        const val RELAY_VOICE_STOP = "relay_voice_stop"
        const val RELAY_VOICE_FRAME = "relay_voice_frame"
    }

    object Intent {
        const val PLAY = "play"
        const val PAUSE = "pause"
        const val SEEK = "seek"
        const val SEEK_DELTA = "seek_delta"
        const val SPEED = "speed"
    }

    /** Marker distinguishing a shared-stream source from a local file hash. */
    const val URL_HASH_PREFIX = "url:"

    /** A URL source reports this as its size, standing in for a real byte count. */
    const val URL_SOURCE_SIZE = 1L

    /** Server-side cap on a display name, applied as bytes rather than characters. */
    const val MAX_NAME_BYTES = 64

    /** True for a code the generator could have produced. Advisory only — see [normalizeCode]. */
    fun isValidCode(code: String): Boolean =
        code.length == CODE_LENGTH && code.all { it in CODE_ALPHABET }

    /**
     * Trim only — deliberately **not** upper-cased.
     *
     * The relay compares codes byte-for-byte after trimming (`signaling_server.cpp`, the
     * `join` branch), and a session can carry arbitrary extra codes as aliases, including
     * a lower-case session password. Upper-casing here would silently address a different
     * session, so `abc123` and `ABC123` must stay distinct exactly as they are upstream.
     */
    fun normalizeCode(raw: String): String = raw.trim()

    /**
     * Build the invite link the desktop's "Copy Session Link" produces.
     *
     * Both values are percent-encoded with the RFC 3986 unreserved set and **upper-case**
     * hex, matching `UrlEncodeComponent` upstream — lower-case escapes would still parse,
     * but the links would not compare equal between the two builds.
     */
    /**
     * Delegates to [Invites.build] rather than formatting a second time.
     *
     * Two independent builders is how the desktop ended up with divergent copies, and this
     * one had already drifted: it appended `&url=` unconditionally, so a host with no
     * advertised address produced `…&url=`, which is a present-but-empty URL and therefore
     * rejected by our own parser.
     */
    fun inviteLink(code: String, url: String): String = Invites.build(code, url)

    private const val HEX_DIGITS = "0123456789ABCDEF"

    private fun urlEncode(raw: String): String = buildString {
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val c = value.toChar()
            val unreserved = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                c == '-' || c == '_' || c == '.' || c == '~'
            if (unreserved) {
                append(c)
            } else {
                append('%')
                append(HEX_DIGITS[(value shr 4) and 0xF])
                append(HEX_DIGITS[value and 0xF])
            }
        }
    }

    /** Generate a session code in the upstream alphabet. */
    fun generateCode(random: kotlin.random.Random = kotlin.random.Random.Default): String =
        buildString(CODE_LENGTH) {
            repeat(CODE_LENGTH) { append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)]) }
        }

    /**
     * Truncate a display name to at most [MAX_NAME_BYTES] UTF-8 bytes, never splitting a
     * character.
     *
     * The C++ server does `name.resize(64)` on a byte string, which can cut a multi-byte
     * sequence in half and then throws when the roster is serialised. Truncating on a
     * codepoint boundary keeps the same limit without inheriting the bug — which matters
     * for any non-Latin nickname, where 64 bytes is far fewer than 64 characters.
     */
    fun truncateName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return trimmed
        var end = trimmed.length
        while (end > 0) {
            val candidate = trimmed.substring(0, end)
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return candidate
            end--
        }
        return ""
    }
}
