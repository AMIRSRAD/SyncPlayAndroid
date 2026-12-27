package com.syncplay.android.net

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue

/** Answers each new connection with the next of [replies], for what the real relay won't do on cue. */
class FakeRelay : AutoCloseable {
    val replies = ConcurrentLinkedQueue<String>()
    private val open = ConcurrentLinkedQueue<DefaultWebSocketServerSession>()

    private val engine = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        install(WebSockets)
        routing {
            webSocket("/{...}") {
                open += this
                replies.poll()?.let { send(Frame.Text(it)) }
                incoming.consumeEach { }
            }
        }
    }.also { it.start(wait = false) }

    val port: Int = runBlocking { engine.resolvedConnectors().first().port }

    fun dropAll() {
        while (true) (open.poll() ?: return).cancel()
    }

    /** The last word, then the end of the connection, as close together as they can be. */
    fun sayAndClose(text: String) = runBlocking {
        open.poll()!!.run {
            send(Frame.Text(text))
            close()
        }
    }

    override fun close() = engine.stop(0, 0)

    companion object {
        const val WELCOME = """{"type":"peer_update","host":true,"guests":1,"names":["Me"],"hostName":"H"}"""
        const val BLOCKED = """{"type":"join_error","reason":"too_many_attempts"}"""
    }
}
