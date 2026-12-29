package com.music.bitchord.playback

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import kotlinx.coroutines.CancellationException

/** Most AutoPlay-suggested tracks kept queued ahead of the current one at once. */
const val MAX_QUEUED_AUTOPLAY = 10

/**
 * Whether AutoPlay is on for the music this device is playing.
 *
 * In a party it is the party's setting and not this phone's: AutoPlay is shared
 * there, so one member's preference cannot be what decides. [localPreference] is
 * `AppSettings.autoplay` and applies everywhere else.
 *
 * Shared by the playback service and by every surface that draws the toggle,
 * because they went their own ways once and the result was a button that lied:
 * the player read the local preference while the service obeyed the party's, so
 * a listener could sit under "AutoPlay on" getting no suggestions at all, press
 * it, and watch the label stay exactly as it was.
 */
fun autoplayEnabledFor(party: ListenTogether.State, localPreference: Boolean): Boolean =
    if (party.inParty) party.playback.autoplayEnabled else localPreference

/**
 * The one device in a party that tops the queue up, or null if there is none.
 *
 * Everybody runs this over the same membership and gets the same answer, which
 * is what stops five phones appending five different sets of suggestions to one
 * queue. The host supplies while it is connected; otherwise the lowest member id
 * takes over, chosen for being stable rather than for meaning anything.
 *
 * Except in a party locked to its host, where there is no stand-in. The server
 * refuses a `queueAdd` from a listener outright — `host_only`, whatever the
 * listener believes it is doing — so electing one produced a control that was
 * always refused, an error on that listener's phone and suggestions for nobody.
 * Returning null instead lets AutoPlay wait for the host, which is what the
 * party's own policy already says should happen.
 */
fun autoplaySupplierId(party: ListenTogether.State): String? {
    if (!party.inParty) return null
    val host = party.members.firstOrNull { it.isHost && it.connected }?.memberId
    if (party.hostOnlyControl) return host
    return host ?: party.members.asSequence()
        .filter { it.connected }
        .minByOrNull { it.memberId }
        ?.memberId
}

/**
 * Whether AutoPlay should forget its last seed and try the current track again.
 *
 * A completed load normally leaves its seed behind to de-duplicate the several
 * player callbacks caused by one queue edit. If that edit leaves the current
 * track with nothing after it, however, the seed is no longer useful: keeping
 * it would make an enabled AutoPlay queue stay empty forever.
 */
fun autoplayQueueNeedsRefresh(
    enabled: Boolean,
    repeatAll: Boolean,
    currentIndex: Int,
    itemCount: Int,
    loadInProgress: Boolean,
): Boolean = enabled &&
    !repeatAll &&
    !loadInProgress &&
    currentIndex >= 0 &&
    currentIndex == itemCount - 1

/**
 * Finds the YouTube id that should seed AutoPlay for a song. Module tracks do not
 * carry YouTube ids, so they are matched on YouTube before the radio request.
 */
suspend fun youtubeSeedFor(song: Song): String? {
    if (SourceRegistry.parseTrackKey(song.videoId) == null) return song.videoId
    val target = TrackMatcher.targetOf(song)
    val query = TrackMatcher.queries(target).firstOrNull() ?: return null
    return YtMusicRepository.search(query, SearchFilter.SONGS)
        .getOrNull()
        ?.filterIsInstance<SearchResult.Track>()
        ?.map { it.song }
        ?.let { TrackMatcher.best(it, target) }
        ?.videoId
}

/**
 * Loads, de-duplicates and resolves one AutoPlay batch. The playback service is
 * the only caller for the AutoPlay toggle; the player UI's explicit radio start
 * uses this same helper for its initial station batch.
 */
suspend fun loadAutoplayTracks(
    existing: List<Song>,
    seedSong: Song,
    limit: Int = MAX_QUEUED_AUTOPLAY,
): Result<List<Song>> {
    val seed = youtubeSeedFor(seedSong) ?: return Result.success(emptyList())
    // A music video plays on with music videos, as YouTube Music does — unless
    // they would only be converted again, when the station's songs are the answer.
    val videos = seedSong.isVideo && seed == seedSong.videoId && !MusicOnlyPlayback.isActive()
    val related = YtMusicRepository.radio(seed, preferVideo = videos).getOrElse { return Result.failure(it) }
    var extra = QueueBuilder.extend(existing, related, limit, preferVideos = videos)
    // A single or a niche track's radio can hold nothing the queue and the
    // session haven't already got, and the queue then simply stopped after it.
    // Fall back on the same artist's other songs rather than end the session.
    if (extra.isEmpty()) {
        extra = artistFallback(existing, seedSong, limit)
    }
    if (extra.isEmpty()) return Result.success(emptyList())

    return Result.success(extra.map {
        it.copy(
            radioName = seedSong.radioName,
            playbackSource = seedSong.playbackSource,
            playbackSourceType = seedSong.playbackSourceType,
            playbackSourceId = seedSong.playbackSourceId,
        ).asQueueEntry(QueueTier.AUTOPLAY)
    })
}

/**
 * Rows of [rows] to drop because AutoPlay
 * brought a song that is already there, ascending. Between an AutoPlay video and the AutoPlay
 * audio of the same song, the video goes. History, the playing track and the listener's rows never do.
 */
internal fun autoplayRepeats(rows: List<Song>, currentIndex: Int = 0): List<Int> {
    val kept = mutableListOf<Int>()
    val dropped = mutableListOf<Int>()
    for ((i, song) in rows.withIndex()) {
        if (i <= currentIndex || song.queueTier != QueueTier.AUTOPLAY) {
            kept += i
            continue
        }
        val twin = kept.firstOrNull {
            QueueBuilder.isSameRecording(rows[it], song) || QueueBuilder.isSameTitle(rows[it], song)
        }
        if (twin == null) {
            kept += i
        } else if (twin > currentIndex && rows[twin].queueTier == QueueTier.AUTOPLAY && rows[twin].isVideo && !song.isVideo) {
            kept -= twin
            dropped += twin
            kept += i
        } else {
            dropped += i
        }
    }
    return dropped.sorted()
}

/** Words that mark a backing track, which is never a good thing to be played on after a song. */
private val BACKING_MARKERS = listOf(
    "伴奏", "instrumental", "inst.", "karaoke", "ktv", "off vocal", "off-vocal", "backing track", "純音樂", "纯音乐",
)

/** True for an instrumental / karaoke / backing version, going by its title. */
internal fun looksLikeBackingTrack(title: String): Boolean {
    val lower = title.lowercase()
    return BACKING_MARKERS.any { it in lower }
}

/**
 * Other songs by the seed's first credited artist, for when the seed's radio has
 * nothing new to offer. Backing tracks and anything already queued or heard are
 * left out.
 */
private suspend fun artistFallback(existing: List<Song>, seedSong: Song, limit: Int): List<Song> {
    val artist = seedSong.artist
        .split(',', '，', '&', '、', '/', '＆')
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: return emptyList()
    val pool = YtMusicRepository.search(artist, SearchFilter.SONGS)
        .getOrNull()
        ?.filterIsInstance<SearchResult.Track>()
        ?.map { it.song }
        ?.filter { it.artist.contains(artist, ignoreCase = true) && !looksLikeBackingTrack(it.title) }
        .orEmpty()
    return QueueBuilder.extend(existing, pool, limit, preferVideos = false)
}
