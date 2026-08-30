package com.syncplay.android

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.syncplay.android.session.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tapped invite must never join on its own.
 *
 * The intent-filter is browsable, so any web page, message or QR code can fire one of
 * these. Joining hands the far end control of playback on this device and discloses the
 * nickname to it, so the only acceptable behaviour is to ask first.
 *
 * Needs a device or emulator. `assembleDebugAndroidTest` compiles it without one.
 */
@RunWith(AndroidJUnit4::class)
class InviteConfirmationTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private val app: SyncPlayApp
        get() = ApplicationProvider.getApplicationContext()

    private fun inviteIntent(link: String) =
        Intent(Intent.ACTION_VIEW, Uri.parse(link)).apply {
            setPackage(ApplicationProvider.getApplicationContext<SyncPlayApp>().packageName)
        }

    @Test
    fun aValidLinkAsksBeforeJoining() {
        val link = "syncplay://join?code=AB12CD&url=ws%3A%2F%2F10.255.255.1%3A49152"

        ActivityScenario.launch<MainActivity>(inviteIntent(link)).use {
            compose.waitForIdle()

            // The dialog is up, and it names both things the user needs to judge the risk.
            compose.onNodeWithText("Join this session?").assertIsDisplayed()
            compose.onNodeWithText("Code: AB12CD").assertIsDisplayed()
            compose.onNodeWithText("Host: ws://10.255.255.1:49152").assertIsDisplayed()

            // The important half: nothing has connected. A dialog that appears *after* the
            // join has already started would still pass a "dialog is shown" assertion.
            assertEquals(ConnectionState.IDLE, app.controller.state.value.connection)
        }
    }

    @Test
    fun dismissingTheDialogDoesNotJoin() {
        val link = "syncplay://join?code=AB12CD&url=ws%3A%2F%2F10.255.255.1%3A49152"

        ActivityScenario.launch<MainActivity>(inviteIntent(link)).use {
            compose.waitForIdle()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()

            assertEquals(ConnectionState.IDLE, app.controller.state.value.connection)
        }
    }

    @Test
    fun anInvalidLinkExplainsItselfAndDoesNotJoin() {
        // A scheme the client will not dial. The app should say so rather than opening to
        // an ordinary home screen with no explanation.
        val link = "syncplay://join?code=AB12CD&url=file%3A%2F%2F%2FC%3A%2Fevil"

        ActivityScenario.launch<MainActivity>(inviteIntent(link)).use {
            compose.waitForIdle()

            compose.onNodeWithText("Can't use that link").assertIsDisplayed()
            assertEquals(ConnectionState.IDLE, app.controller.state.value.connection)
        }
    }
}
