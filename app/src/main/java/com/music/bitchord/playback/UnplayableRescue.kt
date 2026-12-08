package com.music.bitchord.playback

import android.os.Build
import androidx.annotation.RequiresApi
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.spotify.LocalPlaylistStore
import com.music.bitchord.data.MonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Finds another upload of a track YouTube will no longer serve.
 *
 * A playlist keeps the video id a track had the day it was added. Labels take
 * releases down and put them back up under new ids, and regional licences
 * change, so the stored id goes on answering "This video is not available"
 * while the same recording sits one search away under another id — which is
 * exactly what the listener found by hand: the "(完整版)" entry dead, the plain
 * catalogue entry of the same song by the same artist playing at once.
 *
 * The bar for "the same song" is deliberately high. A cover sung on stream,
 * a DJ remix, an instrumental or a sped-up edit all share the title and are
 * all worse than silence when the listener asked for the original, so a
 * candidate has to be by the same artist, carry the same title once version
 * notes are set aside, add no version marker the original did not have, and
 * run about as long. Anything that fails that is not offered; the track is
 * skipped as before.
 */
object UnplayableRescue {
    private const val TAG = "Rescue"

    /** How long a "nothing suitable" answer is kept before searching again. */
    private const val MISS_TTL_MS = 10 * 60 * 1000L

    /** Candidates actually opened before giving up; each costs a resolve. */
    private const val MAX_TRIED = 3

    private class Answer(val song: Song?, val at: Long)

    private val answers = ConcurrentHashMap<String, Answer>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Playlist entries already repaired, so one fix is never sent twice. */
    private val repaired = ConcurrentHashMap.newKeySet<String>()

    /**
     * A playable stand-in for [original], proven to resolve, or null when
     * nothing close enough exists. Concurrent asks for one track share one
     * search.
     */
    suspend fun replacementFor(original: Song): Song? {
        val id = original.videoId
        answers[id]?.let { answer ->
            if (answer.song != null || MonotonicClock.nowMs() - answer.at < MISS_TTL_MS) return answer.song
        }
        val lock = locks.getOrPut(id) { Mutex() }
        return lock.withLock {
            answers[id]?.let { answer ->
                if (answer.song != null || MonotonicClock.nowMs() - answer.at < MISS_TTL_MS) {
                    return@withLock answer.song
                }
            }
            val found = try {
                search(original)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "search for a stand-in failed: ${e.message}", about = id)
                null
            }
            answers[id] = Answer(found, MonotonicClock.nowMs())
            found
        }
    }

    private suspend fun search(original: Song): Song? {
        val id = original.videoId
        val title = displayBase(original.title)
        val artist = original.artist.substringBefore(" - Topic").trim()
        if (title.isBlank()) return null
        val query = if (artist.isBlank()) title else "$title $artist"
        TrackLog.i(TAG, "$id is gone; looking for another upload of \"$query\"", about = id)

        for (filter in listOf(SearchFilter.SONGS, SearchFilter.VIDEOS)) {
            val rows = YtMusicRepository.search(query, filter).getOrNull().orEmpty()
            val ranked = rows.mapNotNull { row ->
                when (row) {
                    is SearchResult.TopTrack -> row.song
                    is SearchResult.Track -> row.song
                    is SearchResult.Browse -> null
                }
            }
                .distinctBy { it.videoId }
                .mapNotNull { candidate ->
                    score(original, candidate, strictArtist = filter == SearchFilter.VIDEOS)?.let { candidate to it }
                }
                .sortedBy { it.second }
                .map { it.first }
            for (candidate in ranked.take(MAX_TRIED)) {
                val playable = try {
                    StreamResolver.resolve(candidate.videoId)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TrackLog.d(TAG, "stand-in ${candidate.videoId} does not play either: ${e.message}", about = id)
                    false
                }
                if (playable) {
                    TrackLog.i(
                        TAG,
                        "$id → ${candidate.videoId} \"${candidate.title}\" by ${candidate.artist} (${filter.name})",
                        about = id,
                    )
                    return candidate
                }
            }
        }
        TrackLog.w(TAG, "no faithful stand-in for $id; it will be skipped", about = id)
        return null
    }

    /**
     * Lower is better; null rejects. Duration closeness decides between
     * candidates that pass, with a catalogue song preferred over a video.
     */
    internal fun score(original: Song, candidate: Song, strictArtist: Boolean): Long? {
        if (candidate.videoId == original.videoId) return null
        val originalTitle = normalize(original.title)
        val candidateTitle = normalize(candidate.title)

        // A version the original did not ask for.
        if (MARKERS.any { it in candidateTitle && it !in originalTitle }) return null

        val originalArtists = artistsOf(original.artist)
        val candidateArtists = artistsOf(candidate.artist)
        // Without an artist to hold a candidate to, a title match is as likely
        // to be a cover as the song; not worth the risk.
        if (originalArtists.isEmpty()) return null
        run {
            val shared = candidateArtists.any { c -> originalArtists.any { o -> c == o } }
            val loose = !strictArtist && candidateArtists.any { c ->
                originalArtists.any { o -> o.length >= 2 && c.length >= 2 && (c.contains(o) || o.contains(c)) }
            }
            if (!shared && !loose) return null
        }

        val wanted = base(original.title, originalArtists)
        val got = base(candidate.title, originalArtists)
        if (wanted.isEmpty() || got.isEmpty()) return null
        val sameTitle = wanted == got || run {
            val (short, long) = if (wanted.length <= got.length) wanted to got else got to wanted
            short.length >= 4 && long.contains(short) && short.length * 10 >= long.length * 7
        }
        if (!sameTitle) return null

        val originalMs = original.durationMillis()
        val candidateMs = candidate.durationMillis()
        val gap = if (originalMs > 0 && candidateMs > 0) abs(originalMs - candidateMs) else 0L
        if (originalMs > 0 && candidateMs > 0 && gap > maxOf(45_000L, originalMs * 3 / 10)) return null

        var score = gap
        if (candidate.isVideo) score += 60_000L
        if (wanted != got) score += 20_000L
        return score
    }

    /** The title as a person would type it: version notes in brackets dropped. */
    private fun displayBase(title: String): String =
        BRACKETS.replace(title, " ").replace(Regex("\\s+"), " ").trim().ifBlank { title.trim() }

    /** [displayBase], normalised, with an "Artist - " prefix and punctuation gone. */
    private fun base(title: String, artists: List<String>): String {
        var text = normalize(BRACKETS.replace(title, " "))
        // "陳小滿 - 愛是獎勵還是懲罰": a video titled the uploader's way.
        val dash = text.indexOf(" - ")
        if (dash > 0) {
            val head = text.substring(0, dash).trim()
            if (artists.any { it == head.filterNot(Char::isWhitespace) || head.contains(it) }) {
                text = text.substring(dash + 3)
            }
        }
        return text.filter { it.isLetterOrDigit() }
    }

    private fun artistsOf(raw: String): List<String> =
        normalize(raw.substringBefore(" - Topic").substringBefore(" - topic"))
            .split(',', '，', '&', '、', '/', '＆', '·')
            .flatMap { it.split(" x ", " feat. ", " feat ", " ft. ") }
            .map { part -> part.filter { it.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }

    private val BRACKETS = Regex("[(（\\[【『《][^)）\\]】』》]*[)）\\]】』》]")

    /**
     * Width-folded, lower-cased and, where the platform can, written in
     * Traditional characters — so "爱是奖励" and "愛是獎勵" compare equal.
     */
    internal fun normalize(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        return toTraditional(folded)
    }

    private val hansToHant: ((String) -> String)? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) IcuHant.converter() else null
    }

    private fun toTraditional(text: String): String {
        val convert = hansToHant ?: return text
        return runCatching { convert(text) }.getOrDefault(text)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object IcuHant {
        fun converter(): ((String) -> String)? = runCatching {
            val transliterator = android.icu.text.Transliterator.getInstance("Hans-Hant")
            val convert: (String) -> String = { text -> synchronized(transliterator) { transliterator.transliterate(text) } }
            convert
        }.getOrNull()
    }

    /** Version notes that make a different recording, in both scripts. */
    private val MARKERS: List<String> by lazy {
        listOf(
            "dj", "伴奏", "instrumental", "inst.", "karaoke", "ktv", "remix", "cover", "翻唱", "翻自",
            "live", "现场", "現場", "直播", "歌回", "抖音", "tiktok", "女版", "男版", "合唱版",
            "加速", "降调", "降調", "升调", "升調", "慢速", "sped up", "speed up", "slowed", "reverb",
            "nightcore", "8d", "0.8x", "0.9x", "1.1x", "1.2x", "1.25x", "1.5x", "纯音乐", "純音樂",
            "钢琴版", "鋼琴版", "吉他版", "片段", "副歌", "demo", "国粤", "國粵", "粤语版", "粵語版",
            "英文版", "日文版", "韩文版", "韓文版", "串烧", "串燒", "mashup", "medley", "reaction",
            "教学", "教學", "舞蹈", "dance ver", "mv reaction",
        ).map(::normalize).distinct()
    }

    /**
     * Puts [replacement] where [original] stood in the playlist it was played
     * from, when that playlist is the listener's own. Local playlists are
     * rewritten in place; a YouTube playlist gets the new entry added, moved
     * into the old one's position and the old one removed; Liked Music gets the
     * new song liked and the old one un-liked.
     *
     * @return true when a playlist was changed.
     */
    suspend fun repairPlaylist(original: Song, replacement: Song): Boolean {
        val sourceId = original.playbackSourceId ?: return false
        if (original.playbackSourceType != PlaybackSourceType.BROWSE) return false
        val key = "$sourceId|${original.videoId}"
        if (!repaired.add(key)) return false
        return try {
            when {
                LocalPlaylistStore.getPlaylist(sourceId) != null ->
                    LocalPlaylistStore.replaceSong(sourceId, original.videoId, replacement)
                sourceId == YtMusicRepository.LIKED_MUSIC -> {
                    YtMusicRepository.rate(replacement.videoId, LikeStatus.LIKE).getOrThrow()
                    YtMusicRepository.rate(original.videoId, LikeStatus.INDIFFERENT).getOrThrow()
                    true
                }
                sourceId.startsWith("VL") -> repairYouTubePlaylist(sourceId, original, replacement)
                else -> false
            }.also { changed ->
                // A playlist that is not the listener's, or no longer holds the
                // track, is remembered too: asking again only costs requests.
                if (changed) TrackLog.i(TAG, "playlist $sourceId now holds ${replacement.videoId} in place of ${original.videoId}", about = original.videoId)
            }
        } catch (e: CancellationException) {
            repaired.remove(key)
            throw e
        } catch (e: Exception) {
            repaired.remove(key)
            TrackLog.w(TAG, "could not update playlist $sourceId: ${e.message}", about = original.videoId)
            false
        }
    }

    private suspend fun repairYouTubePlaylist(browseId: String, original: Song, replacement: Song): Boolean {
        if (YtMusicRepository.playlistOwned(browseId).getOrNull() != true) return false
        val before = YtMusicRepository.playlistEntries(browseId).getOrThrow()
        val oldIndex = before.indexOfFirst { it.videoId == original.videoId }
        if (oldIndex < 0) return false
        val oldEntry = before[oldIndex]
        val oldSet = oldEntry.setVideoId ?: return false
        if (before.any { it.videoId == replacement.videoId }) {
            // Already in there: just take the dead copy out.
            YtMusicRepository.removeFromPlaylist(browseId, listOf(oldSet to original.videoId)).getOrThrow()
            return true
        }
        val added = YtMusicRepository.addToPlaylist(browseId, listOf(replacement.videoId)).getOrThrow()
        YtMusicRepository.removeFromPlaylist(browseId, listOf(oldSet to original.videoId)).getOrThrow()
        val newSet = added[replacement.videoId] ?: return true
        val sets = before.mapNotNull { it.setVideoId }
        val current = sets.filter { it != oldSet } + newSet
        val target = sets.map { if (it == oldSet) newSet else it }
        if (current != target) {
            YtMusicRepository.reorderPlaylist(browseId, current, target)
                .onFailure { TrackLog.w(TAG, "new entry left at the end of $browseId: ${it.message}") }
        }
        return true
    }
}
