package com.syncplay.android

import android.app.Application
import com.syncplay.android.session.SessionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Holds the single [SessionController] for the process.
 *
 * It lives here rather than in the Activity so a rotation, or the Activity being
 * destroyed while the foreground service keeps playing, never tears down the session.
 */
class SyncPlayApp : Application() {

    // Dispatchers.Main.immediate keeps relay callbacks and sync state on one thread.
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val controller: SessionController by lazy { SessionController(this, scope) }
}
