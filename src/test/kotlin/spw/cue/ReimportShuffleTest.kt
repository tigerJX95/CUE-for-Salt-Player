package spw.cue

import java.nio.file.Path
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ReimportShuffleTest {
    private val a = OrderedSong(AlbumHookTarget.Track("a", Any()), null)
    private val b = OrderedSong(AlbumHookTarget.Track("b", Any()), null)
    private val disc = AlbumHookTarget.Track("image", Any())
    private val parts = (1..10).map {
        OrderedSong(disc, CueTrack(it, "Part $it", null, Path.of("disc.wav"), 150L * (it - 1), null, null, null))
    }
    private val full = parts + listOf(b, a)
    private val view = CueSongOrder.View(Any(), "title", false, "")
    private val seen = mutableListOf<OrderedSong>()
    private val play: (OrderedSong,Boolean,Boolean) -> Unit = { song, _, _ -> seen.add(song) }
    private fun songs(rows: List<OrderedSong>, version: Long, scope: CueSongOrder.View = view) =
        CueSongOrder.Songs(rows).apply { attach(scope, version) }
    private fun cursor(row: OrderedSong) = checkNotNull(CueSongOrder.current("Random", row.source.id, row.cue?.audio))
    private class Rank(val rank: Int, val count: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = error("Expected a bounded rank")
        override fun nextInt(until: Int): Int {
            assertEquals(count, until)
            return rank
        }
    }

    @After fun clear() = CueSongOrder.clear()

    @Test fun twoOrdinarySongsRegainEverySegmentWithoutRestartingPlayback() {
        val two = songs(listOf(a, b), 0)
        val twelve = songs(full, 1)
        for (i in two.rows.indices) {
            val now = two.rows[i]
            CueSongOrder.resumeSongs(two, i, { true }) { _, _, _ -> fail("Stale two-song callback") }
            val stale = cursor(now)
            seen.clear()
            assertTrue(CueSongOrder.reconnect(twelve, emptySet(), play))
            assertTrue(seen.isEmpty())
            assertFalse(CueSongOrder.advance(stale, "Random", 1, emptySet(), { fail() }, atFileEnd = true))
            val current = cursor(now)
            assertSame(now, current.row)
            val order = checkNotNull(current.songs)
            val candidates = (0..10).map { order.rows[checkNotNull(order.choose(current.index, emptySet(), Rank(it, 11)))] }
            assertEquals((full - now).toSet(), candidates.toSet())
            assertEquals(10, candidates.count { it.cue != null })
            assertTrue(CueSongOrder.advance(current,"Random",1,emptySet(),{ fail() },atFileEnd = true))
            assertTrue(seen.single() in candidates)
        }
    }

    @Test fun previousFollowsIdentityAfterReorderAndRetainsCurrentCueOffset() {
        val two = songs(listOf(a,b), 0)
        CueSongOrder.resumeSongs(two, 0, { true }, play)
        assertTrue(CueSongOrder.step("Random","a",null,1,emptySet()) { fail() })
        assertEquals(b, seen.single())
        assertTrue(CueSongOrder.reconnect(songs(full, 1), emptySet(), play))
        assertTrue(CueSongOrder.step("Random","b",null,-1,emptySet()) { fail() })
        assertEquals(a, seen.last())
        CueSongOrder.resumeSongs(songs(listOf(parts[6], b), 2), 0, { true }, play)
        assertTrue(CueSongOrder.reconnect(songs(full, 3), emptySet(), play))
        val current = cursor(parts[6])
        assertEquals(6, current.index)
        assertEquals(12000L, current.row.cue?.startMs)
        assertEquals(2, seen.size)
    }

    @Test fun staleReimportCannotReplaceOtherScopesOrMissingCurrentRow() {
        val two = songs(listOf(a,b), 4)
        CueSongOrder.resumeSongs(two, 0, { true }, play)
        val original = cursor(a)
        for (scope in listOf(view.copy(owner=Any()),view.copy(query="disc"),view.copy(descending=true),view.copy(sort="album"))) {
            assertFalse(CueSongOrder.reconnect(songs(full,5,scope), emptySet(), play))
        }
        assertFalse(CueSongOrder.reconnect(songs(full,3),emptySet(),play))
        assertFalse(CueSongOrder.reconnect(songs(full-a,5),emptySet(),play))
        assertSame(original, cursor(a))
        CueSongOrder.remember(listOf(a,b),0,{ true },play)
        assertFalse(CueSongOrder.reconnect(songs(full,5),emptySet(),play))
        assertFalse(CueSongOrder.inSongs())
        assertTrue(seen.isEmpty())
    }

    @Test fun hiddenTrackAndWholeImageDoNotBecomeShuffleCandidatesAfterReimport() {
        val two = songs(listOf(a,b), 0)
        val removed = setOf(checkNotNull(parts.last().visibilityKey))
        val order = songs(listOf(OrderedSong(disc,null)) + full - parts[3], 1)
        CueSongOrder.resumeSongs(two,0,{ true },play)
        assertTrue(CueSongOrder.reconnect(order,removed,play))
        val now = cursor(a)
        val candidates = (0..8).map { order.rows[checkNotNull(order.choose(now.index,removed,Rank(it,9)))] }
        assertEquals((parts.dropLast(1) - parts[3] + b).toSet(),candidates.toSet())
    }

    @Test fun nativePairCanRecoverWithoutANewClickButDifferentQueuesStayUntouched() {
        val order = songs(full, 1)
        val keys = parts.mapTo(hashSetOf()) { checkNotNull(it.visibilityKey) }
        fun recover(ids: Set<String>, now: String = "a") =
            CueSongOrder.recoverNativeShuffle(order, keys, ids, now, { true }, play)
        val pair = setOf("a", "b")
        assertFalse(recover(pair - "b"))
        assertFalse(recover(pair + "other"))
        assertFalse(recover(setOf("a", "other")))
        assertFalse(recover(pair, "other"))
        assertFalse(CueSongOrder.recoverNativeShuffle(songs(full, 1, view.copy(query = "a")), keys, pair, "a", { true }, play))
        assertFalse(CueSongOrder.recoverNativeShuffle(order, keys.drop(1).toSet(), pair, "a", { true }, play))
        assertTrue(recover(pair))
        assertFalse(recover(pair))
        val current = cursor(a)
        assertSame(order, current.songs)
        assertTrue(seen.isEmpty())
        assertTrue(CueSongOrder.advance(current,"Random",1,emptySet(),{ fail() },atFileEnd = true))
        assertNotEquals(a, seen.single())
        CueSongOrder.remember(listOf(a,b),0,{ true },play)
        assertFalse(recover(pair))
    }

    @Test fun continueRandomAcrossRemovalAndReimportWithoutAnyPlaybackRestart() {
        val keys = parts.mapTo(hashSetOf()) { checkNotNull(it.visibilityKey) }
        for (natural in listOf(false,true)) {
            seen.clear()
            val original = songs(listOf(a,b)+parts,0)
            CueSongOrder.startSongs(original,0,{ true },play)
            assertTrue(CueSongOrder.step("Random","a",null,1,keys) { fail() })
            assertEquals(listOf(a,b),seen)
            val restored = songs(full,1)
            assertTrue(CueSongOrder.reconnect(restored,emptySet(),play))
            assertEquals(listOf(a,b),seen)
            val current = cursor(b)
            val choices = (0..10).map { full[checkNotNull(restored.choose(current.index,emptySet(),Rank(it,11)))] }
            assertEquals((parts+a).toSet(),choices.toSet())
            if (natural) assertTrue(CueSongOrder.advance(current,"Random",1,emptySet(),{ fail() },atFileEnd=true))
            else assertTrue(CueSongOrder.step("Random","b",null,1,emptySet()) { fail() })
            assertEquals(3,seen.size)
            assertTrue(seen.last() in choices)
        }
    }

    private fun audio(id: String) = Path.of("$id.flac").toAbsolutePath()
    private fun queue(vararg ids: String, changed: String? = null): HostCueQueue.Snapshot {
        val sources = ids.mapIndexed { index, id ->
            HostCueQueue.Source(index, Any(), id, audio(if (id == changed) "replacement" else id))
        }
        return HostCueQueue.Snapshot(sources.map { it.media }, sources)
    }
    private fun watch(order: CueSongOrder.Songs) {
        val keys = parts.mapTo(hashSetOf()) { checkNotNull(it.visibilityKey) }
        CueSongOrder.watchImport(order, keys, { true }, { audio(it.id) }, play) {}
    }

    @Test fun delayedNativeSourceAfterReimportRepairsBothManualAndNaturalEnd() {
        for (natural in listOf(false, true)) for (complete in listOf(false, true)) {
            val order = songs(full, 2)
            CueSongOrder.resumeSongs(songs(full, 1),full.lastIndex,{ true },play)
            watch(order)
            assertTrue(CueSongOrder.reconnect(order, emptySet(), play))
            CueSongOrder.sourceChanged("a", audio("a"))
            CueSongOrder.sourceChanged("b", audio("b"))
            assertNull(CueSongOrder.current("Random","b",audio("b")))
            val live = if (complete) queue("b","image","a") else queue("b","a")
            CueSongOrder.beforeNavigation("Random","b",audio("b"),"预读") { null }
            assertNull(CueSongOrder.current("Random","b",audio("b")))
            CueSongOrder.beforeNavigation("Random","b",audio("b"), if (natural) "自然结束" else "下一首") { live }
            val current = cursor(b)
            assertSame(order, current.songs)
            assertTrue(seen.isEmpty())
            assertEquals((parts + a).toSet(), (0..10).map {
                full[checkNotNull(order.choose(current.index, emptySet(), Rank(it, 11)))]
            }.toSet())
            assertTrue(CueSongOrder.advance(current, "Random", 1, emptySet(), { fail() }, atFileEnd = natural))
            assertEquals(1, seen.size)
            seen.clear()
            CueSongOrder.clear()
        }
    }

    @Test fun delayedRepairRejectsStalePathsSubsetsDuplicatesAndNewSelection() {
        for (live in listOf(queue("a"), queue("a","b","b"), queue("a","elsewhere"),
            queue("a","b",changed="b"), queue("a","image","b",changed="image"))) {
            watch(songs(full, 2))
            CueSongOrder.beforeNavigation("Random","a",audio("a"),"下一首") { live }
            assertFalse(CueSongOrder.inSongs())
        }
        watch(songs(full, 2))
        CueSongOrder.startWholeFile(a.source) { true }
        CueSongOrder.beforeNavigation("Random","a",audio("a"),"下一首") { fail(); null }
        assertFalse(CueSongOrder.inSongs())
        CueSongOrder.clear()
        watch(songs(full, 2, view.copy(query = "filtered")))
        CueSongOrder.beforeNavigation("Random","a",audio("a"),"下一首") { fail(); null }
        assertTrue(seen.isEmpty())
    }

    @Test fun repairRemainsUntilTheHostAcknowledgesEverySource() {
        val order = songs(full, 2)
        watch(order)
        CueSongOrder.beforeNavigation("Random","a",audio("a"),"预读") { queue("a","b") }
        assertSame(order, cursor(a).songs)
        CueSongOrder.sourceChanged("b",audio("b"))
        CueSongOrder.beforeNavigation("Random","b",audio("b"),"自然结束") { queue("a","b") }
        assertSame(order, cursor(b).songs)
        CueSongOrder.sourceChanged("a",audio("a"))
        assertTrue(CueSongOrder.awaitingQueue())
        CueSongOrder.beforeNavigation("Random","a",audio("a"),"队列更新") { queue("b","a") }
        assertSame(order, cursor(a).songs)
        assertTrue(CueSongOrder.awaitingQueue())
        CueSongOrder.beforeNavigation("Random","a",audio("a"),"队列更新") { queue("b","a","image") }
        assertFalse(CueSongOrder.awaitingQueue())
        CueSongOrder.sourceChanged("b",audio("b"))
        CueSongOrder.beforeNavigation("Random","b",audio("b"),"下一首") { fail(); null }
        assertFalse(CueSongOrder.inSongs())
        assertTrue(seen.isEmpty())
    }

    @Test fun partialQueueAndRepeatedNotificationsCannotConsumeTheRecovery() {
        val order = songs(full, 2)
        watch(order)
        for (i in 0..19) {
            val id = if (i % 2 == 0) "a" else "b"
            CueSongOrder.sourceChanged(id,audio(id))
            CueSongOrder.beforeNavigation("Random",id,audio(id),"队列更新") { queue(id) }
            assertFalse(CueSongOrder.inSongs())
            CueSongOrder.beforeNavigation("Random",id,audio(id),"队列更新") { queue("b","a") }
            assertSame(order, CueSongOrder.current("Random",id,audio(id))?.songs)
        }
        CueSongOrder.forgetImport(view.owner)
        assertFalse(CueSongOrder.awaitingQueue())
        assertTrue(seen.isEmpty())
    }

    @Test fun queueMonitorDoesNotUndoAnInFlightSwitchOrClaimAnotherPlaylist() {
        val order = songs(full, 2)
        CueSongOrder.resumeSongs(order, full.lastIndex, { true }, play)
        watch(order)
        CueSongOrder.beforeNavigation("Random","b",audio("b"),"队列更新") { queue("b","a") }
        assertSame(order, cursor(a).songs)
        CueSongOrder.sourceChanged("b",audio("b"))
        CueSongOrder.beforeNavigation("Random","b",audio("b"),"队列更新") { queue("b","elsewhere") }
        assertFalse(CueSongOrder.awaitingQueue())
        assertFalse(CueSongOrder.inSongs())
        assertTrue(seen.isEmpty())
    }

    @Test fun traceIsBoundedAndResetsBetweenSessions() {
        CueSessionTrace.clear()
        repeat(120) { CueSessionTrace.add("记录-$it") }
        val lines = CueSessionTrace.report().lines()
        assertEquals(61, lines.size)
        assertTrue(lines[1].endsWith("记录-60"))
        assertTrue(lines.last().endsWith("记录-119"))
        CueSessionTrace.clear()
        assertEquals(1,CueSessionTrace.report().lines().size)
    }

    @Test fun previousAfterThreeReducedSkipsCanDrawEveryRestoredCue() {
        val restored = parts.mapTo(hashSetOf()) { checkNotNull(it.visibilityKey) }
        val old = songs(listOf(a, b) + parts, 0)
        val live = songs(full, 1)
        val reached = mutableSetOf<OrderedSong>()
        for (rank in 0..10) {
            CueSongOrder.resumeSongs(old, 0, { true }, play)
            for (current in listOf(a, b, a)) {
                assertTrue(CueSongOrder.advance(cursor(current), "Random", 1, restored, { fail() }))
            }
            assertEquals(listOf(a, b, a), cursor(b).history.map { old.rows[it] })
            val before = seen.size
            assertTrue(CueSongOrder.reconnect(live, emptySet(), play, restored))
            assertEquals(before, seen.size)
            assertTrue(cursor(b).history.isEmpty())
            assertTrue(CueSongOrder.advance(cursor(b), "Random", -1, emptySet(), { fail() }, random=Rank(rank,11)))
            reached.add(seen.last())
            assertTrue(cursor(seen.last()).history.isEmpty())
        }
        assertEquals((parts + a).toSet(), reached)
    }

    @Test fun repeatedPreviousNeverBouncesAndForwardMovementStillRetraces() {
        val order = songs(full, 1)
        CueSongOrder.resumeSongs(order, full.lastIndex, { true }, play)
        fun go(from: OrderedSong, direction: Int, expected: OrderedSong, natural: Boolean = false) {
            val others = full - from
            assertTrue(CueSongOrder.advance(cursor(from),"Random",direction,emptySet(),{ fail() },
                atFileEnd = natural, random=Rank(others.indexOf(expected), others.size)))
            assertSame(expected,seen.last())
        }
        go(a,-1,b)
        go(b,-1,parts[4])
        go(parts[4],-1,parts[5])
        assertTrue(cursor(parts[5]).history.isEmpty())
        go(parts[5],1,parts[7])
        go(parts[7],1,a,true)
        assertEquals(2,cursor(a).history.size)
        for (previous in listOf(parts[7],parts[5])) {
            val current = cursor(seen.last())
            assertTrue(CueSongOrder.advance(current,"Random",-1,emptySet(),{ fail() },random=Rank(0,0)))
            assertSame(previous, seen.last())
        }
        assertTrue(cursor(parts[5]).history.isEmpty())
        go(parts[5],-1,parts[9])
        assertTrue(CueSessionTrace.report().contains("上一首 · 历史回退"))
        assertTrue(CueSessionTrace.report().contains("上一首 · 随机抽取"))
    }

    @Test fun nativePreviousConsumesHistoryWithoutAddingItsDeparture() {
        val history = ArrayDeque<CueShuffleEntry>()
        val first = CueShuffleEntry(0,audio("a"),"a",null,1000L)
        val second = CueShuffleEntry(1,audio("b"),"b",null,1000L)
        history.recordShuffleMove(1,null,first)
        history.recordShuffleMove(1,null,second)
        history.recordShuffleMove(-1,second,first)
        assertEquals(listOf(first),history.toList())
        history.recordShuffleMove(-1,first,second)
        assertTrue(history.isEmpty())
        repeat(8) { history.recordShuffleMove(-1,null,first) }
        assertTrue(history.isEmpty())
        history.add(first)
        history.recordShuffleMove(-1,null,second)
        assertTrue(history.isEmpty())
    }

    @Test fun ordinaryFileEndAfterReimportCanReachEveryRestoredCueAndReturnOnce() {
        val two = songs(listOf(a,b), 0)
        val live = songs(full, 1)
        for (rank in 0..10) {
            CueSessionTrace.clear()
            seen.clear()
            CueSongOrder.resumeSongs(two, 0, { true }, play)
            assertTrue(CueSongOrder.reconnect(live, emptySet(), play))
            val before = cursor(a)
            assertTrue(CueSongOrder.advance(before, "Random", 1, emptySet(), { fail() },
                atFileEnd = true, random = Rank(rank, 11)))
            assertFalse(CueSongOrder.advance(before, "Random", 1, emptySet(), { fail() }, atFileEnd = true))
            assertSame(full[rank], seen.single())
            val event = CueSessionTrace.report().lines().single { "自然结束" in it }
            assertTrue(event.contains("随机抽取 候选=12"))
            assertTrue(event.contains("历史=1 来源=普通文件结束"))
            assertTrue(CueSongOrder.advance(cursor(full[rank]), "Random", -1, emptySet(), { fail() }))
            assertSame(a, seen.last())
            assertTrue(cursor(a).history.isEmpty())
        }
    }

    @Test fun contiguousSegmentEndDoesNotResubmitAndFinalFileEndStillAdvances() {
        CueSessionTrace.clear()
        val first = parts[8].let { it.copy(cue = it.cue!!.copy(endMs = parts.last().cue!!.startMs)) }
        val last = parts.last()
        val rows = parts.take(8) + listOf(first, last, b, a)
        val order = songs(rows, 1)
        CueSongOrder.resumeSongs(order, 8, { true }, play)
        val previous = cursor(first)
        assertTrue(CueSongOrder.advance(previous, "Random", 1, emptySet(), { fail() },
            segmentEnded = true, random = Rank(8,11)))
        assertTrue(seen.isEmpty())
        assertSame(last, cursor(last).row)
        assertFalse(CueSongOrder.advance(previous, "Random", 1, emptySet(), { fail() }, segmentEnded = true))
        assertTrue(CueSongOrder.advance(cursor(last), "Random", 1, emptySet(), { fail() },
            atFileEnd = true, random = Rank(10,11)))
        assertSame(a, seen.single())
        assertEquals(listOf(8,9), cursor(a).history)
        val log = CueSessionTrace.report().lines().filter { "自然结束" in it }
        assertEquals(2, log.size)
        assertTrue(log.first().contains("来源=分轨边界 衔接=连续"))
        assertTrue(log.last().contains("来源=分轨文件结束"))
    }

    @Test fun segmentJumpAndManualNextHaveDistinctReportsWithoutFileOrTitle() {
        CueSessionTrace.clear()
        CueSongOrder.resumeSongs(songs(full,1), 0, { true }, play)
        assertTrue(CueSongOrder.advance(cursor(parts[0]), "Random", 1, emptySet(), { fail() },
            segmentEnded = true, random = Rank(5,11)))
        assertSame(parts[6], seen.single())
        assertTrue(CueSongOrder.advance(cursor(parts[6]), "Random", 1, emptySet(), { fail() }, random = Rank(0,11)))
        val log = CueSessionTrace.report()
        assertTrue(log.contains("来源=分轨边界 衔接=切换"))
        assertTrue(log.lines().last().contains("下一首 · 随机抽取"))
        assertFalse(log.lines().last().contains("来源="))
        assertFalse(log.contains("disc.wav") || log.contains("Part "))
    }

    @Test fun longSessionKeepsOneMilestonePerKindInTimeOrderWithoutDuplicates() {
        CueSessionTrace.clear()
        for (mark in CueSessionTrace.Mark.entries) CueSessionTrace.add("old-$mark", mark)
        val marks = CueSessionTrace.Mark.entries.reversed()
        for (mark in marks) CueSessionTrace.add("new-$mark", mark)
        assertFalse(CueSessionTrace.report().contains("较早的关键事件"))
        repeat(120) { CueSessionTrace.add("切歌-$it") }
        val lines = CueSessionTrace.report().lines()
        assertEquals(marks.map { "new-$it" }, lines.filter { "new-" in it }.map { it.substringAfter("ms ") })
        assertFalse(lines.any { "old-" in it })
        assertEquals(60, lines.count { "切歌-" in it })
        assertEquals(63 + marks.size, lines.size)
        CueSessionTrace.clear()
        assertEquals("多选与随机播放 · 本次会话", CueSessionTrace.report())
    }
}
