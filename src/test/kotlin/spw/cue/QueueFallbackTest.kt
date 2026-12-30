package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class QueueFallbackTest {
    private val root = Path.of("fixture").toAbsolutePath()
    private val first = root.resolve("a/disc 1.flac")
    private val other = root.resolve("b/disc 1.flac")
    private fun media(path: Path, duration: Long, id: String = "library") =
        MediaItem("song", "", "", "", path.toString(), id = id, duration = duration)
    private fun row(path: Path, id: String = "old") = HostCueQueue.Source(0, Any(), id, path)

    @Test fun repeatPathsDoNotOverwriteExactMatchesOrZeroDurations() {
        val library = listOf(media(first, 500, "exact"), media(first, 0), media(other, 100))
        val queue = listOf(row(first), row(other), row(first, "exact"), row(first))
        assertArrayEquals(longArrayOf(0, 100, 500, 0), queueDurations(queue, library) { true })
    }

    @Test fun singleMissRequiresTheCompletePathAndNotJustTheFilename() {
        val library = listOf(media(first, 55), media(other, 70), media(root.resolve("not-disc 1.flac"), 90))
        assertEquals(55L, queueDurations(listOf(row(first)), library) { true }.single())
        assertEquals(0L, queueDurations(listOf(row(root.resolve("c/disc 1.flac"))), library) { true }.single())
    }

    @Test fun fileUrisUnicodeTrailingSeparatorsAndDotSegmentsKeepTheirMeaning() {
        val chinese = root.resolve("音乐/专辑 第1碟.flac")
        for (path in listOf(first, chinese)) {
            for (raw in listOf(path.toUri().toASCIIString(), path.toString() + "/", path.resolve(".").toString(),
                    path.resolve("temporary/..").toString(), path.toString())) {
                val library = listOf(media(path, 20), media(path, 88).copy(path = raw))
                assertEquals(path, LibraryProbe.pathOf(library.last()))
                assertEquals(88L, queueDurations(listOf(row(path)), library) { true }.single())
            }
        }
    }

    @Test fun lastHitEndsReverseTraversalOnlyAfterAllPathsAreKnown() {
        val list = List(500) { media(root.resolve("unrelated.wav"), 5) } +
            listOf(media(first, 6),media(other, 8),media(first, 9))
        var reads = 0
        val counted = object : AbstractList<MediaItem>() {
            override val size = list.size
            override fun get(index: Int) = list[index].also { reads++ }
        }
        val actual = queueDurations(listOf(row(first),row(other),row(first)),counted) { true }
        assertArrayEquals(longArrayOf(9,8,9),actual)
        assertEquals(list.size + 2, reads)
    }

    @Test fun unorderedCollectionAndLinkedListRetainLastLibraryMatch() {
        val items = listOf(media(first, 21),media(other, 25),media(first, 99))
        val queue = listOf(row(first), row(other), row(first))
        for (input in listOf(items.toCollection(LinkedHashSet()), java.util.LinkedList(items))) {
            assertArrayEquals(longArrayOf(99,25,99), queueDurations(queue,input) { true })
        }
    }

    @Test fun reimportWithSameIdCannotUseThePreviousPathAfterAnEdit() {
        val list = mutableListOf(media(first, 44,"orig"),media(other, 99,"same"))
        val queue = listOf(row(first,"same"))
        assertEquals(44L, queueDurations(queue,list) { true }.single())
        list.removeAt(0)
        assertEquals(0L, queueDurations(queue,list) { true }.single())
        list.add(media(first, 70,"reimport"))
        assertEquals(70L, queueDurations(queue,list) { true }.single())
    }

    @Test fun randomSinglePathLookupsAgreeWithFullNormalization() {
        val r = Random(1504)
        val paths = listOf(first,other,root.resolve("A.wav"),root.resolve("a.wav"),root.resolve("音乐/演奏版.flac"))
        repeat(100) {
            val target = paths.random(r)
            val library = List(48) { i ->
                val path = paths.random(r)
                val raw = when (r.nextInt(6)) {
                    0 -> path.toUri().toASCIIString()
                    1 -> path.resolve("dir/..").toString()
                    2 -> "file:%"
                    3 -> "relative/track.wav"
                    else -> path.toString()
                }
                media(path, i.toLong()+1).copy(path=raw)
            }
            val expected = library.lastOrNull { LibraryProbe.pathOf(it) == target }?.duration ?: 0L
            assertEquals(expected,queueDurations(listOf(row(target)),library) { true }.single())
        }
    }
}
