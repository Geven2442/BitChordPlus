package com.music.bitchord.playback

import android.content.SharedPreferences
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BoundedContextPersistenceTest {

    private lateinit var prefs: FakeSharedPreferences

    @Before
    fun setUp() {
        prefs = FakeSharedPreferences()
        BoundedContextPersistence.initForTesting(prefs)
    }

    @Test
    fun `round trip preserves song metadata source continuation and planned window`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(4) { index ->
            song("track-$index").copy(
                queueTier = QueueTier.CONTEXT,
                artistId = "artist-id",
                artists = listOf(ArtistRef("Artist", "artist-id")),
                albumId = "album-id",
                albumName = "Album",
                isVideo = index == 3,
                isVideoOrigin = index == 3,
                setVideoId = "set-$index",
                radioName = "Station",
                localUri = "content://$index",
                downloadFormat = "FLAC",
                localPath = "/music/$index",
                localDateAddedSeconds = 10L,
                localDateModifiedSeconds = 20L,
                sourceQuality = "LOSSLESS",
                isExplicit = true,
                playbackSource = source.title,
                playbackSourceType = source.type,
                playbackSourceId = source.id,
            )
        }
        val window = QueueWindow(4, shuffleSeed = 1234L).startAt(2, shuffle = true)
        window.upcoming(25, repeatAll = true) // materialise a planned cycle
        val active = window.snapshot()
        val entries = listOf(
            BoundedContextPersistence.Entry(canonical[2].copy(queueEntryId = "current"), 2, 0L),
            BoundedContextPersistence.Entry(canonical[3].copy(queueEntryId = "context-next"), 3, 0L),
            BoundedContextPersistence.Entry(
                song("user").copy(queueTier = QueueTier.USER_QUEUE, queueEntryId = "user"),
            ),
        )
        val state = BoundedContextPersistence.State(
            context = context(canonical, source, ContinuationState.IN_FLIGHT, "page-2"),
            source = source,
            window = active,
            entries = entries,
            currentIndex = 0,
            positionMs = 8_765L,
        )

        val raw = requireNotNull(BoundedContextPersistence.encode(state))
        val restored = requireNotNull(BoundedContextPersistence.decode(raw))
        assertEquals(state.source, restored.source)
        assertEquals(state.window, restored.window)
        assertEquals(state.context.copy(version = 0L), restored.context)
        assertEquals(state.entries, restored.entries)
        assertEquals(8_765L, restored.positionMs)
    }

    @Test
    fun `round trip preserves every continuation state and token shape`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(2) { song("track-$it") }
        val window = QueueWindow(2).startAt(0).snapshot()
        listOf(
            ContinuationState.AVAILABLE to "available-token",
            ContinuationState.IN_FLIGHT to "in-flight-token",
            ContinuationState.EXHAUSTED to null,
            ContinuationState.BLOCKED to "blocked-token",
        ).forEach { (continuationState, token) ->
            val restored = BoundedContextPersistence.decode(
                requireNotNull(
                    BoundedContextPersistence.encode(
                        state(
                            canonical,
                            source,
                            window,
                            entries = listOf(entry("current", QueueTier.CONTEXT, 0, 0L)),
                            currentIndex = 0,
                            sourceSnapshot = context(canonical, source, continuationState, token),
                        ),
                    ),
                ),
            )
            assertEquals(continuationState, restored?.context?.continuationState)
            assertEquals(token, restored?.context?.continuationToken)
        }
    }

    @Test
    fun `projection keeps bounded history ids and arranges all tails by tier`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(8) { song("track-$it") }
        val window = QueueWindow(8).startAt(3, shuffle = false)
        val upcoming = window.upcoming(25)
        val history = listOf(
            entry("old-1", QueueTier.CONTEXT, 0, 0L),
            entry("old-2", QueueTier.CONTEXT, 1, 0L),
            entry("old-3", QueueTier.CONTEXT, 2, 0L),
        )
        val state = state(
            canonical = canonical,
            source = source,
            window = window.snapshot(),
            entries = history + listOf(
                entry("current", QueueTier.CONTEXT, 3, 0L),
                entry("user-1", QueueTier.USER_QUEUE),
                entry("context-4", QueueTier.CONTEXT, 4, 0L),
                entry("auto-1", QueueTier.AUTOPLAY),
                entry("user-2", QueueTier.USER_QUEUE),
                entry("auto-2", QueueTier.AUTOPLAY),
            ),
            currentIndex = history.size,
            sourceSnapshot = context(canonical, source),
        )

        val projected = requireNotNull(BoundedContextPersistence.restoreProjection(state))
        assertEquals(listOf("track-0", "track-1", "track-2", "track-3", "user-1-song", "user-2-song", "track-4", "track-5", "track-6", "track-7", "auto-1-song", "auto-2-song"), projected.entries.map { it.song.videoId })
        assertEquals(listOf("old-1", "old-2", "old-3"), projected.entries.take(3).map { it.song.queueEntryId })
        assertEquals("context-4", projected.entries[6].song.queueEntryId)
        assertEquals(history.size, projected.currentIndex)
        assertEquals(upcoming.map { it.canonicalIndex }, projected.entries.drop(6).take(4).map { it.canonicalIndex })
    }

    @Test
    fun `repeat-all restore does not expose next cycle before active cycle ends`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(4) { song("track-$it") }
        val window = QueueWindow(4).startAt(1)
        val state = state(
            canonical = canonical,
            source = source,
            window = window.snapshot(),
            entries = listOf(
                entry("current", QueueTier.CONTEXT, 1, 0L),
                entry("context-2", QueueTier.CONTEXT, 2, 0L),
            ),
            currentIndex = 0,
            sourceSnapshot = context(canonical, source),
        )

        val projected = requireNotNull(
            BoundedContextPersistence.restoreProjection(state, repeatAll = true),
        )

        assertTrue(
            projected.entries.drop(1).all {
                it.canonicalIndex == null || it.cycleId == 0L
            },
        )
    }

    @Test
    fun `unrelated context history without anchors is retained but never mapped`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(3) { song("track-$it") }
        val window = QueueWindow(3).startAt(1)
        val state = state(
            canonical,
            source,
            window.snapshot(),
            entries = listOf(
                BoundedContextPersistence.Entry(song("from-old-queue").copy(queueTier = QueueTier.CONTEXT, queueEntryId = "old")),
                entry("current", QueueTier.CONTEXT, 1, 0L),
            ),
            currentIndex = 1,
            sourceSnapshot = context(canonical, source),
        )

        val projected = requireNotNull(BoundedContextPersistence.restoreProjection(state))
        assertEquals("from-old-queue", projected.entries.first().song.videoId)
        assertNull(projected.entries.first().canonicalIndex)
        assertNull(projected.entries.first().cycleId)
    }

    @Test
    fun `user and autoplay current rows do not break context cursor validation`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(5) { song("track-$it") }
        val window = QueueWindow(5).startAt(1)
        val entries = listOf(
            entry("history", QueueTier.CONTEXT, 1, 0L),
            entry("current-user", QueueTier.USER_QUEUE),
            entry("context-tail", QueueTier.CONTEXT, 2, 0L),
            entry("current-auto-tail", QueueTier.AUTOPLAY),
        )
        val userCurrent = state(
            canonical = canonical,
            source = source,
            window = window.snapshot(),
            entries = entries,
            currentIndex = 1,
            sourceSnapshot = context(canonical, source),
        )
        val userPlan = requireNotNull(BoundedContextPersistence.restoreProjection(userCurrent))
        assertEquals(listOf("track-1", "current-user-song", "track-2", "track-3", "track-4", "current-auto-tail-song"), userPlan.entries.map { it.song.videoId })

        val autoCurrent = userCurrent.copy(currentIndex = 3)
        val autoPlan = requireNotNull(BoundedContextPersistence.restoreProjection(autoCurrent))
        assertEquals(3, autoPlan.currentIndex)
        assertEquals("current-auto-tail", autoPlan.entries[autoPlan.currentIndex].song.queueEntryId)
    }

    @Test
    fun `history from a completed logical cycle remains restorable`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(3) { song("track-$it") }
        val window = QueueWindow(3).startAt(0)
        window.advanceAutomatically(repeatAll = true)
        window.advanceAutomatically(repeatAll = true)
        val current = requireNotNull(window.advanceAutomatically(repeatAll = true))
        assertEquals(1L, current.cycleId)

        val state = state(
            canonical = canonical,
            source = source,
            window = window.snapshot(),
            entries = listOf(
                entry("previous-1", QueueTier.CONTEXT, 1, 0L),
                entry("previous-2", QueueTier.CONTEXT, 2, 0L),
                entry("current", QueueTier.CONTEXT, current.canonicalIndex, current.cycleId),
            ),
            currentIndex = 2,
            sourceSnapshot = context(canonical, source),
        )

        assertNotNull(BoundedContextPersistence.encode(state))
        assertNotNull(BoundedContextPersistence.restoreProjection(state))
    }

    @Test
    fun `invalid anchors duplicate ids schema and malformed json are rejected`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(3) { song("track-$it") }
        val window = QueueWindow(3).startAt(1)
        val valid = state(
            canonical,
            source,
            window.snapshot(),
            entries = listOf(entry("current", QueueTier.CONTEXT, 1, 0L)),
            currentIndex = 0,
            sourceSnapshot = context(canonical, source),
        )
        assertNull(BoundedContextPersistence.encode(valid.copy(entries = listOf(
            entry("current", QueueTier.CONTEXT, 2, 0L),
        ))))
        assertNull(BoundedContextPersistence.encode(valid.copy(entries = listOf(
            entry("current", QueueTier.CONTEXT, 1, 0L),
            entry("current", QueueTier.USER_QUEUE),
        ))))
        assertNull(BoundedContextPersistence.decode("{\"schemaVersion\":999}"))
        assertNull(BoundedContextPersistence.decode("{\"schemaVersion\":1"))
    }

    @Test
    fun `progress sampling only updates matching persisted entry and clear removes scalars`() {
        val source = QueueSource("Release", PlaybackSourceType.BROWSE, "release-1")
        val canonical = List(2) { song("track-$it") }
        val window = QueueWindow(2).startAt(0)
        val state = state(
            canonical,
            source,
            window.snapshot(),
            entries = listOf(entry("current", QueueTier.CONTEXT, 0, 0L)),
            currentIndex = 0,
            positionMs = 1_000L,
            sourceSnapshot = context(canonical, source),
        )

        BoundedContextPersistence.saveImmediately(state)
        BoundedContextPersistence.savePlaybackState("stale", 99_000L)
        assertEquals(1_000L, requireNotNull(BoundedContextPersistence.load()).positionMs)
        BoundedContextPersistence.savePlaybackState("current", 2_000L)
        assertEquals(2_000L, requireNotNull(BoundedContextPersistence.load()).positionMs)
        BoundedContextPersistence.clearImmediately()
        assertTrue(prefs.getAll().isEmpty())
        assertNull(BoundedContextPersistence.load())
    }

    @Test
    fun `projection remains bounded for large canonical contexts`() {
        listOf(100, 1_000, 10_000).forEach { size ->
            val source = QueueSource("Large", PlaybackSourceType.BROWSE, "large")
            val canonical = List(size) { song("track-$it") }
            val window = QueueWindow(size, shuffleSeed = 55L).startAt(size / 2, shuffle = true)
            val logical = window.upcoming(25)
            val state = state(
                canonical,
                source,
                window.snapshot(),
                entries = listOf(entry("current", QueueTier.CONTEXT, size / 2, 0L)) +
                    logical.mapIndexed { index, item ->
                        entry("context-$index", QueueTier.CONTEXT, item.canonicalIndex, item.cycleId)
                    } + listOf(
                    entry("user", QueueTier.USER_QUEUE),
                    entry("auto", QueueTier.AUTOPLAY),
                ),
                currentIndex = 0,
                sourceSnapshot = context(canonical, source),
            )
            val projected = requireNotNull(BoundedContextPersistence.restoreProjection(state))
            assertTrue(projected.entries.size <= 1 + 25 + 2)
            assertEquals("current", projected.entries.first().song.queueEntryId)
            assertEquals(size / 2, projected.entries.first().canonicalIndex)
            assertEquals(logical.map { it.canonicalIndex }, projected.entries.drop(2).take(25).map { it.canonicalIndex })
        }
    }

    @Test
    fun `a playlist's video playing as its audio still saves where it got to`() {
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val canonical = List(6) { song("track-$it").copy(isVideo = it == 2, queueTier = QueueTier.CONTEXT) }
        val window = QueueWindow(6).startAt(0)
        fun save(at: Int, swapped: Boolean) {
            window.jumpTo(at)
            val rows = canonical.mapIndexed { i, s ->
                val cut = if (swapped && i == 2) s.copy(videoId = "audio-2", isVideo = false) else s
                BoundedContextPersistence.Row(cut.copy(queueEntryId = "row-$i"), i, window.cycleId)
            }
            BoundedContextPersistence.save(
                state(canonical, source, window.snapshot(),
                    BoundedContextPersistence.entriesOf(rows, at, canonical, window.cycleId), at,
                    sourceSnapshot = context(canonical, source)),
            )
        }
        save(0, swapped = false)
        save(2, swapped = true)
        val onVideo = requireNotNull(BoundedContextPersistence.load())
        assertEquals("audio-2", onVideo.entries[onVideo.currentIndex].song.videoId)
        save(4, swapped = true)
        val later = requireNotNull(BoundedContextPersistence.load())
        assertEquals("track-4", later.entries[later.currentIndex].song.videoId)
        val restored = requireNotNull(BoundedContextPersistence.restoreProjection(later))
        assertEquals("track-4", restored.entries[restored.currentIndex].song.videoId)
        assertEquals("audio-2", restored.entries[2].song.videoId)
        assertEquals("track-5", restored.entries.last().song.videoId)
    }

    @Test
    fun `rows a snapshot has no place for do not void it`() {
        val canonical = List(4) { song("track-$it").copy(queueTier = QueueTier.CONTEXT) }
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val window = QueueWindow(4).startAt(1)
        fun row(id: String, at: Int?, entry: String?) = BoundedContextPersistence.Row(
            song(id).copy(queueTier = QueueTier.CONTEXT, queueEntryId = entry), at, at?.let { 0L },
        )
        val rows = listOf(row("track-1", 1, "a"), row("track-1", 1, "b"), row("dragged", null, "b"), row("track-2", 2, null))
        val entries = BoundedContextPersistence.entriesOf(rows, 1, canonical, 0L)
        assertEquals(listOf(null, 1, null, 2), entries.map { it.canonicalIndex })
        assertEquals(QueueTier.USER_QUEUE, entries[2].song.queueTier)
        assertNotNull(
            BoundedContextPersistence.encode(
                state(canonical, source, window.snapshot(), entries, 1, sourceSnapshot = context(canonical, source)),
            ),
        )
    }

    @Test
    fun `rows that lost their place never come back as queued ones`() {
        val canonical = List(6) { song("track-$it").copy(queueTier = QueueTier.CONTEXT) }
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val window = QueueWindow(6).startAt(1)
        // The playing row and all those ahead as a desktop hands them back: no ids, no places.
        val rows = listOf(BoundedContextPersistence.Row(canonical[0].copy(queueEntryId = "a"), 0, 0L)) +
            (1..5).map { BoundedContextPersistence.Row(canonical[it], null, null) } +
            BoundedContextPersistence.Row(canonical[3], null, null) +
            BoundedContextPersistence.Row(song("other").copy(queueTier = QueueTier.CONTEXT), null, null)
        val entries = BoundedContextPersistence.entriesOf(rows, 1, canonical, 0L)
        assertTrue(entries.none { it.song.queueTier == QueueTier.USER_QUEUE })
        val saved = requireNotNull(BoundedContextPersistence.encode(
            state(canonical, source, window.snapshot(), entries, 1, sourceSnapshot = context(canonical, source)),
        ))
        val restored = requireNotNull(BoundedContextPersistence.restoreProjection(requireNotNull(BoundedContextPersistence.decode(saved))))
        assertEquals(List(6) { "track-$it" }, restored.entries.map { it.song.videoId })
    }

    @Test
    fun `stepping back through a shuffle and restarting keeps the order on screen`() {
        val canonical = List(8) { song("track-$it").copy(queueTier = QueueTier.CONTEXT) }
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val window = QueueWindow(8, shuffleSeed = 7L).startAt(2, shuffle = true)
        val order = window.order
        repeat(4) { window.advance() }
        repeat(3) { window.previous() }
        val rows = order.map { BoundedContextPersistence.Row(canonical[it].copy(queueEntryId = "row-$it"), it, 0L) }
        val entries = BoundedContextPersistence.entriesOf(rows, 1, canonical, 0L)
        val restored = requireNotNull(BoundedContextPersistence.restoreProjection(
            state(canonical, source, window.snapshot(), entries, 1, sourceSnapshot = context(canonical, source)),
        ))
        assertEquals(1, restored.currentIndex)
        assertEquals(order.map { "track-$it" }, restored.entries.map { it.song.videoId })
    }

    @Test
    fun `a playing row outside the list leaves the restore to LastPlayed`() {
        val canonical = List(3) { song("track-$it").copy(queueTier = QueueTier.CONTEXT) }
        val stray = BoundedContextPersistence.Row(song("other").copy(queueTier = QueueTier.CONTEXT), null, null)
        assertTrue(BoundedContextPersistence.entriesOf(listOf(stray), 0, canonical, 0L).isEmpty())
    }

    @Test
    fun `rows an earlier version queued by mistake are put back in order`() {
        val canonical = List(5) { song("track-$it").copy(queueTier = QueueTier.CONTEXT) }
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val window = QueueWindow(5).startAt(0)
        assertTrue(window.exclude(QueueWindowEntry(4, 0L)))
        fun queued(id: String, entry: String) = BoundedContextPersistence.Entry(
            song(id).copy(queueTier = QueueTier.USER_QUEUE, queueEntryId = entry),
        )
        val entries = listOf(
            BoundedContextPersistence.Entry(canonical[0].copy(queueEntryId = "now"), 0, 0L),
            queued("track-3", "saved:3"), queued("track-2", "window:x"),
            queued("track-4", "window:moved"), queued("picked", "own"),
        )
        val restored = requireNotNull(BoundedContextPersistence.restoreProjection(
            state(canonical, source, window.snapshot(), entries, 0, sourceSnapshot = context(canonical, source)),
        ))
        assertEquals(
            listOf("track-0", "track-4", "picked", "track-1", "track-2", "track-3"),
            restored.entries.map { it.song.videoId },
        )
    }

    @Test
    fun `a save that cannot be written does not leave the older one to be restored`() {
        val canonical = List(3) { song("track-$it") }
        val source = QueueSource("Mix", PlaybackSourceType.BROWSE, "PL1")
        val window = QueueWindow(3).startAt(0).snapshot()
        val good = state(canonical, source, window, listOf(entry("current", QueueTier.CONTEXT, 0, 0L)), 0, sourceSnapshot = context(canonical, source))
        BoundedContextPersistence.save(good)
        assertNotNull(BoundedContextPersistence.load())
        BoundedContextPersistence.save(good.copy(currentIndex = 9))
        assertNull(BoundedContextPersistence.load())
    }

    @Test
    fun `a long queue is saved again before its saved rows run out`() {
        assertFalse(LastPlayed.runsOut(index = 10, size = 300, savedStart = 0, savedSize = 51))
        assertTrue(LastPlayed.runsOut(index = 26, size = 300, savedStart = 0, savedSize = 51))
        assertFalse(LastPlayed.runsOut(index = 40, size = 51, savedStart = 0, savedSize = 51))
        assertTrue(LastPlayed.runsOut(index = 3, size = 300, savedStart = 20, savedSize = 76))
    }

    private fun context(
        songs: List<Song>,
        source: QueueSource,
        continuationState: ContinuationState = ContinuationState.EXHAUSTED,
        token: String? = null,
    ) = ContextSnapshot(
        contextToken = "context-token",
        sourceKey = "${source.type.name}:${source.id.orEmpty()}",
        browseId = source.id,
        songs = songs,
        version = 8L,
        continuationToken = token,
        continuationState = continuationState,
        diagnostic = if (continuationState == ContinuationState.BLOCKED) {
            ContinuationDiagnostic.NO_PROGRESS
        } else {
            null
        },
    )

    private fun state(
        canonical: List<Song>,
        source: QueueSource,
        window: QueueWindowSnapshot,
        entries: List<BoundedContextPersistence.Entry>,
        currentIndex: Int,
        positionMs: Long = 0L,
        sourceSnapshot: ContextSnapshot,
    ) = BoundedContextPersistence.State(
        context = sourceSnapshot,
        source = source,
        window = window,
        entries = entries,
        currentIndex = currentIndex,
        positionMs = positionMs,
    )

    private fun entry(
        id: String,
        tier: QueueTier,
        canonicalIndex: Int? = null,
        cycleId: Long? = null,
    ) = BoundedContextPersistence.Entry(
        song(canonicalIndex?.let { "track-$it" } ?: "$id-song")
            .copy(queueTier = tier, queueEntryId = id),
        canonicalIndex,
        cycleId,
    )

    private fun song(id: String) = Song(
        videoId = id,
        title = "Title $id",
        artist = "Artist",
        thumbnailUrl = "https://img/$id",
        durationText = "3:21",
    )

    private class FakeSharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = data[key] as? Set<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(this)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class Editor(private val prefs: FakeSharedPreferences) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }
            override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values
                return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun remove(key: String?): SharedPreferences.Editor { if (key != null) removed += key; return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) prefs.data.clear()
                removed.forEach(prefs.data::remove)
                pending.forEach { (key, value) ->
                    if (value == null) prefs.data.remove(key) else prefs.data[key] = value
                }
            }
        }
    }
}
