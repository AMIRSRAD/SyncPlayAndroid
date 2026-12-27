package com.syncplay.core.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The 1.3.1 additions a client has to understand. */
class JoiningTest {

    @Test
    fun `join carries a host key only when there is one`() {
        assertFalse("hostKey" in MessageCodec.join("ABC234", "guest", "relay", "Me"))
        assertTrue("\"hostKey\":\"k\"" in MessageCodec.join("ABC234", "host", "relay", "Me", "k"))
    }

    @Test
    fun `join_error decodes, with or without a reason`() {
        assertEquals(
            Incoming.JoinError("unknown_code"),
            MessageCodec.decode("""{"type":"join_error","reason":"unknown_code"}"""),
        )
        assertEquals(Incoming.JoinError(""), MessageCodec.decode("""{"type":"join_error"}"""))
    }

    @Test
    fun `refusals are explained`() {
        assertTrue(JoinRefusal.message("unknown_code", wasIn = false).startsWith("No session with that code"))
        assertTrue(JoinRefusal.message("unknown_code", wasIn = true).contains("Ask the host for the new code"))
        assertEquals("The host removed you from the session.", JoinRefusal.message("removed", wasIn = true))
        assertTrue(JoinRefusal.message("too_many_attempts", wasIn = false).startsWith("Too many wrong codes"))
        assertEquals("The host refused the connection.", JoinRefusal.message("not_host", wasIn = false))
        assertEquals("The host refused the connection.", JoinRefusal.message("something_new", wasIn = true))
    }

    @Test
    fun `a desktop 2 code is accepted with or without its dash`() {
        assertEquals("K7M2QX4P", Wire.normalizeCode(" K7M2-QX4P "))
        assertTrue(Wire.isValidCode(Wire.normalizeCode("K7M2-QX4P")))
        assertEquals("K7M2QX4P", Wire.normalizeCode("K7M2QX4P"))
        // Not the shape of a generated code, so a password: the dash belongs to it.
        assertEquals("movie-night", Wire.normalizeCode("movie-night"))
        assertEquals("AB-CD", Wire.normalizeCode("AB-CD"))
    }

    @Test
    fun `what desktop 2 adds to known messages is ignored`() {
        assertEquals(
            Incoming.State(time = 5.0, playing = true, speed = 1.0, seq = 9, lat = 0.0),
            MessageCodec.decode(
                """{"type":"state","timestamp":5,"playing":true,"speed":1,"seq":9,"lat":0,"at":123.5,"act":"seek","by":"Sara","byPid":"0a","val":5,"pid":"0b"}""",
            ),
        )
        assertEquals(Incoming.Ignored("countdown"), MessageCodec.decode("""{"type":"countdown","at":1}"""))
    }

    @Test
    fun `the code is sent as typed and looked up without case`() {
        assertEquals("Movie Night", Wire.normalizeCode(" Movie Night "))
        assertEquals(Wire.codeKey("MOVIE NIGHT"), Wire.codeKey(" Movie Night"))
    }

    @Test
    fun `open_url marks repeats and leaves the flag out otherwise`() {
        assertFalse("repeat" in MessageCodec.openUrl("C", "u"))
        assertEquals(Incoming.OpenUrl("u", repeat = true), MessageCodec.decode(MessageCodec.openUrl("C", "u", true)))
        assertEquals(Incoming.OpenUrl("u", repeat = false), MessageCodec.decode(MessageCodec.openUrl("C", "u")))
    }

    @Test
    fun `a repeated offer asks once`() {
        val offers = StreamOffers()
        assertTrue(offers.shouldPrompt(Incoming.OpenUrl("a", repeat = true)), "a newcomer has not been asked")
        assertFalse(offers.shouldPrompt(Incoming.OpenUrl("a", repeat = true)))
        assertTrue(offers.shouldPrompt(Incoming.OpenUrl("a")), "the host chose it again")
        assertTrue(offers.shouldPrompt(Incoming.OpenUrl("b", repeat = true)), "a different link")
        offers.forget()
        assertTrue(offers.shouldPrompt(Incoming.OpenUrl("b", repeat = true)), "a new session")
    }

    @Test
    fun `an unusable offer is neither shown nor remembered`() {
        val offers = StreamOffers()
        assertFalse(offers.shouldPrompt(Incoming.OpenUrl("")))
        assertFalse(offers.shouldPrompt(Incoming.OpenUrl("x".repeat(Wire.MAX_URL_LENGTH + 1))))
    }

    @Test
    fun `a guest sees the host and the other guests, a host only guests`() {
        val update = Incoming.PeerUpdate(host = true, guests = 3, names = listOf("Me", "", "Me"), hostName = "Boss")
        assertEquals(listOf("Boss", "Guest", "Me"), Roster.others(update, "Me", hosting = false))
        assertEquals(listOf("Me", "Guest", "Me"), Roster.others(update, "Boss", hosting = true))
        assertEquals(
            emptyList(),
            Roster.others(Incoming.PeerUpdate(true, 0, emptyList(), "Boss"), "Boss", hosting = true),
        )
    }

    @Test
    fun `a name is cut to 64 bytes without splitting a character`() {
        assertEquals("x".repeat(62), Wire.truncateName("x".repeat(62) + "😀"))
        assertEquals("س".repeat(32), Wire.truncateName("س".repeat(40)))
    }
}
