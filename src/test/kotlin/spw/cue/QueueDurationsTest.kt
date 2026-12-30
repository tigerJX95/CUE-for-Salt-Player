package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class QueueDurationsTest {
    private val a = Path.of("disc one.wav").toAbsolutePath()
    private val b = a.resolveSibling("disc two.wav")
    private fun source(id: String, path: Path?) = HostCueQueue.Source(0, Any(), id, path)
    private fun item(id: String, path: Path, duration: Long) =
        MediaItem("Test", "", "", "", path.toString(), id = id, duration = duration)

    @Test fun exactIdAndPathWinOverDuplicateAudio() {
        val library = listOf(item("x", a, 101), item("y", a, 202))
        val queue = listOf(source("y", a), source("x", a), source("x", a))
        assertArrayEquals(longArrayOf(202, 101, 101), queueDurations(queue, library) { true })
    }

    @Test fun sameIdDifferentFileUsesLastMatchingAudioOrZero() {
        val queue = listOf(source("x", b), source("missing", b), source("y", a.resolveSibling("none.wav")))
        val library = listOf(item("x", a, 101), item("y", b, 202), item("z", b, 303))
        assertArrayEquals(longArrayOf(303, 303, 0), queueDurations(queue, library) { true })
    }

    @Test fun reimportDoesNotReuseThePreviousLibraryDuration() {
        val queue = listOf(source("old", a))
        assertEquals(101L, queueDurations(queue, listOf(item("old", a, 101))) { true }.single())
        assertEquals(0L, queueDurations(queue, emptyList()) { true }.single())
        assertEquals(505L, queueDurations(queue, listOf(item("new", a, 505))) { true }.single())
    }

    @Test fun nonLocalEntriesDoNotShareNullKeys() {
        val library = listOf(item("stream", a, 321).copy(path = "https://example.invalid/music"))
        val queue = listOf(source("stream", null), source("other", null))
        assertArrayEquals(longArrayOf(321, 0), queueDurations(queue, library) { true })
    }

    @Test fun cancelledIndexingStopsWithoutPublishingPartialResults() {
        val library = List(1000) { item("id$it", a, it.toLong()) }
        var calls = 0
        assertThrows(InterruptedException::class.java) {
            queueDurations(listOf(source("x", b)), library) { ++calls < 2 }
        }
        assertEquals(2, calls)
    }

    @Test fun emptyQueueNeedsNoLibraryAccess() {
        val library = object : AbstractCollection<MediaItem>() {
            override val size = 1
            override fun iterator(): Iterator<MediaItem> = error("unexpected scan")
        }
        assertTrue(queueDurations(emptyList(), library) { true }.isEmpty())
    }

    @Test fun fullPathFallbackIndexIsBuiltAtMostOnceAndOnlyOnDemand() {
        val items = listOf(item("x", a, 12), item("y", b, 34))
        var scans = 0
        val library = object : AbstractCollection<MediaItem>() {
            override val size = items.size
            override fun iterator(): Iterator<MediaItem> { scans++; return items.iterator() }
        }
        queueDurations(listOf(source("x", a), source("y", b)), library) { true }
        assertEquals(1, scans)
        scans = 0
        queueDurations(List(20) { source("missing", a) }, library) { true }
        assertEquals(2, scans)
    }

    @Test fun mixedDuplicatePathsAndIdsMatchPre1AcrossRefreshes() {
        val random = Random(1502)
        val paths = List(12) { a.resolveSibling("disc $it.wav") }
        repeat(50) {
            val library = List(80) { i ->
                val entry = item("id" + random.nextInt(30), paths.random(random), i.toLong() + 1)
                if (i % 3 == 0) entry.copy(path = Path.of(entry.path).toUri().toString()) else entry
            }
            val queue = List(120) { source("id" + random.nextInt(35), paths.random(random)) }
            val byId = library.associateBy { it.id }
            val byPath = library.mapNotNull { item -> LibraryProbe.pathOf(item)?.let { it to item } }.toMap()
            val expected = queue.map { src ->
                (byId[src.id]?.takeIf { LibraryProbe.pathOf(it) == src.audio } ?: byPath[src.audio])?.duration ?: 0L
            }
            assertEquals(expected, queueDurations(queue, library) { true }.toList())
        }
    }
}
