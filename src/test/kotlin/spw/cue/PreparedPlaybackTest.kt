package spw.cue

import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PreparedPlaybackTest {
    private fun track(id: String, path: String = id) = AlbumHookTarget.Track(id, Path.of(path))
    private fun convert(t: AlbumHookTarget.Track) = CuePlaybackSource(t.id, t.entity as Path, t.entity)

    @Test fun repeatUsesOneConversionAndNewViewsNeverBorrowOldPositions() {
        val a = track("a")
        val b = track("b")
        val changed = track("b", "new-file")
        val input = mutableListOf(a, b)
        val view = SongPlaybackList(input)
        val prepared = checkNotNull(view.prepare(::convert))
        input.clear()
        assertSame(prepared, view.prepare { error("converted twice") })
        assertEquals(1, prepared.index(view, b))
        assertEquals(-1, prepared.index(view, changed))
        assertEquals(-1, prepared.index(view, track("absent")))
        val reordered = SongPlaybackList(listOf(changed, a))
        assertNull(reordered.existing())
        val next = checkNotNull(reordered.prepare(::convert))
        assertEquals(0, next.index(reordered, changed))
        assertEquals(listOf(changed.entity, a.entity), next.items)
        assertNull(SongPlaybackList(listOf(b)).prepare(::convert))
    }

    @Test fun aliasesAndUnresolvedPathsRetainFirstOccurrenceAndLogicalClick() {
        val rows = listOf(track("a"), track("b"), track("alias", "a"), track("c"), track("d"))
        val view = SongPlaybackList(rows)
        val sources = rows.map { t -> convert(t).let { if (it.id in setOf("c","d")) it.copy(audio = null) else it } }
        val prepared = checkNotNull(view.prepare { sources[rows.indexOf(it)] })
        assertFalse(prepared.distinct)
        rows.forEachIndexed { index, source ->
            val old = cuePlaybackScope(emptyList(), sources, sources[index], true)
            assertEquals(old.index, prepared.index(view, source))
            assertEquals(old.sources.map { it.media }, prepared.items)
        }
        assertNull(SongPlaybackList(listOf(track("a"), track("a", "changed"))).prepare(::convert))
        assertNull(SongPlaybackList(listOf(track("a"), track("alias","a"))).prepare(::convert))
    }

    @Test fun failedConversionCannotPublishPartialQueueAndConcurrentReadersShareOneBuild() {
        val view = SongPlaybackList(List(750) { track("id$it") })
        assertThrows(IllegalStateException::class.java) {
            view.prepare { if (it.id == "id400") error("interrupted conversion") else convert(it) }
        }
        assertNull(view.existing())
        val calls = AtomicInteger()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(8) { Callable { view.prepare { calls.incrementAndGet(); convert(it) } } }
            val results = pool.invokeAll(tasks, 10, TimeUnit.SECONDS).map { checkNotNull(it.get()) }
            assertTrue(results.all { it === results.first() })
            assertEquals(view.size, calls.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun mutableHostModelsMustNotUseTheFastPath() {
        class Mutable(var id: String)
        class Nested(val value: Mutable)
        class Immutable(val id: String, val time: Long)
        assertFalse(SongPlaybackList.immutable(Mutable::class.java))
        assertFalse(SongPlaybackList.immutable(Nested::class.java))
        assertTrue(SongPlaybackList.immutable(Immutable::class.java))
    }

    @Test fun positionsPreserveNullKeysAndCollisionsEvenWhenEveryKeyHitsOneBucket() {
        class Key(val value: Int) {
            override fun hashCode() = 0
            override fun equals(other: Any?) = other is Key && other.value == value
        }
        val slots = PositionIndex<Key?>(100)
        val ref = hashMapOf<Key?, Int>()
        for (step in 0..3) for (i in -1..98) {
            val key = if (i < 0) null else Key(i)
            val replace = step % 2 == 1
            val pos = step * 100 + i + 1
            val previous = if (replace) ref.put(key, pos) else ref.putIfAbsent(key, pos)
            assertEquals(previous ?: -1, slots.put(key, pos, replace))
            assertEquals(ref[key], slots[key])
        }
        assertEquals(-1, slots[Key(999)])
        assertEquals(ref.size, slots.size)
        val seen = hashMapOf<Key?, Int>()
        slots.forEach { key, rank -> seen[key] = rank }
        assertEquals(ref, seen)
    }

    @Test fun aliasesAtEachPositionPreserveEverySubsequentClick() {
        for (aliasAt in listOf(1, 2, 127, 254, 255, 256)) {
            val rows = List(256) { i ->
                val path = when {
                    i == aliasAt -> "file0"
                    i > aliasAt && i % 4 == 0 -> "file1"
                    else -> "file$i"
                }
                track("id$i", path)
            }
            val view = SongPlaybackList(rows)
            val ready = checkNotNull(view.prepare(::convert))
            val paths = rows.map { it.entity }.distinct()
            assertEquals(aliasAt == rows.size, ready.distinct)
            assertEquals(paths, ready.items)
            for (row in rows) assertEquals(paths.indexOf(row.entity), ready.index(view, row))
            assertEquals(-1, ready.index(view, track("id255", "replaced")))
        }
    }
}
