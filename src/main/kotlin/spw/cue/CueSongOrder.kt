package spw.cue

import java.nio.file.Path
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class OrderedSong(
    val source: AlbumHookTarget.Track, val cue: CueTrack?, val wholeArtist: String? = null,
    val visibilityKey: String? = cue?.let(SongVisibility::key)
)

/** Keep the visible song order separately from the native queue of whole audio files. */
internal object CueSongOrder {
    // Only the main Songs page supplies this projection. The booklet and album keep their own scope.
    class Songs(
        val rows: List<OrderedSong>,
        split: Set<String> = rows.mapNotNullTo(hashSetOf()) { if (it.cue != null) it.source.id else null }
    ) {
        // Prepare indices with the projection so the first skip never has to scan the library for CUE.
        private val candidates: IntArray
        init {
            val seenFiles = hashSetOf<String>()
            val seenCues = hashSetOf<String>()
            val indices = IntArray(rows.size)
            var count = 0
            for ((index, row) in rows.withIndex()) {
                val unique = if (row.visibilityKey != null) seenCues.add(row.visibilityKey)
                    else row.source.id !in split && seenFiles.add(row.source.id)
                if (unique) indices[count++] = index
            }
            candidates = if (count == indices.size) indices else indices.copyOf(count)
        }

        fun startIndex(source: String?, mode: String?, excluded: Set<String>): Int? = when {
            source != null -> rows.indexOfFirst { it.source.id == source && it.cue == null }.takeIf { it >= 0 }
            mode == "Random" -> choose(-1, excluded)
            else -> 0.takeIf { rows.isNotEmpty() }
        }

        fun available(index: Int, current: Int, excluded: Set<String>): Boolean {
            val row = rows[index]
            return index != current && (row.visibilityKey == null || row.visibilityKey !in excluded)
        }

        fun choose(current: Int, excluded: Set<String>, random: Random = Random.Default): Int? {
            val pool = candidates
            if (excluded.isEmpty()) {
                val skip = pool.binarySearch(current)
                val count = pool.size - if (skip >= 0) 1 else 0
                if (count == 0) return null
                val rank = random.nextInt(count)
                return pool[if (skip in 0..rank) rank + 1 else rank]
            }
            val count = pool.count { available(it, current, excluded) }
            if (count == 0) return null
            var rank = random.nextInt(count)
            return pool.firstOrNull { available(it, current, excluded) && rank-- == 0 }
        }
    }

    internal class Cursor(
        val rows: List<OrderedSong>,
        val index: Int,
        val active: () -> Boolean,
        val play: ((OrderedSong, Boolean, Boolean) -> Unit)?,
        val songs: Songs? = null,
        val history: List<Int> = emptyList()
    ) {
        val row: OrderedSong get() = rows[index]
        fun handles(mode: String?) = play != null && (isOrdered(mode) || mode == "Random" && songs != null)
        @Volatile private var reachedSource = false

        fun matches(id: String?, audio: Path?): Boolean =
            id == row.source.id || audio != null && audio == row.cue?.audio

        fun hasReachedSource(matches: Boolean): Boolean {
            if (matches) reachedSource = true
            return reachedSource
        }
    }

    private val selected = MutableStateFlow<Cursor?>(null)

    val wholeSourceId = selected.map { it?.wholeSourceId() }.distinctUntilChanged()

    private fun Cursor.wholeSourceId(): String? = row.source.id.takeIf { row.cue == null && active() }

    fun isWholeFile(id: String?): Boolean = id != null && id == selected.value?.wholeSourceId()

    fun wholeFileArtist(id: String?): String? {
        val cursor = selected.value ?: return null
        return cursor.row.wholeArtist.takeIf { id != null && id == cursor.wholeSourceId() }
    }

    fun clear() { selected.value = null }

    fun isOrdered(mode: String?): Boolean = mode == "Circle" || mode == "CircleEnd"

    fun start(
        rows: List<OrderedSong>, index: Int, active: () -> Boolean,
        replaceQueue: Boolean = true, switchSource: Boolean = true,
        play: (OrderedSong, Boolean, Boolean) -> Unit
    ) {
        begin(Cursor(rows, index, active, play), switchSource, replaceQueue)
    }

    fun startSongs(songs: Songs, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        begin(Cursor(songs.rows, index, active, play, songs), switchSource = true, replaceQueue = true)
    }

    fun resumeSongs(songs: Songs, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        selected.value = Cursor(songs.rows, index, active, play, songs)
    }

    fun inSongs(): Boolean = selected.value?.let { it.songs != null && it.active() } == true

    private fun begin(cursor: Cursor, switchSource: Boolean, replaceQueue: Boolean) {
        selected.value = cursor
        try {
            checkNotNull(cursor.play)(cursor.row, switchSource, replaceQueue)
        } catch (error: Throwable) {
            selected.compareAndSet(cursor, null)
            throw error
        }
    }

    fun remember(rows: List<OrderedSong>, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        selected.value = Cursor(rows, index, active, play)
    }

    fun startWholeFile(source: AlbumHookTarget.Track, artist: String? = null, active: () -> Boolean) {
        selected.value = Cursor(listOf(OrderedSong(source, null, artist)), 0, active, play = null)
    }

    fun sourceChanged(id: String?, audio: Path?) {
        // Rebuilding the host queue can briefly emit no current media.
        if (id == null && audio == null) return
        matchingCursor(id, audio)
    }

    private fun matchingCursor(id: String?, audio: Path?): Cursor? {
        val cursor = selected.value ?: return null
        if (!cursor.active()) return null
        val matches = cursor.matches(id, audio)
        if (cursor.hasReachedSource(matches) && !matches && (id != null || audio != null)) {
            selected.compareAndSet(cursor, null)
        }
        return cursor.takeIf { matches }
    }

    fun current(mode: String?, id: String?, audio: Path?): Cursor? =
        matchingCursor(id, audio)?.takeIf { it.handles(mode) }

    fun ownsNavigation(mode: String?): Boolean =
        selected.value?.let { it.handles(mode) && it.active() } == true

    fun step(
        mode: String?, id: String?, audio: Path?, direction: Int,
        excluded: Set<String>, stop: () -> Unit
    ): Boolean {
        val cursor = current(mode, id, audio)
        if (!ownsNavigation(mode)) return false
        // During a source switch and at the first row, there is no native CUE mark to step to.
        if (cursor != null) advance(cursor, mode, direction, excluded, stop)
        return true
    }

    fun advance(
        cursor: Cursor, mode: String?, direction: Int,
        excluded: Set<String>, stop: () -> Unit, segmentEnded: Boolean = false, atFileEnd: Boolean = false
    ): Boolean {
        val play = cursor.play ?: return false
        if (!cursor.active() || selected.value !== cursor || !cursor.handles(mode)) return false
        val shuffle = cursor.songs?.takeIf { mode == "Random" }
        val previous = if (shuffle != null && direction < 0) cursor.history.indexOfLast {
            shuffle.available(it, cursor.index, excluded)
        } else -1
        val next = when {
            shuffle == null -> nextOrderedSong(cursor.rows, cursor.index, direction, mode == "Circle", excluded)
            previous >= 0 -> cursor.history[previous]
            else -> shuffle.choose(cursor.index, excluded)
                ?: cursor.index.takeUnless { cursor.row.visibilityKey?.let(excluded::contains) == true }
        }
        if (next == null) {
            if (direction < 0) return false
            stop()
            return true
        }
        val history = when {
            shuffle == null -> emptyList()
            previous >= 0 -> cursor.history.take(previous)
            else -> cursor.history.takeLast(127) + cursor.index
        }
        val target = Cursor(cursor.rows, next, cursor.active, play, cursor.songs, history)
        if (!selected.compareAndSet(cursor, target)) return false
        val sameSource = target.row.source.id == cursor.row.source.id
        val nextCue = target.row.cue
        val contiguous = segmentEnded && sameSource && nextCue != null && cursor.row.cue?.endMs == nextCue.startMs
        try {
            if (!contiguous) play(target.row, atFileEnd || !sameSource, false)
        } catch (error: Throwable) {
            selected.compareAndSet(target, cursor)
            throw error
        }
        return true
    }
}

internal fun nextOrderedSong(
    rows: List<OrderedSong>, current: Int, direction: Int, loop: Boolean, excluded: Set<String>
): Int? {
    if (current !in rows.indices || direction !in listOf(-1, 1)) return null
    var index = current
    repeat(rows.size) {
        index += direction
        if (index !in rows.indices) {
            if (!loop) return null
            index = if (direction > 0) 0 else rows.lastIndex
        }
        val key = rows[index].visibilityKey
        if (key == null || key !in excluded) return index
    }
    return null
}
