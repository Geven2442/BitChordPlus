package com.music.bitchord

import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasSource
import com.music.bitchord.data.canvas.normalizeAlbumForMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasAlbumMatchTest {

    private val apple = CanvasArtwork(
        url = "https://example.invalid/clip.m3u8",
        title = "LOCKED IN",
        artist = "BABYMONSTER",
        album = "춤 (CHOOM) - EP",
        source = CanvasSource.APPLE,
    )

    @Test
    fun `an Apple EP is the same record as YouTube's plain album`() {
        assertTrue(apple.matches("LOCKED IN", "BABYMONSTER", "춤 (CHOOM)"))
        assertTrue(apple.matches("LOCKED IN", "BABYMONSTER", null))
    }

    @Test
    fun `a different song on the same EP is still refused`() {
        assertFalse(apple.matches("MOON", "BABYMONSTER", "춤 (CHOOM)"))
    }

    @Test
    fun `release-type labels fold, editions do not`() {
        assertEquals("forever".normalizeAlbumForMatch(), "FOREVER - Single".normalizeAlbumForMatch())
        assertEquals("something", "Something (EP)".normalizeAlbumForMatch())
        assertNotEquals("1989".normalizeAlbumForMatch(), "1989 (Taylor's Version)".normalizeAlbumForMatch())
        assertEquals("the ep", "The EP".normalizeAlbumForMatch())
    }

    @Test
    fun `an album page takes Apple's EP clip`() {
        val record = apple.copy(title = "춤 (CHOOM) - EP")
        assertTrue(record.matchesRelease("춤 (CHOOM)", "BABYMONSTER"))
        assertFalse(record.matchesRelease("WE GO UP", "BABYMONSTER"))
    }
}
