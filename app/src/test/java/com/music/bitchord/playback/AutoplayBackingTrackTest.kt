package com.music.bitchord.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoplayBackingTrackTest {
    @Test
    fun `backing versions are recognised by title`() {
        assertTrue(looksLikeBackingTrack("分寸 (伴奏)"))
        assertTrue(looksLikeBackingTrack("Song Name (Instrumental)"))
        assertTrue(looksLikeBackingTrack("曲名 Karaoke Version"))
        assertFalse(looksLikeBackingTrack("分寸"))
        assertFalse(looksLikeBackingTrack("Hello World"))
    }
}
