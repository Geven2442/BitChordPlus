package com.music.bitchord.playback

import android.os.Build
import androidx.annotation.RequiresApi
import com.music.bitchord.data.LikeState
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
import kotlinx.coroutines.withTimeoutOrNull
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
    private const val MAX_TRIED = 2

    /** The whole search, both filters and every resolve, within this. */
    private const val OVERALL_TIMEOUT_MS = 8_000L

    /** Whether an answer for [videoId] is already known, so no wait is coming. */
    fun isSettled(videoId: String): Boolean = answers.containsKey(videoId)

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
            var failed = false
            val found = try {
                // A listener is staring at a stopped player: past this, moving
                // on beats a perfect answer.
                withTimeoutOrNull(OVERALL_TIMEOUT_MS) { search(original) }.also { if (it == null) failed = true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "search for a stand-in failed: ${e.message}", about = id)
                failed = true
                null
            }
            // A search that timed out or never got an answer says nothing about
            // whether a stand-in exists, so it is not remembered as "none".
            if (found != null || !failed) answers[id] = Answer(found, MonotonicClock.nowMs())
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
        // "A(別名) 和 B": the whole string rarely searches well, so also try the
        // title with just the first credited artist, brackets dropped.
        val firstArtist = BRACKETS.replace(artist, " ")
            .split(" 和 ", " 與 ", " 与 ", " & ", "、", ",", "，", "/")
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
        val queries = listOfNotNull(
            query,
            firstArtist?.takeIf { it.isNotBlank() }?.let { "$title $it" }?.takeIf { it != query },
        )

        for (filter in listOf(SearchFilter.SONGS, SearchFilter.VIDEOS)) for (q in queries) {
            val rows = YtMusicRepository.search(q, filter).getOrThrow()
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
        if (MARKERS.any { hasMarker(candidateTitle, it) && !hasMarker(originalTitle, it) }) return null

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

        // Songs carry exact catalogue lengths; a song that runs well off the
        // original is a different edit, not the same record.
        if (!candidate.isVideo && originalMs > 0 && candidateMs > 0 && gap > maxOf(20_000L, originalMs / 10)) return null

        var score = gap
        // An unknown length proves nothing, so it never outranks a known match.
        if (originalMs > 0 && candidateMs <= 0) score += 30_000L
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
            .flatMap { it.split(" x ", " feat. ", " feat ", " ft. ", " 和 ", " 與 ", " 与 ") }
            // "xmaswu(吴骜)" is credited as "xmaswu" on some uploads: accept both.
            .flatMap { part -> listOf(part, BRACKETS.replace(part, " ")) }
            .map { part -> part.filter { it.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }
            .distinct()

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

    /** Simplified → Traditional where the platform can (API 29+), else [text] as is. */
    fun toTraditional(text: String): String {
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

    /**
     * Whether [marker] occurs in [text] as a word of its own. Latin markers
     * need word edges — "Oliver Tree" is not "live", "DJ Snake" credits are
     * not a DJ edit when the artist matched — while CJK markers have no spaces
     * to stand between and are matched as they are.
     */
    private fun hasMarker(text: String, marker: String): Boolean {
        if (marker.any { it.code > 0x2E7F }) return marker in text
        var from = 0
        while (true) {
            val at = text.indexOf(marker, from)
            if (at < 0) return false
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(at + marker.length)
            if ((before == null || !before.isLetterOrDigit()) && (after == null || !after.isLetterOrDigit())) return true
            from = at + 1
        }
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
            "教学", "教學", "舞蹈", "dance ver", "mv reaction", "acoustic", "piano ver", "inst",
            "japanese ver", "korean ver", "english ver", "chinese ver", "jpn ver", "eng ver",
            "カバー", "ライブ", "커버", "라이브", "日語版", "日语版", "韓語版", "韩语版", "英語版", "英语版",
            "cover by", "remastered live", "sped", "slowed + reverb", "tv size", "tv ver",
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
                    // The new upload is liked so Liked Music plays it; the
                    // original stays liked — un-liking is the listener's call.
                    YtMusicRepository.rate(replacement.videoId, LikeStatus.LIKE).getOrThrow()
                    LikeState.set(replacement.videoId, LikeStatus.LIKE)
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
        // The row that was actually playing, when the queue kept its entry id;
        // otherwise the first copy of that track.
        val oldIndex = original.setVideoId
            ?.let { set -> before.indexOfFirst { it.setVideoId == set } }
            ?.takeIf { it >= 0 }
            ?: before.indexOfFirst { it.videoId == original.videoId }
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
