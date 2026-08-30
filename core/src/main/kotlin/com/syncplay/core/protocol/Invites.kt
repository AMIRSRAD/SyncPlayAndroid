package com.syncplay.core.protocol

/**
 * A session invite.
 *
 * [url] may be empty, and that is a normal link rather than a broken one: the desktop only
 * appends `&url=` when its own relay is running, so a link copied from a machine that is
 * itself a guest carries the code alone. The joiner supplies the address in that case,
 * exactly as the desktop does by falling back to its own server field.
 */
data class Invite(val code: String, val url: String) {
    val hasUrl: Boolean get() = url.isNotEmpty()
}

/**
 * `syncplay://` invite links, as produced by "Copy Session Link" on the desktop build.
 *
 * The format is `syncplay://join?code=<encoded>&url=<encoded>` — see `buildInviteLink` in
 * the Windows `src/main.cpp`. Parsing lives here, in pure Kotlin, because it is reached
 * from two very different places (an `ACTION_VIEW` intent and text pasted into the join
 * form) and both must accept exactly the same thing.
 */
object Invites {

    const val SCHEME = "syncplay"

    /**
     * The one accepted prefix, matched case-sensitively.
     *
     * The reference does a bare prefix match, so `syncplay://joinXYZ?…` passes there. That
     * laxness is deliberately not copied: the host must be exactly `join`, so a link is
     * either the one shape we understand or rejected outright.
     */
    private const val PREFIX = "syncplay://join"

    /** Schemes the relay client can actually dial. */
    private val ALLOWED_URL_SCHEMES = setOf("ws", "wss", "http", "https")

    /** Cheap check for "is the user trying to paste an invite", before doing real work. */
    fun looksLikeInvite(text: String): Boolean = tidy(text).startsWith(PREFIX)

    /**
     * Strip what a copy-paste adds but a human cannot see.
     *
     * Text copied in a right-to-left locale routinely carries a bidi control character —
     * a right-to-left mark, or an Arabic letter mark — at the front. Zero-width spaces and
     * a UTF-8 BOM travel the same way. All of them are zero-width, so the pasted link
     * looks *identical* to a correct one while failing a prefix match, which reads to the
     * user as the app rejecting a link that is plainly right there.
     *
     * These are formatting characters with no textual content, and neither a session code
     * nor a URL can legitimately contain one, so removing them everywhere is safe. A mark
     * that was deliberately percent-encoded still survives, because decoding happens after
     * this.
     */
    private fun tidy(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            val invisible = c == '﻿' ||
                c == '​' ||
                Character.getType(c) == Character.FORMAT.toInt()
            if (!invisible) append(c)
        }
    }.trim().trim('"').trim()

    /**
     * Parse an invite, returning null if it is not one or is not usable.
     *
     * The code is required. The URL is optional — see [Invite] — but when one *is* present
     * it must carry a scheme we are willing to dial, because an invite is untrusted input
     * arriving from a browsable intent-filter. A present-but-unusable URL is a rejection;
     * an absent one is not.
     */
    fun parse(raw: String): Invite? {
        // The shell can hand over a quoted argument, and pasted text picks up whitespace
        // and invisible formatting marks — see `tidy`.
        val text = tidy(raw)
        if (!text.startsWith(PREFIX)) return null

        // The host must be exactly `join`: after the prefix, only a query may follow.
        val afterPrefix = text.substring(PREFIX.length)
        if (afterPrefix.isEmpty() || afterPrefix[0] != '?') return null

        // A trailing slash or newline survives a copy-paste and must not land inside the
        // last value.
        val query = afterPrefix.substring(1).trimEnd('/', '\r', '\n')

        var code = ""
        var url = ""
        var sawUrlKey = false
        for (pair in query.split('&')) {
            // First `=` only: a percent-decoded value may legitimately contain more.
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq).lowercase()
            val value = urlDecode(pair.substring(eq + 1))
            // Last occurrence wins, matching the reference's straight assignment.
            when (key) {
                "code" -> code = value.trim()
                "url" -> {
                    sawUrlKey = true
                    url = value.trim()
                }
            }
        }

        if (code.isEmpty()) return null
        // A URL that is present must be usable. Absent is a different thing — the desktop
        // omits it whenever the copying machine is not itself hosting — and the caller
        // resolves that by falling back to the address already known.
        if (sawUrlKey && url.isEmpty()) return null
        if (url.isNotEmpty() && !isAcceptableRelayUrl(url)) return null
        return Invite(code = code, url = url)
    }

    /**
     * Why [parse] said no, in words for the user.
     *
     * "That isn't a SyncPlay invite link" is useless when the link looks correct — which
     * it does whenever the cause is invisible, or a rule the user cannot see. Naming the
     * failing rule turns a dead end into something they can act on.
     */
    fun describeRejection(raw: String): String {
        val text = tidy(raw)
        if (text.isEmpty()) return "There's nothing on the clipboard."
        if (!text.startsWith(PREFIX)) {
            return "That doesn't look like an invite link — it should begin with " +
                "syncplay://join"
        }

        val afterPrefix = text.substring(PREFIX.length)
        if (afterPrefix.isEmpty() || afterPrefix[0] != '?') {
            return "That link has no session details after syncplay://join"
        }

        // Re-read the parts so the reason names the specific failure.
        var code = ""
        var url = ""
        var sawUrlKey = false
        for (pair in afterPrefix.substring(1).trimEnd('/', '\r', '\n').split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            when (pair.substring(0, eq).lowercase()) {
                "code" -> code = urlDecode(pair.substring(eq + 1)).trim()
                "url" -> {
                    sawUrlKey = true
                    url = urlDecode(pair.substring(eq + 1)).trim()
                }
            }
        }

        if (code.isEmpty()) return "That link is missing the session code."
        if (sawUrlKey && url.isEmpty()) return "That link has an empty host address."
        if (url.isNotEmpty() && !isAcceptableRelayUrl(url)) {
            return "That link's host address isn't one this app can connect to: $url"
        }
        return "That invite link couldn't be read."
    }

    /** Build a link in the same shape the desktop produces, for sharing from Android. */
    fun build(code: String, url: String): String = buildString {
        append(PREFIX).append("?code=").append(urlEncode(code))
        if (url.isNotEmpty()) append("&url=").append(urlEncode(url))
    }

    /**
     * Reject anything the relay client would silently coerce.
     *
     * `RelayClient.normalizeUrl` turns an unrecognised string into `http://…`, so without
     * an explicit scheme check a link could point the client at an arbitrary host over an
     * arbitrary protocol.
     */
    fun isAcceptableRelayUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        // Bytes, not characters: the cap is a wire limit and a multi-byte host name would
        // otherwise slip past a length measured in code units.
        if (url.toByteArray(Charsets.UTF_8).size > Wire.MAX_URL_LENGTH) return false

        // No control characters anywhere. A decoded CR/LF would let a crafted link smuggle
        // extra lines into whatever the URL is later written into, and a TAB has no
        // business in an authority either.
        if (url.any { it == '\r' || it == '\n' || it == '\t' }) return false

        val separator = url.indexOf("://")
        if (separator <= 0) return false
        val scheme = url.substring(0, separator).lowercase()
        if (scheme !in ALLOWED_URL_SCHEMES) return false

        // Something has to follow the scheme, or there is no host to dial. Note this
        // deliberately does not parse the authority: a bracketed IPv6 literal such as
        // `ws://[2a00:1a28::1]:49152` must survive intact, brackets and inner colons.
        return url.length > separator + 3
    }

    /**
     * Percent-decoding, matching `UrlDecodeComponent` in the Windows build — including its
     * treatment of `+` as a space.
     *
     * Decoding is done at the byte level and only then converted to text, so a
     * percent-encoded multi-byte UTF-8 character survives instead of becoming two mojibake
     * characters. A nickname in a non-Latin script travels inside these links.
     */
    private fun urlDecode(input: String): String {
        val out = java.io.ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length) {
                val hi = hexValue(input[i + 1])
                val lo = hexValue(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (c == '+') {
                out.write(' '.code)
            } else {
                // Any character that was not encoded is written back as UTF-8.
                out.write(c.toString().toByteArray(Charsets.UTF_8))
            }
            i++
        }
        // Deliberately NOT ByteArrayOutputStream.toString(Charset): that overload is Java
        // 10, which Android only gained at API 33. It compiles against a modern compileSdk
        // and then throws NoSuchMethodError on every device below Android 13. The String
        // constructor has been there since the beginning.
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun urlEncode(input: String): String = buildString {
        for (byte in input.toByteArray(Charsets.UTF_8)) {
            val v = byte.toInt() and 0xFF
            val c = v.toChar()
            if (c.isLetterOrDigit() && v < 0x80 || c == '-' || c == '_' || c == '.' || c == '~') {
                append(c)
            } else {
                append('%').append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
        }
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private const val HEX = "0123456789ABCDEF"
}
