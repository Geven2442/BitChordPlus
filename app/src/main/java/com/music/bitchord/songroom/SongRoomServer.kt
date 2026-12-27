package com.music.bitchord.songroom

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * The web page guests open and the few calls it makes, served by the host phone
 * to its own network. Everything sits under `/r/<code>`: without the code from
 * the QR there is nothing here to see. [SongRoomDesk] does the answering.
 */
class SongRoomServer(
    private val code: String,
    private val desk: SongRoomDesk,
    private val page: () -> String,
) {
    private var server: EmbeddedServer<*, *>? = null

    /** The port it ended up on, or null when it couldn't start. */
    suspend fun start(): Int? {
        for (candidate in listOf(DEFAULT_PORT, 0)) {
            // CIO binds on a coroutine of its own, where "already in use" would
            // escape and take the app down, so the port is tried first (LanConnect).
            if (candidate != 0 && !portFree(candidate)) continue
            val started = runCatching {
                embeddedServer(CIO, port = candidate, host = "0.0.0.0") {
                    routing {
                        get("/r/{code}") { inRoom { sendPage() } }
                        listOf("state", "search").forEach { name -> get("/r/{code}/$name") { inRoom { pass(name) } } }
                        listOf("join", "add", "remove").forEach { name -> post("/r/{code}/$name") { inRoom { pass(name) } } }
                    }
                }.also { it.start(wait = false) }
            }.getOrNull() ?: continue
            server = started
            return started.engine.resolvedConnectors().firstOrNull()?.port
        }
        return null
    }

    fun stop() {
        server?.stop(200, 800)
        server = null
    }

    private suspend fun RoutingContext.inRoom(block: suspend ApplicationCall.() -> Unit) {
        call.response.header("Cache-Control", "no-store")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
        // This network's own devices only, whatever interface it arrived on.
        if (!isLocal(call.address()) || call.parameters["code"] != code) call.send(SongRoomDesk.fail(404, "gone")) else call.block()
    }

    private suspend fun ApplicationCall.sendPage() {
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src https: data:; " +
                "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )
        respondText(page(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }

    private suspend fun ApplicationCall.pass(name: String) {
        val length = request.contentLength() ?: 0L
        send(
            desk.answer(
                SongRoomDesk.Ask(
                    call = name,
                    from = address(),
                    token = request.headers[TOKEN_HEADER],
                    query = listOf("q", "v", "e").mapNotNull { key -> request.queryParameters[key]?.let { key to it } }.toMap(),
                    body = if (length in 1..SongRoomDesk.MAX_BODY) runCatching { receiveText() }.getOrNull() else null,
                ),
            ),
        )
    }

    private suspend fun ApplicationCall.send(answer: SongRoomDesk.Answer) =
        respondText(answer.body, ContentType.Application.Json.withCharset(Charsets.UTF_8), HttpStatusCode.fromValue(answer.status))

    private fun ApplicationCall.address(): String = request.local.remoteAddress

    private fun portFree(port: Int): Boolean = runCatching {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
        }
    }.isSuccess

    companion object {
        const val DEFAULT_PORT = 47820
        const val TOKEN_HEADER = "X-Room-Token"
        /** Which device a request through a relay comes from, where a whole house shares one address. */
        const val DEVICE_HEADER = "X-Room-Device"

        internal fun isLocal(address: String): Boolean = runCatching {
            // Always digits here, never a name to look up.
            val parsed = InetAddress.getByName(address.substringBefore('%').ifEmpty { return false })
            parsed.isSiteLocalAddress || parsed.isLoopbackAddress || parsed.isLinkLocalAddress
        }.getOrDefault(false)
    }
}
