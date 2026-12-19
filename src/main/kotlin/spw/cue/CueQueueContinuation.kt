package spw.cue

import java.nio.file.Path

internal data class CuePlaybackSource(val id: String, val audio: Path?, val media: Any)
internal data class CuePlaybackScope(val sources: List<CuePlaybackSource>, val index: Int)

internal fun sameSongSources(existing: List<CuePlaybackSource>, songs: List<AlbumHookTarget.Track>): Boolean =
    existing.size == songs.size && existing.indices.all { existing[it].id == songs[it].id }

/** Start from the selected page, or retain the established queue when continuing playback. */
internal fun cuePlaybackScope(
    existing: List<CuePlaybackSource>, context: List<CuePlaybackSource>, target: CuePlaybackSource,
    replaceQueue: Boolean = false
): CuePlaybackScope {
    fun index(sources: List<CuePlaybackSource>): Int = sources.indexOfFirst {
        it.id == target.id || target.audio != null && it.audio == target.audio
    }
    val existingIndex = if (replaceQueue) -1 else index(existing)
    if (existing.size > 1 && existingIndex >= 0) return CuePlaybackScope(existing, existingIndex)
    val distinctContext = context.distinctBy { it.audio ?: it.id }
    val contextIndex = index(distinctContext)
    if (contextIndex >= 0 && distinctContext.size > 1) return CuePlaybackScope(distinctContext, contextIndex)
    if (existingIndex >= 0) return CuePlaybackScope(existing, existingIndex)
    return CuePlaybackScope(listOf(target), 0)
}

internal fun cueSourceEdge(tracks: List<CueTrack>, current: CueTrack, durationMs: Long, step: Int): Boolean {
    if (step != -1 && step != 1) return false
    val edge = if (step > 0) tracks.lastOrNull { CuePlaybackWindow.from(it, durationMs) != null }
        else tracks.firstOrNull { CuePlaybackWindow.from(it, durationMs) != null }
    return edge?.matchesPlaybackTrack(current) == true
}

/** Move by source position, so the current disc's first segment is never mistaken for its successor. */
internal fun nextCueQueueSource(
    entries: List<CueShuffleEntry>, currentSource: Int, direction: Int, mode: String?, removed: Set<String>
): CueShuffleEntry? {
    if (direction != -1 && direction != 1 || mode != "Circle" && mode != "CircleEnd") return null
    // Visit in playback direction so equal source indices keep the first/last playable segment.
    // Choose the closest source and retain the loop fallback without regrouping or sorting the queue.
    val forward = direction > 0
    fun before(a: Int, b: Int) = if (forward) a < b else a > b
    var next: CueShuffleEntry? = null
    var wrap: CueShuffleEntry? = null
    val indices = if (forward) entries.indices else entries.indices.reversed()
    for (i in indices) {
        val entry = entries[i]
        if (entry.track != null && entry.key in removed) continue
        val index = entry.sourceIndex
        if (before(currentSource, index)) {
            if (index == currentSource + direction) return entry
            if (next == null || before(index, next.sourceIndex)) next = entry
        } else if (mode == "Circle" && (wrap == null || before(index, wrap.sourceIndex))) {
            wrap = entry
        }
    }
    return next ?: wrap
}
