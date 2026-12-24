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
            if (wasIn) "The host started a new session. Ask for the new code or link."
            else "No session with that code. Check the code with the host."
        Wire.JoinError.TOO_MANY_ATTEMPTS -> "Too many wrong codes. Try again in 5 minutes."
        else -> "The host refused the connection."
    }
}
