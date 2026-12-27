package com.syncplay.core.protocol

/** What to tell the user when joining ends in failure. Same wording as the desktop. */
object JoinRefusal {
    const val UNREACHABLE = "Could not reach the host. Check the address, or ask for a new link."

    /**
     * @param reason `join_error.reason`
     * @param wasIn true if this session had accepted us before, so the code did work once
     */
    fun message(reason: String, wasIn: Boolean): String = when (reason) {
        Wire.JoinError.UNKNOWN_CODE ->
            // The host may have opened another session, or only changed the code of this one.
            if (wasIn) "This code no longer works. Ask the host for the new code or link."
            else "No session with that code. Check the code with the host."
        Wire.JoinError.TOO_MANY_ATTEMPTS -> "Too many wrong codes. Try again in 5 minutes."
        Wire.JoinError.REMOVED -> "The host removed you from the session."
        Wire.JoinError.CLOSED -> "The host closed the session."
        Wire.JoinError.DECLINED -> "The host did not let you in."
        Wire.JoinError.ROOM_FULL -> "This session is full."
        else -> "The host refused the connection."
    }
}
