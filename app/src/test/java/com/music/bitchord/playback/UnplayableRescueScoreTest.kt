package com.music.bitchord.playback

import com.music.bitchord.data.model.Song
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UnplayableRescueScoreTest {

    private fun song(id: String, title: String, artist: String, length: String? = "3:14", video: Boolean = false) =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = length, isVideo = video)

    private val original = song("dead", "Some Song (Full Version)", "Artist")

    @Test
    fun `the same song by the same artist is accepted`() {
        assertNotNull(UnplayableRescue.score(original, song("alive", "Some Song", "Artist"), strictArtist = false))
    }

    @Test
    fun `the same id is never a stand-in`() {
        assertNull(UnplayableRescue.score(original, song("dead", "Some Song", "Artist"), strictArtist = false))
    }

    @Test
    fun `versions the original did not ask for are refused`() {
        for (title in listOf("Some Song (DJ Remix)", "Some Song (Live)", "Some Song - Instrumental", "Some Song (Cover)")) {
            assertNull(title, UnplayableRescue.score(original, song("x", title, "Artist"), strictArtist = false))
        }
    }

    @Test
    fun `markers only count as whole words`() {
        // "Oliver" holds "live", "DJ" would not be a word in "Adjust".
        assertNotNull(UnplayableRescue.score(original, song("y", "Some Song (Oliver Mix Credit)", "Artist"), strictArtist = false))
    }

    @Test
    fun `another artist is refused`() {
        assertNull(UnplayableRescue.score(original, song("z", "Some Song", "Someone Else"), strictArtist = false))
    }

    @Test
    fun `a song far off the original length is refused`() {
        assertNull(UnplayableRescue.score(original, song("w", "Some Song", "Artist", length = "4:30"), strictArtist = false))
    }

    @Test
    fun `no artist to hold the candidate to means no stand-in`() {
        assertNull(UnplayableRescue.score(song("d", "Some Song", ""), song("e", "Some Song", "Artist"), strictArtist = false))
    }

    @Test
    fun `a duet credited with a connecting word matches either singer`() {
        val duet = song("gone", "夏天的风", "XMASwu(吴骜) 和 yihuik苡慧", length = "3:28")
        assertNotNull(UnplayableRescue.score(duet, song("a", "夏天的风", "XMASwu", length = "3:28"), strictArtist = true))
        assertNotNull(UnplayableRescue.score(duet, song("b", "夏天的风", "yihuik苡慧", length = "3:28"), strictArtist = true))
        assertNull(UnplayableRescue.score(duet, song("c", "夏天的风", "別人", length = "3:28"), strictArtist = true))
    }
}
