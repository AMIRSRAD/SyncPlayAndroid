package com.syncplay.android.media

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.syncplay.core.sync.HostFile
import com.syncplay.core.sync.HostSyncSession
import com.syncplay.core.sync.HostTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the real ExoPlayer reports right after a seek.
 *
 * mpv keeps returning the old position until a seek lands, which once made a paused desktop
 * host send guests to the wrong place. Hosting here relies on ExoPlayer answering with the
 * target at once, so that is checked against the player itself rather than assumed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ExoPlayerEngineTest {

    private val engine = ExoPlayerEngine(ApplicationProvider.getApplicationContext())
    private val video = Uri.parse("asset:///does-not-matter.mp4")
    private val sent = mutableListOf<Pair<Double, Boolean>>()

    private val host = HostSyncSession(
        engine,
        object : HostTransport {
            override fun sendState(time: Double, playing: Boolean, speed: Double, seq: Long, lat: Double) {
                sent += time to playing
            }
            override fun sendFile(size: Long, duration: Double, hash: String) = Unit
            override fun sendOpenUrl(url: String, repeat: Boolean) = Unit
        },
    ).apply {
        transportReady = true
        setLocalFile(HostFile(1, 0.0, "url:x"))
    }

    @After
    fun tearDown() = engine.release()

    @Test
    fun `a paused host's seek is broadcast with the new position`() {
        engine.load(video)
        host.onRosterUpdate(1, 0.0)
        sent.clear()

        engine.seek(1_234.5)
        host.notifyLocalAction(0.0)
        host.onIntent("seek", 60.0, 0.0)
        host.onIntent("seek_delta", 5.0, 0.0)

        assertEquals(listOf(1_234.5 to false, 60.0 to false, 65.0 to false), sent)
    }

    @Test
    fun `reloading for subtitles never reports the start`() {
        engine.load(video, startPositionSeconds = 3_600.0)
        engine.play()
        host.onRosterUpdate(1, 0.0)
        sent.clear()

        // Both run to completion on the main thread, so no broadcast can fall in between.
        engine.reloadWithSubtitle(video, SubtitleSource(Uri.parse("asset:///s.srt"), "s.srt"))
        host.sendStateNow(0.0)

        assertEquals(listOf(3_600.0 to true), sent)
        assertFalse(engine.isBuffering)
    }
}
