package spw.cue

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LargeLibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private val disc = AlbumHookTarget.Track("disc", Any())
    private val track = CueTrack(1, "A", null, Path.of("disc.wav"), 0, null, null, null)
    private fun file(id: String) = OrderedSong(AlbumHookTarget.Track(id, Any()), null)
    private class Rank(private val rank: Int, private val bound: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = error("Expected bounded draw")
        override fun nextInt(until: Int): Int {
            assertEquals(bound, until)
            return rank
        }
    }

    @Test fun hundredThousandRowsDoNotRescanForClicksOrRepeatedDraws() {
        val list = List(100_000) { i ->
            if (i % 2 == 0) file("f$i") else OrderedSong(disc, track, visibilityKey = "t$i")
        }
        val reads = AtomicInteger()
        val rows = object : AbstractList<OrderedSong>() {
            override val size get() = list.size
            override fun get(index: Int) = list[index].also { reads.incrementAndGet() }
        }
        val songs = CueSongOrder.Songs(rows)
        val removed = RemovedSnapshot(setOf("t1", "t99999"))
        assertEquals(99998, songs.choose(0, removed, Rank(99996, 99997)))
        reads.set(0)
        repeat(100) {
            assertEquals(99998, songs.startIndex("f99998", null, removed))
            assertNull(songs.startIndex("not-on-page", null, removed))
            assertEquals(0, songs.choose(99998, removed, Rank(0, 99997)))
        }
        assertEquals("An unchanged list must reuse its indices", 0, reads.get())
    }

    @Test fun duplicateSourcesAndReorderedWholeRowsKeepFirstVisibleCredit() {
        val whole = OrderedSong(disc, null, "A")
        val cue = OrderedSong(disc, track)
        val other = file("file")
        val first = CueSongOrder.Songs(listOf(cue, other, whole, whole.copy(wholeArtist = "B"), other))
        assertEquals(2, first.startIndex("disc", null, emptySet()))
        assertEquals(1, first.choose(0, emptySet(), Rank(0, 1)))
        val reordered = CueSongOrder.Songs(listOf(other, whole.copy(wholeArtist = "B"), cue))
        assertEquals(1, reordered.startIndex("disc", null, emptySet()))
        assertNull(CueSongOrder.Songs(listOf(cue)).startIndex("disc", null, emptySet()))
    }

    @Test fun equalSizeRemovalSwapAndRestoreInvalidateBothPools() {
        val a = OrderedSong(disc, track)
        val b = OrderedSong(disc, track.copy(number = 2, startFrame = 75))
        val rows = listOf(file("start"), a, b)
        val songs = CueSongOrder.Songs(rows)
        val entries = rows.mapIndexed { i, r ->
            CueShuffleEntry(i, r.cue?.audio ?: Path.of("file.flac"), r.source.id, r.cue, 3000)
        }
        val queue = CueShuffleCandidates(entries)
        fun verify(removed: Set<String>, targets: List<Int>) {
            for ((rank, target) in targets.withIndex()) {
                assertEquals(target, songs.choose(0, removed, Rank(rank, targets.size)))
                assertSame(entries[target], queue.choose(entries[0].audio, null, removed, Rank(rank, targets.size)))
            }
        }
        val keys = mutableSetOf(a.visibilityKey!!)
        verify(keys, listOf(2))
        keys.clear()
        keys.add(b.visibilityKey!!)
        verify(keys, listOf(1))
        val snapshot = RemovedSnapshot(keys)
        keys.clear()
        verify(snapshot, listOf(1))
        verify(keys, listOf(1, 2))
        verify(RemovedSnapshot(setOf(a.visibilityKey)), listOf(2))
        assertSame(entries[2], queue.current(track.audio, b.cue!!.copy(performer = "Changed")))
        assertTrue(queue.contains(entries[2]))
        assertFalse(queue.contains(entries[2].copy(track = track.copy(number = 3))))
    }

    @Test fun repeatedFileAndItsSegmentsSkipAllMatchesInOriginalOrder() {
        val image = CueShuffleEntry(0, track.audio, "disc", null, 4000)
        val a = image.copy(track = track)
        val b = image.copy(track = track.copy(number = 2, startFrame = 75))
        val outside = image.copy(audio = Path.of("other.flac"), sourceId = "other")
        val pool = CueShuffleCandidates(listOf(a, outside, image, b, a))
        assertSame(outside, pool.choose(track.audio, track, emptySet(), Rank(0, 2)))
        assertSame(b, pool.choose(track.audio, track, emptySet(), Rank(1, 2)))
        assertSame(image, pool.current(track.audio, null))
        assertSame(outside, pool.choose(track.audio, track, setOf(b.key), Rank(0, 1)))
    }

    @Test fun directoryHintsExpireAndCannotSurviveInvalidationDuringScan() {
        val dir = temp.root.toPath()
        var clock = 0L
        val hints = FolderCover.DirectoryHints { clock }
        hints.scan(dir) { emptyList() }
        assertTrue(hints.lookup(dir)!!.isEmpty())
        clock = 750_000_000L
        assertNull(hints.lookup(dir))
        hints.scan(dir) { hints.invalidate(dir); emptyList() }
        assertNull(hints.lookup(dir))
        hints.scan(dir) { emptyList() }
        Files.setLastModifiedTime(dir, FileTime.fromMillis(Files.getLastModifiedTime(dir).toMillis() + 10000))
        assertNull(hints.lookup(dir))
        hints.scan(dir) { List(33) { dir.resolve("variant$it") } }
        assertNull(hints.lookup(dir))
    }

    @Test fun cancelledScanDoesNotCacheAnEmptyResult() {
        val hints = FolderCover.DirectoryHints()
        val dir = temp.root.toPath()
        try {
            assertThrows(InterruptedException::class.java) {
                hints.scan(dir) { Thread.currentThread().interrupt(); emptyList() }
            }
        } finally { Thread.interrupted() }
        assertNull(hints.lookup(dir))
    }

    @Test fun filteredRanksMatchEverySubsetIncludingEmptyAndAdjacentBlocks() {
        val all = intArrayOf(1, 3, 7, 10, 11, 19, 30, 41)
        val ranks = PositionIndex<String>(all.size)
        all.indices.forEach { ranks.put("key$it", it) }
        val indices = ShuffleIndices(all, ranks)
        for (mask in 0..255) {
            val keys = all.indices.filter { mask and (1 shl it) != 0 }.map { "key$it" }.toSet()
            val expected = all.filterIndexed { i, _ -> "key$i" !in keys }.toIntArray()
            for (items in listOf(keys, keys + (1..12).map { "other$it" })) {
                val removed = RemovedSnapshot(items)
                val selected = indices.playable(removed)
                assertArrayEquals(expected, selected)
                assertSame(selected, indices.playable(removed))
                for (current in all + intArrayOf(-1, 2)) {
                    val valid = expected.filterNot { it == current }
                    if (valid.isEmpty()) assertNull(selected.drawExcept(current, Rank(0, 0)))
                    valid.forEachIndexed { rank, index ->
                        assertEquals(index, selected.drawExcept(current, Rank(rank, valid.size)))
                    }
                }
            }
        }
    }

    @Test fun aMissIsDiscardedOnManualRefreshEvenWithUnchangedFolderTime() {
        val dir = temp.newFolder("refresh").toPath()
        val audio = dir.resolve("track.wav")
        val cache = FolderCover.DecodedCache()
        val stamp = Files.getLastModifiedTime(dir)
        assertNull(FolderCover.loadSong(audio, cache = cache))
        val image = java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image, "png", dir.resolve("CoVeR.PnG").toFile())
        Files.setLastModifiedTime(dir, stamp)
        cache.invalidateSong(audio)
        assertNotNull(FolderCover.loadSong(audio, cache = cache))
        Files.delete(dir.resolve("CoVeR.PnG"))
        cache.clear()
        assertNull(FolderCover.loadSong(audio, cache = cache))
    }

    @Test fun repairedArtworkIsRetriedWithoutChangingDirectoryTime() {
        val dir = temp.newFolder("repair").toPath()
        val audio = dir.resolve("album.wav")
        val cache = FolderCover.DecodedCache()
        val file = Files.writeString(dir.resolve("cover.png"), "broken")
        assertNull(FolderCover.loadSong(audio, cache = cache))
        val image = java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(image, "png", file.toFile())
        assertNotNull(FolderCover.loadSong(audio, cache = cache))
    }

    @Test fun skewedSongListsPreserveAllRanksEvenWithNoRowsOfOneKind() {
        for (n in listOf(0, 1, 1023, 1024)) {
            val rows = List(1024) { i ->
                if (i < n) OrderedSong(disc, track, visibilityKey = "segment-$i") else file("file-$i")
            }.shuffled(Random(7))
            val songs = CueSongOrder.Songs(rows)
            val excluded = rows.mapNotNull { it.visibilityKey }.filterIndexed { i, _ -> i % 3 == 0 }.toSet()
            val allowed = rows.indices.filter { rows[it].visibilityKey !in excluded }
            assertEquals(allowed.size, songs.candidateCount(excluded))
            for ((i, row) in rows.withIndex()) assertEquals(i, songs.indexFor(row))
            for ((rank, index) in allowed.withIndex()) {
                assertEquals(index, songs.choose(-1, excluded, Rank(rank, allowed.size)))
            }
        }
        assertEquals(0, CueSongOrder.Songs(emptyList()).candidateCount(emptySet()))
    }

    @Test fun sharedPathRunsKeepEverySegmentAndAllowSeparatedEqualPaths() {
        val rows = List(1000) { i ->
            val audio = if (i < 900) track.audio else Path.of("disc.wav")
            val part = track.copy(number = i + 1, startFrame = i * 75L, audio = audio)
            CueShuffleEntry(0, audio, "disc", part, 1_100_000L)
        }
        val foreign = CueShuffleEntry(1, null, "outside", null, 1000L)
        for (input in listOf(rows, rows.take(925) + foreign + rows.drop(925) + rows.first())) {
            val pool = CueShuffleCandidates(input)
            assertEquals(input.distinctBy { it.key }, pool.entries)
            for (i in listOf(0, 899, 900, 924, 925, 999)) {
                assertSame(rows[i], pool.current(track.audio, rows[i].track))
                assertTrue(pool.contains(rows[i]))
            }
            assertSame(rows[999], pool.choose(track.audio, rows[0].track, setOf(rows[1].key),
                Rank(pool.entries.size - 3, pool.entries.size - 2)))
        }
        assertNull(CueShuffleCandidates(emptyList()).choose(null, null, emptySet()))
    }
}
