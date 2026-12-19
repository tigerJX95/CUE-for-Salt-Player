package spw.cue

import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CueSelectionScopeTest {
    @get:Rule val temp = TemporaryFolder()
    private val tracks = (1..3).map { n -> CueTrack(n, "Song $n", "Artist", Path.of("album.wav"), (n - 1) * 750L, n * 750L, null, null) }
    private val keys = tracks.map(SongVisibility::key)
    private val entries = keys.mapIndexed { index, key -> "cue:$index" to key }.toMap()

    @Test fun batchHideFromTheVisibleListDoesNotRequireTheMainSongsPage() {
        val store = SongVisibility(temp.root.toPath().resolve("song-visibility.txt"))
        val selected = CueRemoval.selectedEntries(entries, setOf("cue:0", "cue:1", "ordinary"), store)
        assertEquals(keys.take(2).toSet(), selected)
        store.hide(selected)
        assertEquals(listOf(0, 1), filterManagedCueTracks(tracks, keys, "", CueTrackStatusFilter.Hidden, store.recovery.value).map { it.index })
    }

    @Test fun batchRemoveFromTheVisibleListKeepsAllSelectedRecoveryEntries() {
        val store = SongVisibility(temp.root.toPath().resolve("song-visibility.txt"))
        store.remove(CueRemoval.selectedEntries(entries, setOf("cue:0", "cue:1", "cue:2"), store))
        assertEquals(keys.toSet(), store.recovery.value.removedFromLibrary)
        assertTrue(filterManagedCueTracks(tracks, keys, "", CueTrackStatusFilter.All, store.recovery.value).isEmpty())
        assertTrue(CueRemoval.selectedEntries(entries, setOf("cue:0", "cue:1"), store).isEmpty())
    }

    @Test fun selectionFromAnotherPageOrFilteredOutRowsCannotBeRemoved() {
        val store = SongVisibility(temp.root.toPath().resolve("song-visibility.txt"))
        assertTrue(CueRemoval.selectedEntries(entries, setOf("other-page:1", "ordinary"), store).isEmpty())
        val filtered = mapOf("cue:1" to keys[1])
        assertEquals(setOf(keys[1]), CueRemoval.selectedEntries(filtered, setOf("cue:0", "cue:1"), store))
    }

    @Test fun menuEligibilityPreservesSeparateRowsWithOneSharedAudioAndSkipsNativeIds() {
        val a = CUE_SONG_KEY_PREFIX + "disc:1"
        val b = CUE_SONG_KEY_PREFIX + "disc:2"
        val selected = setOf(a, b, "ordinary", null)
        val checked = mutableListOf<Any>()
        val result = CueSongMenuSelection.routableKeys(selected, Any::toString) {
            checked.add(it)
            "shared-file"
        }
        assertEquals(setOf(a, b), result)
        assertEquals(listOf(a, b), checked)
    }

    @Test fun unresolvedSelectionNeverRoutesAPartialBatchToTheHost() {
        val a = CUE_SONG_KEY_PREFIX + "disc:1"
        val b = CUE_SONG_KEY_PREFIX + "disc:2"
        val selected = setOf(a, "ordinary", b)
        assertTrue(CueSongMenuSelection.routableKeys(selected, Any::toString) { if (it == a) "visible" else null }.isEmpty())
        assertTrue(CueSongMenuSelection.routableKeys(setOf("ordinary"), Any::toString) { error("native row") }.isEmpty())
    }

    private class Key(val value: String) {
        var reads = 0
        fun read() = value.also { reads++ }
    }

    @Test fun matchingPositionReadsOnlyOneKeyAndDoesNotScanPreviousGroups() {
        val entries = List(30_000) { Key("row-$it") }
        val method = Key::class.java.getMethod("read").apply { isAccessible = true }
        val rows = NativeSongRange.Rows(entries, method, Key::class.java)
        assertEquals(29_999, rows.indexOf("row-29999", 29_999))
        assertEquals(1, entries.sumOf { it.reads })
    }

    @Test fun staleOrNonSelectablePositionsNeverReplaceTheRequestedSong() {
        val entries = listOf(Key("other"), "heading", Key("target"))
        val method = Key::class.java.getMethod("read").apply { isAccessible = true }
        val rows = NativeSongRange.Rows(entries, method, Key::class.java)
        for (hint in listOf(-1, 0, 1, 2, 3)) assertEquals(2, rows.indexOf("target", hint))
        assertNull(rows.indexOf("filtered-out", 2))
        assertNull(rows.indexOf("heading", 1))
    }
}
