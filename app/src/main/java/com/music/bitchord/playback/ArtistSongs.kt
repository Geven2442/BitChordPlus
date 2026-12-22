package com.music.bitchord.playback

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.SongSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * An artist's whole song list, as the continuation of the few their landing page opens with.
 *
 * Playing an artist before the full list is in starts a bounded context from what is on screen,
 * carrying [tokenFor] in place of a YouTube continuation. The service then reads the rest exactly
 * as it reads the later pages of an album or playlist: into the same section of the queue, in
 * order, whether or not the artist's page is still open, and dropped if something else is played.
 */
object ArtistSongs {
    private const val PREFIX = "artist-songs:"

    data class Target(val browseId: String, val sort: SongSort)

    fun tokenFor(browseId: String, sort: SongSort): String = "$PREFIX${sort.name}:$browseId"

    /** What [token] asks for, or null when it is one of YouTube's own. */
    fun targetOf(token: String): Target? {
        if (!token.startsWith(PREFIX)) return null
        val (sort, browseId) = token.removePrefix(PREFIX).split(':', limit = 2)
            .takeIf { it.size == 2 && it[1].isNotEmpty() } ?: return null
        return Target(browseId, SongSort.entries.firstOrNull { it.name == sort } ?: SongSort.DEFAULT)
    }

    /**
     * The songs of [full] that [started] has not got. Matched as recordings, not ids: the landing
     * page can carry a song under another id than the full list does.
     */
    fun remaining(started: List<Song>, full: List<Song>): List<Song> =
        full.filterNot { song -> started.any { QueueBuilder.isSameRecording(it, song) } }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = HashMap<String, Deferred<Result<ArtistPage>>>()

    /** Reads the full page; the open page and the player asking together share one read. */
    suspend fun page(browseId: String): Result<ArtistPage> {
        val read = synchronized(running) {
            running[browseId]?.takeIf { it.isActive } ?: scope.async {
                YtMusicRepository.artistPage(browseId)
            }.also { running[browseId] = it }
        }
        val result = read.await()
        synchronized(running) { if (running[browseId] === read) running.remove(browseId) }
        return result
    }
}
