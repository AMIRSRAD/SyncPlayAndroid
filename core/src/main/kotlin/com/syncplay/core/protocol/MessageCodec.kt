package com.syncplay.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Encodes and decodes relay frames.
 *
 * Encoding is strict about JSON types on purpose. The Windows peer reads fields with
 * nlohmann's `value<T>()`, which **throws on a type mismatch** rather than falling back
 * to the default — so sending `"playing": "true"` or a stringified number would break the
 * other end, not just be ignored. Booleans go out as booleans and numbers as numbers.
 *
 * Decoding is deliberately forgiving in the other direction: unknown types, missing
 * fields, and malformed frames degrade instead of throwing, so a future protocol
 * addition can never wedge this client.
 */
object MessageCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ---------------------------------------------------------------- decoding

    fun decode(raw: String): Incoming? {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        return when (val type = obj.string("type") ?: return null) {

            Wire.Type.STATE -> Incoming.State(
                time = obj.double("timestamp", 0.0),
                playing = obj.boolean("playing", false),
                speed = obj.double("speed", 1.0),
                seq = obj.long("seq", 0L),
                lat = obj.double("lat", 0.0),
            )

            Wire.Type.FILE -> Incoming.FileInfo(
                size = obj.long("size", 0L),
                duration = obj.double("duration", 0.0),
                hash = obj.string("hash").orEmpty(),
            )

            Wire.Type.OPEN_URL -> Incoming.OpenUrl(
                url = obj.string("url").orEmpty(),
                repeat = obj.boolean("repeat", false),
            )

            Wire.Type.JOIN_ERROR -> Incoming.JoinError(reason = obj.string("reason").orEmpty())

            Wire.Type.CHAT -> Incoming.Chat(
                text = obj.string("text").orEmpty(),
                sender = obj.string("sender").orEmpty(),
                id = obj.string("id").orEmpty(),
            )

            Wire.Type.REACTION -> Incoming.Reaction(emoji = obj.string("emoji").orEmpty())

            Wire.Type.BUFFERING -> Incoming.Buffering(
                sender = obj.string("sender").orEmpty(),
                active = obj.boolean("active", false),
            )

            // Only ever received while hosting: the relay routes intents to the host
            // alone, so a guest never sees one.
            Wire.Type.INTENT -> Incoming.Intent(
                action = obj.string("action").orEmpty(),
                value = obj.double("value", 0.0),
            )

            Wire.Type.PONG -> Incoming.Pong(t = obj.double("t", 0.0))

            Wire.Type.PEER_UPDATE -> Incoming.PeerUpdate(
                host = obj.boolean("host", false),
                guests = obj.long("guests", 0L).toInt(),
                names = obj.stringList("names"),
                hostName = obj.string("hostName").orEmpty(),
            )

            else -> Incoming.Ignored(type)
        }
    }

    // ---------------------------------------------------------------- encoding

    /** [hostKey] is the relay's secret for its own host client. Guests never send one. */
    fun join(code: String, role: String, mode: String, name: String, hostKey: String? = null): String =
        buildJsonObject {
            put("type", Wire.Type.JOIN)
            put("code", code)
            put("role", role)
            put("mode", mode)
            put("name", name)
            if (hostKey != null) put("hostKey", hostKey)
        }.toString()

    /**
     * RTT probe. Carries no `code` — this mirrors the C++ client and is what lets a ping
     * work before joining, so latency is already known when the first `state` lands.
     */
    fun ping(t: Long): String =
        buildJsonObject {
            put("type", Wire.Type.PING)
            put("t", t)
        }.toString()

    fun intent(code: String, action: String, value: Double): String =
        buildJsonObject {
            put("type", Wire.Type.INTENT)
            put("code", code)
            put("action", action)
            put("value", value)
        }.toString()

    // ------------------------------------------------------------- host-originated

    /**
     * Authoritative playback state.
     *
     * `timestamp` is the playback position in seconds — not a wall-clock time — and `lat`
     * is the host's own estimated one-way latency to the relay, which the guest adds its
     * half-RTT to when compensating.
     */
    fun state(
        code: String,
        time: Double,
        playing: Boolean,
        speed: Double,
        seq: Long,
        lat: Double,
    ): String =
        buildJsonObject {
            put("type", Wire.Type.STATE)
            put("code", code)
            put("timestamp", time)
            put("playing", playing)
            put("speed", speed)
            put("seq", seq)
            put("lat", lat)
        }.toString()

    /** Media identity, so guests can confirm they are watching the same thing. */
    fun file(code: String, size: Long, duration: Double, hash: String): String =
        buildJsonObject {
            put("type", Wire.Type.FILE)
            put("code", code)
            put("size", size)
            put("duration", duration)
            put("hash", hash)
        }.toString()

    fun openUrl(code: String, url: String, repeat: Boolean = false): String =
        buildJsonObject {
            put("type", Wire.Type.OPEN_URL)
            put("code", code)
            put("url", url)
            // Left out rather than sent as false, matching the desktop.
            if (repeat) put("repeat", true)
        }.toString()

    fun chat(code: String, text: String, sender: String, id: String): String =
        buildJsonObject {
            put("type", Wire.Type.CHAT)
            put("code", code)
            put("text", text)
            put("sender", sender)
            put("id", id)
        }.toString()

    fun reaction(code: String, emoji: String): String =
        buildJsonObject {
            put("type", Wire.Type.REACTION)
            put("code", code)
            put("emoji", emoji)
        }.toString()

    fun buffering(code: String, sender: String, active: Boolean): String =
        buildJsonObject {
            put("type", Wire.Type.BUFFERING)
            put("code", code)
            put("sender", sender)
            put("active", active)
        }.toString()

    // ---------------------------------------------------------------- helpers

    private fun JsonObject.primitive(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

    private fun JsonObject.string(key: String): String? = primitive(key)?.content

    private fun JsonObject.double(key: String, default: Double): Double {
        val p = primitive(key) ?: return default
        return p.doubleOrNull ?: p.content.toDoubleOrNull() ?: default
    }

    private fun JsonObject.long(key: String, default: Long): Long {
        val p = primitive(key) ?: return default
        p.longOrNull?.let { return it }
        p.content.toLongOrNull()?.let { return it }
        // A large `seq` can arrive in exponent form once it exceeds Long's exact range.
        return p.doubleOrNull?.toLong() ?: default
    }

    private fun JsonObject.boolean(key: String, default: Boolean): Boolean {
        val p = primitive(key) ?: return default
        p.booleanOrNull?.let { return it }
        // Tolerate 1/0 and "true"/"false" from any peer that is less strict than we are.
        return when (p.content.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> default
        }
    }

    private fun JsonObject.stringList(key: String): List<String> {
        val arr = runCatching { this[key]?.jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { (it as? JsonPrimitive)?.content }
    }
}
