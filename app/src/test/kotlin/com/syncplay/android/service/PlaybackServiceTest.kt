package com.syncplay.android.service

import android.content.Context
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlaybackServiceTest {

    @Test
    fun `holds Wi-Fi awake for as long as it runs`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val wifi = shadowOf(context.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        val service = Robolectric.buildService(PlaybackService::class.java).create()

        service.startCommand(0, 1).startCommand(0, 2)
        assertEquals(1, wifi.activeLockCount)

        service.destroy()
        assertEquals(0, wifi.activeLockCount)
    }
}
