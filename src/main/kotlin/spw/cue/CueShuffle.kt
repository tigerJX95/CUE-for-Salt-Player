package spw.cue

import java.nio.file.Path
import kotlin.random.Random

internal data class CueShuffleEntry(
    val sourceIndex: Int, val audio: Path?, val sourceId: String,
    val track: CueTrack?, val durationMs: Long
) {
    val key: String = track?.let(SongVisibility::key) ?: "source:${audio ?: sourceId}"
    val startMs: Long get() = track?.startMs ?: 0L
}

/** Keep one filtered index per projection. The current song changes much more often than removals. */
internal class ShuffleIndices(private val all: IntArray, private val cueRanks: PositionIndex<String>) {
    private class Filtered(val removed: Set<String>, val indices: IntArray)
    @Volatile private var last: Filtered? = null

    fun rowForKey(key: String): Int? = all.getOrNull(cueRanks[key])

    fun playable(removed: Set<String>): IntArray {
        if (removed.isEmpty()) return all
        val cached = last
        if (cached != null && (cached.removed === removed ||
                removed !is RemovedSnapshot && cached.removed == removed)) return cached.indices
        // Callers outside SongVisibility may mutate a set in place, even without changing its size.
        val snapshot = if (removed is RemovedSnapshot) removed else removed.toSet()
        // Index the smaller side. Removals from other pages do not force a copy of this pool.
        val blocked = java.util.BitSet()
        if (snapshot.size <= cueRanks.size) {
            for (key in snapshot) {
                val rank = cueRanks[key]
                if (rank >= 0) blocked.set(rank)
            }
        } else {
            cueRanks.forEach { key, rank -> if (key in snapshot) blocked.set(rank) }
        }
        val result = if (blocked.isEmpty) all else {
            val kept = IntArray(all.size - blocked.cardinality())
            var start = 0
            var out = 0
            var skip = blocked.nextSetBit(0)
            while (skip >= 0) {
                all.copyInto(kept, out, start, skip)
                out += skip - start
                start = blocked.nextClearBit(skip)
                skip = blocked.nextSetBit(start)
            }
            all.copyInto(kept, out, start)
        }
        last = Filtered(snapshot, result)
        return result
    }
}

internal fun IntArray.drawExcept(current: Int, random: Random): Int? {
    val skip = if (current < 0) -1 else binarySearch(current)
    val count = size - if (skip >= 0) 1 else 0
    if (count == 0) return null
    val rank = random.nextInt(count)
    return this[if (skip in 0..rank) rank + 1 else rank]
}

internal class CueShuffleCandidates(rows: List<CueShuffleEntry>) {
    val entries: List<CueShuffleEntry>
    private val candidates: ShuffleIndices
    // Chain slots per audio in display order, including non-contiguous and pathless rows.
    private val first: PositionIndex<Path?>
    private val next: IntArray
    init {
        val unique = ArrayList<CueShuffleEntry>(rows.size)
        val segments = rows.count { it.track != null }
        val cueRanks = PositionIndex<String>(segments)
        val files = HashSet.newHashSet<String>(rows.size - segments)
        var runs = 0
        for (entry in rows) {
            val fresh = if (entry.track == null) files.add(entry.key)
                else cueRanks.put(entry.key, unique.size) < 0
            if (fresh) {
                // Adjacent segments normally share a Path object. Count runs as an upper
                // bound, retaining normal path equality for interleaved or copied paths.
                if (unique.isEmpty() || unique.last().audio !== entry.audio) runs++
                unique.add(entry)
            }
        }
        entries = unique
        candidates = ShuffleIndices(IntArray(entries.size) { it }, cueRanks)
        first = PositionIndex(runs)
        next = IntArray(entries.size)
        for (i in entries.indices.reversed()) next[i] = first.put(entries[i].audio, i, replace = true)
    }

    fun current(audio: Path?, track: CueTrack?): CueShuffleEntry? {
        var i = first[audio]
        while (i >= 0) {
            val row = entries[i]
            if (row.track?.matchesPlaybackTrack(track) ?: (track == null)) return row
            i = next[i]
        }
        return null
    }

    fun contains(row: CueShuffleEntry): Boolean {
        var i = first[row.audio]
        while (i >= 0) {
            if (entries[i].key == row.key) return true
            i = next[i]
        }
        return false
    }

    fun choose(
        currentAudio: Path?, currentTrack: CueTrack?, removed: Set<String>, random: Random = Random.Default
    ): CueShuffleEntry? {
        val pool = candidates.playable(removed)
        var i = first[currentAudio]
        var skip = -1
        while (i >= 0) {
            val track = entries[i].track
            if (track == null || track.matchesPlaybackTrack(currentTrack)) {
                if (skip >= 0) return chooseMultiple(pool, currentAudio, currentTrack, random)
                skip = i
            }
            i = next[i]
        }
        return pool.drawExcept(skip, random)?.let(entries::get)
    }

    // A pathless source or a queue with both the image and its segments can exclude several rows.
    private fun chooseMultiple(pool: IntArray, audio: Path?, track: CueTrack?, random: Random): CueShuffleEntry? {
        fun eligible(index: Int): Boolean {
            val row = entries[index]
            return row.audio != audio || row.track != null && !row.track.matchesPlaybackTrack(track)
        }
        val count = pool.count(::eligible)
        if (count == 0) return null
        var rank = random.nextInt(count)
        return entries[pool.first { eligible(it) && rank-- == 0 }]
    }
}

/** A completed source/segment switch must release the gate in every playback mode. */
internal data class CuePendingTransition(val audio: Path?, val track: CueTrack?, val expires: Long) {
    fun blocks(currentAudio: Path?, currentTrack: CueTrack?, now: Long = System.nanoTime()): Boolean =
        now < expires && !(currentAudio == audio && (track == null || track.matchesPlaybackTrack(currentTrack)))
}

/** A seek or source change establishes a new boundary instead of ending the former track. */
internal class CueShuffleBoundary {
    private data class Anchor(
        val source: Any, val track: CueTrack, val endMs: Long,
        val positionMs: Long, val sampledAt: Long, val seekAt: Long?
    )
    private var anchor: Anchor? = null

    fun reset() { anchor = null }

    fun observe(
        source: Any, tracks: List<CueTrack>, positionMs: Long, durationMs: Long,
        seekAt: Long?, playing: Boolean?, now: Long = System.nanoTime(), speed: Float = 1f
    ): CueTrack? {
        val previous = anchor
        val current = cueTrackAt(tracks, positionMs, durationMs)
        anchor = current?.let { track ->
            CuePlaybackWindow.from(track, durationMs)?.let { window ->
                Anchor(source, track, window.endMs, positionMs, now, seekAt)
            }
        }
        if (playing == false || previous == null || previous.source !== source || previous.seekAt != seekAt) return null
        if (positionMs < previous.positionMs || positionMs < previous.endMs || previous.positionMs >= previous.endMs) return null
        val elapsedMs = ((now - previous.sampledAt).coerceAtLeast(0L) / 1_000_000.0)
        val plausibleAdvance = elapsedMs * speed.takeIf { it.isFinite() && it > 0f }.let { it ?: 1f } + 750.0
        if (positionMs - previous.positionMs > plausibleAdvance) return null
        return previous.track
    }
}

/** Commit a native-queue move only after playback accepted it. */
internal fun ArrayDeque<CueShuffleEntry>.recordShuffleMove(
    direction: Int, previous: CueShuffleEntry?, departed: CueShuffleEntry?
) {
    if (direction < 0) {
        if (previous == null) clear()
        else while (isNotEmpty()) if (removeLast().key == previous.key) break
    } else if (departed != null && lastOrNull()?.key != departed.key) {
        addLast(departed)
        while (size > 128) removeFirst()
    }
}
