package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import java.util.LinkedList
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class QueueDurationOrderTest {
    private val root = Path.of("音乐").toAbsolutePath()
    private fun file(i: Int) = root.resolve("专辑$i/disc.flac")
    private fun item(i: Int, id: String = "id$i", time: Long = i + 1L) =
        MediaItem("song", "", "", "", file(i).toString(), id = id, duration = time)
    private fun source(i: Int, id: String = "id$i") = HostCueQueue.Source(i, Any(), id, file(i))

    @Test fun wholeQueueReadsEachSourceOnceWhenAligned() {
        var reads = 0
        val queue = object : AbstractList<HostCueQueue.Source>() {
            override val size = 512
            override fun get(index: Int) = source(index).also { reads++ }
        }
        val durations = queueDurations(queue, List(queue.size) { item(it) }) { true }
        assertArrayEquals(LongArray(queue.size) { it + 1L }, durations)
        assertEquals(queue.size, reads)
    }

    @Test fun lateDuplicateInvalidatesPreviouslyMatchedDurationIncludingZero() {
        val library = listOf(item(0), item(1), item(2), item(0, time = 0))
        val queue = listOf(source(0), source(1), source(2), source(0))
        assertArrayEquals(longArrayOf(0, 2, 3, 0), queueDurations(queue, library) { true })
    }

    @Test fun differentPathUnderReusedIdRechecksEarlierSource() {
        val library = listOf(item(0), item(1), item(0, "alt", 88), item(2, "id0"))
        val queue = listOf(source(0), source(1), source(0, "alt"), source(2, "id0"))
        assertArrayEquals(longArrayOf(88, 2, 88, 3), queueDurations(queue, library) { true })
    }

    @Test fun renamedTailAndReorderedMiddleResumeOnLinkedList() {
        val library = LinkedList(List(400) { item(it) })
        val queue = LinkedList(List(400) { source(it) })
        queue[399] = source(399, "old")
        val expected = LongArray(400) { it + 1L }
        assertArrayEquals(expected, queueDurations(queue, library) { true })
        java.util.Collections.swap(queue, 200, 203)
        expected[200] = 204
        expected[203] = 201
        assertArrayEquals(expected, queueDurations(queue, library) { true })
    }

    @Test fun recentShortQueueStopsOnceEveryDistinctIdIsResolved() {
        var reads = 0
        val library = object : AbstractList<MediaItem>() {
            override val size = 10000
            override fun get(index: Int): MediaItem {
                reads++
                return when (index) {
                    9999 -> item(1, time = 0)
                    9998 -> item(1)
                    else -> item(index)
                }
            }
        }
        val result = queueDurations(listOf(source(1), source(9997), source(1)), library) { true }
        assertArrayEquals(longArrayOf(0, 9998, 0), result)
        assertEquals(3, reads)
    }

    @Test fun allQueueShapesAgreeWithIndependentLastMatchReference() {
        val random = Random(1505)
        for (n in listOf(1, 8, 9, 32, 33, 40)) repeat(30) {
            val library = List(33) { i ->
                if (i < 12) item(i) else item(random.nextInt(33), "id" + random.nextInt(36), i.toLong())
            }
            val queue = List(n) { i ->
                if (i < 12) source(i) else source(random.nextInt(36), "id" + random.nextInt(36))
            }
            val expected = queue.map { row ->
                val byId = library.lastOrNull { it.id == row.id }
                (byId?.takeIf { LibraryProbe.pathOf(it) == row.audio }
                    ?: library.lastOrNull { LibraryProbe.pathOf(it) == row.audio })?.duration ?: 0L
            }
            assertEquals(expected, queueDurations(queue, library) { true }.toList())
        }
    }

    @Test fun cancellationDuringAlignedScanDoesNotReturnPartialDurations() {
        var calls = 0
        val queue = List(600) { source(it) }
        val library = List(600) { item(it) }
        assertThrows(InterruptedException::class.java) { queueDurations(queue, library) { ++calls < 3 } }
        assertEquals(3, calls)
    }
}
