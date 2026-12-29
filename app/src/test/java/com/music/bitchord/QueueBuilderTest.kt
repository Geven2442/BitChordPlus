package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.QueueBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueBuilderTest {

    private fun song(id: String, title: String, artist: String = "Arijit Singh") =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null)

    private fun video(id: String, title: String, artist: String = "Arijit Singh") =
        song(id, title, artist).copy(isVideo = true)

    @Test
    fun `the music video cut of a mix is left out`() {
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(
                song("aaa", "Dildaara (Stand By Me)", "Vishal-Shekhar"),
                video("bbb", "Lyrical Video: Dildara Song", "Shafqat Amanat Ali"),
                song("ccc", "Sajni"),
            ),
            limit = 10,
        )
        assertEquals(listOf("aaa", "ccc"), extra.map { it.videoId })
    }

    @Test
    fun `a mix of nothing but videos still plays`() {
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(video("aaa", "One", "A"), video("bbb", "Two", "B")),
            limit = 10,
        )
        assertEquals(listOf("aaa", "bbb"), extra.map { it.videoId })
    }

    @Test
    fun `the video cut of a track is the same recording as its audio`() {
        assertTrue(
            QueueBuilder.isSameRecording(
                song("aaa", "Kesariya"),
                song("bbb", "Kesariya (Official Video)"),
            ),
        )
    }

    @Test
    fun `matches across a longer billing of the same credit`() {
        assertTrue(
            QueueBuilder.isSameRecording(
                song("aaa", "Kesariya", "Arijit Singh"),
                song("bbb", "Kesariya | Official Video", "Arijit Singh, Pritam"),
            ),
        )
    }

    @Test
    fun `a remix is not the original`() {
        assertFalse(
            QueueBuilder.isSameRecording(
                song("aaa", "Kesariya"),
                song("bbb", "Kesariya (Remix)"),
            ),
        )
    }

    @Test
    fun `same title from a different artist is a different song`() {
        assertFalse(
            QueueBuilder.isSameRecording(
                song("aaa", "Perfect", "Ed Sheeran"),
                song("bbb", "Perfect", "One Direction"),
            ),
        )
    }

    @Test
    fun `a reordered credit is the same recording`() {
        assertTrue(
            QueueBuilder.isSameRecording(
                song("aaa", "Kalank (Duet)", "Pritam, Arijit Singh & Shilpa Rao"),
                song("bbb", "Kalank (Duet)", "Shilpa Rao, Arijit Singh, & Pritam"),
            ),
        )
    }

    @Test
    fun `topic channels and casing do not affect the credit`() {
        assertEquals(setOf("arijit singh"), QueueBuilder.artistSet("Arijit Singh - Topic"))
        assertEquals(
            setOf("pritam", "arijit singh"),
            QueueBuilder.artistSet("Pritam feat. Arijit Singh"),
        )
    }

    @Test
    fun `extend drops the seed and anything already queued`() {
        val seed = song("aaa", "Kesariya")
        val extra = QueueBuilder.extend(
            existing = listOf(seed),
            candidates = listOf(seed, song("bbb", "Tum Hi Ho"), song("aaa", "Kesariya")),
            limit = 10,
        )
        assertEquals(listOf("bbb"), extra.map { it.videoId })
    }

    @Test
    fun `extend drops a duplicate that only differs by video cut`() {
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(
                song("aaa", "Channa Mereya"),
                song("bbb", "Channa Mereya (Official Video)"),
                song("ccc", "Ae Dil Hai Mushkil"),
            ),
            limit = 10,
        )
        assertEquals(listOf("aaa", "ccc"), extra.map { it.videoId })
    }

    @Test
    fun `extend honours the limit`() {
        val candidates = (1..10).map { song("v$it", "Song $it", "Artist $it") }
        assertEquals(3, QueueBuilder.extend(emptyList(), candidates, limit = 3).size)
    }

    @Test
    fun `one artist cannot take over the station`() {
        val candidates = (1..6).map { song("v$it", "Song $it", "Badshah") }
        val extra = QueueBuilder.extend(
            existing = listOf(song("seed", "Seed", "Diljit Dosanjh")),
            candidates = candidates,
            limit = 10,
        )
        assertEquals(2, extra.size)
    }

    @Test
    fun `the seed's own artist gets more room than the rest`() {
        val seed = song("seed", "Seed", "Diljit Dosanjh")
        val candidates = (1..8).map { song("v$it", "Song $it", "Diljit Dosanjh") }
        val extra = QueueBuilder.extend(listOf(seed), candidates, limit = 10)
        assertEquals(4, extra.size)
    }

    @Test
    fun `the cap counts a reordered credit as one artist`() {
        val seed = song("seed", "Seed", "Nucleya")
        val candidates = listOf(
            song("v1", "One", "Pritam, Arijit Singh"),
            song("v2", "Two", "Arijit Singh, Pritam"),
            song("v3", "Three", "Pritam & Arijit Singh"),
        )
        val extra = QueueBuilder.extend(listOf(seed), candidates, limit = 10)
        assertEquals(listOf("v1", "v2"), extra.map { it.videoId })
    }

    @Test
    fun `the same song name is offered once however the credits read`() {
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(
                song("aaa", "Can I Call You Now", "Jocelyn 9.4.0 和 KIRE"),
                song("bbb", "Can I Call You Now", "KIRE 和 Jocelyn 9.4.0"),
                song("ccc", "Can I Call You Now", "Someone Else"),
                song("ddd", "Another Song", "Third Artist"),
            ),
            limit = 10,
        )
        assertEquals(listOf("aaa", "ddd"), extra.map { it.videoId })
    }

    @Test
    fun `a song already in the queue is not recommended again under another cut`() {
        val extra = QueueBuilder.extend(
            existing = listOf(song("old", "Can I Call You Now", "KIRE 和 Jocelyn 9.4.0")),
            candidates = listOf(
                song("new", "Can I Call You Now", "Jocelyn 9.4.0 和 KIRE"),
                song("other", "Different Song", "Another"),
            ),
            limit = 10,
        )
        assertEquals(listOf("other"), extra.map { it.videoId })
    }

    @Test
    fun `a remix keeps its own title and stays`() {
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(song("aaa", "Song", "A"), song("bbb", "Song (Remix)", "B")),
            limit = 10,
        )
        assertEquals(listOf("aaa", "bbb"), extra.map { it.videoId })
    }

    @Test
    fun `a music video loses to the song of the same name in a thin video station`() {
        val video = song("vid", "Same Name", "A").copy(isVideo = true)
        val extra = QueueBuilder.extend(
            existing = emptyList(),
            candidates = listOf(
                video,
                song("aud", "Same Name", "A"),
                song("o1", "One", "B").copy(isVideo = true),
            ),
            limit = 10,
            preferVideos = true,
        )
        assertEquals(false, extra.any { it.videoId == "vid" })
    }

    @Test
    fun `one chinese song under two dressed up titles is recommended once`() {
        val extra = QueueBuilder.extend(
            existing = listOf(song("old", "姚曉棠 - 迷人的危險『為什麼最迷人的人都危險』", "4K Music Make")),
            candidates = listOf(
                song("new", "【姚晓棠】《迷人的危险》独唱版来啦", "The light beyond"),
                song("other", "Different Song", "Another"),
            ),
            limit = 10,
        )
        assertEquals(listOf("other"), extra.map { it.videoId })
    }

    @Test
    fun `a bare remix after a dash is not a song name`() {
        assertEquals(null, QueueBuilder.coreKey("晴天 - Remix"))
        assertEquals(true, QueueBuilder.coreKey("姚曉棠 - 迷人的危險『test』") != null)
    }

    @Test
    fun `the same title in traditional and simplified is one recording`() {
        val extra = QueueBuilder.extend(
            existing = listOf(song("a", "一萬零一次沉溺", "李佳薇")),
            candidates = listOf(song("b", "一万零一次沉溺", "李佳薇"), song("c", "Other", "X")),
            limit = 10,
        )
        assertEquals(listOf("c"), extra.map { it.videoId })
    }

    @Test
    fun `an upload titled with its artist is the plain song`() {
        val plain = song("a", "如果還能重來", "PPlin 林芃逸")
        val upload = video("b", "PPLin 林芃逸 - 如果還能重來(Official Music Video)", "PPlin 林芃逸")
        assertTrue(QueueBuilder.isSameTitle(plain, upload))
        assertTrue(QueueBuilder.isSameTitle(upload, plain))
        assertTrue(QueueBuilder.isSameTitle(song("c", "晴天", "周杰倫"), video("d", "周杰倫 - 晴天 (Official MV)", "周杰倫")))
        assertFalse(QueueBuilder.isSameTitle(song("e", "Remix", "X"), song("f", "晴天 - Remix", "周杰倫")))
        assertFalse(QueueBuilder.isSameTitle(plain, song("g", "PPLin 林芃逸 - 另一首歌", "PPlin 林芃逸")))
    }

    @Test
    fun `an upload with a second stage name and an MV suffix is not recommended again`() {
        val audio = song("audio", "Runner Runner", "婁峻碩")
        val mv = video("mv", "婁峻碩SHOU - Runner Runner M/V", "婁峻碩")
        val other = song("other", "Other Song", "Another Artist")
        assertTrue(QueueBuilder.isSameTitle(audio, mv))
        assertTrue(QueueBuilder.isSameTitle(mv, audio))
        assertTrue(QueueBuilder.isSameTitle(audio, mv.copy(isVideo = false)))
        assertEquals(listOf(other), QueueBuilder.extend(listOf(audio), listOf(mv, other), 10, preferVideos = true))
        assertEquals(listOf(other), QueueBuilder.extend(listOf(mv), listOf(audio, other), 10))
        assertFalse(QueueBuilder.isSameTitle(audio, mv.copy(title = "婁峻碩SHOU - Runner Runner (Remix) M/V")))
        assertFalse(QueueBuilder.isSameTitle(audio, mv.copy(title = "其他人SHOU - Runner Runner M/V")))
    }
}
