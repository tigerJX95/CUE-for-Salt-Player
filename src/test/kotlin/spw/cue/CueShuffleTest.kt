package spw.cue

import java.nio.file.Path
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class CueShuffleTest {
    private val audio = Path.of("CD1.wav")
    private val first = CueTrack(1, "First", null, audio, 0, 750, null, null)
    private val second = CueTrack(2, "Second", null, audio, 750, null, null, null)
    private val tracks = listOf(first, second)
    private fun entry(track: CueTrack?, source: Int = 0, path: Path? = audio) =
        CueShuffleEntry(source, path, "source$source", track, 20_000)
    private class Pick(private val index: Int) : Random() {
        override fun nextBits(bitCount: Int): Int = error("Unexpected bits")
        override fun nextInt(until: Int): Int = index.also { require(it in 0 until until) }
    }

    @Test fun randomPoolIncludesOtherSegmentsAndOrdinarySongsWithoutRepeatingTheCurrentTrack() {
        val ordinary = entry(null, 1, Path.of("ordinary.flac"))
        val entries = listOf(entry(first), entry(second), ordinary)
        assertEquals(entry(second), CueShuffleCandidates(entries).choose(audio, first, emptySet(), Pick(0)))
        assertEquals(ordinary, CueShuffleCandidates(entries).choose(audio, first, emptySet(), Pick(1)))
    }

    @Test fun eachIndividualTrackHasOneReachableSlotAndADiscHasNoSpecialPreference() {
        val cue = (1..13).map { number -> first.copy(number = number, startFrame = number * 750L) }.map { entry(it) }
        val ordinary = (1..26).map { entry(null, it, Path.of("ordinary$it.flac")) }
        val chosen = (0 until 39).map {
            CueShuffleCandidates(cue + ordinary).choose(Path.of("outside.wav"), null, emptySet(), Pick(it))!!
        }
        assertEquals(39, chosen.map { it.key }.toSet().size)
        assertEquals(13, chosen.count { it.track != null })
        assertEquals(26, chosen.count { it.track == null })
    }

    @Test fun duplicateRowsAndRemovedTracksCannotIncreaseProbability() {
        val entries = listOf(entry(first), entry(second), entry(second))
        assertEquals(entry(second), CueShuffleCandidates(entries).choose(audio, first, emptySet(), Pick(0)))
        assertNull(CueShuffleCandidates(entries).choose(audio, first, setOf(SongVisibility.key(second))))
        assertNull(CueShuffleCandidates(listOf(entry(first))).choose(audio, first, emptySet()))
    }

    @Test fun anArtistFallbackDoesNotAllowAnImmediateRepeat() {
        assertNull(CueShuffleCandidates(listOf(entry(first))).choose(audio, first.copy(performer = "Fallback"), emptySet()))
    }

    @Test fun retainedPoolRechecksRemovalsAndCurrentTrackOnEveryDraw() {
        val ordinary = entry(null, 1, Path.of("ordinary.flac"))
        val pool = CueShuffleCandidates(listOf(entry(first), ordinary, entry(second), entry(second, 3)))
        assertEquals(listOf(entry(first), ordinary, entry(second)), pool.entries)
        val removed = mutableSetOf(SongVisibility.key(second))
        assertSame(ordinary, pool.choose(audio, first, removed, Pick(0)))
        removed.clear()
        assertEquals(entry(second), pool.choose(audio, first, removed, Pick(1)))
        assertEquals(entry(first), pool.choose(audio, second, removed, Pick(0)))
        assertEquals(entry(second), pool.choose(ordinary.audio, null, removed, Pick(1)))
    }

    @Test fun everyRandomSlotMatchesTheDistinctFilteredOrder() {
        val rows = listOf(entry(first), entry(null, 1, null), entry(second), entry(null, 3, null),
            entry(first, 4), entry(null, 5, Path.of("song.flac")))
        val pool = CueShuffleCandidates(rows)
        for (current in rows) for (removed in listOf(emptySet(), setOf(rows.first().key), rows.map { it.key }.toSet())) {
            val expected = rows.distinctBy { it.key }.filter { e ->
                (e.track == null || e.key !in removed) &&
                    !(e.audio == current.audio && (e.track == null || e.track.matchesPlaybackTrack(current.track)))
            }
            if (expected.isEmpty()) assertNull(pool.choose(current.audio, current.track, removed))
            expected.forEachIndexed { index, target ->
                assertSame(target, pool.choose(current.audio, current.track, removed, Pick(index)))
            }
        }
    }

    @Test fun naturalBoundaryTriggersAtTheCueEndAndOnlyOnce() {
        val gate = CueShuffleBoundary()
        val source = Any()
        assertNull(gate.observe(source, tracks, 9_800, 20_000, null, true, 0L))
        assertEquals(first, gate.observe(source, tracks, 10_050, 20_000, null, true, 250_000_000L))
        assertNull(gate.observe(source, tracks, 10_300, 20_000, null, true, 500_000_000L))
    }

    @Test fun pausesSeeksLargeJumpsAndSourceChangesCannotTriggerAShuffle() {
        val source = Any()
        fun gate() = CueShuffleBoundary().apply { observe(source, tracks, 9_800, 20_000, null, true, 0L) }
        assertNull(gate().observe(source, tracks, 10_050, 20_000, 1L, true, 250_000_000L))
        assertNull(gate().observe(source, tracks, 10_050, 20_000, null, false, 250_000_000L))
        assertNull(gate().observe(Any(), tracks, 10_050, 20_000, null, true, 250_000_000L))
        assertNull(gate().observe(source, tracks, 18_000, 20_000, null, true, 250_000_000L))
        assertNull(gate().observe(source, tracks, 0, 20_000, null, true, 250_000_000L))
    }

    @Test fun resetCancelsTheFormerSegmentsBoundary() {
        val source = Any()
        val gate = CueShuffleBoundary()
        gate.observe(source, tracks, 9_800, 20_000, null, true, 0L)
        gate.reset()
        assertNull(gate.observe(source, tracks, 10_100, 20_000, null, true, 300_000_000L))
    }
}
