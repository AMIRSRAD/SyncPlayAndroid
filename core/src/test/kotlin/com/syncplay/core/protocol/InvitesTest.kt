package com.syncplay.core.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InvitesTest {

    private val realLink = "syncplay://join?code=ABC234&url=ws%3A%2F%2F192.168.1.25%3A49152"

    @Test
    fun `parses a link in the shape the desktop produces`() {
        val invite = Invites.parse(realLink)
        assertEquals("ABC234", invite?.code)
        assertEquals("ws://192.168.1.25:49152", invite?.url)
    }

    @Test
    fun `parses an unencoded link`() {
        val invite = Invites.parse("syncplay://join?code=XYZ789&url=ws://10.0.0.5:49152")
        assertEquals("XYZ789", invite?.code)
        assertEquals("ws://10.0.0.5:49152", invite?.url)
    }

    @Test
    fun `tolerates quotes whitespace and a trailing slash`() {
        // The shell hands over quoted arguments, and pasted text picks up whitespace.
        val invite = Invites.parse("  \"syncplay://join?code=ABC234&url=ws://h:49152/\"  ")
        assertEquals("ABC234", invite?.code)
        assertEquals("ws://h:49152", invite?.url)
    }

    @Test
    fun `parameter order does not matter`() {
        val invite = Invites.parse("syncplay://join?url=wss://h:8443&code=ABC234")
        assertEquals("ABC234", invite?.code)
        assertEquals("wss://h:8443", invite?.url)
    }

    @Test
    fun `decodes percent-encoded multi-byte characters`() {
        // Decoding must happen at the byte level: naive per-character decoding turns a
        // two-byte UTF-8 sequence into two mojibake characters.
        val invite = Invites.parse("syncplay://join?code=%D8%B3%D9%84%D8%A7%D9%85&url=ws://h:1")
        assertEquals("سلام", invite?.code)
    }

    @Test
    fun `plus decodes to a space, matching the desktop decoder`() {
        val invite = Invites.parse("syncplay://join?code=a+b&url=ws://h:1")
        assertEquals("a b", invite?.code)
    }

    @Test
    fun `rejects links that are not invites`() {
        assertNull(Invites.parse("https://example.com/join?code=ABC234&url=ws://h:1"))
        assertNull(Invites.parse("not a link at all"))
        assertNull(Invites.parse(""))
    }

    @Test
    fun `rejects a link with no query`() {
        assertNull(Invites.parse("syncplay://join"))
    }

    @Test
    fun `rejects a missing or empty code`() {
        assertNull(Invites.parse("syncplay://join?url=ws://h:49152"))
        assertNull(Invites.parse("syncplay://join?code=&url=ws://h:49152"))
    }

    @Test
    fun `rejects a url the relay client would coerce into http`() {
        // The danger: normalizeUrl turns a bare host:port into http://…, so an invite
        // could aim the client anywhere. A URL that is present must carry a real scheme.
        assertNull(Invites.parse("syncplay://join?code=ABC234&url=192.168.1.25:49152"))
        assertNull(Invites.parse("syncplay://join?code=ABC234&url=file:///etc/passwd"))
        assertNull(Invites.parse("syncplay://join?code=ABC234&url=javascript:alert(1)"))
    }

    @Test
    fun `accepts a code-only link, which the desktop produces when not hosting`() {
        // `buildInviteLink` in the Windows build appends `&url=` only when its own relay
        // is running, so a link copied from a machine that is itself a guest carries the
        // code alone. Rejecting that made real, correctly-formed links look invalid.
        val invite = Invites.parse("syncplay://join?code=ABC234")
        assertEquals("ABC234", invite?.code)
        assertEquals("", invite?.url)
        assertFalse(invite!!.hasUrl)
    }

    @Test
    fun `a present but empty url is rejected, unlike an absent one`() {
        // `url` supplied and empty is a failed validation. `url` omitted entirely is the
        // legitimate code-only link the desktop produces when it is not hosting.
        assertNull(Invites.parse("syncplay://join?code=ABC234&url="))
        assertFalse(Invites.parse("syncplay://join?code=ABC234")!!.hasUrl)
    }

    @Test
    fun `a link with a url reports that it has one`() {
        assertTrue(Invites.parse("syncplay://join?code=A&url=ws://h:49152")!!.hasUrl)
    }

    @Test
    fun `rejects an absurdly long url`() {
        val long = "ws://" + "h".repeat(Wire.MAX_URL_LENGTH + 10)
        assertNull(Invites.parse("syncplay://join?code=ABC234&url=$long"))
    }

    @Test
    fun `accepts every scheme the client can dial`() {
        listOf("ws", "wss", "http", "https").forEach { scheme ->
            assertTrue(
                Invites.isAcceptableRelayUrl("$scheme://host:49152"),
                "$scheme should be dialable",
            )
        }
        assertFalse(Invites.isAcceptableRelayUrl("ws://"))
        assertFalse(Invites.isAcceptableRelayUrl("://host"))
    }

    @Test
    fun `looksLikeInvite spots pasted text without fully parsing it`() {
        assertTrue(Invites.looksLikeInvite("  syncplay://join?code=A&url=ws://h:1 "))
        // Case-sensitive, matching parse: the two must agree on what looks like a link,
        // or the paste field would offer to handle something parse then refuses.
        assertFalse(Invites.looksLikeInvite("SYNCPLAY://JOIN?code=A"))
        assertFalse(Invites.looksLikeInvite("ws://192.168.1.25:49152"))
        assertFalse(Invites.looksLikeInvite("ABC234"))
    }

    @Test
    fun `build round-trips through parse`() {
        val link = Invites.build("ABC234", "ws://192.168.1.25:49152")
        val invite = Invites.parse(link)
        assertEquals("ABC234", invite?.code)
        assertEquals("ws://192.168.1.25:49152", invite?.url)
    }

    @Test
    fun `build round-trips a non-Latin nickname-style code`() {
        val link = Invites.build("سلام", "ws://h:1")
        assertEquals("سلام", Invites.parse(link)?.code)
    }
}
