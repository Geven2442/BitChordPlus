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
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * The web page guests open and the few calls it makes, served by the host phone
 * to its own network. Everything sits under `/r/<code>`: without the code from
 * the QR there is nothing here to see. A guest can search, ask for a song and
 * take back their own; nothing else about the phone is reachable.
 */
class SongRoomServer(
    private val code: String,
    private val guests: SongRoomGuests,
    private val host: Host,
    private val page: () -> String,
) {
    /** What the server asks of the phone it runs on. */
    interface Host {
        val roomName: String
        val inTurn: Boolean
        suspend fun search(query: String, videos: Boolean): List<RoomSong>?
        suspend fun add(guest: SongRoomGuests.Guest, song: RoomSong, force: Boolean): AddAnswer
        suspend fun remove(guest: SongRoomGuests.Guest, rid: String): Boolean
        /** What is playing and waiting, with who asked for each by guest id. */
        suspend fun line(): Line
        fun onGuestsChanged() {}
    }

    class Line(val now: RoomNow?, val rows: List<Pair<RoomRow, String?>>)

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
                        post("/r/{code}/join") { inRoom { join() } }
                        get("/r/{code}/state") { asGuest { guest -> state(guest) } }
                        get("/r/{code}/search") { asGuest(costly = true) { search() } }
                        post("/r/{code}/add") { asGuest(costly = true) { guest -> add(guest) } }
                        post("/r/{code}/remove") { asGuest(costly = true) { guest -> remove(guest) } }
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

    // ---- The calls ------------------------------------------------------------

    private suspend fun io.ktor.server.routing.RoutingContext.inRoom(block: suspend ApplicationCall.() -> Unit) {
        val call = call
        call.response.header("Cache-Control", "no-store")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
        val address = call.address()
        when {
            // This network's own devices only, whatever interface it arrived on.
            !isLocal(address) || call.parameters["code"] != code -> call.fail(HttpStatusCode.NotFound, "gone")
            guests.isBarred(address) -> call.fail(HttpStatusCode.Forbidden, "kicked")
            else -> try {
                call.block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                runCatching { call.fail(HttpStatusCode.InternalServerError, "failed") }
            }
        }
    }

    private suspend fun io.ktor.server.routing.RoutingContext.asGuest(
        costly: Boolean = false,
        block: suspend ApplicationCall.(SongRoomGuests.Guest) -> Unit,
    ) = inRoom {
        val guest = guests.of(request.headers[TOKEN_HEADER])
        when {
            guest == null -> fail(HttpStatusCode.Unauthorized, "join")
            costly && !guests.allow(guest) -> fail(HttpStatusCode.TooManyRequests, "slow")
            else -> block(guest)
        }
    }

    private suspend fun ApplicationCall.sendPage() {
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src https: data:; " +
                "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )
        respondText(page(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }

    private suspend fun ApplicationCall.join() {
        val asked = body<JoinRequest>() ?: return fail(HttpStatusCode.BadRequest, "bad")
        val (token, guest) = guests.join(asked.name, address()) ?: return fail(HttpStatusCode.BadRequest, "name")
        host.onGuestsChanged()
        send(JoinAnswer(token, guest.name, host.roomName))
    }

    private suspend fun ApplicationCall.state(guest: SongRoomGuests.Guest) {
        val line = host.line()
        send(
            RoomView(
                room = host.roomName,
                you = guest.name,
                fair = host.inTurn,
                now = line.now,
                queue = line.rows.map { (row, asker) -> row.copy(mine = asker == guest.id) },
            ),
        )
    }

    private suspend fun ApplicationCall.search() {
        val query = request.queryParameters["q"].orEmpty().clean(120)
        if (query.isEmpty()) return send(SearchAnswer(emptyList()))
        val found = host.search(query, videos = request.queryParameters["v"] == "1")
            ?: return fail(HttpStatusCode.BadGateway, "search")
        send(SearchAnswer(found.mapNotNull { it.checked() }))
    }

    private suspend fun ApplicationCall.add(guest: SongRoomGuests.Guest) {
        val asked = body<AddRequest>() ?: return fail(HttpStatusCode.BadRequest, "bad")
        val song = asked.song.checked() ?: return fail(HttpStatusCode.BadRequest, "bad")
        send(host.add(guest, song, asked.force))
    }

    private suspend fun ApplicationCall.remove(guest: SongRoomGuests.Guest) {
        val asked = body<RemoveRequest>() ?: return fail(HttpStatusCode.BadRequest, "bad")
        if (host.remove(guest, asked.rid)) send(AddAnswer("ok")) else fail(HttpStatusCode.Conflict, "late")
    }

    // ---- Plumbing -------------------------------------------------------------

    private suspend inline fun <reified T> ApplicationCall.body(): T? {
        val length = request.contentLength() ?: return null
        if (length !in 1..MAX_BODY) return null
        return runCatching { SongRoomJson.decodeFromString(serializer<T>(), receiveText()) }.getOrNull()
    }

    private suspend inline fun <reified T> ApplicationCall.send(value: T, status: HttpStatusCode = HttpStatusCode.OK) {
        val serializer: KSerializer<T> = serializer()
        respondText(SongRoomJson.encodeToString(serializer, value), ContentType.Application.Json.withCharset(Charsets.UTF_8), status)
    }

    private suspend fun ApplicationCall.fail(status: HttpStatusCode, error: String) = send(RoomError(error), status)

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
        private const val MAX_BODY = 8L * 1024

        internal fun isLocal(address: String): Boolean = runCatching {
            // Always digits here, never a name to look up.
            val parsed = InetAddress.getByName(address.substringBefore('%').ifEmpty { return false })
            parsed.isSiteLocalAddress || parsed.isLoopbackAddress || parsed.isLinkLocalAddress
        }.getOrDefault(false)
    }
}
