package spw.cue

import java.nio.file.Path

// One entry per monitor. Re-read the raw location on every callback, even for
// a reused ID. No media, CUE results or file existence checks are cached.
internal class PlaybackPath {
    private class Entry(val raw: String, val path: Path?)
    @Volatile private var last: Entry? = null

    fun resolve(raw: String?): Path? {
        if (raw == null) {
            last = null
            return null
        }
        val previous = last
        if (previous != null && previous.raw == raw) return previous.path
        val path = LibraryProbe.localPath(raw)
        last = if (raw.length <= 8192) Entry(raw, path) else null
        return path
    }
}

// During reimport a stale cursor can point at a different file with the same ID.
// Keep the cursor for duplicates, but never accept two conflicting local paths.
internal fun currentQueueIndex(
    sources: List<HostCueQueue.Source>, cursor: Int?, media: Any, id: String, audio: Path?
): Int? {
    fun compatible(source: HostCueQueue.Source) = if (audio != null && source.audio != null)
        audio == source.audio else id == source.id
    val selected = cursor?.let(sources::getOrNull)
    if (selected != null && compatible(selected) && (selected.media === media || selected.id == id)) return selected.index
    var exact: Int? = null
    var fallback: Int? = null
    for (source in sources) {
        if (!compatible(source)) continue
        if (source.media === media) return source.index
        if (source.id == id && source.audio == audio && exact == null) exact = source.index
        if (fallback == null) fallback = source.index
    }
    return exact ?: selected?.takeIf { compatible(it) }?.index ?: fallback
}
