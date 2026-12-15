package com.music.bitchord.data.connector

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.PlaylistPrivacy
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.isUnresolvedSpotify
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ACTION_TOGGLE_SHUFFLE
import com.music.bitchord.playback.BoundedQueuePlanner
import com.music.bitchord.playback.QueueCoordinator
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.QueueSource
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.playback.playBoundedContext
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import com.music.bitchord.voice.VoiceActions
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * What the Claude connector can ask the phone to do.
 *
 * Every command goes through the same doors the app's own screens use: the
 * playback service's [MediaController], [QueueCoordinator] for where a song
 * lands in the queue, and [YtMusicRepository] for search and the library. So
 * a song Claude queues is queued exactly the way a long-press would queue it.
 *
 * Listen Together is respected the same way as on screen: in a party whose
 * host has locked the controls, only play/pause on this phone and the
 * read-only commands work; and starting something new mid-party is refused,
 * because it would take this phone out of the party's queue.
 *
 * The names and arguments are the server's (see connector/bitchord_connector/server.py).
 */
internal object ConnectorCommands {

    /** A request the phone understood and won't carry out; the message goes back to Claude as is. */
    class Refused(message: String) : Exception(message)

    private const val PARTY_QUEUE_LIMIT = 25

    private var controller: MediaController? = null
    private val controllerLock = Mutex()

    suspend fun run(context: Context, name: String, args: JsonObject): JsonElement = when (name) {
        "status" -> status()
        "now_playing" -> nowPlaying(context)
        "get_queue" -> getQueue(context, args.int("limit") ?: 20)
        "search" -> search(args.string("query").orEmpty(), args.string("kind") ?: "songs", args.int("limit") ?: 8)
        "list_playlists" -> listPlaylists()
        "get_playlist" -> getPlaylist(args.requireString("playlist_id"), args.int("limit") ?: 50)
        "recently_played" -> recentlyPlayed(args.int("limit") ?: 20)
        "set_playing" -> setPlaying(context, args.boolean("playing") ?: true)
        "skip" -> skip(context, args.string("direction") ?: "next")
        "seek" -> seek(context, args.double("position_seconds"), args.double("offset_seconds"))
        "set_volume" -> setVolume(context, args.int("percent") ?: throw Refused("percent is required"))
        "set_mode" -> setMode(context, args.boolean("shuffle"), args.string("repeat"))
        "play" -> play(
            context,
            videoId = args.string("video_id"),
            playlistId = args.string("playlist_id"),
            startIndex = args.int("start_index") ?: 0,
            shuffle = args.boolean("shuffle"),
        )
        "add_to_queue" -> addToQueue(context, args.stringList("video_ids"), args.boolean("play_next") ?: false)
        "rate" -> rate(args.requireString("video_id"), args.string("rating") ?: "like")
        "add_to_playlist" -> addToPlaylist(args.requireString("playlist_id"), args.stringList("video_ids"))
        "create_playlist" -> createPlaylist(
            args.requireString("title"),
            args.stringList("video_ids"),
            args.string("privacy") ?: "private",
        )
        else -> throw Refused("This version of the app doesn't know the command '$name'. Updating BitChord+ may add it.")
    }

    // ---- Reading ---------------------------------------------------------

    private fun status(): JsonElement {
        val party = ListenTogether.state.value
        return buildJsonObject {
            put("in_party", party.inParty)
            put("controls_locked", party.controlsLocked)
            put("casting", CastController.state.value.casting)
            put("signed_in_to_youtube_music", Innertube.cookie != null)
        }
    }

    private suspend fun nowPlaying(context: Context): JsonElement = onPlayer(context) { c ->
        buildJsonObject {
            put("song", c.currentMediaItem?.toSong()?.let(::songJson) ?: JsonNull)
            put("is_playing", c.isPlaying)
            put("position_seconds", (c.currentPosition.coerceAtLeast(0L) / 1000.0).round1())
            c.duration.takeIf { it > 0 }?.let { put("duration_seconds", (it / 1000.0).round1()) }
            put("shuffle", QueueShuffle.enabled.value)
            put("repeat", repeatName(c.repeatMode))
            put("volume_percent", volumePercent(context))
            put("queue_length", c.mediaItemCount)
        }
    }

    private suspend fun getQueue(context: Context, limit: Int): JsonElement = onPlayer(context) { c ->
        val current = c.currentMediaItemIndex
        val end = minOf(c.mediaItemCount, current + 1 + limit.coerceIn(1, 100))
        buildJsonObject {
            put("current", c.currentMediaItem?.toSong()?.let(::songJson) ?: JsonNull)
            put(
                "up_next",
                buildJsonArray {
                    for (i in (current + 1).coerceAtLeast(0) until end) add(songJson(c.getMediaItemAt(i).toSong()))
                },
            )
            put("total_upcoming", (c.mediaItemCount - current - 1).coerceAtLeast(0))
        }
    }

    private suspend fun search(query: String, kind: String, limit: Int): JsonElement {
        if (query.isBlank()) throw Refused("query is empty")
        val filter = when (kind) {
            "songs" -> SearchFilter.SONGS
            "videos" -> SearchFilter.VIDEOS
            "albums" -> SearchFilter.ALBUMS
            "artists" -> SearchFilter.ARTISTS
            "playlists" -> SearchFilter.PLAYLISTS
            else -> SearchFilter.ALL
        }
        val results = YtMusicRepository.search(query, filter).getOrElse { throw Refused("Search failed: ${it.message}") }
        return buildJsonObject {
            put(
                "results",
                buildJsonArray {
                    results.take(limit.coerceIn(1, 25)).forEach { result ->
                        add(
                            when (result) {
                                is SearchResult.TopTrack -> songJson(result.song, kind = "song")
                                is SearchResult.Track -> songJson(result.song, kind = if (result.song.isVideo) "video" else "song")
                                is SearchResult.Browse -> buildJsonObject {
                                    put("kind", result.item.type.name.lowercase())
                                    put("title", result.item.title)
                                    put("subtitle", result.item.subtitle)
                                    put("browse_id", result.item.browseId)
                                    // Albums and playlists can go straight to play(playlist_id=...).
                                    if (result.item.browseId.startsWith("VL") || result.item.browseId.startsWith("MPRE")) {
                                        put("playlist_id", result.item.browseId)
                                    }
                                }
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun listPlaylists(): JsonElement {
        requireSignedIn()
        val lists = YtMusicRepository.userPlaylists().getOrElse { throw Refused("Couldn't load playlists: ${it.message}") }
        return buildJsonObject {
            put(
                "playlists",
                buildJsonArray {
                    lists.forEach { p ->
                        add(
                            buildJsonObject {
                                put("playlist_id", p.playlistId)
                                put("title", p.title)
                                put("subtitle", p.subtitle)
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun getPlaylist(playlistId: String, limit: Int): JsonElement {
        val songs = YtMusicRepository.allSongs(browseIdOf(playlistId))
            .getOrElse { throw Refused("Couldn't open that playlist: ${it.message}") }
        return buildJsonObject {
            put("playlist_id", playlistId)
            put("total", songs.size)
            put("songs", JsonArray(songs.take(limit.coerceIn(1, 200)).map(::songJson)))
        }
    }

    private suspend fun recentlyPlayed(limit: Int): JsonElement {
        requireSignedIn()
        val songs = YtMusicRepository.recentHistory().getOrElse { throw Refused("Couldn't load history: ${it.message}") }
        return buildJsonObject { put("songs", JsonArray(songs.take(limit.coerceIn(1, 50)).map(::songJson))) }
    }

    // ---- Playback --------------------------------------------------------

    private suspend fun setPlaying(context: Context, playing: Boolean): JsonElement = onPlayer(context) { c ->
        // Play/pause stays this phone's own even in a locked party, as on screen.
        if (playing) {
            if (c.mediaItemCount == 0) throw Refused("Nothing is queued. Use play with a song or playlist first.")
            if (c.playbackState == Player.STATE_ENDED) c.seekTo(0L)
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            c.play()
        } else {
            c.pause()
        }
        buildJsonObject { put("is_playing", playing) }
    }

    private suspend fun skip(context: Context, direction: String): JsonElement = onPlayer(context) { c ->
        requireControls()
        if (c.mediaItemCount == 0) throw Refused("Nothing is queued.")
        if (direction == "previous") c.seekToPreviousMediaItem() else c.seekToNextMediaItem()
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        buildJsonObject { put("now", c.currentMediaItem?.toSong()?.let(::songJson) ?: JsonNull) }
    }

    private suspend fun seek(context: Context, position: Double?, offset: Double?): JsonElement = onPlayer(context) { c ->
        requireControls()
        if (c.mediaItemCount == 0) throw Refused("Nothing is playing.")
        val duration = c.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = when {
            position != null -> (position * 1000).toLong()
            offset != null -> c.currentPosition + (offset * 1000).toLong()
            else -> throw Refused("Give position_seconds or offset_seconds.")
        }.coerceIn(0L, duration)
        c.seekTo(target)
        buildJsonObject { put("position_seconds", (target / 1000.0).round1()) }
    }

    private fun setVolume(context: Context, percent: Int): JsonElement {
        val am = audio(context)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (percent.coerceIn(0, 100) / 100f * max).roundToInt(), 0)
        return buildJsonObject { put("volume_percent", volumePercent(context)) }
    }

    private suspend fun setMode(context: Context, shuffle: Boolean?, repeat: String?): JsonElement = onPlayer(context) { c ->
        requireControls()
        if (shuffle != null && shuffle != QueueShuffle.enabled.value) toggleShuffle(c)
        when (repeat) {
            "off" -> c.repeatMode = Player.REPEAT_MODE_OFF
            "one" -> c.repeatMode = Player.REPEAT_MODE_ONE
            "all" -> c.repeatMode = Player.REPEAT_MODE_ALL
        }
        buildJsonObject {
            put("shuffle", shuffle ?: QueueShuffle.enabled.value)
            put("repeat", repeatName(c.repeatMode))
        }
    }

    private suspend fun play(
        context: Context,
        videoId: String?,
        playlistId: String?,
        startIndex: Int,
        shuffle: Boolean?,
    ): JsonElement {
        if ((videoId == null) == (playlistId == null)) throw Refused("Give exactly one of video_id or playlist_id.")
        if (ListenTogether.state.value.inParty) {
            throw Refused(
                "This phone is in a Listen Together party, so starting something new would leave the party's queue. " +
                    "Use add_to_queue instead.",
            )
        }
        requireControls()
        return if (videoId != null) playSong(context, videoId) else playList(context, playlistId!!, startIndex, shuffle)
    }

    /** One song now, as a tap on a search result plays it; AutoPlay carries on after it if it's on. */
    private suspend fun playSong(context: Context, videoId: String): JsonElement {
        val song = YtMusicRepository.trackLinks(videoId).getOrElse { throw Refused("Couldn't find that song: ${it.message}") }
        val source = QueueSource(title = song.title, type = PlaybackSourceType.SEARCH, id = videoId)
        return onPlayer(context) { c ->
            val queue = QueueCoordinator.buildOneOffQueue(
                currentTimeline = keptTimeline(c),
                currentIndex = c.currentMediaItemIndex,
                tappedSong = song,
                source = source,
            )
            c.playSongs(queue, 0)
            buildJsonObject { put("playing", songJson(song)) }
        }
    }

    private suspend fun playList(context: Context, playlistId: String, startIndex: Int, shuffle: Boolean?): JsonElement {
        val browseId = browseIdOf(playlistId)
        val songs = YtMusicRepository.allSongs(browseId)
            .getOrElse { throw Refused("Couldn't open that playlist: ${it.message}") }
            .filterNot { it.isUnresolvedSpotify }
        if (songs.isEmpty()) throw Refused("That playlist has no playable songs.")
        val title = YtMusicRepository.userPlaylists().getOrNull()
            ?.firstOrNull { it.browseId == browseId }?.title
            ?: "Claude"
        val source = QueueSource(title = title, type = PlaybackSourceType.BROWSE, id = browseId)
        val index = startIndex.coerceIn(0, songs.lastIndex)
        return onPlayer(context) { c ->
            if (shuffle != null && shuffle != QueueShuffle.enabled.value) toggleShuffle(c)
            val bounded = songs.size > BoundedQueuePlanner.MAX_PHYSICAL_CONTEXT
            if (bounded && !CastController.state.value.casting) {
                c.playBoundedContext(songs, index, source, continuationToken = null)
            } else {
                val result = QueueCoordinator.buildContextQueue(
                    currentTimeline = keptTimeline(c),
                    currentIndex = c.currentMediaItemIndex,
                    newContextSongs = songs,
                    selectedIndex = index,
                    contextSource = source,
                )
                c.playSongs(result.timeline, result.startIndex)
            }
            buildJsonObject {
                put("playlist", title)
                put("songs", songs.size)
                put("first", songJson(songs[index]))
                put("shuffle", QueueShuffle.enabled.value)
            }
        }
    }

    private suspend fun addToQueue(context: Context, videoIds: List<String>, playNext: Boolean): JsonElement {
        if (videoIds.isEmpty()) throw Refused("video_ids is empty")
        requireControls()
        val found = videoIds.take(PARTY_QUEUE_LIMIT).map { id ->
            YtMusicRepository.trackLinks(id).getOrElse { throw Refused("Couldn't find the song $id: ${it.message}") }
        }
        return onPlayer(context) { c ->
            var toAdd = found
            if (ListenTogether.state.value.inParty) {
                val upcoming = (c.mediaItemCount - (c.currentMediaItemIndex + 1)).coerceAtLeast(0)
                val slots = (PARTY_QUEUE_LIMIT - upcoming).coerceAtLeast(0)
                if (slots == 0) throw Refused("The party queue already has $PARTY_QUEUE_LIMIT songs waiting.")
                toAdd = found.take(slots)
            }
            val current = c.currentMediaItem?.toSong()
            val timeline = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).toSong() }
            var at = if (c.mediaItemCount == 0) {
                0
            } else {
                QueueCoordinator.findUserQueueInsertionIndex(
                    timeline = timeline,
                    currentIndex = c.currentMediaItemIndex,
                    isNext = playNext,
                )
            }
            toAdd.forEach { song ->
                val queued = song.copy(
                    radioName = current?.radioName,
                    playbackSource = current?.playbackSource ?: "Claude",
                    playbackSourceType = current?.playbackSourceType ?: PlaybackSourceType.QUEUE,
                    playbackSourceId = current?.playbackSourceId,
                ).asQueueEntry(QueueTier.USER_QUEUE)
                // In order: each one after the one added before it.
                c.addMediaItem(at++, queued.toMediaItem())
            }
            buildJsonObject {
                put("added", JsonArray(toAdd.map(::songJson)))
                if (toAdd.size < videoIds.size) put("left_out", videoIds.size - toAdd.size)
            }
        }
    }

    // ---- Library ---------------------------------------------------------

    private suspend fun rate(videoId: String, rating: String): JsonElement {
        requireSignedIn()
        val status = when (rating) {
            "like" -> LikeStatus.LIKE
            "dislike" -> LikeStatus.DISLIKE
            "none" -> LikeStatus.INDIFFERENT
            else -> throw Refused("rating must be like, dislike or none")
        }
        YtMusicRepository.rate(videoId, status).getOrElse { throw Refused("Couldn't change the rating: ${it.message}") }
        return buildJsonObject {
            put("video_id", videoId)
            put("rating", rating)
        }
    }

    private suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): JsonElement {
        requireSignedIn()
        if (videoIds.isEmpty()) throw Refused("video_ids is empty")
        YtMusicRepository.addToPlaylist(playlistId.removePrefix("VL"), videoIds)
            .getOrElse { throw Refused("Couldn't add to that playlist: ${it.message}") }
        return buildJsonObject {
            put("playlist_id", playlistId.removePrefix("VL"))
            put("added", videoIds.size)
        }
    }

    private suspend fun createPlaylist(title: String, videoIds: List<String>, privacy: String): JsonElement {
        requireSignedIn()
        val level = when (privacy) {
            "public" -> PlaylistPrivacy.PUBLIC
            "unlisted" -> PlaylistPrivacy.UNLISTED
            else -> PlaylistPrivacy.PRIVATE
        }
        val id = YtMusicRepository.createPlaylist(title, level, videoIds)
            .getOrElse { throw Refused("Couldn't create the playlist: ${it.message}") }
        return buildJsonObject {
            put("playlist_id", id)
            put("title", title)
            put("privacy", level.name.lowercase())
            put("songs", videoIds.size)
        }
    }

    // ---- Helpers ---------------------------------------------------------

    /**
     * Runs [block] on the main thread with the playback service's controller,
     * which is where Media3 wants every call made. One controller is kept for
     * the life of the process and rebuilt if the service dropped it.
     */
    private suspend fun <T> onPlayer(context: Context, block: suspend (MediaController) -> T): T =
        withContext(Dispatchers.Main) {
            val c = controllerLock.withLock {
                controller?.takeIf { it.isConnected }
                    ?: VoiceActions.connect(context).await().also { controller = it }
            }
            block(c)
        }

    /** As on screen: with "keep queued" off, songs waiting in Play next are dropped by a new play. */
    private fun keptTimeline(c: MediaController): List<Song> {
        val timeline = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).toSong() }
        if (AppSettings.keepQueuedOnNewPlay.value) return timeline
        val currentIndex = c.currentMediaItemIndex
        return timeline.filterIndexed { i, s -> i <= currentIndex || s.queueTier != QueueTier.USER_QUEUE }
    }

    private suspend fun toggleShuffle(c: MediaController) {
        c.sendCustomCommand(SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY), Bundle.EMPTY).await()
    }

    private fun requireControls() {
        if (ListenTogether.state.value.controlsLocked) {
            throw Refused("The Listen Together host has locked the controls, so only the host can change what plays.")
        }
    }

    private fun requireSignedIn() {
        if (Innertube.cookie == null) throw Refused("BitChord+ isn't signed in to YouTube Music on this phone.")
    }

    private fun browseIdOf(id: String): String =
        if (id.startsWith("VL") || id.startsWith("MPRE") || id.startsWith("FE")) id else "VL$id"

    private fun audio(context: Context) = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun volumePercent(context: Context): Int {
        val am = audio(context)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    private fun repeatName(mode: Int) = when (mode) {
        Player.REPEAT_MODE_ONE -> "one"
        Player.REPEAT_MODE_ALL -> "all"
        else -> "off"
    }

    private fun Double.round1() = (this * 10).roundToInt() / 10.0

    private fun songJson(song: Song, kind: String? = null): JsonObject = buildJsonObject {
        kind?.let { put("kind", it) }
        put("video_id", song.videoId)
        put("title", song.title)
        put("artist", song.artist)
        song.albumName?.let { put("album", it) }
        song.durationText?.let { put("duration", it) }
        if (song.isVideo) put("is_video", true)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.requireString(key: String): String =
        string(key)?.takeIf { it.isNotBlank() } ?: throw Refused("$key is required")
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}
