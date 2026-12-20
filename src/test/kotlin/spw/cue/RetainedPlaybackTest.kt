package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import java.util.function.BiFunction
import javax.swing.UIManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RetainedPlaybackTest {
    @get:Rule val temp = TemporaryFolder()
    private val disc = AlbumHookTarget.Track("image", Any())
    private val file = OrderedSong(AlbumHookTarget.Track("ordinary", Any()), null)
    private val a = CueTrack(1, "A", null, Path.of("/music/image.wav"), 0L, 750L, null, null)
    private val b = CueTrack(2, "B", null, a.audio, 750L, null, null, null)
    private val keys = listOf(a, b).map(SongVisibility::key)
    private val whole = OrderedSong(disc, null, wholeSource = CueRemovalSource(disc, keys))
    private val rows = listOf(whole, OrderedSong(disc, a), OrderedSong(disc, b), file)

    @After fun reset() { CueSongOrder.clear(); CueRemoval.bind(null) }

    @Test fun loopStartAndBothDirectionsSkipAnExhaustedImage() {
        val removed = keys.toSet()
        val songs = CueSongOrder.Songs(rows)
        assertEquals(3, songs.startIndex(null, "Circle", removed))
        assertEquals(3, songs.startIndex(null, "CircleEnd", removed))
        for (direction in listOf(-1, 1)) assertEquals(3, nextOrderedSong(rows, 3, direction, true, removed))
        assertNull(nextOrderedSong(rows, 3, -1, false, removed))
        assertNull(CueSongOrder.Songs(rows.dropLast(1)).startIndex(null, "Circle", removed))
        assertEquals(2, CueSongOrder.Songs(rows.drop(1)).startIndex(null, "Circle", removed))
        assertEquals(0, songs.startIndex(null, "Circle", setOf(keys.first())))
    }

    @Test fun filteredWholeRowUsesPhysicalSiblingsDuringPendingWritesAndRollback() {
        val store = SongVisibility(temp.root.toPath().resolve("hidden.txt"))
        val filtered = CueSongOrder.Songs(listOf(whole, file))
        fun start() = filtered.startIndex(null, "CircleEnd", store.playbackExclusions())
        store.hide(keys.toSet())
        assertEquals(0, start())
        store.remove(keys.first())
        assertEquals(0, start())
        store.reserveRemoval(setOf(keys.last())).use { assertEquals(1, start()) }
        assertEquals(0, start())
        store.remove(keys.last())
        assertEquals(1, start())
        store.restoreRemoved(setOf(keys.first()))
        assertEquals(0, start())
    }

    @Test fun modeChangeAndNaturalEndCannotReviveARemovedDisc() {
        val played = mutableListOf<String>()
        val songs = CueSongOrder.Songs(rows)
        CueSongOrder.startSongs(songs, 3, { true }) { row, _, _ -> played.add(row.source.id) }
        val cursor = checkNotNull(CueSongOrder.current("Random", file.source.id, null))
        assertTrue(CueSongOrder.advance(cursor, "Circle", 1, keys.toSet(), { fail() }, atFileEnd = true))
        assertEquals(listOf("ordinary", "ordinary"), played)
        assertTrue(CueSongOrder.step("Circle", file.source.id, null, -1, keys.toSet()) { fail() })
        assertEquals("ordinary", played.last())
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun openBookletRejectsRemovedClicksAndRepairsQueueWithoutLosingOrdinarySongs() {
        val store = SongVisibility(temp.root.toPath().resolve("hidden.txt"))
        CueRemoval.bind(store)
        fun media(id: String) = MediaItem(id, "Artist", "Album", "Artist", "/music/$id.wav",
            id, 2000, "", 1, 120000, false, true)
        val image = media("image")
        val ordinary = media("ordinary")
        val calls = mutableListOf<Triple<Long, Boolean, List<String>>>()
        val link = CueBookletLink({ true }, { null }, { null }, { 0L },
            { _, ms, _, replace, queue -> calls.add(Triple(ms, replace, queue.map { it.id })) },
            { image }, { _, _ -> listOf(AlbumCueSource(image.id, a.audio, AlbumCue(listOf(a,b), image.duration))) })
        link.install()
        try {
            val port = UIManager.get(CueBookletLink.KEY) as BiFunction<String, Any, Any?>
            val plan = port.apply("album", listOf(listOf(image,1,1), listOf(ordinary,1,3))) as Map<*,*>
            val control = plan["control"] as BiFunction<String,Any,Boolean>
            fun action(verb:String, id:String, frame:Long) =
                control.apply(verb, mapOf("owner" to "case", "id" to id, "frame" to frame))
            assertTrue(action("enter", image.id, 0L))
            store.hide(keys.toSet())
            assertTrue(action("play", image.id, 0L))
            store.remove(keys.first())
            assertFalse(action("play", image.id, 0L))
            assertTrue(action("play", image.id, 750L))
            assertEquals(Triple(10000L, false, listOf("image", "ordinary")), calls.last())
            store.reserveRemoval(setOf(keys.last())).use {
                assertFalse(action("play", image.id, 750L))
                assertTrue(action("play", ordinary.id, -1L))
                assertEquals(Triple(0L, true, listOf("ordinary")), calls.last())
            }
            assertTrue(action("play", image.id, 750L))
            assertEquals(listOf("image","ordinary"), calls.last().third)
            assertEquals(4, calls.size)
        } finally { link.close() }
    }
}
