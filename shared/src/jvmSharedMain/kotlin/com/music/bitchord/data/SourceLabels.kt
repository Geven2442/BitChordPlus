package com.music.bitchord.data

/**
 * Whether a "Playing from" label is an id rather than a name — what a page
 * opened before its header arrived could stamp on its tracks. Shown as is, it
 * read "Playing from b6fbc6ff6bfbffbbf", and a page reopened from that label
 * kept the id as its title and handed it on to the next queue.
 */
fun isRawSourceId(label: String, sourceId: String?): Boolean {
    val text = label.trim()
    if (text.isEmpty()) return true
    if (sourceId != null && (text == sourceId || text == sourceId.removePrefix("VL") || "VL$text" == sourceId)) return true
    return RAW_SOURCE_ID.matches(text)
}

private val RAW_SOURCE_ID = Regex(
    "^(?:[0-9a-f]{12,}|(?:VL|PL|RD|OLAK5uy_|MPRE|MPSP|UC)[A-Za-z0-9_-]{10,}|local:\\S+|sp_local_\\d+)$",
)
