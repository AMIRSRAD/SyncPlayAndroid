package com.syncplay.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

class MessageCodecTest {

    private fun obj(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    // ------------------------------------------------------------------ decoding

    @Test
    fun `decodes a state frame`() {
        val m = MessageCodec.decode(
            """{"type":"state","code":"ABC234","timestamp":123.5,"playing":true,"speed":1.0,"seq":42,"lat":0.03}"""
        )
        assertIs<Incoming.State>(m)
        assertEquals(123.5, m.time)
        assertTrue(m.playing)
        assertEquals(1.0, m.speed)
        assertEquals(42L, m.seq)
        assertEquals(0.03, m.lat)
    }

    @Test
    fun `state defaults are safe when fields are absent`() {
        val m = MessageCodec.decode("""{"type":"state"}""")
        assertIs<Incoming.State>(m)
        assertEquals(0.0, m.time)
        assertEquals(false, m.playing)
        assertEquals(1.0, m.speed, "speed must default to 1x, not 0")
        assertEquals(0L, m.seq)
    }

    @Test
    fun `decodes a local file identity`() {
        val m = MessageCodec.decode(
            """{"type":"file","size":734003200,"duration":5423.1,"hash":"a1b2c3"}"""
        )
        assertIs<Incoming.FileInfo>(m)
        assertEquals(734003200L, m.size)
        assertEquals(5423.1, m.duration)
        assertEquals(false, m.isUrlSource)
        assertNull(m.sourceUrl)
    }

    @Test
    fun `recognises a url source`() {
        val m = MessageCodec.decode(
            """{"type":"file","size":1,"duration":0.0,"hash":"url:https://example.com/a.m3u8"}"""
        )
        assertIs<Incoming.FileInfo>(m)
        assertTrue(m.isUrlSource)
        assertEquals("https://example.com/a.m3u8", m.sourceUrl)
    }

    @Test
    fun `decodes chat with structured identity`() {
        val m = MessageCodec.decode(
            """{"type":"chat","text":"hello","sender":"Amir","id":"m-1"}"""
        )
        assertIs<Incoming.Chat>(m)
        assertEquals("hello", m.text)
        assertEquals("Amir", m.sender)
        assertEquals("m-1", m.id)
    }

    @Test
    fun `decodes peer update including the roster`() {
        val m = MessageCodec.decode(
            """{"type":"peer_update","host":true,"guests":2,"names":["Amir","Sara"],"hostName":"PC"}"""
        )
        assertIs<Incoming.PeerUpdate>(m)
        assertTrue(m.host)
        assertEquals(2, m.guests)
        assertEquals(listOf("Amir", "Sara"), m.names)
        assertEquals("PC", m.hostName)
    }

    @Test
    fun `peer update tolerates a missing roster`() {
        // Older hosts sent only host/guests.
        val m = MessageCodec.decode("""{"type":"peer_update","host":true,"guests":1}""")
        assertIs<Incoming.PeerUpdate>(m)
        assertEquals(emptyList(), m.names)
        assertEquals("", m.hostName)
    }

    @Test
    fun `decodes buffering`() {
        val m = MessageCodec.decode("""{"type":"buffering","sender":"Sara","active":true}""")
        assertIs<Incoming.Buffering>(m)
        assertEquals("Sara", m.sender)
        assertTrue(m.active)
    }

    @Test
    fun `decodes pong`() {
        val m = MessageCodec.decode("""{"type":"pong","t":1234567.0}""")
        assertIs<Incoming.Pong>(m)
        assertEquals(1234567.0, m.t)
    }

    @Test
    fun `unknown types degrade to Ignored`() {
        val m = MessageCodec.decode("""{"type":"relay_voice_frame","data":"AAAA"}""")
        assertIs<Incoming.Ignored>(m)
        assertEquals("relay_voice_frame", m.type)
    }

    @Test
    fun `malformed input returns null instead of throwing`() {
        assertNull(MessageCodec.decode("not json"))
        assertNull(MessageCodec.decode(""))
        assertNull(MessageCodec.decode("[1,2,3]"))
        assertNull(MessageCodec.decode("""{"no":"type"}"""))
    }

    @Test
    fun `tolerates numeric booleans from a lenient peer`() {
        val m = MessageCodec.decode("""{"type":"state","playing":1,"timestamp":5.0}""")
        assertIs<Incoming.State>(m)
        assertTrue(m.playing)
    }

    @Test
    fun `tolerates a stringified number`() {
        val m = MessageCodec.decode("""{"type":"state","timestamp":"12.5","seq":"7"}""")
        assertIs<Incoming.State>(m)
        assertEquals(12.5, m.time)
        assertEquals(7L, m.seq)
    }

    // ------------------------------------------------------------------ encoding

    @Test
    fun `join carries the name field`() {
        // join.name was undocumented on the Windows side but is required for the roster.
        val o = obj(MessageCodec.join("ABC234", Wire.ROLE_GUEST, Wire.MODE_RELAY, "Amir"))
        assertEquals("join", o.text("type"))
        assertEquals("ABC234", o.text("code"))
        assertEquals("guest", o.text("role"))
        assertEquals("relay", o.text("mode"))
        assertEquals("Amir", o.text("name"))
    }

    @Test
    fun `ping omits the code so it works before joining`() {
        val o = obj(MessageCodec.ping(987654L))
        assertEquals("ping", o.text("type"))
        assertTrue("code" !in o, "ping must not carry a code")
        assertEquals("987654", (o["t"] as JsonPrimitive).content)
    }

    @Test
    fun `playing is encoded as a real json boolean`() {
        // nlohmann's value<bool>() throws on a string, so a quoted "true" would break
        // the Windows peer rather than being quietly ignored.
        val o = obj(MessageCodec.buffering("ABC234", "Amir", true))
        val active = o["active"] as JsonPrimitive
        assertEquals(false, active.isString, "must not be quoted")
        assertEquals("true", active.content)
    }

    @Test
    fun `intent encodes action and numeric value`() {
        val o = obj(MessageCodec.intent("ABC234", Wire.Intent.SEEK, 42.5))
        assertEquals("intent", o.text("type"))
        assertEquals("seek", o.text("action"))
        val v = o["value"] as JsonPrimitive
        assertEquals(false, v.isString)
        assertEquals(42.5, v.content.toDouble())
    }

    @Test
    fun `chat round-trips through decode`() {
        val encoded = MessageCodec.chat("ABC234", "hi there", "Amir", "id-9")
        val decoded = MessageCodec.decode(encoded)
        assertIs<Incoming.Chat>(decoded)
        assertEquals("hi there", decoded.text)
        assertEquals("Amir", decoded.sender)
        assertEquals("id-9", decoded.id)
    }

    @Test
    fun `chat escapes characters that would break the frame`() {
        val encoded = MessageCodec.chat("ABC234", "he said \"hi\"\nnewline", "A\\B", "id")
        val decoded = MessageCodec.decode(encoded)
        assertIs<Incoming.Chat>(decoded)
        assertEquals("he said \"hi\"\nnewline", decoded.text)
        assertEquals("A\\B", decoded.sender)
    }

    @Test
    fun `unicode survives the round trip`() {
        val decoded = MessageCodec.decode(MessageCodec.chat("ABC234", "سلام 👋", "امیر", "id"))
        assertIs<Incoming.Chat>(decoded)
        assertEquals("سلام 👋", decoded.text)
        assertEquals("امیر", decoded.sender)
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.content
}

class ChatFallbackTest {

    @Test
    fun `splits a legacy prefixed message`() {
        val (sender, text) = ChatFallback.split("Amir: hello there")
        assertEquals("Amir", sender)
        assertEquals("hello there", text)
    }

    @Test
    fun `splits on the first separator so messages may contain one`() {
        val (sender, text) = ChatFallback.split("Amir: look: this")
        assertEquals("Amir", sender)
        assertEquals("look: this", text)
    }

    @Test
    fun `falls back to anonymous when there is no prefix`() {
        val (sender, text) = ChatFallback.split("just a message")
        assertEquals(Wire.ANONYMOUS_PEER, sender)
        assertEquals("just a message", text)
    }
}

class WireTest {

    @Test
    fun `accepts a well-formed code`() {
        assertTrue(Wire.isValidCode("ABC234"))
    }

    @Test
    fun `rejects ambiguous characters excluded from the alphabet`() {
        assertEquals(false, Wire.isValidCode("ABC01I"), "0, 1, O and I are excluded")
        assertEquals(false, Wire.isValidCode("ABCO23"))
    }

    @Test
    fun `rejects wrong lengths and lowercase`() {
        assertEquals(false, Wire.isValidCode("ABC23"))
        assertEquals(false, Wire.isValidCode("ABC2345"))
        assertEquals(false, Wire.isValidCode("abc234"))
    }

    @Test
    fun `normalizing trims but never changes case`() {
        // The relay compares codes byte-for-byte after trimming, and a session may be
        // addressed by an arbitrary lower-case alias or password. Upper-casing here would
        // silently address a different session, so case has to survive.
        assertEquals("abc234", Wire.normalizeCode("  abc234 "))
        assertEquals("ABC234", Wire.normalizeCode(" ABC234 "))
        assertEquals("my secret", Wire.normalizeCode("  my secret  "))
    }

    @Test
    fun `generated codes are always valid`() {
        repeat(200) {
            val code = Wire.generateCode()
            assertEquals(true, Wire.isValidCode(code), "generated $code should be valid")
        }
    }

    @Test
    fun `names are truncated to 64 utf-8 bytes on a character boundary`() {
        // The C++ resizes the byte string to 64, which can split a multi-byte character
        // and then throws when the roster is serialised. Persian and other non-Latin
        // names hit that long before 64 characters.
        val persian = "ن".repeat(40)          // 2 bytes each = 80 bytes
        val truncated = Wire.truncateName(persian)
        assertEquals(true, truncated.toByteArray(Charsets.UTF_8).size <= 64)
        assertEquals(32, truncated.length, "32 two-byte characters fit in 64 bytes")
        // And it must still be valid text, not a severed sequence.
        assertEquals(truncated, String(truncated.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test
    fun `short names pass through untouched apart from trimming`() {
        assertEquals("Ali", Wire.truncateName("  Ali  "))
    }

    @Test
    fun `invite links escape the url with upper-case hex`() {
        // Matches UrlEncodeComponent on the desktop, which the two builds must agree on.
        assertEquals(
            "syncplay://join?code=ABC234&url=ws%3A%2F%2F192.168.1.25%3A49152",
            Wire.inviteLink("ABC234", "ws://192.168.1.25:49152"),
        )
    }

    @Test
    fun `invite links round-trip through the deep-link parser`() {
        val link = Wire.inviteLink("ABC234", "ws://192.168.1.25:49152")
        val query = link.substringAfter('?')
        val params = query.split('&').associate {
            val (k, v) = it.split('=', limit = 2)
            k to java.net.URLDecoder.decode(v, "UTF-8")
        }
        assertEquals("ABC234", params["code"])
        assertEquals("ws://192.168.1.25:49152", params["url"])
    }
}
