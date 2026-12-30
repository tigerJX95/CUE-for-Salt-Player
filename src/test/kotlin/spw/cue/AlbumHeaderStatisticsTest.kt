package spw.cue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AlbumHeaderStatisticsTest {
    class Album(val count: Int)
    class Entry(val album: Album, val metadata: Long)
    class Other(val album: Album, val tag: String)

    @Test fun preservesPlainCatalogEntities() {
        val binding = CatalogEntityBinding.resolve(Album::class.java, Album::class.java)
        val raw = Album(2)
        val display = Album(26)
        assertSame(raw, binding.read(raw))
        assertSame(display, binding.replace(raw, display))
    }

    @Test fun wrappedCountKeepsCoverMetadataAndDoesNotChangeLibraryData() {
        val binding = CatalogEntityBinding.resolve(Entry::class.java, Album::class.java)
        val original = Entry(Album(2), 9_876_543_210L)
        val display = binding.replace(original, Album(26)) as Entry
        assertSame(original.album, binding.read(original))
        assertEquals(2, original.album.count)
        assertEquals(26, display.album.count)
        assertEquals(original.metadata, display.metadata)
    }

    @Test fun refusesUnknownWrapperShapes() {
        assertThrows(NoSuchMethodException::class.java) {
            CatalogEntityBinding.resolve(Other::class.java, Album::class.java)
        }
    }

    @Test fun countsDiscsAndReplacesEachWholeTrackWithItsVisibleCueTracks() {
        val groups = listOf(listOf("cd1"), listOf("cd2"))
        assertEquals(AlbumHeaderCount(2, 26), albumHeaderCount(groups, mapOf("cd1" to 13, "cd2" to 13)))
        assertEquals(AlbumHeaderCount(2, 25), albumHeaderCount(groups, mapOf("cd1" to 12, "cd2" to 13)))
    }

    @Test fun keepsNativeSongsInMixedAlbumsAndCountsFullyRemovedCueSourcesAsZero() {
        val groups = listOf(listOf("image", "single"), listOf("bonus"))
        assertEquals(AlbumHeaderCount(2, 14), albumHeaderCount(groups, mapOf("image" to 12)))
        assertEquals(AlbumHeaderCount(2, 2), albumHeaderCount(groups, mapOf("image" to 0)))
        assertEquals(AlbumHeaderCount(1, 13), albumHeaderCount(listOf(listOf("cd1")), mapOf("cd1" to 13)))
        assertNull(albumHeaderCount(groups, emptyMap()))
    }
}
