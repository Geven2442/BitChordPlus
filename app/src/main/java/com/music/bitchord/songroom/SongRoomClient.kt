package com.music.bitchord.songroom

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import com.music.bitchord.data.model.Song
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * BitChord+ fork: being a guest in somebody else's 點歌房 from this app rather
 * than from the web page. The calls are the page's own; what the app adds is
 * that any song in it can be sent over from its menu.
 */
object SongRoomClient {
    data class State(
        /** The room a link pointed at, joined or about to be. */
        val link: String? = null,
        val token: String? = null,
        val view: RoomView? = null,
        /** gone, kicked or offline; null while all is well. */
        val problem: String? = null,
    ) {
        val joined: Boolean get() = token != null
        /** Reached from any network, rather than over a shared Wi-Fi. */
        val far: Boolean get() = link?.let(SongRoomAddress::isFar) == true
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _open = MutableStateFlow(false)
    /** Somebody asked for the room's page: a link, the player's menu, or Settings. */
    val open: StateFlow<Boolean> = _open.asStateFlow()

    fun requestOpen() { _open.value = true }
    fun opened() { _open.value = false }

    private lateinit var app: Context

    fun init(context: Context) {
        app = context.applicationContext
    }

    /**
     * `bitchord://songroom?u=<the room's address>`, from the web page's "Open in
     * BitChord+", or `?server=<the relay's setup link>`, from the relay's own page.
     */
    fun consume(intent: Intent?): Boolean {
        val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return false
        if (uri.scheme != "bitchord" || uri.host != "songroom") return false
        runCatching { SongRoomServerLink.parse(uri.getQueryParameter("server")) }.getOrNull()?.let {
            intent.data = null
            SongRoom.offerServer(it)
            requestOpen()
            return true
        }
        val link = roomIn(uri) ?: return false
        intent.data = null
        if (_state.value.link != link) _state.value = State(link = link)
        requestOpen()
        return true
    }

    private fun roomIn(uri: Uri): String? = runCatching { SongRoomAddress.parse(uri.getQueryParameter("u")) }.getOrNull()

    fun leave() { _state.value = State() }

    /** False when the name was refused or the room could not be reached; [State.problem] says which. */
    suspend fun join(name: String): Boolean {
        val link = _state.value.link ?: return false
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_NAME, name.trim()).apply()
        val answer = call<JoinRequest, JoinAnswer>("$link/join", null, JoinRequest(name)) ?: return false
        _state.update { if (it.link == link) it.copy(token = answer.token, problem = null) else it }
        refresh()
        return true
    }

    fun lastName(): String = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_NAME, null).orEmpty()

    suspend fun refresh() {
        val now = _state.value
        val link = now.link ?: return
        val tag = now.view?.tag
        val answer = call<Unit, JsonObject>("$link/state${if (tag != null) "?e=$tag" else ""}", now.token ?: return, null) ?: return
        val view = if ("same" in answer) {
            now.view
        } else {
            runCatching { SongRoomJson.decodeFromJsonElement(serializer<RoomView>(), answer) }.getOrNull()
        } ?: return
        _state.update { if (it.link == link && it.joined) it.copy(view = view, problem = null) else it }
    }

    suspend fun search(query: String, videos: Boolean): List<RoomSong>? {
        val now = _state.value
        val q = withContext(Dispatchers.Default) { URLEncoder.encode(query, "UTF-8") }
        return call<Unit, SearchAnswer>("${now.link ?: return null}/search?q=$q&v=${if (videos) 1 else 0}", now.token, null)?.songs
    }

    suspend fun add(song: RoomSong, force: Boolean = false): AddAnswer? {
        val now = _state.value
        return call<AddRequest, AddAnswer>("${now.link ?: return null}/add", now.token, AddRequest(song, force))?.also { refresh() }
    }

    suspend fun remove(rid: String) {
        val now = _state.value
        call<RemoveRequest, AddAnswer>("${now.link ?: return}/remove", now.token, RemoveRequest(rid))
        refresh()
    }

    /** This song as a room takes it; null for a file on this phone or an addon's own track. */
    fun portable(song: Song): RoomSong? =
        RoomSong(song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.isVideo).checked()

    // ---- Calls -----------------------------------------------------------------------

    private suspend inline fun <reified Q, reified A> call(url: String, token: String?, body: Q?): A? {
        val sent = body?.let { SongRoomJson.encodeToString(serializer<Q>(), it) }
        val (code, text) = withContext(Dispatchers.IO) { exchange(url, token, sent) }
        if (code == 200) return runCatching { SongRoomJson.decodeFromString(serializer<A>(), text) }.getOrNull()
        when (code) {
            // Shown the door, or the room was closed and its address answers no more.
            403 -> _state.update { State(link = it.link, problem = "kicked") }
            404 -> _state.update { State(link = it.link, problem = "gone") }
            401 -> _state.update { it.copy(token = null, view = null) }
            0, 503 -> _state.update { it.copy(problem = "offline") }
        }
        return null
    }

    private fun exchange(url: String, token: String?, body: String?): Pair<Int, String> = runCatching {
        // The host is on the Wi-Fi, which needn't be the network Android sends
        // everything else over (a hotspot without internet, say).
        val target = URL(url)
        val far = SongRoomAddress.isFar(url)
        val connection = (wifi().takeUnless { far }?.openConnection(target, Proxy.NO_PROXY) ?: target.openConnection(Proxy.NO_PROXY)) as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            if (far) connection.setRequestProperty(SongRoomServer.DEVICE_HEADER, deviceFor(url))
            token?.let { connection.setRequestProperty(SongRoomServer.TOKEN_HEADER, it) }
            if (body != null) {
                val bytes = body.toByteArray()
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            val stream = if (code == 200) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(0 to "")

    /** This phone's name for itself in one room; another room gets another, so the two can't be matched up. */
    private fun deviceFor(url: String): String {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val own = prefs.getString(KEY_DEVICE, null) ?: SongRoomGuests.randomCode(32).also { prefs.edit().putString(KEY_DEVICE, it).apply() }
        val room = url.substringBefore("/r/") + url.substringAfter("/r/").take(8)
        return MessageDigest.getInstance("SHA-256").digest("$own|$room".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION") // The callback API can't answer "is there one right now".
    private fun wifi() = runCatching {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager.allNetworks.firstOrNull {
            manager.getNetworkCapabilities(it)?.let { c ->
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        }
    }.getOrNull()

    private const val PREFS = "bitchord_songroom"
    private const val KEY_NAME = "guest_name"
    private const val KEY_DEVICE = "guest_device"
}
