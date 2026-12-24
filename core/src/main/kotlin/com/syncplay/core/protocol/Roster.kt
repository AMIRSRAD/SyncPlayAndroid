package com.syncplay.core.protocol

/** Turns a `peer_update` into "everyone except me". */
object Roster {

    /**
     * A guest sees the host plus the other guests; a host sees only guests.
     *
     * `names` includes every guest, so a guest drops exactly **one** entry matching its own
     * name. Dropping every match would hide somebody who shares it. A host is not in
     * `names`, and must not list itself through `hostName` either.
     */
    fun others(update: Incoming.PeerUpdate, self: String, hosting: Boolean): List<String> {
        val guests = update.names.map { it.ifEmpty { Wire.ANONYMOUS_PEER } }
        if (hosting) return guests
        val others = guests.toMutableList().apply { remove(self) }
        return if (update.host) listOf(update.hostName.ifEmpty { Wire.ANONYMOUS_HOST }) + others else others
    }
}
