package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path

internal class NativeQueuePool(
    val queue: HostCueQueue.Snapshot, val candidates: CueShuffleCandidates, val timelines: Map<Path, AlbumCue>
)

private val noCandidates = CueShuffleCandidates(emptyList())

internal fun prepareNativeQueue(
    snapshot: HostCueQueue.Snapshot, cues: Map<Path, LocatedCue>, start: Long,
    active: () -> Boolean, plainFlacHits: Int = 0, plainFlacOverflow: Int = 0,
    loadLibrary: () -> Collection<MediaItem>
): NativeQueuePool {
    val discovered = System.nanoTime()
    if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
    // Retain the physical snapshot for import acknowledgement. Neither ordered nor
    // random navigation consumes a plugin candidate when there is no CUE timeline.
    if (cues.isEmpty()) {
        CueSessionTrace.queueDelegated(snapshot.sources.size, discovered - start, plainFlacHits, plainFlacOverflow)
        return NativeQueuePool(snapshot, noCandidates, emptyMap())
    }
    var libraryNs: Long? = null
    val durations = cueSourceDurations(snapshot.sources, cues.keys, active) {
        val before = System.nanoTime()
        val library = loadLibrary()
        libraryNs = System.nanoTime() - before
        library
    }
    val matched = System.nanoTime()
    val entries = ArrayList<CueShuffleEntry>(snapshot.sources.size)
    val timelines = mutableMapOf<Path, AlbumCue>()
    for (source in snapshot.sources) {
        if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
        val duration = durations[source.index]
        val sheet = cues[source.audio]?.sheet
        val before = entries.size
        if (sheet != null) {
            val tracks = sheet.tracks.filter { it.audio == source.audio }
            for (track in tracks) {
                if (CuePlaybackWindow.from(track, duration) != null) {
                    entries.add(CueShuffleEntry(source.index, source.audio, source.id, track, duration))
                }
            }
            if (entries.size > before) timelines[checkNotNull(source.audio)] = AlbumCue(tracks, duration)
        }
        if (entries.size == before) entries.add(CueShuffleEntry(source.index, source.audio, source.id, null, duration))
        check(entries.size <= 200_000) { "随机分轨候选过多" }
    }
    val candidates = if (timelines.isEmpty()) noCandidates else CueShuffleCandidates(entries)
    val built = NativeQueuePool(snapshot, candidates, timelines)
    CueSessionTrace.queueBuilt(snapshot.sources.size, cues.size, discovered - start, libraryNs,
        matched - discovered - (libraryNs ?: 0L), System.nanoTime() - matched, plainFlacHits, plainFlacOverflow)
    return built
}
