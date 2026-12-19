package spw.cue

import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class CueQueueContinuationTest {
    private val cueAudio = Path.of("album.wav")
    private val regularAudio = Path.of("next.flac")
    private val first = CueTrack(1, "First", null, cueAudio, 0, 750, null, null)
    private val last = CueTrack(2, "Last", null, cueAudio, 750, null, null, null)
    private val original = CuePlaybackSource("library", cueAudio, Any())
    private val dragged = CuePlaybackSource("dragged", cueAudio, Any())
    private val regular = CuePlaybackSource("next", regularAudio, Any())
    private fun segment(track: CueTrack, source: Int) = CueShuffleEntry(source, track.audio, "source$source", track, 20_000)
    private val entries = listOf(segment(first, 0), segment(last, 0), CueShuffleEntry(1, regularAudio, "next", null, 50_000))

    private fun candidates(scope: CuePlaybackScope): List<CueShuffleEntry> =
        scope.sources.mapIndexed { index, source ->
            CueShuffleEntry(index, source.audio, source.id, first.takeIf { it.audio == source.audio }, 20_000)
        }

    @Test fun sourceAfterLastCueIsTheNextOrdinarySongNotTheFirstCue() {
        assertEquals(entries[2], nextCueQueueSource(entries, 0, 1, "CircleEnd", emptySet()))
        assertEquals(entries[2], nextCueQueueSource(entries, 0, 1, "Circle", emptySet()))
    }

    @Test fun sourceAfterLastCueCanBeTheNextDiscsFirstSegment() {
        val nextDisc = first.copy(audio = Path.of("CD2.wav"))
        val next = segment(nextDisc, 1)
        assertEquals(next, nextCueQueueSource(entries.take(2) + next, 0, 1, "CircleEnd", emptySet()))
        assertEquals(entries[1], nextCueQueueSource(entries.take(2) + next, 1, -1, "CircleEnd", emptySet()))
    }

    @Test fun sequentialQueueEndStopsAndListLoopWrapsOnlyAtTheWholeQueueEnd() {
        assertNull(nextCueQueueSource(entries, 1, 1, "CircleEnd", emptySet()))
        assertEquals(entries.first(), nextCueQueueSource(entries, 1, 1, "Circle", emptySet()))
        assertNull(nextCueQueueSource(emptyList(), 0, 1, "CircleEnd", emptySet()))
        assertNull(nextCueQueueSource(entries, 0, 1, "RepeatOne", emptySet()))
        assertNull(nextCueQueueSource(entries, 0, 1, "Random", emptySet()))
    }

    @Test fun removedSegmentsAreSkippedAtTheNextSource() {
        val nextFirst = first.copy(audio = Path.of("CD2.wav"))
        val nextLast = last.copy(audio = nextFirst.audio)
        val ordinary = entries.last().copy(sourceIndex = 2)
        val scoped = entries.take(2) + listOf(segment(nextFirst, 1), segment(nextLast, 1), ordinary)
        assertEquals(segment(nextLast, 1), nextCueQueueSource(scoped, 0, 1, "CircleEnd", setOf(SongVisibility.key(nextFirst))))
        assertEquals(ordinary, nextCueQueueSource(scoped, 0, 1, "CircleEnd", setOf(SongVisibility.key(nextFirst), SongVisibility.key(nextLast))))
    }

    @Test fun navigationPreservesSourceOrderAndSegmentOrderAcrossGapsAndWraps() {
        val other = Path.of("CD2.wav")
        val all = listOf(segment(first.copy(audio = other), 7), entries.first(), entries.last().copy(sourceIndex = 3),
            entries[1], segment(last.copy(audio = other), 7))
        for (mask in 0 until (1 shl all.size)) {
            val removed = all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.map { it.key }.toSet()
            val sorted = all.filter { it.track == null || it.key !in removed }.sortedBy { it.sourceIndex }
            for (current in -1..8) for (direction in listOf(-1, 1)) for (mode in listOf("Circle", "CircleEnd")) {
                val order = if (direction > 0) sorted else sorted.asReversed()
                val expected = order.firstOrNull { (it.sourceIndex - current) * direction > 0 }
                    ?: order.firstOrNull().takeIf { mode == "Circle" }
                assertSame(expected, nextCueQueueSource(all, current, direction, mode, removed))
            }
        }
    }

    @Test fun queueWithOnlyRemovedSegmentsHasNoLoopTarget() {
        val rows = entries.take(2)
        val removed = rows.map { it.key }.toSet()
        for (direction in listOf(-1, 1)) {
            assertNull(nextCueQueueSource(rows, 0, direction, "Circle", removed))
            assertSame(if (direction > 0) rows.first() else rows.last(),
                nextCueQueueSource(rows, 0, direction, "Circle", emptySet()))
        }
    }

    @Test fun firstAndLastBoundariesIgnoreArtistFallbacksAndRejectNonEdges() {
        assertTrue(cueSourceEdge(listOf(first, last), last.copy(performer = "Fallback"), 20_000, 1))
        assertTrue(cueSourceEdge(listOf(first, last), first, 20_000, -1))
        assertFalse(cueSourceEdge(listOf(first, last), first, 20_000, 1))
        assertFalse(cueSourceEdge(listOf(first, last), last, 20_000, -1))
    }

    @Test fun fullQueueMatchesTheTargetByAudioEvenWhenItsIdCameFromDragging() {
        val existing = listOf(dragged, regular)
        assertEquals(CuePlaybackScope(existing, 0), cuePlaybackScope(existing, emptyList(), original))
    }

    @Test fun repairingAnOldSingleFileQueueRestoresTheVisibleSongsAndTheirOrder() {
        val context = listOf(regular, original)
        assertEquals(CuePlaybackScope(context, 1), cuePlaybackScope(listOf(dragged), context, original))
    }

    @Test fun anExistingCompleteQueueTakesPrecedenceOverASearchResultSubset() {
        val existing = listOf(original, regular)
        assertEquals(CuePlaybackScope(existing, 0), cuePlaybackScope(existing, listOf(original), original))
    }

    @Test fun contextProjectionDoesNotEnqueueOneCopyOfTheAudioForEveryCueTrack() {
        val context = listOf(original, original.copy(media = Any()), regular)
        val scope = cuePlaybackScope(emptyList(), context, original)
        assertEquals(listOf(original, regular), scope.sources)
        assertEquals(0, scope.index)
    }

    @Test fun aSourceOutsideBothScopesDoesNotInventUnrelatedLibraryEntries() {
        assertEquals(CuePlaybackScope(listOf(original), 0), cuePlaybackScope(listOf(regular), listOf(regular), original))
    }

    @Test fun startingFromAnotherPageReplacesTheQueueEvenWhenBothPagesContainTheTarget() {
        val second = CuePlaybackSource("CD2", Path.of("CD2.wav"), Any())
        val album = listOf(original, second)
        val songs = listOf(dragged, regular, second)
        val albumQueue = cuePlaybackScope(songs, album, second, replaceQueue = true)
        assertEquals(CuePlaybackScope(album, 1), albumQueue)
        val albumCandidates = candidates(albumQueue)
        assertNull(nextCueQueueSource(albumCandidates, albumQueue.index, 1, "CircleEnd", emptySet()))
        assertEquals(original.audio, nextCueQueueSource(albumCandidates, albumQueue.index, 1, "Circle", emptySet())?.audio)
        assertEquals(original.audio, CueShuffleCandidates(albumCandidates).choose(second.audio, null, emptySet())?.audio)

        val songsQueue = cuePlaybackScope(albumQueue.sources, songs, second, replaceQueue = true)
        assertEquals(CuePlaybackScope(songs, 2), songsQueue)
        val songsCandidates = candidates(songsQueue)
        assertEquals(regular.audio, nextCueQueueSource(songsCandidates, 0, 1, "CircleEnd", emptySet())?.audio)
        assertEquals(regular.audio, CueShuffleCandidates(songsCandidates).choose(second.audio, null, setOf(SongVisibility.key(first)))?.audio)

        val singleAlbum = cuePlaybackScope(songs, listOf(original), original, replaceQueue = true)
        assertEquals(CuePlaybackScope(listOf(original), 0), singleAlbum)
    }
}
