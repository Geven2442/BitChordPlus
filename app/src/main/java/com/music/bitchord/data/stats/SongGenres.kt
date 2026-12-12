package com.music.bitchord.data.stats

import android.content.Context
import android.net.Uri
import android.util.Log
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A genre for one song, for sorting a playlist by type.
 *
 * YouTube Music rows carry no genre, so the song's own is looked up by title
 * and artist in Apple's public catalogue search (no key needed), which names a
 * primary genre per track. A song it can't find falls back to its artist's
 * main genre from [ArtistFacts]. Answers are kept by video id, including the
 * "nothing found" ones for a while, so a playlist is only ever looked up once.
 */
object SongGenres {
    private const val TAG = "BitChordSongGenres"
    private const val FILE_NAME = "song_genres.json"
    private const val SPACING_MS = 3_200L // the search endpoint allows roughly 20 a minute
    private const val RETRY_DAYS = 14L
    private const val MAX_ENTRIES = 20_000

    private lateinit var file: File
    // videoId -> "<millis>|<genre or empty>"
    private val known = ConcurrentHashMap<String, String>()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()
    @Volatile private var dirty = false

    /** How far a running lookup has got — songs done and songs to do — or null when none is running. */
    data class Progress(val done: Int, val total: Int, val ids: Set<String>)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    // Lookups run one list at a time, in the app's own scope, so one that was started by
    // opening a playlist carries on after the page is left and is there when it is sorted.
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    private val lock = kotlinx.coroutines.sync.Mutex()
    private val queued = ConcurrentHashMap.newKeySet<String>()

    /**
     * Starts classifying [songs] in the background without waiting to be asked: opening a
     * playlist calls this, so by the time it is sorted by genre the answers are already
     * cached. Songs already known are skipped, and a list that is already queued or
     * running is not queued twice.
     */
    fun prefetch(songs: List<Song>) {
        if (!this::file.isInitialized || songs.isEmpty()) return
        val key = songs.joinToString(",") { it.videoId }.hashCode().toString() + ":" + songs.size
        if (!queued.add(key)) return
        scope.launch {
            try {
                lock.withLock { lookUp(songs) }
            } finally {
                queued.remove(key)
            }
        }
    }

    fun init(context: Context) {
        file = File(context.filesDir, FILE_NAME)
        runCatching {
            if (file.exists()) {
                Json.parseToJsonElement(file.readText()).jsonObject.forEach { (k, v) ->
                    known[k] = v.jsonPrimitive.content
                }
            }
        }.onFailure { Log.w(TAG, "Could not read song genre cache", it) }
    }

    private fun save() {
        if (!dirty || !this::file.isInitialized) return
        dirty = false
        runCatching {
            val newest = known.entries.sortedByDescending { it.value.substringBefore('|').toLongOrNull() ?: 0L }
                .take(MAX_ENTRIES)
            val obj = kotlinx.serialization.json.buildJsonObject {
                newest.forEach { put(it.key, kotlinx.serialization.json.JsonPrimitive(it.value)) }
            }
            file.writeText(obj.toString())
        }.onFailure { Log.w(TAG, "Could not write song genre cache", it) }
    }

    private fun leadArtist(song: Song): String? =
        song.artist.split(',', '，', '&', '、', '/', '＆').map { it.trim() }.firstOrNull { it.isNotEmpty() }

    /** The genre to sort [song] under: its own if known, else its artist's, else null. */
    fun genreOf(song: Song): String? {
        known[song.videoId]?.substringAfter('|', "")?.takeIf { it.isNotEmpty() }?.let { return it }
        return leadArtist(song)?.let { ArtistFacts.genresForSort(it).firstOrNull() }
    }

    /**
     * Looks up the songs in [songs] not yet answered, one at a time, spaced out,
     * and bumps [revision] after each so an open page re-sorts as answers land.
     * The artist fallback is filled in alongside. Cancelling the caller stops it.
     */
    suspend fun lookUp(songs: List<Song>) {
        if (!this::file.isInitialized) return
        val retryAfter = TimeUnit.DAYS.toMillis(RETRY_DAYS)
        val now = { System.currentTimeMillis() }
        val todo = songs.distinctBy { it.videoId }
        val todoIds = todo.mapTo(HashSet()) { it.videoId }
        var done = 0
        try {
            for (song in todo) {
                _progress.value = Progress(done, todo.size, todoIds)
                done++
                val entry = known[song.videoId]
                val stamp = entry?.substringBefore('|')?.toLongOrNull() ?: 0L
                val hasGenre = entry?.substringAfter('|', "")?.isNotEmpty() == true
                if (hasGenre || now() - stamp < retryAfter) continue
                val artist = leadArtist(song)
                val genre = runCatching {
                    withContext(Dispatchers.IO) { fetch(song.title, artist) }
                }.onFailure { Log.w(TAG, "Genre lookup failed for ${song.title}", it) }.getOrNull()
                // A network failure leaves no entry so it is tried again later.
                if (genre != null) {
                    known[song.videoId] = "${now()}|$genre"
                    dirty = true
                } else if (entry == null) {
                    // Not found, or failed: don't hammer, but the artist fallback still applies.
                    known[song.videoId] = "${now()}|"
                    dirty = true
                }
                _revision.value++
                delay(SPACING_MS)
            }
            ArtistFacts.lookUpGenres(songs.mapNotNull { leadArtist(it) })
        } finally {
            _progress.value = null
            save()
        }
    }

    private fun fetch(title: String, artist: String?): String? {
        val term = listOfNotNull(artist, title).joinToString(" ")
        val url = "https://itunes.apple.com/search?term=${Uri.encode(term)}" +
            "&country=TW&media=music&entity=song&limit=5&lang=zh_tw"
        val request = Request.Builder().url(url)
            .header("User-Agent", "BitChord/${BuildConfig.VERSION_NAME}").build()
        val body = Http.client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) return null
            r.body?.string()
        } ?: return null
        val results = Json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return null
        fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val wantTitle = norm(title)
        val wantArtist = artist?.let { norm(it) }
        // Only a result that agrees on the title (and the artist, if known) is believed.
        for (r in results) {
            val o = r.jsonObject
            val t = norm(o["trackName"]?.jsonPrimitive?.content.orEmpty())
            val a = norm(o["artistName"]?.jsonPrimitive?.content.orEmpty())
            val titleOk = t.isNotEmpty() && (t.contains(wantTitle) || wantTitle.contains(t))
            val artistOk = wantArtist == null || wantArtist.isEmpty() || a.contains(wantArtist) || wantArtist.contains(a)
            if (titleOk && artistOk) {
                val g = o["primaryGenreName"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (g.isNotEmpty() && g != "音樂" && !g.equals("Music", true)) return g
            }
        }
        return null
    }
}
