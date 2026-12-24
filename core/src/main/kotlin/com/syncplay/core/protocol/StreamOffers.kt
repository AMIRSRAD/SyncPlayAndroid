package com.syncplay.core.protocol

/**
 * Decides whether a host's `open_url` should prompt the user.
 *
 * The host re-sends its link to everyone whenever somebody joins. Those copies are marked
 * `repeat`; people who were already asked about that link must not be asked again. Without
 * the mark (a new choice by the host, or an older host) the user is always asked.
 */
class StreamOffers {
    private var last: String? = null

    fun shouldPrompt(offer: Incoming.OpenUrl): Boolean {
        if (offer.url.isEmpty() || offer.url.length > Wire.MAX_URL_LENGTH) return false
        if (offer.repeat && offer.url == last) return false
        last = offer.url
        return true
    }

    /** Call when leaving a session. A reconnect is not leaving. */
    fun forget() {
        last = null
    }
}
