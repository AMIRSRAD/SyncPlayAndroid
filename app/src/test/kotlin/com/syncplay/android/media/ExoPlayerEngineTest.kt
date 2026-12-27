package com.syncplay.android.media

import android.net.Uri
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.test.core.app.ApplicationProvider
import com.syncplay.core.sync.HostFile
import com.syncplay.core.sync.HostSyncSession
import com.syncplay.core.sync.HostTransport
import com.syncplay.core.sync.SyncEngine
import com.syncplay.core.sync.SyncState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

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

    /**
     * Our copy ends before the host's, and the host plays on. The desktop used to start such a
     * film again from the beginning.
     */
    @Test
    fun `a film that has ended is not started again by a host that plays on`() {
        engine.player.setMediaSource(SilenceMediaSource(5_000_000))
        engine.player.prepare()
        engine.seek(4.8)
        engine.play()
        runUntil { engine.player.playbackState == Player.STATE_ENDED }

        val sync = SyncEngine(engine)
        val positions = mutableListOf<Double>()
        engine.player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                positions += engine.currentTime()
            }
        })
        // Past our end by a little, then by more than it takes to seek. Paused in between, too.
        for (second in 0..5) {
            sync.applyState(SyncState(5.1 + second, playing = second != 3, 1.0, 0), false)
            repeat(20) { runMain() }
            positions += engine.currentTime()
        }
        assertTrue("went back: $positions", positions.all { it > 4.5 })
    }

    private fun runMain() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        Thread.sleep(5)
    }

    private fun runUntil(done: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { "state ${engine.player.playbackState} at ${engine.currentTime()}, ${engine.player.playerError}" }
            runMain()
        }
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
