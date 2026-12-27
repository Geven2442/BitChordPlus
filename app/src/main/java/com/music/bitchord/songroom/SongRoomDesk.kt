package com.music.bitchord.songroom

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.serializer

/**
 * Answers what guests ask, however it got here: over the phone's own network
 * ([SongRoomServer]) or through a relay ([SongRoomRelay]). A guest can search,
 * ask for a song and take back their own; nothing else about the phone is reachable.
 */
class SongRoomDesk(private val guests: SongRoomGuests, private val host: Host) {
    /** What the desk asks of the phone it runs on. */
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

    /** One request; [from] is the device it came from, as well as that can be told. */
    class Ask(
        val call: String,
        val from: String,
        val token: String? = null,
        val query: Map<String, String> = emptyMap(),
        val body: String? = null,
    )

    class Answer(val status: Int, val body: String)

    suspend fun answer(ask: Ask): Answer = when {
        guests.isBarred(ask.from) -> fail(403, "kicked")
        else -> try {
            when (ask.call) {
                "join" -> join(ask)
                "state" -> asGuest(ask) { state(it, ask) }
                "search" -> asGuest(ask, costly = true) { search(ask) }
                "add" -> asGuest(ask, costly = true) { add(it, ask) }
                "remove" -> asGuest(ask, costly = true) { remove(it, ask) }
                else -> fail(404, "gone")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fail(500, "failed")
        }
    }

    private suspend fun asGuest(ask: Ask, costly: Boolean = false, block: suspend (SongRoomGuests.Guest) -> Answer): Answer {
        val guest = guests.of(ask.token) ?: return fail(401, "join")
        return if (costly && !guests.allow(guest)) fail(429, "slow") else block(guest)
    }

    private fun join(ask: Ask): Answer {
        val asked = ask.read<JoinRequest>() ?: return fail(400, "bad")
        val (token, guest) = guests.join(asked.name, ask.from) ?: return fail(400, "name")
        host.onGuestsChanged()
        return send(JoinAnswer(token, guest.name, host.roomName))
    }

    private suspend fun state(guest: SongRoomGuests.Guest, ask: Ask): Answer {
        val line = host.line()
        val view = RoomView(
            room = host.roomName,
            you = guest.name,
            fair = host.inTurn,
            now = line.now,
            queue = line.rows.map { (row, asker) -> row.copy(mine = asker == guest.id) },
        )
        // Every page asks every couple of seconds and little changes in between,
        // which adds up when it all goes out over this phone's mobile data.
        val tag = tagOf(SongRoomJson.encodeToString(serializer<RoomView>(), view))
        return if (ask.query["e"] == tag) send(SameView()) else send(view.copy(tag = tag))
    }

    private suspend fun search(ask: Ask): Answer {
        val query = ask.query["q"].orEmpty().clean(120)
        if (query.isEmpty()) return send(SearchAnswer(emptyList()))
        val found = host.search(query, videos = ask.query["v"] == "1") ?: return fail(502, "search")
        return send(SearchAnswer(found.mapNotNull { it.checked() }))
    }

    private suspend fun add(guest: SongRoomGuests.Guest, ask: Ask): Answer {
        val asked = ask.read<AddRequest>() ?: return fail(400, "bad")
        val song = asked.song.checked() ?: return fail(400, "bad")
        return send(host.add(guest, song, asked.force))
    }

    private suspend fun remove(guest: SongRoomGuests.Guest, ask: Ask): Answer {
        val asked = ask.read<RemoveRequest>() ?: return fail(400, "bad")
        return if (host.remove(guest, asked.rid)) send(AddAnswer("ok")) else fail(409, "late")
    }

    private inline fun <reified T> Ask.read(): T? =
        body?.takeIf { it.length <= MAX_BODY }?.let { runCatching { SongRoomJson.decodeFromString(serializer<T>(), it) }.getOrNull() }

    private inline fun <reified T> send(value: T) = Answer(200, SongRoomJson.encodeToString(serializer<T>(), value))

    private fun tagOf(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_BODY = 8 * 1024

        fun fail(status: Int, error: String) = Answer(status, SongRoomJson.encodeToString(serializer<RoomError>(), RoomError(error)))
    }
}
