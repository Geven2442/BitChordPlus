package com.music.bitchord.songroom

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.widget.Toast
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.bitchord.BuildConfig
import com.music.bitchord.R
import com.music.bitchord.connect.ConnectStore
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueBuilder
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.queueEntryId
import com.music.bitchord.playback.queueTier
import com.music.bitchord.playback.removeQueueItemWithUndo
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * BitChord+ fork: 點歌房 on the phone that plays. Opening it starts
 * [SongRoomServer] on the local network; every song a guest asks for becomes an
 * ordinary "Playing next" row in this phone's queue, so it can be dragged and
 * removed like any other, and the list that was playing carries on after them.
 */
object SongRoom {
    /** One of this phone's own addresses a guest could reach. */
    data class Way(val address: String, val hotspot: Boolean)

    data class GuestRow(val id: String, val name: String, val here: Boolean)

    data class State(
        val opening: Boolean = false,
        val open: Boolean = false,
        val failed: Boolean = false,
        val name: String = "",
        val inTurn: Boolean = true,
        val code: String = "",
        val port: Int = 0,
        val ways: List<Way> = emptyList(),
        /** The address picked by hand; null while the best one is used. */
        val picked: String? = null,
        val guests: List<GuestRow> = emptyList(),
        val now: RoomNow? = null,
        val rows: List<RoomRow> = emptyList(),
    ) {
        val way: Way? get() = ways.firstOrNull { it.address == picked } ?: ways.firstOrNull()
        val link: String? get() = way?.takeIf { open }?.let { "http://${it.address}:$port/r/$code" }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("bitchord_songroom", Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })

    private var server: SongRoomServer? = null
    private var guests = SongRoomGuests()
    private var closer: Job? = null

    private class Asked(val guestId: String, val guestName: String)

    /** Who asked for which queue entry; entries keep their id for as long as they are queued. */
    private val asked = ConcurrentHashMap<String, Asked>()

    /** One change to the line at a time, so two guests can't both take the same place. */
    private val changing = Mutex()

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        _state.update {
            it.copy(
                name = prefs.getString(KEY_NAME, null) ?: ConnectStore.systemName(app).clean(MAX_ROOM_NAME),
                inTurn = prefs.getBoolean(KEY_IN_TURN, true),
            )
        }
    }

    // ---- The host's own controls ---------------------------------------------------

    fun open() {
        if (_state.value.open || _state.value.opening) return
        _state.update { it.copy(opening = true, failed = false) }
        scope.launch {
            guests = SongRoomGuests()
            asked.clear()
            val code = SongRoomGuests.randomCode(8)
            val html = runCatching {
                app.assets.open("songroom.html").bufferedReader().use { it.readText() }
                    .replace("__APP_ID__", BuildConfig.APPLICATION_ID)
            }.getOrNull()
            val started = html?.let { SongRoomServer(code, guests, host) { it } }
            val port = started?.start()
            if (started == null || port == null) {
                started?.stop()
                _state.update { it.copy(opening = false, failed = true) }
                return@launch
            }
            server = started
            _state.update {
                it.copy(opening = false, open = true, code = code, port = port, ways = ways(), picked = null, guests = emptyList())
            }
            closer?.cancel()
            closer = launch { closeWhenForgotten() }
        }
    }

    fun close() {
        closer?.cancel()
        val stopping = server
        server = null
        _state.update { State(name = it.name, inTurn = it.inTurn) }
        scope.launch {
            stopping?.stop()
            // The songs asked for stay queued; only this room's hold on the player goes.
            withContext(Dispatchers.Main) {
                connecting.withLock { if (!_state.value.open) controller.also { controller = null }?.release() }
            }
        }
    }

    fun rename(name: String) {
        val clean = name.clean(MAX_ROOM_NAME).ifEmpty { ConnectStore.systemName(app).clean(MAX_ROOM_NAME) }
        prefs.edit().putString(KEY_NAME, clean).apply()
        _state.update { it.copy(name = clean) }
    }

    fun setInTurn(on: Boolean) {
        prefs.edit().putBoolean(KEY_IN_TURN, on).apply()
        _state.update { it.copy(inTurn = on) }
    }

    fun pickWay(address: String) = _state.update { it.copy(picked = address) }

    fun kick(guestId: String) {
        guests.kick(guestId)
        showGuests()
    }

    fun remove(rid: String) {
        scope.launch { takeOut(rid); refresh() }
    }

    /** Brings a waiting song to the front of the line. */
    fun playNext(rid: String) {
        scope.launch {
            changing.withLock {
                onPlayer { c ->
                    val at = c.upcoming().firstOrNull { c.getMediaItemAt(it).queueEntryId == rid } ?: return@onPlayer
                    c.moveMediaItem(at, c.currentMediaItemIndex + 1)
                }
            }
            refresh()
        }
    }

    /** Brings [state] up to date; the room's page asks while it is on screen. */
    suspend fun refresh() {
        if (!_state.value.open) return
        val line = host.line()
        val found = withContext(Dispatchers.IO) { ways() }
        _state.update { if (it.open) it.copy(now = line.now, rows = line.rows.map { row -> row.first }, ways = found) else it }
        showGuests()
    }

    private fun showGuests() = _state.update { s ->
        if (!s.open) s else s.copy(guests = guests.all().map { GuestRow(it.id, it.name, guests.isHere(it)) })
    }

    /** A room nobody has used for hours is one somebody forgot to close. */
    private suspend fun closeWhenForgotten() {
        val opened = System.currentTimeMillis()
        while (true) {
            delay(CHECK_MS)
            if (System.currentTimeMillis() - maxOf(opened, guests.lastSeen()) > FORGOTTEN_MS) return close()
        }
    }

    // ---- What guests can ask for ---------------------------------------------------

    private val host = object : SongRoomServer.Host {
        override val roomName: String get() = _state.value.name
        override val inTurn: Boolean get() = _state.value.inTurn

        override suspend fun search(query: String, videos: Boolean): List<RoomSong>? =
            YtMusicRepository.search(query, if (videos) SearchFilter.VIDEOS else SearchFilter.SONGS).getOrNull()
                ?.mapNotNull {
                    when (it) {
                        is SearchResult.Track -> it.song
                        is SearchResult.TopTrack -> it.song
                        is SearchResult.Browse -> null
                    }?.toRoomSong()
                }
                ?.distinctBy { it.id }
                ?.take(30)

        override suspend fun add(guest: SongRoomGuests.Guest, song: RoomSong, force: Boolean): AddAnswer {
            val answer = changing.withLock { addToLine(guest, song, force) }
            if (answer.status == "ok") {
                scope.launch { refresh() }
                withContext(Dispatchers.Main) {
                    Toast.makeText(app, app.getString(R.string.songroom_asked, guest.name, song.title), Toast.LENGTH_SHORT).show()
                }
            }
            return answer
        }

        override suspend fun remove(guest: SongRoomGuests.Guest, rid: String): Boolean =
            asked[rid]?.guestId == guest.id && takeOut(rid)

        override suspend fun line(): SongRoomServer.Line = onPlayer { c ->
            if (c.mediaItemCount == 0) return@onPlayer SongRoomServer.Line(null, emptyList())
            val current = c.currentMediaItem
            SongRoomServer.Line(
                now = current?.let { RoomNow(it.toSong().toRoomSong(any = true)!!, asked[it.queueEntryId]?.guestName, c.isPlaying) },
                rows = c.waiting().take(MAX_SHOWN).map { index ->
                    val item = c.getMediaItemAt(index)
                    val by = asked[item.queueEntryId]
                    RoomRow(
                        rid = item.queueEntryId.orEmpty(),
                        song = item.toSong().toRoomSong(any = true)!!,
                        by = by?.guestName ?: _state.value.name,
                    ) to by?.guestId
                },
            )
        } ?: SongRoomServer.Line(null, emptyList())

        override fun onGuestsChanged() = showGuests()
    }

    private suspend fun addToLine(guest: SongRoomGuests.Guest, song: RoomSong, force: Boolean): AddAnswer {
        val entry = Song(
            videoId = song.id,
            title = song.title,
            artist = song.artist,
            thumbnailUrl = song.art,
            durationText = song.dur,
            isVideo = song.video,
            playbackSource = app.getString(R.string.songroom_source, guest.name),
            playbackSourceType = PlaybackSourceType.QUEUE,
        )
        return onPlayer { c ->
            // A party's queue is shared with other phones and has its own rules.
            if (ListenTogether.state.value.inParty) return@onPlayer AddAnswer("busy")
            if (c.mediaItemCount == 0) {
                val first = entry.asQueueEntry(QueueTier.CONTEXT)
                asked[first.queueEntryId!!] = Asked(guest.id, guest.name)
                c.playSongs(listOf(first), 0)
                return@onPlayer AddAnswer("ok")
            }
            val waiting = c.waiting()
            if (waiting.size >= MAX_WAITING || waiting.count { askerAt(c, it) == guest.id } >= MAX_EACH) return@onPlayer AddAnswer("full")
            if (!force) {
                val current = c.currentMediaItemIndex
                (listOf(current) + waiting).firstOrNull { index ->
                    c.getMediaItemAt(index).toSong().let { it.videoId == song.id || QueueBuilder.isSameRecording(it, entry) }
                }?.let { index ->
                    return@onPlayer AddAnswer("dup", asked[c.getMediaItemAt(index).queueEntryId]?.guestName ?: _state.value.name)
                }
            }
            val request = entry.copy(radioName = c.currentMediaItem?.toSong()?.radioName).asQueueEntry(QueueTier.USER_QUEUE)
            asked[request.queueEntryId!!] = Asked(guest.id, guest.name)
            if (c.playbackState == Player.STATE_ENDED) {
                // The list ran out: this song is what plays now.
                c.addMediaItem(request.toMediaItem())
                c.seekTo(c.mediaItemCount - 1, 0L)
                c.prepare()
                c.play()
                return@onPlayer AddAnswer("ok")
            }
            val place = SongRoomLine.placeFor(
                guest = guest.id,
                waiting = waiting.map { askerAt(c, it) },
                playing = asked[c.currentMediaItem?.queueEntryId]?.guestId,
                inTurn = _state.value.inTurn,
            )
            c.addMediaItem(waiting.getOrNull(place) ?: ((waiting.lastOrNull() ?: c.currentMediaItemIndex) + 1), request.toMediaItem())
            AddAnswer("ok", ahead = place)
        } ?: AddAnswer("busy")
    }

    private suspend fun takeOut(rid: String): Boolean = changing.withLock {
        onPlayer { c ->
            val at = c.upcoming().firstOrNull { c.getMediaItemAt(it).queueEntryId == rid } ?: return@onPlayer false
            c.removeQueueItemWithUndo(at, c.getMediaItemAt(at).toSong())
        } ?: false
    }

    /** The host's own queued songs take turns too, as one more person. */
    private fun askerAt(c: MediaController, index: Int): String = asked[c.getMediaItemAt(index).queueEntryId]?.guestId ?: HOST

    private fun MediaController.upcoming(): IntRange = (currentMediaItemIndex + 1) until mediaItemCount

    /** The rows queued by hand, which play before the list goes on. */
    private fun MediaController.waiting(): List<Int> =
        upcoming().takeWhile { getMediaItemAt(it).queueTier == QueueTier.USER_QUEUE }

    /** [any] is for showing what this phone plays, which need not be a YouTube song. */
    private fun Song.toRoomSong(any: Boolean = false): RoomSong? =
        RoomSong(videoId, title, artist, thumbnailUrl, durationText, isVideo).let { song ->
            song.checked() ?: song.takeIf { any }?.copy(id = "", art = thumbnailUrl?.takeIf { it.startsWith("https://") })
        }

    // ---- The player ----------------------------------------------------------------

    private var controller: MediaController? = null
    private val connecting = Mutex()

    private suspend fun <T> onPlayer(block: suspend (MediaController) -> T): T? = withContext(Dispatchers.Main) {
        val c = connecting.withLock {
            controller?.takeIf { it.isConnected } ?: runCatching {
                MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
                    .setApplicationLooper(Looper.getMainLooper())
                    .buildAsync()
                    .await()
            }.getOrNull().also { controller = it }
        }
        c?.let { block(it) }
    }

    // ---- The network ---------------------------------------------------------------

    /**
     * This phone's addresses on networks other people can be on too: Wi-Fi it
     * has joined, or the hotspot it makes. Mobile data and VPNs are left out.
     */
    private fun ways(): List<Way> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && NOT_SHARED.none { prefix -> it.name.startsWith(prefix) } }
            .flatMap { face ->
                face.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
                    .map { Way(it.hostAddress.orEmpty(), hotspot = isHotspot(face.name)) }
            }
            .distinct()
            // The hotspot is on because somebody wanted people on it.
            .sortedByDescending { it.hotspot }
    }.getOrDefault(emptyList())

    private fun isHotspot(name: String): Boolean = name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name == "wlan1"

    private val NOT_SHARED = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "wg", "clat", "v4-", "dummy", "ipsec", "p2p")

    private const val HOST = "host"
    private const val KEY_NAME = "name"
    private const val KEY_IN_TURN = "in_turn"
    private const val MAX_ROOM_NAME = 24
    private const val MAX_WAITING = 150
    private const val MAX_EACH = 30
    private const val MAX_SHOWN = 60
    private const val CHECK_MS = 10 * 60_000L
    private const val FORGOTTEN_MS = 6 * 60 * 60_000L
}
