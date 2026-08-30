package com.syncplay.android.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Looks up this device's public address, for an invite link that works off the LAN.
 *
 * **Only ever call this from an explicit user action.** It reveals the user's IP address
 * to a third party, so it must not run at startup, on a timer, or speculatively — the
 * desktop build takes the same position. The endpoints match the ones upstream uses
 * (`core/public_ip.cpp`), IPv4 first, because the port-forwarding advice that accompanies
 * the link only applies to IPv4.
 */
object PublicIp {

    private val ENDPOINTS = listOf(
        "https://api4.ipify.org",
        "https://api.ipify.org",
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    /** The address, or null if it could not be determined. Never throws. */
    suspend fun lookup(): String? = withContext(Dispatchers.IO) {
        for (endpoint in ENDPOINTS) {
            val body = runCatching {
                http.newCall(Request.Builder().url(endpoint).build()).execute().use { response ->
                    if (response.isSuccessful) response.body?.string()?.trim() else null
                }
            }.getOrNull()

            // The response is echoed straight into a URL, so anything that is not
            // plausibly a bare address is discarded rather than trusted.
            if (body != null && body.isNotEmpty() && body.length <= 64 && looksLikeAddress(body)) {
                return@withContext body
            }
        }
        null
    }

    /**
     * Build the internet invite link.
     *
     * The port is taken from the *advertised* URL, not from configuration: when the
     * preferred port is busy the relay binds a different one, and the configured value
     * would then be wrong.
     */
    fun linkFor(code: String, publicAddress: String, advertisedUrl: String): String {
        val port = portOf(advertisedUrl) ?: com.syncplay.core.protocol.Wire.DEFAULT_PORT
        // An IPv6 literal must be bracketed inside a URL authority, or its colons are read
        // as a port separator. Some echo services answer with IPv6 even when v4 exists.
        val host = if (publicAddress.contains(':')) "[$publicAddress]" else publicAddress
        return com.syncplay.core.protocol.Invites.build(code, "ws://$host:$port")
    }

    private fun portOf(url: String): Int? {
        val colon = url.lastIndexOf(':')
        if (colon < 0) return null
        val digits = url.substring(colon + 1).takeWhile { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun looksLikeAddress(text: String): Boolean =
        text.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' || it in 'A'..'F' }
}
