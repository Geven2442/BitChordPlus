package com.music.bitchord.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.io.IOException
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The video ID is still the lookup key for offline playback. The metadata
 * identifies the particular file allowed to fill gaps under that key.
 */
@UnstableApi
internal class YouTubeCacheGuard(private val cache: Cache) : Cache by cache {
    class Mismatch(val key: String) : IOException("YouTube cache file changed for $key")

    // Media3 locks ranges, so two writers of non-overlapping holes can start
    // before either commits a span. The first origin claim must cover both.
    private val writers = mutableMapOf<String, Int>()

    override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan =
        synchronized(cache) { cache.startReadWrite(key, position, length).also(::trackWriter) }

    override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan? =
        synchronized(cache) { cache.startReadWriteNonBlocking(key, position, length)?.also(::trackWriter) }

    private fun trackWriter(span: CacheSpan) {
        if (span.isHoleSpan) writers[span.key] = (writers[span.key] ?: 0) + 1
    }

    override fun releaseHoleSpan(holeSpan: CacheSpan) = synchronized(cache) {
        cache.releaseHoleSpan(holeSpan)
        val key = holeSpan.key
        val remaining = (writers[key] ?: 1) - 1
        if (remaining > 0) {
            writers[key] = remaining
        } else {
            writers.remove(key)
            // A failed open can reserve a file without writing any bytes.
            if (cache.getCachedSpans(key).isEmpty()) clearFileMetadata(key)
        }
    }

    fun beforeRead(key: String, assumeYouTube: Boolean) = synchronized(cache) {
        val metadata = cache.getContentMetadata(key)
        val origin = metadata.get(META_ORIGIN, null as String?)
        if ((origin == "YOUTUBE" || (origin == null && assumeYouTube)) &&
            !metadata.contains(META_FILE) &&
            cache.getCachedSpans(key).isNotEmpty() &&
            !isComplete(key, metadata)
        ) {
            throw Mismatch(key)
        }
    }

    /** [url] is null for other sources and for manifests, which have their own segments. */
    fun beforeUpstream(key: String, url: String?) {
        val file = url?.let(::fileOf)
        synchronized(cache) {
            val metadata = cache.getContentMetadata(key)
            val expected = metadata.get(META_FILE, null as String?)
            if (expected != null) {
                if (expected != file?.id) throw Mismatch(key)
                return
            }
            val origin = metadata.get(META_ORIGIN, null as String?)
            if (file == null && origin != "YOUTUBE") return
            if (cache.getCachedSpans(key).isNotEmpty()) throw Mismatch(key)
            if (file == null || key !in writers) return

            val change = ContentMetadataMutations().set(META_FILE, file.id).set(META_ORIGIN, "YOUTUBE")
            file.length?.let { ContentMetadataMutations.setContentLength(change, it) }
            // Failure to persist the identity must fail the open too.
            cache.applyContentMetadataMutations(key, change)
        }
    }

    fun fileLength(key: String): Long? = synchronized(cache) {
        val metadata = cache.getContentMetadata(key)
        if (!metadata.contains(META_FILE)) return@synchronized null
        ContentMetadata.getContentLength(metadata).takeIf { it > 0 }
    }

    /** Called after the failed loader has closed. A concurrent writer may still hold a range. */
    fun discardIncomplete(key: String): Boolean = synchronized(cache) {
        if (isComplete(key, cache.getContentMetadata(key))) return@synchronized true
        if (key in writers) return@synchronized false
        cache.removeResource(key)
        clearFileMetadata(key)
        true
    }

    private fun isComplete(key: String, metadata: ContentMetadata): Boolean {
        val length = ContentMetadata.getContentLength(metadata)
        return length > 0 && cache.isCached(key, 0, length)
    }

    private fun clearFileMetadata(key: String) {
        if (!cache.getContentMetadata(key).contains(META_FILE)) return
        cache.applyContentMetadataMutations(
            key,
            ContentMetadataMutations().remove(META_FILE).remove(META_ORIGIN).remove(ContentMetadata.KEY_CONTENT_LENGTH),
        )
    }

    private data class FileIdentity(val id: String, val length: Long?)

    private fun fileOf(url: String): FileIdentity {
        val parsed = url.toHttpUrlOrNull()
        val itag = parsed?.queryParameter("itag")?.toIntOrNull()?.takeIf { it > 0 }
        val length = parsed?.queryParameter("clen")?.toLongOrNull()?.takeIf { it > 0 }
        val modified = parsed?.queryParameter("lmt")?.toLongOrNull()?.takeIf { it > 0 }
        if (itag != null && length != null && modified != null) {
            return FileIdentity("$itag:$length:$modified", length)
        }
        // Without all three fields a refreshed URL cannot prove it's the same
        // file. An exact URL may still reopen in this session, without storing
        // its expiring credentials in the cache index.
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return FileIdentity("url:" + digest.joinToString("") { "%02x".format(it) }, length)
    }

    companion object {
        private const val META_FILE = "bc_youtube_file"
        const val META_ORIGIN = "bc_origin"

        fun mismatchIn(error: Throwable?): Mismatch? =
            generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
                .take(8)
                .filterIsInstance<Mismatch>()
                .firstOrNull()

        suspend fun retryFrom(
            positionMs: Long,
            waitForRelease: suspend () -> Unit,
            discard: suspend () -> Boolean,
            reopen: suspend (Long) -> Unit,
        ): Boolean {
            repeat(3) {
                waitForRelease()
                if (discard()) {
                    reopen(positionMs)
                    return true
                }
            }
            return false
        }
    }
}
