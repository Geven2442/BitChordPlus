package com.music.bitchord.playback

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.DefaultContentMetadata
import java.io.File
import java.lang.reflect.Proxy
import java.util.TreeSet
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeCacheGuardTest {
    @Test
    fun `a restarted loader cannot append a different quality and reopens at the current time`() = runBlocking {
        val disk = Disk()
        disk.write(YouTubeCacheGuard(disk.cache), URL_A, "AAAA")
        val restarted = YouTubeCacheGuard(disk.cache)

        val error = assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            disk.write(restarted, URL_B, "BBBB")
        }

        assertEquals("AAAA", disk.bytes)
        val lock = requireNotNull(restarted.startReadWriteNonBlocking(KEY, 4, 4))
        var attempts = 0
        var reopenedAt = -1L
        assertTrue(YouTubeCacheGuard.retryFrom(
            positionMs = 31_000,
            waitForRelease = { if (++attempts == 2) restarted.releaseHoleSpan(lock) },
            discard = { restarted.discardIncomplete(error.key) },
        ) { positionMs ->
            reopenedAt = positionMs
            disk.write(restarted, URL_B, "BBBBBBBB")
        })
        assertEquals(2, attempts)
        assertEquals(31_000L, reopenedAt)
        assertEquals("BBBBBBBB", disk.bytes)
    }

    @Test
    fun `a refreshed URL for the same file appends to the existing prefix`() {
        val disk = Disk()
        disk.write(YouTubeCacheGuard(disk.cache), URL_A, "AAAA")
        disk.write(
            YouTubeCacheGuard(disk.cache),
            "https://r3.googlevideo.com/videoplayback?lmt=1234&clen=8&itag=251&expire=123",
            "aaaa",
        )

        assertEquals("AAAAaaaa", disk.bytes)
    }

    @Test
    fun `the same itag does not permit a different revision or file size`() {
        val disk = Disk()
        disk.write(YouTubeCacheGuard(disk.cache), URL_A, "AAAA")
        val restarted = YouTubeCacheGuard(disk.cache)

        assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            disk.write(restarted, URL_A.replace("lmt=1234", "lmt=1235"), "BBBB")
        }
        assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            disk.write(restarted, URL_A.replace("clen=8", "clen=9"), "BBBB")
        }
        assertEquals("AAAA", disk.bytes)
    }

    @Test
    fun `a missing identity field requires the same exact URL`() {
        val url = URL_A.substringBefore("&lmt=")
        val disk = Disk()
        val guard = YouTubeCacheGuard(disk.cache)

        disk.write(guard, url, "AA")
        disk.write(guard, url, "AA")
        assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            disk.write(guard, "$url&expire=123", "BBBB")
        }
        assertEquals("AAAA", disk.bytes)
    }

    @Test
    fun `an old incomplete entry cannot be read or continued`() {
        val disk = Disk(bytes = "AAAA")
        val guard = YouTubeCacheGuard(disk.cache)

        assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            guard.beforeRead(KEY, assumeYouTube = true)
        }
        assertThrows(YouTubeCacheGuard.Mismatch::class.java) {
            disk.write(guard, URL_A, "BBBB")
        }
        assertTrue(guard.discardIncomplete(KEY))
        assertEquals("", disk.bytes)
    }

    @Test
    fun `a whole legacy file remains readable offline and survives recovery`() {
        val disk = Disk(bytes = "AAAAAAAA")
        val guard = YouTubeCacheGuard(disk.cache)

        guard.beforeRead(KEY, assumeYouTube = true)
        assertTrue(guard.discardIncomplete(KEY))
        assertEquals("AAAAAAAA", disk.bytes)
    }

    @Test
    fun `an empty entry is reserved before its first writer commits bytes`() {
        val disk = Disk()
        val guard = YouTubeCacheGuard(disk.cache)
        val first = requireNotNull(guard.startReadWriteNonBlocking(KEY, 0, 4))
        guard.beforeUpstream(KEY, URL_A)
        val second = requireNotNull(guard.startReadWriteNonBlocking(KEY, 4, 4))

        assertThrows(YouTubeCacheGuard.Mismatch::class.java) { guard.beforeUpstream(KEY, URL_B) }
        assertFalse(guard.discardIncomplete(KEY))
        guard.releaseHoleSpan(second)
        guard.releaseHoleSpan(first)
        disk.write(guard, URL_B, "BBBBBBBB")
        assertEquals("BBBBBBBB", disk.bytes)
    }

    @Test
    fun `a known non-YouTube entry keeps its existing behavior`() {
        val disk = Disk(bytes = "AAAA", origin = "OTHER")
        val guard = YouTubeCacheGuard(disk.cache)

        guard.beforeRead(KEY, assumeYouTube = false)
        disk.write(guard, null, "aaaa")
        assertEquals("AAAAaaaa", disk.bytes)
    }

    private class Disk(var bytes: String = "", origin: String? = null) {
        private var metadata = DefaultContentMetadata().copyWithMutationsApplied(
            ContentMetadataMutations().apply {
                ContentMetadataMutations.setContentLength(this, 8)
                if (origin != null) set("bc_origin", origin)
            },
        )

        val cache: Cache = Proxy.newProxyInstance(Cache::class.java.classLoader, arrayOf(Cache::class.java)) { _, method, args ->
            when (method.name) {
                "getContentMetadata" -> metadata
                "applyContentMetadataMutations" -> {
                    metadata = metadata.copyWithMutationsApplied(args[1] as ContentMetadataMutations)
                    null
                }
                "getCachedSpans" -> TreeSet<CacheSpan>().apply {
                    if (bytes.isNotEmpty()) add(CacheSpan(KEY, 0, bytes.length.toLong(), 0, File("synthetic-cache")))
                }
                "isCached" -> bytes.length >= args[2] as Long
                "startReadWrite", "startReadWriteNonBlocking" -> CacheSpan(KEY, args[1] as Long, args[2] as Long)
                "releaseHoleSpan" -> null
                "removeResource" -> {
                    bytes = ""
                    metadata = DefaultContentMetadata.EMPTY
                    null
                }
                else -> error("Unexpected cache call: ${method.name}")
            }
        } as Cache

        fun write(guard: YouTubeCacheGuard, url: String?, body: String) {
            val hole = requireNotNull(guard.startReadWriteNonBlocking(KEY, bytes.length.toLong(), body.length.toLong()))
            try {
                guard.beforeUpstream(KEY, url)
                bytes += body
            } finally {
                guard.releaseHoleSpan(hole)
            }
        }
    }

    private companion object {
        const val KEY = "synthetic"
        const val URL_A = "https://r1.googlevideo.com/videoplayback?itag=251&clen=8&lmt=1234"
        const val URL_B = "https://r2.googlevideo.com/videoplayback?itag=140&clen=8&lmt=1234"
    }
}
