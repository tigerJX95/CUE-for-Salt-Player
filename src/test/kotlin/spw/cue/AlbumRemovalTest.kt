package spw.cue

import java.awt.EventQueue
import java.nio.file.Path
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AlbumRemovalTest {
    @get:Rule val temp = TemporaryFolder()
    private val cue = AlbumCue((1..2).map { n ->
        CueTrack(n, "Song", null, Path.of("disc.wav"), (n - 1) * 750L, null, null, null)
    }, 20000L)
    private val keys = cue.tracks.map(SongVisibility::key)
    private val tracks = listOf("CD1", "ordinary", "CD2").map { AlbumHookTarget.Track(it, Any()) }
    private fun bind() = SongVisibility(temp.root.toPath().resolve("hidden.txt")).also { CueRemoval.bind(it) }
    private fun flush() = EventQueue.invokeAndWait {}

    @After fun reset() { CueRemoval.bind(null); flush() }

    @Test fun lastRemovalDoesNotRevealOriginalOnRefreshOrRestart() {
        val store = bind()
        assertFalse(hideAlbumSource(null, true))
        assertFalse(hideAlbumSource(AlbumCue(emptyList(), 1), true))
        store.hide(keys.toSet())
        flush()
        assertFalse(hideAlbumSource(cue, false))
        assertTrue(hideAlbumSource(cue, true))
        store.remove(keys.first())
        flush()
        assertFalse(hideAlbumSource(cue, false))
        store.remove(keys.last())
        flush()
        for (hide in listOf(false, true)) assertTrue(hideAlbumSource(cue, hide))
        val reopened = bind()
        reopened.refresh()
        flush()
        assertTrue(hideAlbumSource(cue, false))
        reopened.restoreRemoved(keys.toSet())
        flush()
        assertFalse(hideAlbumSource(cue, false))
        assertTrue(hideAlbumSource(cue, true))
        assertEquals(keys.toSet(), reopened.recovery.value.hiddenInSongs)
    }

    @Test fun recoveryActionsSurviveRemovalAndFollowRestoration() {
        val store = bind()
        val page = AlbumPageCues(listOf(AlbumCueSource("disc", cue.tracks.first().audio, cue)), false)
        assertTrue(page.showActions)
        assertFalse(page.recoverable)
        store.remove(keys.toSet())
        flush()
        assertTrue(CueRemoval.visibleAlbum(cue).tracks.isEmpty())
        assertTrue(page.showActions && page.recoverable)
        assertFalse(AlbumPageCues(emptyList(), false).showActions)
        store.restoreRemoved(keys.toSet())
        flush()
        assertTrue(page.showActions && !page.recoverable)
    }

    @Test fun mixedAlbumQueueDropsOnlyTheExhaustedPhysicalFile() {
        val store = bind()
        val other = cue.copy(tracks = cue.tracks.map { it.copy(audio = Path.of("other.wav")) })
        val matches = mapOf("CD1" to cue, "CD2" to other)
        assertSame(tracks, albumPlaybackSources(tracks, matches))
        store.remove(keys.toSet())
        flush()
        assertEquals(tracks.drop(1), albumPlaybackSources(tracks, matches))
        assertFalse(hideAlbumSource(other, false))
        store.restoreRemoved(setOf(keys.last()))
        flush()
        assertSame(tracks, albumPlaybackSources(tracks, matches))
    }
}
