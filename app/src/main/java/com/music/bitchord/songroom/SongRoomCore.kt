package com.music.bitchord.songroom

import java.security.SecureRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * BitChord+ fork: 點歌房, a karaoke-style request room. One phone plays; everyone
 * else drops songs into its queue from a web page the phone itself serves on the
 * local network, or from BitChord+. This file is the part with no Android in it:
 * the wire, who is in the room, and where a request goes in the line.
 */

val SongRoomJson: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** A song as guests see and send it. [id] is always a YouTube video id. */
@Serializable
data class RoomSong(
    val id: String,
    val title: String,
    val artist: String = "",
    val art: String? = null,
    val dur: String? = null,
    val video: Boolean = false,
) {
    /** What a guest sent, trimmed to something safe to put in the player; null when it isn't a song. */
    fun checked(): RoomSong? {
        if (!VIDEO_ID.matches(id)) return null
        val name = title.clean(200).ifEmpty { return null }
        return copy(
            title = name,
            artist = artist.clean(200),
            art = art?.takeIf { it.length <= 600 && ART_HOST.containsMatchIn(it) },
            dur = dur?.takeIf { DURATION.matches(it) },
        )
    }

    companion object {
        val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
        private val ART_HOST = Regex("^https://([a-z0-9-]+\\.)*(googleusercontent\\.com|ggpht\\.com|ytimg\\.com)/")
        private val DURATION = Regex("^\\d{1,3}(:\\d{2}){1,2}$")
    }
}

/** One line of the queue: [rid] names it, [by] is who asked, [mine] whether the reader may take it out. */
@Serializable
data class RoomRow(val rid: String, val song: RoomSong, val by: String, val mine: Boolean = false)

@Serializable
data class RoomNow(val song: RoomSong, val by: String? = null, val playing: Boolean = false)

/** What a guest is told every couple of seconds. */
@Serializable
data class RoomView(
    val room: String,
    val you: String,
    val fair: Boolean,
    val now: RoomNow? = null,
    val queue: List<RoomRow> = emptyList(),
    /** Names this very answer; a guest that sends it back is told [SameView] while nothing changed. */
    val tag: String? = null,
)

@Serializable data class SameView(val same: Boolean = true)
@Serializable data class JoinRequest(val name: String = "")
@Serializable data class JoinAnswer(val token: String, val name: String, val room: String)
@Serializable data class AddRequest(val song: RoomSong, val force: Boolean = false)
@Serializable data class RemoveRequest(val rid: String)
@Serializable data class SearchAnswer(val songs: List<RoomSong>)

/** [status]: ok, dup (already waiting, asked for by [by]), full, busy (the host can't take songs now). */
@Serializable data class AddAnswer(val status: String, val by: String? = null, val ahead: Int = 0)

@Serializable data class RoomError(val error: String)

internal fun String.clean(max: Int): String =
    filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        .replace(Regex("\\s+"), " ").trim().take(max)

/** Where a request goes among the songs already waiting. */
object SongRoomLine {
    /**
     * The place in [waiting] (whose request each waiting song is) for one more
     * from [guest]. In turn, everybody's first song comes before anybody's
     * second: it goes ahead of the first song that is a later turn than its own.
     * The song playing now counts as its asker's turn. Otherwise, the end.
     */
    fun placeFor(guest: String, waiting: List<String>, playing: String?, inTurn: Boolean): Int {
        if (!inTurn) return waiting.size
        val turns = HashMap<String, Int>()
        if (playing != null) turns[playing] = 1
        val mine = (turns[guest] ?: 0) + waiting.count { it == guest } + 1
        waiting.forEachIndexed { index, who ->
            val turn = (turns[who] ?: 0) + 1
            turns[who] = turn
            if (turn > mine) return index
        }
        return waiting.size
    }
}

/** Who is in the room. Safe to call from any thread. */
class SongRoomGuests(private val random: SecureRandom = SecureRandom(), private val now: () -> Long = System::currentTimeMillis) {
    class Guest internal constructor(val id: String, val name: String, val address: String, internal var seen: Long) {
        // How many requests it may make right now; refilled as time passes.
        internal var allowance = BURST
    }

    private val byToken = LinkedHashMap<String, Guest>()
    private val barred = HashSet<String>()

    /** Null when the address was shown the door, or the room is full. */
    @Synchronized
    fun join(name: String, address: String): Pair<String, Guest>? {
        if (address in barred) return null
        val wanted = name.clean(MAX_NAME).ifEmpty { return null }
        // One device joining again and again only pushes out its own older
        // names, and somebody long gone makes room for somebody new.
        byToken.entries.filter { it.value.address == address }.takeIf { it.size >= PER_DEVICE }?.let { byToken.remove(it.first().key) }
        if (byToken.size >= MAX_GUESTS) {
            val gone = byToken.entries.filterNot { isHere(it.value) }.minByOrNull { it.value.seen } ?: return null
            byToken.remove(gone.key)
        }
        // Two of one name would make "asked for by" useless.
        val taken = byToken.values.mapTo(HashSet()) { it.name.lowercase() }
        val given = generateSequence(1) { it + 1 }.map { if (it == 1) wanted else "$wanted $it" }.first { it.lowercase() !in taken }
        val guest = Guest(randomId(8), given, address, now())
        val token = randomId(32)
        byToken[token] = guest
        return token to guest
    }

    /** The guest behind [token], charged one request; null when unknown. */
    @Synchronized
    fun of(token: String?): Guest? {
        val guest = byToken[token ?: return null] ?: return null
        val at = now()
        guest.allowance = (guest.allowance + (at - guest.seen) / 1000.0 * PER_SECOND).coerceAtMost(BURST)
        guest.seen = at
        return guest
    }

    /** False when the guest is asking faster than a person can. */
    @Synchronized
    fun allow(guest: Guest): Boolean {
        if (guest.allowance < 1) return false
        guest.allowance -= 1
        return true
    }

    /** Out, and not back in from the same device while this room is open. */
    @Synchronized
    fun kick(id: String) {
        val token = byToken.entries.firstOrNull { it.value.id == id }?.key ?: return
        byToken.remove(token)?.let { barred += it.address }
    }

    @Synchronized
    fun isBarred(address: String): Boolean = address in barred

    /** Everybody, in the order they came. */
    @Synchronized
    fun all(): List<Guest> = byToken.values.toList()

    @Synchronized
    fun isHere(guest: Guest): Boolean = now() - guest.seen < AWAY_MS

    @Synchronized
    fun lastSeen(): Long = byToken.values.maxOfOrNull { it.seen } ?: 0L

    private fun randomId(length: Int): String = randomCode(length, random)

    companion object {
        const val MAX_NAME = 16
        const val MAX_GUESTS = 40
        private const val PER_DEVICE = 4
        private const val AWAY_MS = 15_000L
        private const val BURST = 20.0
        private const val PER_SECOND = 3.0

        // Without the characters that get misread when a link is typed by hand.
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

        fun randomCode(length: Int, random: SecureRandom = SecureRandom()): String =
            buildString { repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
    }
}

/**
 * A room's address, from a QR code or a link: a phone on a private network, or
 * a relay somebody runs, which is only ever spoken to over HTTPS.
 */
object SongRoomAddress {
    private val NEAR = Regex("^http://(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3}):(\\d{4,5})/r/([a-z0-9]{8})/?$")
    private val FAR = Regex("^(https://$DOMAIN)/r/([a-z0-9]{8})/?$")

    /** [text] in its plain form, or null when it is not a room's address. */
    fun parse(text: String?): String? {
        val given = text?.trim() ?: return null
        FAR.matchEntire(given)?.let { far ->
            return far.groupValues[1].takeIf(::portFits)?.let { "$it/r/${far.groupValues[2]}" }
        }
        val match = NEAR.matchEntire(given) ?: return null
        val (a, b, c, d) = match.destructured.toList().take(4).map { it.toInt() }
        if (listOf(a, b, c, d).any { it > 255 } || match.groupValues[5].toInt() !in 1024..65535) return null
        val private = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        return if (private) "http://$a.$b.$c.$d:${match.groupValues[5]}/r/${match.groupValues[6]}" else null
    }

    /** Whether a room's address works from anywhere rather than only on one network. */
    fun isFar(link: String): Boolean = link.startsWith("https://")

    internal fun portFits(base: String): Boolean =
        base.removePrefix("https://").substringAfter(':', "443").toInt() in 1..65535

    // A name, never a bare number: certificates and links are both for names.
    internal const val DOMAIN = "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9](?::\\d{1,5})?"
}

/** The relay this phone's rooms go through: whose it is and the key that lets a phone open rooms on it. */
data class SongRoomServerLink(val base: String, val key: String) {
    val name: String get() = base.removePrefix("https://")
    /** The link itself, as the relay's installer shows it. */
    val text: String get() = "$base/setup#$key"

    companion object {
        private val SHAPE = Regex("^(https://${SongRoomAddress.DOMAIN})/setup#([A-Za-z0-9_-]{24,128})$")

        /** From the link the relay's installer shows, `https://<name>/setup#<key>`. */
        fun parse(text: String?): SongRoomServerLink? =
            SHAPE.matchEntire(text?.trim() ?: return null)
                ?.takeIf { SongRoomAddress.portFits(it.groupValues[1]) }
                ?.let { SongRoomServerLink(it.groupValues[1], it.groupValues[2]) }
    }
}
