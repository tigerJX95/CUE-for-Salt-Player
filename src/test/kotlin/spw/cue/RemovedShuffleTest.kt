package spw.cue

import java.nio.file.Path
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemovedShuffleTest {
    @get:Rule val temp = TemporaryFolder()
    private val image = AlbumHookTarget.Track("A", Any())
    private val other = AlbumHookTarget.Track("B", Any())
    private val file = AlbumHookTarget.Track("single", Any())
    private val parts = (1..3).map {
        OrderedSong(image, CueTrack(it, "Song", null, Path.of("disc.wav"), it * 750L, null, null, null))
    }
    private val keys = parts.map { checkNotNull(it.visibilityKey) }
    private val source = CueRemovalSource(image, keys)
    private val second = CueRemovalSource(other, listOf("b1", "b2"))
    private fun store() = SongVisibility(temp.root.toPath().resolve("songs.txt"))

    @After fun reset() = CueSongOrder.clear()

    @Test fun toolbarRestartCannotSelectAnImageAfterItsLastSegmentDisappears() {
        val rows = listOf(OrderedSong(image, null), OrderedSong(file, null))
        val songs = CueSongOrder.Songs(rows, setOf(image.id))
        assertEquals(1, songs.startIndex(null, "Random", keys.toSet()))
        assertEquals(0, songs.startIndex(image.id, null, emptySet()))
        assertFalse(songs.available(0, 1, keys.toSet()))
        val imageOnly = CueSongOrder.Songs(rows.take(1), setOf(image.id))
        assertNull(imageOnly.startIndex(null, "Random", keys.toSet()))
        var stops = 0
        CueSongOrder.resumeSongs(imageOnly, 0, { true }) { _, _, _ -> fail("Played a removed image") }
        assertTrue(CueSongOrder.step("Random", image.id, null, 1, keys.toSet()) { stops++ })
        assertEquals(1, stops)
    }

    @Test fun immediateRandomAndRestartUseTheSameExclusionsEvenBeforeDiskWrite() {
        val visibility = store()
        val songs = CueSongOrder.Songs(parts + OrderedSong(image, null))
        visibility.remove(keys[0])
        val pending = visibility.reserveRemoval(setOf(keys[1]))
        assertEquals(2, songs.startIndex(null, "Random", visibility.playbackExclusions()))
        visibility.remove(keys[1])
        pending.close()
        assertEquals(2, songs.startIndex(null, "Random", store().playbackExclusions()))
        visibility.remove(keys[2])
        assertNull(songs.startIndex(null, "Random", visibility.playbackExclusions()))
        visibility.restoreRemoved(setOf(keys[0]))
        assertEquals(0, songs.startIndex(null, "Random", visibility.playbackExclusions()))
    }

    @Test fun cancelledOrFailedRemovalOnlyReleasesItsOwnReservation() {
        val visibility = store()
        val a = visibility.reserveRemoval(setOf(keys[0], keys[1]))
        val b = visibility.reserveRemoval(setOf(keys[1], keys[2]))
        a.close()
        assertEquals(keys.drop(1).toSet(), visibility.playbackExclusions())
        b.close()
        assertTrue(visibility.playbackExclusions().isEmpty())
        assertTrue(store().playbackExclusions().isEmpty())
    }

    @Test fun lastSegmentUsesAllPhysicalSiblingsAndIgnoresHiddenAndSearchState() {
        val visibility = store()
        visibility.remove(keys[0])
        visibility.hide(keys[1])
        val selection = CueSongMenuSelection(emptySet(), setOf(keys[2]), setOf(source))
        assertTrue(selection.completedSources(visibility.playbackExclusions()).isEmpty())
        visibility.remove(keys[1])
        val sourceSet = selection.completedSources(visibility.playbackExclusions())
        assertEquals(setOf(image.entity), sourceSet)
        assertTrue(selection.promptWithSources(sourceSet).contains("对应整轨"))
        assertFalse(source.exhausted(visibility.playbackExclusions()))
        visibility.remove(keys[2])
        assertTrue(source.exhausted(visibility.playbackExclusions()))
        assertTrue(selection.completedSources(visibility.playbackExclusions()).isEmpty())
    }

    @Test fun sharedCueClosesOnlyTheFinishedFileAndNeverDuplicatesCheckedImages() {
        val selected = CueSongMenuSelection(setOf(file.entity), keys.toSet() + "b1", setOf(source, second))
        assertEquals(setOf(image.entity), selected.completedSources(emptySet()))
        assertEquals(setOf(image.entity, other.entity), selected.completedSources(setOf("b2")))
        assertEquals(setOf(other.entity), selected.copy(nativeTracks = setOf(image.entity)).completedSources(setOf("b2")))
        assertFalse(CueRemovalSource(image, emptyList()).exhausted(keys.toSet()))
    }

    @Test fun cleanupRechecksTheExactPreviewAndSubmitsEachImageOnce() {
        val path = Path.of("album.wav")
        val plan = CueCleanup(mapOf(path to source))
        val submissions = mutableListOf<Set<Any>>()
        assertThrows(IllegalStateException::class.java) {
            plan.submit(CueCleanup(emptyMap()), submissions::add)
        }
        assertThrows(IllegalStateException::class.java) {
            plan.submit(CueCleanup(mapOf(path to second)), submissions::add)
        }
        assertTrue(submissions.isEmpty())
        plan.submit(CueCleanup(mapOf(path to source)), submissions::add)
        assertThrows(IllegalStateException::class.java) { plan.submit(plan, submissions::add) }
        assertEquals(listOf(setOf(image.entity)), submissions)
    }

    @Test fun movedAlbumWithRelativeCueCanBeReadWithoutInheritingOldRemoval() {
        val folder = temp.newFolder("original").toPath()
        java.nio.file.Files.write(folder.resolve("album.wav"), byteArrayOf(0))
        java.nio.file.Files.writeString(folder.resolve("album.cue"), """
            FILE "album.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
            TRACK 02 AUDIO
              INDEX 01 00:10:00
        """.trimIndent())
        fun scan(dir: Path) = requireNotNull(CueDiscovery.find(dir.resolve("album.wav"))).sheet.tracks
        val visibility = store()
        val original = scan(folder)
        assertEquals(2, original.size)
        visibility.remove(original.mapTo(hashSetOf(), SongVisibility::key))
        val moved = scan(java.nio.file.Files.move(folder, folder.resolveSibling("moved")))
        assertEquals(listOf(0L, 10000L), moved.map { it.startMs })
        val order = CueSongOrder.Songs(moved.map { OrderedSong(image, it) })
        assertTrue(moved.indices.all { order.isCandidate(it, store().playbackExclusions()) })
    }
}
