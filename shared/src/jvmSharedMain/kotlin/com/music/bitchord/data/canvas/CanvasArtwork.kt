package com.music.bitchord.data.canvas

import java.text.Normalizer
import java.util.Locale

/**
 * Which provider a clip came from — read in one place, by
 * [CanvasArtworkPlayer][com.music.bitchord.ui.player.CanvasArtworkPlayer]'s
 * caller, to decide whether the backdrop should keep re-tinting itself off
 * the clip as it loops rather than settling on its first frame. See that
 * call site for why Spotify's Canvas gets the periodic re-tint and the other
 * three don't.
 */
enum class CanvasSource { SPOTIFY, APPLE, OTHER }

/**
 * A looping video that stands in for a track's cover art — what Spotify calls
 * a Canvas and Apple calls motion artwork.
 *
 * [url] is what the player mounts; [fallbackUrl] is tried once if that errors,
 * which is how the Apple provider hands over a second rendition of the same
 * clip when the preferred one won't decode. The three metadata fields are not
 * decoration: providers search by free text and will happily return the wrong
 * album's clip, so [matches] re-checks the answer against what's playing.
 */
data class CanvasArtwork(
    val url: String,
    val fallbackUrl: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val source: CanvasSource = CanvasSource.OTHER,
    /**
     * The same clip framed 3:4, when the provider has one. Only the phone
     * player takes it (it runs the clip under the whole screen); everywhere
     * else keeps the square [url].
     */
    val portraitUrl: String? = null,
) {
    /**
     * Whether this clip really belongs to the track we asked about.
     *
     * Title and artists must match exactly once punctuation, case and accents
     * are stripped — a near miss here is a different song by the same artist,
     * which is the one failure mode users notice. The album is only held to
     * that standard when both sides know it: BitChord resolves a track's album
     * asynchronously after the player opens, and a track queued from search
     * may never get one, so requiring it outright would mean no canvas at all
     * for most of a session.
     */
    fun matches(wantTitle: String, wantArtist: String, wantAlbum: String?): Boolean {
        // A store often names the same song with an edition tag the other side lacks —
        // "Blank Space" against "Blank Space (Taylor's Version)" — so a title that
        // differs only by such a tag is still the same song.
        val titleOk = title == null || wantTitle.isBlank() || sameCanvasName(title, wantTitle) ||
            sameCanvasName(title.withoutEdition(), wantTitle.withoutEdition())

        val titleArtists = splitCanvasArtists(wantArtist)
        val ourArtists = splitCanvasArtists(artist.orEmpty())
        val artistOk = artist == null || wantArtist.isBlank() ||
            (titleArtists.isNotEmpty() && ourArtists.isNotEmpty() &&
                titleArtists.all { want -> ourArtists.any { sameCanvasName(it, want) } })

        // Likewise "1989 (Deluxe)" against "1989 (Taylor's Version)": same record, other edition.
        val albumOk = album.isNullOrBlank() || wantAlbum.isNullOrBlank() ||
            sameCanvasRelease(album, wantAlbum) ||
            sameCanvasRelease(album.withoutEdition(), wantAlbum.withoutEdition())

        return titleOk && artistOk && albumOk
    }

    /**
     * [matches] for a clip looked up by release rather than by track, where
     * the "title" is itself an album name and so gets the album's folding —
     * Apple's "춤 (CHOOM) - EP" is the album page's "춤 (CHOOM)".
     */
    fun matchesRelease(wantAlbum: String, wantArtist: String): Boolean {
        val name = title ?: album
        val nameOk = name == null || wantAlbum.isBlank() || sameCanvasRelease(name, wantAlbum)
        return nameOk && matches(wantTitle = "", wantArtist = wantArtist, wantAlbum = wantAlbum)
    }
}

/**
 * [normalizeForMatch] for a release name, with the release-type label the
 * stores append taken off first.
 *
 * Apple names every EP "<name> - EP" and every single "<name> - Single";
 * YouTube Music, Spotify and Tidal call the same records plain "<name>". Held
 * to exact equality, that one suffix turned down Apple's clip for every EP and
 * single the moment the player knew the album — BABYMONSTER's "LOCKED IN" on
 * "춤 (CHOOM) - EP" against YouTube's "춤 (CHOOM)" — which is why a track
 * could show its moving cover while its album was still loading and lose it
 * once the album arrived. Editions ("Deluxe", "Remastered") are left alone:
 * those are different records, often with different clips.
 */
fun String.normalizeAlbumForMatch(): String =
    RELEASE_TYPE_SUFFIX.replace(trim(), "").normalizeForMatch()

private val RELEASE_TYPE_SUFFIX = Regex(
    "(?:\\s*[-\u2013\u2014]\\s*|\\s*[(\\[]\\s*)(?:ep|single|lp|mini album)\\s*[)\\]]?\\s*$",
    RegexOption.IGNORE_CASE,
)

/**
 * Folding for canvas matching that keeps every script's letters, unlike
 * [normalizeForMatch], which keeps only a–z and 0–9 and so turned a purely
 * Chinese, Japanese or Korean title or artist into "". An empty artist list
 * meant no clip ever matched those artists; an empty title meant any such
 * title "matched" any other by the same artist. Width-folded (NFKC), accents
 * dropped, lower-cased and, where the app installs one, run through
 * [canvasScriptFolder] (Simplified → Traditional on Android) so "陈小满" and
 * "陳小滿" agree. [normalizeForMatch] itself stays upstream's.
 */
fun String.canvasKey(): String {
    val width = Normalizer.normalize(this, Normalizer.Form.NFKC)
    val bare = Normalizer.normalize(
        Normalizer.normalize(width, Normalizer.Form.NFD).replace(Regex("\\p{InCombiningDiacriticalMarks}+"), ""),
        Normalizer.Form.NFC,
    )
    val script = canvasScriptFolder?.let { fold -> runCatching { fold(bare) }.getOrNull() } ?: bare
    return script.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/** Set by the Android app to fold Simplified into Traditional Chinese. */
@Volatile
var canvasScriptFolder: ((String) -> String)? = null

/**
 * Whether two names are the same for canvas purposes: equal [canvasKey]s, or —
 * when one side is written in Latin letters only, as stores often do for
 * "춤 (CHOOM)" against "CHOOM" — equal [normalizeForMatch] keys. Two names
 * that both carry other scripts must agree in them, and an empty key never
 * matches anything.
 */
fun sameCanvasName(a: String, b: String): Boolean {
    val ka = a.canvasKey()
    val kb = b.canvasKey()
    if (ka.isEmpty() || kb.isEmpty()) return false
    if (ka == kb) return true
    val la = a.normalizeForMatch()
    val lb = b.normalizeForMatch()
    val oneSideLatin = ka == la || kb == lb
    return oneSideLatin && la.isNotEmpty() && la == lb
}

/** [sameCanvasName] for release names, with Apple's "- EP" / "- Single" folded off. */
fun sameCanvasRelease(a: String, b: String): Boolean =
    sameCanvasName(a.withoutReleaseType(), b.withoutReleaseType())

/** [splitArtists] that keeps names written in any script. */
fun splitCanvasArtists(raw: String): List<String> =
    raw.split(ARTIST_SEPARATORS).map { it.trim() }.filter { it.canvasKey().isNotEmpty() }

/**
 * Takes a trailing edition tag off a title or release name: "(Deluxe)", "(Deluxe Edition)",
 * "(Taylor's Version)", "(Remastered 2011)", "[Expanded]" and the like. Names with no such tag
 * come back untouched, and an empty result falls back to the original.
 */
fun String.withoutEdition(): String {
    val stripped = EDITION_SUFFIX.replace(trim(), "").trim()
    return stripped.ifEmpty { this }
}

private val EDITION_SUFFIX = Regex(
    "\\s*[(\\[\\-\u2013\u2014]\\s*(?:[^()\\[\\]]*\\b(?:version|deluxe|edition|remaster(?:ed)?|expanded|anniversary|bonus|special|explicit|clean|mono|stereo)\\b[^()\\[\\]]*)\\s*[)\\]]?\\s*$",
    RegexOption.IGNORE_CASE,
)

fun String.withoutReleaseType(): String = RELEASE_TYPE_SUFFIX.replace(trim(), "")

/**
 * Case, accents and punctuation all differ between YouTube Music, Apple and
 * Tidal for the same release — "Beyoncé - CRAZY IN LOVE (feat. JAY-Z)" against
 * "Beyonce Crazy in Love feat Jay Z". Fold all three away before comparing.
 */
fun String.normalizeForMatch(): String =
    Normalizer.normalize(this, Normalizer.Form.NFD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

/**
 * One credit string into its individual artists. Every service picks its own
 * separator — commas, ampersands, "feat.", a bare "x" between collaborators —
 * so comparing the joined strings would fail on formatting alone.
 */
fun splitArtists(raw: String): List<String> =
    raw.split(ARTIST_SEPARATORS)
        .map { it.normalizeForMatch() }
        .filter { it.isNotBlank() }

private val ARTIST_SEPARATORS = Regex(
    "(?:\\s*,\\s*|\\s*&\\s*|\\s+×\\s+|\\s+x\\s+|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b)",
    RegexOption.IGNORE_CASE,
)
