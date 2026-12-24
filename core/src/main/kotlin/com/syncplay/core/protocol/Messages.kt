package com.syncplay.core.protocol

/**
 * Messages arriving from the relay.
 *
 * Only the types a v1 guest acts on are modelled. Everything else — voice frames, file
 * share, and messages from future versions — decodes to [Ignored] rather than failing,
 * so an older or newer peer can never wedge the client.
 */
sealed interface Incoming {

    /** Authoritative playback state from the host. Wire type `state`. */
    data class State(
        val time: Double,
        val playing: Boolean,
        val speed: Double,
        val seq: Long,
        val lat: Double,
    ) : Incoming

    /**
     * Source identity for verification. Wire type `file`.
     *
     * For a shared stream URL, [size] is 1 and [hash] is `url:<link>` — content hashing
     * is meaningless when nobody holds the bytes locally.
     */
    data class FileInfo(
        val size: Long,
        val duration: Double,
        val hash: String,
    ) : Incoming {
        val isUrlSource: Boolean get() = hash.startsWith(Wire.URL_HASH_PREFIX)
        val sourceUrl: String? get() = if (isUrlSource) hash.removePrefix(Wire.URL_HASH_PREFIX) else null
    }

    /**
     * Host is sharing a stream URL; the guest prompts for consent. Wire type `open_url`.
     *
     * [repeat] marks a copy sent to everyone because somebody joined, not a new choice.
     */
    data class OpenUrl(val url: String, val repeat: Boolean = false) : Incoming

    /**
     * Chat message. Wire type `chat`.
     *
     * [sender] and [id] travel out of band. Peers older than that change send both empty
     * with the author glued into the text as `"nick: message"`; [ChatFallback] recovers
     * the author in that case so mixed-version sessions still read correctly.
     */
    data class Chat(
        val text: String,
        val sender: String,
        val id: String,
    ) : Incoming

    /** Ephemeral floating emoji. Wire type `reaction`. */
    data class Reaction(val emoji: String) : Incoming

    /** A peer's cache ran dry or recovered. Wire type `buffering`. */
    data class Buffering(val sender: String, val active: Boolean) : Incoming

    /** A guest asking the host to change playback. Wire type `intent`. */
    data class Intent(val action: String, val value: Double) : Incoming

    /** RTT probe echo. Wire type `pong`. */
    data class Pong(val t: Double) : Incoming

    /** The server refused our join. Wire type `join_error`. */
    data class JoinError(val reason: String) : Incoming

    /**
     * Presence. Wire type `peer_update`.
     *
     * [names] is the guest list as the server sees it, which **includes us**. Callers
     * must drop exactly one entry matching their own nickname — dropping every match
     * would hide a peer who happens to share the name.
     */
    data class PeerUpdate(
        val host: Boolean,
        val guests: Int,
        val names: List<String>,
        val hostName: String,
    ) : Incoming

    /** A known-but-unhandled or unrecognised message. Carries the type for logging. */
    data class Ignored(val type: String) : Incoming
}

/** Recovers the author from legacy `"nick: message"` chat text. */
object ChatFallback {
    private const val SEPARATOR = ": "

    /**
     * Splits a legacy chat line into sender and text.
     *
     * Only applied when the structured [Incoming.Chat.sender] is empty. Splits on the
     * first separator, so a *message* containing ": " survives; a legacy *nickname*
     * containing it does not, which is precisely why the structured field was added.
     */
    fun split(text: String): Pair<String, String> {
        val idx = text.indexOf(SEPARATOR)
        if (idx <= 0) return Wire.ANONYMOUS_PEER to text
        return text.substring(0, idx) to text.substring(idx + SEPARATOR.length)
    }
}
