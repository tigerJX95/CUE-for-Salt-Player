package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class PlaybackPathTest {
    private val a = Path.of("音乐", "disc one.wav").toAbsolutePath()
    private val b = a.resolveSibling("disc two.wav")
    private fun source(index: Int, id: String, path: Path?) = HostCueQueue.Source(index, Any(), id, path)
    private fun item(id: String, path: Path, duration: Long) =
        MediaItem("Test", "", "", "", path.toString(), id = id, duration = duration)

    @Test fun progressReusesOnlyTheLastRawPath() {
        val cache = PlaybackPath()
        val first = cache.resolve(a.toString())
        assertEquals(a, first)
        assertSame(first, cache.resolve(String(a.toString().toCharArray())))
        assertEquals(b, cache.resolve(b.toString()))
        assertNotSame(first, cache.resolve(a.toString()))
    }

    @Test fun invalidAndRemoteMediaNeverInheritTheLastSong() {
        val cache = PlaybackPath()
        for (raw in listOf(null, "", "relative.wav", "https://example.invalid/song", "file:%", "x\u0000y")) {
            assertEquals(a, cache.resolve(a.toUri().toString()))
            assertNull(cache.resolve(raw))
            assertNull(cache.resolve(raw))
        }
    }

    @Test fun normalizationAndUriHandlingFollowTheLibrary() {
        val cache = PlaybackPath()
        for (raw in listOf(a.toString(), a.toUri().toASCIIString(), a.resolveSibling("dir/../disc one.wav").toString())) {
            assertEquals(LibraryProbe.localPath(raw), cache.resolve(raw))
            assertEquals(a, cache.resolve(raw))
        }
    }

    @Test fun sameIdWrongLocalFileIsNeverChosen() {
        val queue = listOf(source(0, "same", a), source(1, "same", b))
        assertEquals(1, currentQueueIndex(queue, 0, Any(), "same", b))
        assertNull(currentQueueIndex(queue.take(1), 0, Any(), "same", b))
        assertNull(currentQueueIndex(queue.take(1), 0, queue[0].media, "same", b))
    }

    @Test fun duplicatedAudioKeepsCursorAndRenamedIdsStillResolve() {
        val queue = listOf(source(0, "first", a), source(1, "second", a))
        assertEquals(1, currentQueueIndex(queue, 1, Any(), "second", a))
        assertEquals(1, currentQueueIndex(queue, 1, Any(), "renamed", a))
        assertEquals(1, currentQueueIndex(queue, -1, queue[1].media, "second", a))
        assertEquals(1, currentQueueIndex(queue, 0, Any(), "second", a))
    }

    @Test fun nonLocalMediaUsesIdAndMissingEntriesReturnNull() {
        val queue = listOf(source(0, "stream1", null), source(1, "stream2", null))
        assertEquals(1, currentQueueIndex(queue, 0, Any(), "stream2", null))
        assertNull(currentQueueIndex(queue, null, Any(), "missing", null))
        assertNull(currentQueueIndex(emptyList(), 0, Any(), "missing", a))
    }

    @Test fun shortQueueInLargeLibraryKeepsLastIdAndPathRules() {
        val library = List(10_000) { item("irrelevant$it", b, 100) } +
            listOf(item("x", b, 201), item("x", a, 202), item("y", a, 203), item("z", b, 204))
        val queue = listOf(source(0,"x",a), source(1,"missing",a), source(2,"x",b), source(3,"z",b))
        assertArrayEquals(longArrayOf(202,203,204,204), queueDurations(queue,library) { true })
    }

    @Test fun sparseIndexMatchesFullIndexAcrossThresholdAndFileUris() {
        val queue = listOf(source(0,"x",a), source(1,"y",b), source(2,"old",a))
        for (size in listOf(11,12,13,1200)) {
            val library = List(size - 2) { item("unrelated", b, 50) } + listOf(
                item("x", a, 222).copy(path = a.toUri().toASCIIString()),
                item("y", b, 333).copy(path = b.resolveSibling("temp/../disc two.wav").toString()))
            assertArrayEquals(longArrayOf(222,333,222), queueDurations(queue,library) { true })
        }
    }

    @Test fun sparsePathScanCanBeCancelled() {
        val queue = listOf(source(0,"notPresent",a))
        val library = List(1024) { item("item$it", b, 50) }
        var calls = 0
        assertThrows(InterruptedException::class.java) { queueDurations(queue, library) { ++calls < 9 } }
    }
}
