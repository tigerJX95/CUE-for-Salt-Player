package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class NativeQueuePoolTest {
    private val disc = Path.of("音乐", "专辑", "disc.flac").toAbsolutePath()
    private val tracks = List(10) { i ->
        CueTrack(i+1, "track$i", null, disc, 75L*i, (75L*(i+1)).takeIf { i < 9 }, null, null)
    }
    private val cues = mapOf(disc to LocatedCue(disc.resolveSibling("disc.cue"), CueSheet("UTF-8", null, tracks)))
    private fun queue(vararg paths: Path?): HostCueQueue.Snapshot {
        val sources = paths.mapIndexed { i, p -> HostCueQueue.Source(i, Any(), "id$i", p) }
        return HostCueQueue.Snapshot(sources.map { it.media }, sources)
    }
    private fun media(duration: Long) = MediaItem("Song", "", "", "", disc.toString(), id="id1", duration=duration)
    private fun prepare(q: HostCueQueue.Snapshot, duration: Long = 10000L) =
        prepareNativeQueue(q, cues, System.nanoTime(), {true}) { listOf(media(duration)) }
    private fun ordinary(q: HostCueQueue.Snapshot) =
        prepareNativeQueue(q, emptyMap(), System.nanoTime(), {true}) { error("unnecessary library read") }

    @Test fun ordinaryAndPathlessSourcesKeepTheirPhysicalPositions() {
        val q = queue(null, disc, disc, null)
        val pool = ordinary(q)
        assertSame(q, pool.queue)
        assertEquals(4, pool.queue.sources.size)
        assertTrue(pool.candidates.entries.isEmpty())
        assertTrue(pool.timelines.isEmpty())
        assertSame(pool.candidates, ordinary(queue()).candidates)
    }

    @Test fun largeOrdinaryQueueDoesNotVisitSourcesAfterDiscovery() {
        val unreadable = object : AbstractList<HostCueQueue.Source>() {
            override val size = 100000
            override fun get(index: Int): HostCueQueue.Source = error("read after discovery at $index")
        }
        val q = HostCueQueue.Snapshot(java.util.Collections.nCopies(100000, Any()), unreadable)
        assertSame(q, ordinary(q).queue)
    }

    @Test fun reimportOnTheSamePhysicalQueueRebuildsAllPlayableWindows() {
        val q = queue(null, disc, disc.resolveSibling("other.wav"))
        assertEquals(12, prepare(q).candidates.entries.size)
        assertTrue(ordinary(q).candidates.entries.isEmpty())
        val restored = prepare(q, 11000)
        assertEquals(11000L, restored.timelines.getValue(disc).durationMs)
        val entries = restored.candidates.entries
        assertEquals(12, entries.size)
        assertEquals(tracks, entries.mapNotNull { it.track })
        assertEquals(1, nextCueQueueSource(entries, 0, 1, "Circle", emptySet())?.track?.number)
        assertEquals(10, nextCueQueueSource(entries, 2, -1, "Circle", emptySet())?.track?.number)
        assertEquals(2, nextCueQueueSource(entries, 1, 1, "Circle", emptySet())?.sourceIndex)
        assertEquals(0, nextCueQueueSource(entries, 1, -1, "Circle", emptySet())?.sourceIndex)
    }

    @Test fun zeroDurationDoesNotRetainCandidatesAndCanRecover() {
        val q = queue(null, disc, null)
        val invalid = prepare(q, 0)
        assertTrue(invalid.timelines.isEmpty())
        assertTrue(invalid.candidates.entries.isEmpty())
        assertEquals(12, prepare(q).candidates.entries.size)
    }

    @Test fun repeatedAudioKeepsFirstSourceAndRemovedSegmentsAreExcluded() {
        val pool = prepare(queue(null, disc, disc, null))
        val entries = pool.candidates.entries
        assertEquals(12, entries.size)
        assertTrue(entries.filter { it.track != null }.all { it.sourceIndex == 1 })
        val excluded = tracks.drop(1).map(SongVisibility::key).toSet()
        assertEquals(tracks.first(), pool.candidates.choose(null, null, excluded)?.track)
    }

    @Test fun cancellationBeforeFastReturnCannotPublishAnEmptyPool() {
        assertThrows(InterruptedException::class.java) {
            prepareNativeQueue(queue(null), emptyMap(), System.nanoTime(), {false}) { error("late read") }
        }
    }

    @Test fun plainFlacReuseCountsReachBothDiagnosticPaths() {
        CueSessionTrace.clear()
        try {
            val q = queue(null, disc, null)
            prepareNativeQueue(q, cues, System.nanoTime(), {true}, 1) { listOf(media(10_000)) }
            prepareNativeQueue(q, emptyMap(), System.nanoTime(), {true}, 2) { error("unnecessary library read") }
            val lines = CueSessionTrace.report().lines().filter { "队列准备" in it }
            assertTrue(lines.first().contains("CUE音源=1") && lines.first().endsWith("普通FLAC复用=1"))
            assertTrue(lines.last().contains("原生播放") && lines.last().endsWith("普通FLAC复用=2"))
            assertFalse(lines.any { "disc" in it })
        } finally { CueSessionTrace.clear() }
    }

    @Test fun onlyNonzeroOverflowIsReportedForCueAndDelegatedQueues() {
        CueSessionTrace.clear()
        try {
            val q = queue(null, disc, null)
            prepareNativeQueue(q, cues, System.nanoTime(), {true}, 1, 1) { listOf(media(10_000)) }
            prepareNativeQueue(q, emptyMap(), System.nanoTime(), {true}, 1, 2) { error("unnecessary read") }
            val lines = CueSessionTrace.report().lines().filter { "队列准备" in it }
            assertTrue(lines.first().endsWith("普通FLAC复用=1 · 普通FLAC因容量未缓存=1"))
            assertTrue(lines.last().endsWith("普通FLAC复用=1 · 普通FLAC因容量未缓存=2"))
            assertFalse(lines.any { "disc" in it || "音乐" in it })
            ordinary(queue(null, disc))
            assertFalse(CueSessionTrace.report().lines().last { "队列准备" in it }.contains("因容量未缓存"))
        } finally { CueSessionTrace.clear() }
    }

    @Test fun delegatedDiagnosticsReportSkippedWorkWithoutSongData() {
        CueSessionTrace.clear()
        try {
            ordinary(queue(null, disc))
            repeat(64) { CueSessionTrace.add("播放") }
            val line = CueSessionTrace.report().lines().single { "队列准备" in it }
            assertTrue(line.contains("音源=2 CUE音源=0"))
            assertTrue(line.contains("读取曲库=跳过 时长匹配=跳过 候选=跳过 · 原生播放"))
            assertFalse(line.contains("disc"))
        } finally { CueSessionTrace.clear() }
    }
}
