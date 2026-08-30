package com.syncplay.core.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The agreed invite-link vectors, kept as a table so the contract is readable in one
 * place. Anything that changes parsing has to answer to this file.
 */
class InviteVectorsTest {

    private data class Vector(
        val name: String,
        val input: String,
        val code: String?,
        val url: String?,
    ) {
        val shouldAccept: Boolean get() = code != null
    }

    private val vectors = listOf(
        Vector(
            "percent-encoded url",
            "syncplay://join?code=AB12CD&url=ws%3A%2F%2F192.168.1.25%3A49152",
            "AB12CD", "ws://192.168.1.25:49152",
        ),
        Vector(
            "trailing slash is stripped",
            "syncplay://join?code=AB12CD&url=ws://192.168.1.25:49152/",
            "AB12CD", "ws://192.168.1.25:49152",
        ),
        Vector(
            "order-independent, scheme case preserved but accepted",
            "syncplay://join?url=WS%3A%2F%2FHost%3A49152&code=XY99ZZ",
            "XY99ZZ", "WS://Host:49152",
        ),
        Vector(
            "bracketed IPv6 authority survives intact",
            "syncplay://join?code=AB12CD&url=ws%3A%2F%2F%5B2a00%3A1a28%3A%3A1%5D%3A49152",
            "AB12CD", "ws://[2a00:1a28::1]:49152",
        ),
        Vector(
            "file scheme rejected",
            "syncplay://join?code=AB12CD&url=file%3A%2F%2F%2FC%3A%2Fevil",
            null, null,
        ),
        Vector(
            "javascript scheme rejected",
            "syncplay://join?code=AB12CD&url=javascript%3Aalert(1)",
            null, null,
        ),
        Vector(
            "embedded CRLF rejected",
            "syncplay://join?code=AB12CD&url=ws%3A%2F%2Fhost%0D%0AX%3A%201",
            null, null,
        ),
        Vector(
            "over-long url rejected",
            "syncplay://join?code=AB12CD&url=ws%3A%2F%2F" + "a".repeat(2050),
            null, null,
        ),
        Vector(
            "missing code rejected",
            "syncplay://join?url=ws%3A%2F%2Fhost%3A49152",
            null, null,
        ),
        Vector(
            "empty code rejected",
            "syncplay://join?code=&url=ws%3A%2F%2Fhost%3A49152",
            null, null,
        ),
        Vector(
            "no query rejected",
            "syncplay://join",
            null, null,
        ),
        Vector(
            "wrong host rejected",
            "syncplay://other?code=AB12CD",
            null, null,
        ),
    )

    @Test
    fun `every vector behaves as specified`() {
        val failures = mutableListOf<String>()

        for (v in vectors) {
            val result = Invites.parse(v.input)
            when {
                v.shouldAccept && result == null ->
                    failures += "${v.name}: expected accept, got reject"

                !v.shouldAccept && result != null ->
                    failures += "${v.name}: expected reject, got ${result.code} / ${result.url}"

                v.shouldAccept && result != null -> {
                    if (result.code != v.code) {
                        failures += "${v.name}: code was '${result.code}', expected '${v.code}'"
                    }
                    if (result.url != v.url) {
                        failures += "${v.name}: url was '${result.url}', expected '${v.url}'"
                    }
                }
            }
        }

        // Reported together: one run should show every disagreement, not just the first.
        if (failures.isNotEmpty()) {
            throw AssertionError("${failures.size} vector(s) failed:\n" + failures.joinToString("\n"))
        }
    }

    // ------------------------------------------------------- rules without a vector

    @Test
    fun `the join host must be exact, not merely a prefix`() {
        // The reference prefix-matches, so `joinXYZ` passes there. Deliberately stricter.
        assertNull(Invites.parse("syncplay://joinXYZ?code=AB12CD&url=ws://h:1"))
    }

    @Test
    fun `the prefix is matched case-sensitively`() {
        assertNull(Invites.parse("SYNCPLAY://JOIN?code=AB12CD&url=ws://h:1"))
    }

    @Test
    fun `a bare scheme with no authority is rejected`() {
        assertNull(Invites.parse("syncplay://join?code=AB12CD&url=ws%3A%2F%2F"))
    }

    @Test
    fun `a present but empty url is a failed validation, not an absent url`() {
        assertNull(Invites.parse("syncplay://join?code=AB12CD&url="))
    }

    @Test
    fun `duplicate keys take the last occurrence`() {
        val invite = Invites.parse("syncplay://join?code=FIRST1&code=LAST22&url=ws://h:1")
        assertEquals("LAST22", invite?.code)
    }

    @Test
    fun `unknown keys are ignored`() {
        val invite = Invites.parse("syncplay://join?x=1&code=AB12CD&y=2&url=ws://h:1&z=3")
        assertEquals("AB12CD", invite?.code)
        assertEquals("ws://h:1", invite?.url)
    }

    @Test
    fun `a malformed percent escape is left literal rather than dropped`() {
        // %ZZ is not a valid escape, and a truncated %A at the very end has nothing to
        // decode. Both stay as written instead of silently vanishing.
        assertEquals("a%ZZb", Invites.parse("syncplay://join?code=a%ZZb&url=ws://h:1")?.code)
        assertEquals("ab%A", Invites.parse("syncplay://join?code=ab%A&url=ws://h:1")?.code)
    }

    @Test
    fun `only the first equals splits a pair`() {
        // A percent-decoded value can legitimately contain more of them.
        val invite = Invites.parse("syncplay://join?code=AB12CD&url=ws%3A%2F%2Fh%3A1%3Fa%3Db")
        assertEquals("ws://h:1?a=b", invite?.url)
    }

    @Test
    fun `a tab in the url is rejected`() {
        assertNull(Invites.parse("syncplay://join?code=AB12CD&url=ws%3A%2F%2Fho%09st%3A1"))
    }

    @Test
    fun `a url exactly at the cap is accepted`() {
        // Guards the boundary in both directions: 2048 is allowed, 2049 is not.
        val host = "a".repeat(Wire.MAX_URL_LENGTH - "ws://".length)
        val atCap = "ws://$host"
        assertEquals(Wire.MAX_URL_LENGTH, atCap.length)
        assertEquals(atCap, Invites.parse("syncplay://join?code=AB12CD&url=ws%3A%2F%2F$host")?.url)
        assertNull(Invites.parse("syncplay://join?code=AB12CD&url=ws%3A%2F%2F${host}a"))
    }
}
