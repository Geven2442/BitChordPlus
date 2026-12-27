package com.music.bitchord.songroom

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Keeps a room reachable from any network through a relay the host runs
 * (`songroom-relay/` in this repository). The phone connects out to it, so
 * nothing has to reach the phone itself; the relay passes each guest's request
 * down that one connection and [desk] answers it as it does the local network's.
 */
class SongRoomRelay(
    private val link: SongRoomServerLink,
    private val code: String,
    private val page: String,
    private val desk: SongRoomDesk,
    private val scope: CoroutineScope,
) {
    enum class Status {
        /** On its way, or on its way back after the connection dropped. */
        CONNECTING,
        ON,
        /** The relay doesn't take this key; there is no use in trying again. */
        REFUSED,
        /** The relay already has as many rooms as it holds. */
        FULL,
    }

    private val _status = MutableStateFlow(Status.CONNECTING)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** What guests open. */
    val address: String get() = "${link.base}/r/$code"

    @Serializable
    private data class Say(
        val code: String? = null,
        val page: String? = null,
        val bye: Boolean? = null,
        val id: Long? = null,
        val status: Int? = null,
        val body: String? = null,
    )

    @Serializable
    private data class Heard(
        val ready: Boolean = false,
        val id: Long = 0,
        val call: String = "",
        val from: String = "",
        val token: String? = null,
        val query: Map<String, String> = emptyMap(),
        val body: String? = null,
    )

    private var job: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    private val hurry = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        job = scope.launch {
            var tries = 0
            while (!closed) {
                val worked = connection()
                if (closed || _status.value == Status.REFUSED) return@launch
                tries = if (worked) 0 else tries + 1
                // A relay that is down is asked less and less often, but a phone
                // that has just found a network again tries at once.
                withTimeoutOrNull(RETRY_MS[tries.coerceAtMost(RETRY_MS.lastIndex)]) { hurry.receive() }
            }
        }
    }

    /** This phone is on another network now: whatever was open is dead, and the next try may work. */
    fun networkChanged(another: Boolean) {
        if (another) socket?.cancel()
        hurry.trySend(Unit)
    }

    fun stop() {
        closed = true
        // Said rather than just hung up, so guests hear it closed instead of waiting.
        socket?.let {
            it.send(SongRoomJson.encodeToString(serializer<Say>(), Say(bye = true)))
            it.close(1000, null)
        }
        job?.cancel()
    }

    /** One connection from start to end; true when the room was up on it. */
    private suspend fun connection(): Boolean {
        val over = CompletableDeferred<Unit>()
        var up = false
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(SongRoomJson.encodeToString(serializer<Say>(), Say(code = code, page = page)))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val heard = runCatching { SongRoomJson.decodeFromString(serializer<Heard>(), text) }.getOrNull() ?: return
                if (heard.ready) {
                    up = true
                    if (!closed) _status.value = Status.ON
                    return
                }
                scope.launch {
                    val answer = desk.answer(SongRoomDesk.Ask(heard.call, "relay:${heard.from}", heard.token, heard.query, heard.body))
                    webSocket.send(SongRoomJson.encodeToString(serializer<Say>(), Say(id = heard.id, status = answer.status, body = answer.body)))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                ended(if (code == CLOSED_FULL) Status.FULL else Status.CONNECTING)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                ended(if (response?.code == 401) Status.REFUSED else Status.CONNECTING)

            private fun ended(status: Status) {
                if (!closed) _status.value = status
                over.complete(Unit)
            }
        }
        val request = Request.Builder().url("${link.base}/host").header("Authorization", "Bearer ${link.key}").build()
        val opened = http.newWebSocket(request, listener)
        socket = opened
        // Closed between the loop's check and here, where [stop] had nothing to hang up.
        if (closed) opened.cancel()
        try {
            over.await()
        } finally {
            socket = null
            // Leaves a goodbye already queued by [stop] to go out first.
            if (!closed) opened.cancel()
        }
        return up
    }

    companion object {
        private const val CLOSED_FULL = 4001
        private val RETRY_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 20_000, 30_000)

        private val http by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
        }
    }
}
