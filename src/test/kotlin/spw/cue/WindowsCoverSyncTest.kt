package spw.cue

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WindowsCoverSyncTest {
    @Test fun lateCoverRefreshesWithoutChangingSegmentAndCannotReplayAfterRestart() = runBlocking {
        val sync = WindowsCoverSync()
        val item = Any()
        val calls = mutableListOf<Any>()
        fun listen() = launch(start = CoroutineStart.UNDISPATCHED) {
            sync.observe({ item }) { calls.add(it) }
        }
        val observer = listen()
        val transition = PlaybackCoverTransition<String>()
        assertTrue(transition.interceptMissing(item, true) { fail("No cover yet") })
        assertTrue(transition.complete(item, item, "folder", false) { pixels ->
            sync.published(item) { pixels == "folder" }
        })
        yield()
        assertSame(item, calls.single())
        observer.cancelAndJoin()
        sync.published(item) { true }
        val next = listen()
        yield()
        next.cancelAndJoin()
        assertEquals(1, calls.size)
    }

    @Test fun equalReplacementWholeFileAndSupersededOwnerSkipRefresh() = runBlocking {
        val sync = WindowsCoverSync()
        data class Item(val id: Int)
        val first = Item(1)
        var segmented: Item? = first
        var owned = true
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            sync.observe({ segmented }) { fail("Late cover reached a stale owner or a non-CUE song") }
        }
        sync.published(first) { true }
        segmented = first.copy()
        yield()
        segmented = null
        sync.published(first) { true }
        yield()
        segmented = first
        sync.published(first) { owned }
        owned = false
        yield()
        observer.cancelAndJoin()
    }

    @Test fun pendingChangesCoalesceToTheLatestCoverWhileJmtcIsBusy() = runBlocking {
        val sync = WindowsCoverSync()
        val first = Any()
        val last = Any()
        var current = first
        val calls = mutableListOf<Any>()
        val resume = CompletableDeferred<Unit>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            sync.observe({ current }) { calls.add(it); resume.await() }
        }
        sync.published(first) { true }
        yield()
        assertSame(first, calls.single())
        current = last
        repeat(10) { sync.published(last) { fail("Superseded event"); false } }
        sync.published(last) { true }
        resume.complete(Unit)
        yield()
        observer.cancelAndJoin()
        assertEquals(listOf(first, last), calls)
    }

    @Test fun diagnosticSeparatesMissingDefaultAndPresentFilesWithoutPaths() {
        val dir = Files.createTempDirectory("cue-jmtc").toFile()
        try {
            val file = File(dir, "private.jpg")
            assertEquals("无文件", windowsCoverStatus(null))
            assertEquals("默认图", windowsCoverStatus(File(dir, "ic_track_cover_default.png")))
            assertEquals("文件不可用", windowsCoverStatus(file))
            file.createNewFile()
            assertEquals("文件不可用", windowsCoverStatus(file))
            file.writeBytes(byteArrayOf(1))
            assertEquals("文件就绪", windowsCoverStatus(file))
        } finally { dir.deleteRecursively() }
    }
}
