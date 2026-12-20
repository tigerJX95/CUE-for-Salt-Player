package spw.cue

import java.nio.file.Path

// Only offer complete, still-present sources from the native album being managed.
// A partially removed disc may contain deliberate per-song exclusions.
internal data class AlbumRecovery(
    val ids: List<String>,
    val rows: Map<String, String>,
    val files: Map<Path, Path>
) {
    val keys get() = rows.keys
}

internal fun ProbeResult.albumRecovery(ids: List<String>, removed: Set<String>): AlbumRecovery? {
    if (ids.isEmpty() || removed.isEmpty()) return null
    val rows = linkedMapOf<String, String>()
    val files = linkedMapOf<Path, Path>()
    for (source in albumRecognition.orEmpty()) {
        val id = matches[source.audio]?.id ?: continue
        val cue = source.cue ?: continue
        if (id !in ids || !source.readable || source.tracks.isEmpty()) continue
        if (source.tracks.any { it.audio != source.audio }) continue
        val disc = source.tracks.associate { SongVisibility.key(it) to cueRowKey(id, it.number) }
        if (disc.size != source.tracks.size || !removed.containsAll(disc.keys)) continue
        files[source.audio] = cue
        rows.putAll(disc)
    }
    return if (rows.isEmpty()) null else AlbumRecovery(ids.toList(), rows, files)
}

// Restrict automatic repair to a completely empty album, including every physical
// source in the host header. Re-read the library and CUE before changing any key.
internal fun SongVisibility.legacyAlbumRecovery(
    ids: List<String>, sources: List<AlbumCueSource>, active: () -> Boolean
): AlbumRecovery? {
    val removed = recovery.value.removedFromLibrary
    if (removed.isEmpty() || !active() || ids.isEmpty() || ids.size != sources.size ||
        ids.toSet().size != ids.size || sources.map { it.trackId }.toSet() != ids.toSet()) return null
    val rows = linkedMapOf<String, String>()
    for ((id, audio, cue) in sources) {
        if (id.isBlank() || cue.tracks.isEmpty() || !removed.containsAll(cue.removalKeys)) return null
        for ((i, track) in cue.tracks.withIndex()) {
            if (track.audio != audio || CuePlaybackWindow.from(track, cue.durationMs) == null) return null
            if (rows.put(cue.removalKeys[i], cueRowKey(id, track.number)) != null) return null
        }
    }
    if (!canRecoverLegacy(rows.keys) || !active()) return null
    val fresh = LibraryProbe.inspectAlbum(ids, active)
    val plan = fresh.albumRecovery(ids, removed) ?: return null
    if (!active() || plan.rows != rows || plan.files.size != ids.size) return null
    if (fresh.albumRecognition.orEmpty().any { source ->
        source.tracks.any { CuePlaybackWindow.from(it, source.durationMs) == null }
    }) return null
    return plan
}
