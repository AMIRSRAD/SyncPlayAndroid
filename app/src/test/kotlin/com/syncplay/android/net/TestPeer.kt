package com.syncplay.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A bare WebSocket client that says exactly what a test tells it to. */
class TestPeer(port: Int) {
    val received = LinkedBlockingQueue<JsonObject>()
    val closed = CountDownLatch(1)

    private val opened = CountDownLatch(1)
    private val socket = http.newWebSocket(
        Request.Builder().url("http://127.0.0.1:$port").build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = opened.countDown()
            override fun onMessage(webSocket: WebSocket, text: String) {
                received += Json.parseToJsonElement(text).jsonObject
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                closed.countDown()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = closed.countDown()
        },
    )

    init {
        check(opened.await(5, TimeUnit.SECONDS)) { "could not connect" }
    }

    fun send(vararg fields: Pair<String, Any>) {
        val json = JsonObject(
            fields.associate { (key, value) ->
                key to when (value) {
                    is Number -> JsonPrimitive(value)
                    is Boolean -> JsonPrimitive(value)
                    else -> JsonPrimitive(value.toString())
                }
            },
        )
        check(socket.send(json.toString()))
    }

    fun join(code: String, role: String = "guest", name: String = "G", hostKey: String? = null) {
        val fields = arrayOf<Pair<String, Any>>("type" to "join", "code" to code, "role" to role, "name" to name)
        if (hostKey == null) send(*fields) else send(*fields, "hostKey" to hostKey)
    }

    /** Skips to the next message of [type] and returns it. */
    fun expect(type: String, timeoutMs: Long = 5_000): JsonObject {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        val skipped = mutableListOf<String>()
        while (true) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            val message = received.poll(left.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                ?: throw AssertionError("no $type; got $skipped")
            if (message.type == type) return message
            skipped += message.type
        }
    }

    /**
     * Everything that has arrived by now. A ping answered by the server proves it has dealt
     * with all we sent before, without guessing at a delay.
     */
    fun drain(): List<JsonObject> {
        send("type" to "ping", "t" to 1)
        val messages = mutableListOf<JsonObject>()
        while (true) {
            val next = received.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no pong")
            if (next.type == "pong") return messages
            messages += next
        }
    }

    fun close() = socket.close(1000, null)

    companion object {
        val http = OkHttpClient()
        val JsonObject.type: String get() = text("type")
        fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.content.orEmpty()
    }
}
