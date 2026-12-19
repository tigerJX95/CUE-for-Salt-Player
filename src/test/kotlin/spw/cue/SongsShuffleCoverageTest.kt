package spw.cue

import java.nio.file.Path
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

/** Historical #26 and its reverse. Enumerate ranks instead of relying on a lucky shuffle. */
class SongsShuffleCoverageTest {
    private val files = (1..20).map { OrderedSong(AlbumHookTarget.Track("file-$it.flac", Any()), null) }
    private val disc = AlbumHookTarget.Track("image.wav", Any())
    private val image = OrderedSong(disc, null)
    private val segments = (1..10).map { n ->
        OrderedSong(disc, CueTrack(n, "Track $n", null, Path.of("image.wav"), (n - 1) * 750L, null, null, null))
    }

    private class Rank(val rank: Int, val count: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = error("Expected a bounded rank")
        override fun nextInt(until: Int): Int {
            assertEquals("Unexpected size of shuffle pool", count, until)
            return rank
        }
    }

    private fun checkDirection(fromFile: Boolean) {
        for (showImage in listOf(false, true)) for (removeOne in listOf(false, true)) {
            // Omit a hidden segment, then remove another after the projection has been built.
            val visible = segments.filterNot { it.cue?.number == 4 }
            val rows = files.take(9) + visible + listOfNotNull(image.takeIf { showImage }) + files.drop(9)
            val songs = CueSongOrder.Songs(rows)
            val removed = if (removeOne) setOf(checkNotNull(segments[6].visibilityKey)) else emptySet()
            val playable = visible.filterNot { removeOne && it.cue?.number == 7 }
            for (start in if (fromFile) files else playable) {
                val expected = (files + playable).filterNot { it == start }
                val from = rows.indexOf(start)
                val drawn = expected.indices.map { rank ->
                    rows[checkNotNull(songs.choose(from, removed, Rank(rank, expected.size)))]
                }
                val context = "from=${start.source.id}/${start.cue?.number}, image=$showImage, removed=$removeOne"
                assertEquals(context, expected.toSet(), drawn.toSet())
                assertEquals(context, expected.size, drawn.distinct().size)
            }
        }
    }

    @Test fun ordinaryStartReachesEveryVisibleSegment() = checkDirection(fromFile = true)
    @Test fun cueStartReachesEveryOrdinaryFile() = checkDirection(fromFile = false)
}
