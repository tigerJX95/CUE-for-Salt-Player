package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ShortQueueTest {
    private fun path(n: Int) = Path.of("音乐", "目录$n", "disc.flac").toAbsolutePath()
    private fun source(index: Int, id: String, file: Int?) =
        HostCueQueue.Source(index, Any(), id, file?.let(::path))
    private fun song(id: String, file: Int, duration: Long) =
        MediaItem("Song", "", "", "", path(file).toString(), id = id, duration = duration)

    @Test fun ordinaryQueueNeverAsksForTheLibrary() {
        val queue = listOf(source(0,"s",null), source(1,"a",1))
        for (paths in listOf(emptySet(),setOf(path(2)))) {
            val actual = cueSourceDurations(queue, paths, { true }) { error("Unexpected library access") }
            assertArrayEquals(longArrayOf(0,0), actual)
        }
    }

    @Test fun mixedQueueOnlyMatchesCueSourcesAndPreservesRepeatedPositions() {
        val queue = listOf(source(0,"lost",0),source(1,"a",1),source(2,"stream",null),
            source(3,"b",1),source(4,"a",1))
        var requests = 0
        val actual = cueSourceDurations(queue, setOf(path(1)), { true }) {
            requests++
            listOf(song("a",1,101),song("b",1,202),song("changed",0,303))
        }
        assertEquals(1, requests)
        assertArrayEquals(longArrayOf(0,101,0,202,101), actual)
    }

    @Test fun cueRemovalAndReimportNeverReuseAStaleDuration() {
        val queue = listOf(source(0,"old",1))
        var calls = 0
        fun read(paths: Set<Path>, ms: Long) = cueSourceDurations(queue,paths,{true}) {
            calls++
            listOf(song("old",2,83), song("new",1,ms))
        }.single()
        assertEquals(40L, read(setOf(path(1)), 40))
        assertEquals(0L, read(emptySet(), 77))
        assertEquals(80L, read(setOf(path(1)), 80))
        assertEquals(2, calls)
    }

    @Test fun longScanUsesExactIdsDespiteHashCollisionsAndZeroDurations() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val items = listOf(song("Aa",1,71),song("BB",1,92),song("Aa",1,0)) +
            List(6000) { song("skip",2,50) } + song("recent",2,111)
        val queue = listOf(source(0,"BB",1),source(1,"recent",2),source(2,"Aa",1),source(3,"Aa",1))
        assertArrayEquals(longArrayOf(92,111,0,0),queueDurations(queue,items) { true })
    }

    @Test fun laterDuplicateWinsEvenWhenQueueMatchesTheHead() {
        val queue = listOf(source(0,"a",1),source(1,"b",2))
        val items = listOf(song("a",1,30),song("b",2,40)) +
            List(5000) { song("z",3,20) } + song("a",1,55)
        assertArrayEquals(longArrayOf(55,40),queueDurations(queue,items){true})
    }

    @Test fun headMiddleTailAndInteriorOffsetsAgreeWithReference() {
        val rng = Random(1506)
        val items = List(8192) { i -> song("id$i",i%11,i.toLong()+1) }
        for (n in listOf(1,12,128,1000)) {
            val positions = listOf(0, items.size/2, items.size-n, items.size-maxOf(n*2,128)-1)
            for (start in positions) {
                val indexes = (start until start+n).shuffled(rng)
                val queue = indexes.mapIndexed { i,v -> source(i,"id$v",v%11) }
                val actual = queueDurations(queue,items){true}
                assertArrayEquals(indexes.map { it+1L }.toLongArray(), actual)
            }
        }
    }

    @Test fun repeatedIdWithDifferentPathsAndLateZeroUsesTheLastMatch() {
        val queue = listOf(source(0,"same",1), source(1,"same",2), source(2,"same",1))
        val library = listOf(song("same",1,3), song("new",1,18)) +
            List(128) { song("other",3,29) } + song("same",2,0)
        for (rows in listOf(library,java.util.LinkedList(library))) {
            val actual = cueSourceDurations(queue,setOf(path(1),path(2)),{true}) { rows }
            assertArrayEquals(longArrayOf(18,0,18), actual)
        }
    }

    @Test fun cancelledScanNeverLoadsOrReturnsAPartialQueue() {
        val queue = listOf(source(0,"a",1))
        assertThrows(InterruptedException::class.java) {
            cueSourceDurations(queue,setOf(path(1)),{false}) { error("should not load") }
        }
        val items = listOf(song("a",1,20)) + List(6000) { song("other",2,30) }
        var calls = 0
        assertThrows(InterruptedException::class.java) { queueDurations(queue,items){ ++calls < 8 } }
    }

    @Test fun queueTimingsDistinguishSkippedAndCompletedLibraryRequests() {
        CueSessionTrace.clear()
        try {
            CueSessionTrace.queueBuilt(12,0,1_230_000,null,20_000,4_560_000)
            assertTrue(CueSessionTrace.report().contains("识别=1.2ms 读取曲库=跳过 时长匹配=0.0ms 候选=4.5ms"))
            CueSessionTrace.queueBuilt(12,1,120_000,15_600_000,250_000,4_000_000)
            repeat(65) { CueSessionTrace.add("选曲") }
            val line = CueSessionTrace.report().lines().single { "队列准备" in it }
            assertTrue(line.contains("音源=12 CUE音源=1"))
            assertTrue(line.contains("读取曲库=15.6ms 时长匹配=0.2ms"))
        } finally { CueSessionTrace.clear() }
    }
}
