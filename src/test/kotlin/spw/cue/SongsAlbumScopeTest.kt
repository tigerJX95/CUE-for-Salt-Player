package spw.cue

import java.nio.file.Path
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SongsAlbumScopeTest {
    private fun file(id: String) = OrderedSong(AlbumHookTarget.Track(id, Any()), null)
    private fun disc(id: String) = OrderedSong(AlbumHookTarget.Track(id, Any()),
        CueTrack(1, id, null, Path.of("albumB", id), 0, null, null, null))

    private val albumA = listOf(file("albumA/01.flac"), file("albumA/02.flac"))
    private val albumB = listOf(disc("CD1.wav"), disc("CD2.wav"))
    private val library = albumA + albumB
    private val songs = CueSongOrder.Songs(library)

    @After fun reset() = CueSongOrder.clear()

    @Test fun listLoopTraversesBothAlbumsAtNaturalEndsAndManualSkips() {
        for (start in library.indices) for (natural in listOf(true, false)) {
            val previous = if (start < albumA.size) albumA else albumB
            val anchor = library[start]
            CueSongOrder.remember(previous, previous.indexOf(anchor), { true }) { _, _, _ ->
                fail("A Songs click must supersede the album callback")
            }
            val stale = checkNotNull(CueSongOrder.current("Circle", anchor.source.id, null))
            val played = mutableListOf<OrderedSong>()
            CueSongOrder.startSongs(songs, start, { true }) { row, _, replace ->
                if (played.isEmpty()) assertTrue("Even a shared source must replace the album queue", replace)
                played += row
            }
            assertFalse(CueSongOrder.advance(stale, "Circle", 1, emptySet(), { fail() }, atFileEnd = true))
            repeat(library.size * 2) { offset ->
                val row = library[(start + offset) % library.size]
                val id = row.source.id
                val audio = row.cue?.audio
                if (natural) {
                    val cursor = checkNotNull(CueSongOrder.current("Circle", id, audio))
                    assertTrue(CueSongOrder.advance(cursor, "Circle", 1, emptySet(), { fail() }, atFileEnd = true))
                } else {
                    assertTrue(CueSongOrder.step("Circle", id, audio, 1, emptySet()) { fail() })
                }
                assertSame("Loop boundary from $id, natural=$natural",
                    library[(start + offset + 1) % library.size], played.last())
            }
            assertEquals(1 + 2 * library.size, played.size)
            assertTrue(CueSongOrder.step("Circle", anchor.source.id, anchor.cue?.audio, -1, emptySet()) { fail() })
            assertSame(library[(start + library.lastIndex) % library.size], played.last())
        }
    }

    @Test fun shuffleLeavesTheOldAlbumAndCircleContinuesAtTheNewSong() {
        val played = mutableListOf<OrderedSong>()
        CueSongOrder.remember(albumB, 0, { true }) { _, _, _ -> fail("Retained album callback") }
        CueSongOrder.startSongs(songs, albumA.size, { true }) { row, _, _ -> played += row }
        // The only eligible destinations are the two files outside the old album.
        val excluded = setOf(checkNotNull(albumB.last().visibilityKey))
        val from = albumB.first()
        assertTrue(CueSongOrder.step("Random", from.source.id, from.cue?.audio, 1, excluded) { fail() })
        val next = played.last()
        assertTrue("Shuffle remained in the previous album", next in albumA)
        assertTrue(CueSongOrder.step("Circle", next.source.id, null, 1, excluded) { fail() })
        assertSame(library[library.indexOf(next) + 1], played.last())
    }
}
