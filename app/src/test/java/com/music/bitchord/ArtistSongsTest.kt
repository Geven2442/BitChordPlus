package com.music.bitchord

import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.ArtistSongs
import com.music.bitchord.playback.ContextRegistry
import com.music.bitchord.playback.ContinuationPage
import com.music.bitchord.playback.QueueWindow
import com.music.bitchord.playback.autoplayRepeats
import com.music.bitchord.data.settings.SongSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtistSongsTest {
    private fun song(id: String, title: String = id, tier: QueueTier = QueueTier.CONTEXT, video: Boolean = false) =
        Song(videoId = id, title = title, artist = "OSN", thumbnailUrl = null, isVideo = video, queueTier = tier)

    @Test
    fun `the token names its artist and sort, and is never mistaken for YouTube's`() {
        val token = ArtistSongs.tokenFor("UCabc", SongSort.TITLE_ASC)
        assertEquals(ArtistSongs.Target("UCabc", SongSort.TITLE_ASC), ArtistSongs.targetOf(token))
        assertNull(ArtistSongs.targetOf("4qmFsgKrAhIhVkx"))
    }

    @Test
    fun `an artist started early plays on in the full list's order`() {
        val full = (1..48).map { song("s$it") }
        val landing = full.take(4) + song("other-id", "s5")
        val registry = ContextRegistry()
        registry.register("t", "k", "UCabc", landing, ArtistSongs.tokenFor("UCabc", SongSort.DEFAULT))
        val window = QueueWindow(landing.size).startAt(0, false)
        val request = registry.claimContinuation("t")!!
        registry.complete(request, ContinuationPage(ArtistSongs.remaining(landing, full), null))
        val songs = registry.snapshot()!!.songs
        window.extendTo(songs.size)
        val order = window.slice(1, 47).map { songs[it.canonicalIndex].title }
        assertEquals((2..48).map { "s$it" }, order)
    }

    @Test
    fun `of an AutoPlay song and its video the song stays`() {
        val rows = listOf(
            song("now"),
            song("mine", "Mine", QueueTier.USER_QUEUE),
            song("v", "KISS N TELL", QueueTier.AUTOPLAY, video = true),
            song("x", "Else", QueueTier.AUTOPLAY),
            song("a", "KISS N TELL", QueueTier.AUTOPLAY),
            song("again", "now", QueueTier.AUTOPLAY),
            song("m2", "Mine", QueueTier.AUTOPLAY, video = true),
        )
        assertEquals(listOf(2, 5, 6), autoplayRepeats(rows))
    }

    @Test
    fun `autoplay cannot replay an alternate music video for a song already heard`() {
        val audio = song("audio", "Runner Runner", QueueTier.AUTOPLAY).copy(artist = "婁峻碩")
        val mv = song("mv", "婁峻碩SHOU - Runner Runner M/V", QueueTier.AUTOPLAY, video = true)
            .copy(artist = "婁峻碩")
        val current = song("current")
        val manuallyQueued = mv.copy(videoId = "manual", queueTier = QueueTier.USER_QUEUE)
        val rows = listOf(audio, current, mv, manuallyQueued, song("another", tier = QueueTier.AUTOPLAY))

        assertEquals(listOf(2), autoplayRepeats(rows, currentIndex = 1))
        assertEquals(listOf(2), autoplayRepeats(listOf(mv, current, audio), currentIndex = 1))
        assertEquals(listOf(1), autoplayRepeats(listOf(current, mv, audio)))
    }
}
