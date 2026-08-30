package com.syncplay.core.sync

/**
 * The authoritative playback state as it travels on the wire.
 *
 * Mirrors `struct SyncState` in the Windows build. Note the wire field for [time] is
 * named `timestamp`, although it is a playback position in seconds, not a date.
 *
 * [seq] is a monotonic sequence number used for ordering and de-duplication. It is
 * `uint64_t` on the C++ side; Kotlin's [Long] is signed, but the host increments from 1
 * and would need to run for longer than the universe has existed to overflow into the
 * negative range, so the comparison stays sound.
 */
data class SyncState(
    val time: Double,
    val playing: Boolean,
    val speed: Double,
    val seq: Long,
)
