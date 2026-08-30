package com.syncplay.core.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

/** A link copied from a real desktop session, reported as rejected. */
class RealLinkTest {

    private val reported = "syncplay://join?code=ZJHMEX&url=ws%3A%2F%2F192.168.0.132%3A49152"

    @Test
    fun `the reported link parses`() {
        val invite = Invites.parse(reported)
        assertEquals("ZJHMEX", invite?.code)
        assertEquals("ws://192.168.0.132:49152", invite?.url)
    }

    @Test
    fun `survives the damage a clipboard round-trip can add`() {
        val variants = mapOf(
            "leading and trailing spaces" to "  $reported  ",
            "trailing newline" to "$reported\n",
            "trailing CRLF" to "$reported\r\n",
            "wrapped in quotes" to "\"$reported\"",
            "non-breaking space around" to "\u00A0$reported\u00A0",
            "zero-width space leading" to "\u200B$reported",
            "zero-width joiner trailing" to "$reported\u200D",
            "bidi mark leading" to "\u200F$reported",
        )
        val failures = variants.filter { (_, text) -> Invites.parse(text) == null }.keys
        assertEquals(emptySet(), failures, "these paste variants were rejected")
    }
}
