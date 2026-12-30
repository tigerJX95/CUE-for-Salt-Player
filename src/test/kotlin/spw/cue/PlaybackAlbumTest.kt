package spw.cue

import java.awt.image.BufferedImage
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class PlaybackAlbumTest {
    private fun album(path: String, title: String? = "Collection", credit: String? = "Artist", cue: String? = null) =
        PlaybackAlbum(Path.of(path), cue?.let { Path.of(it) }, title, credit)
    private fun pixels(color: Int) = PlaybackCoverPixels.prepare(
        BufferedImage(3, 3, BufferedImage.TYPE_INT_ARGB).apply { setRGB(1, 1, color) }
    )

    @Test fun rapidRandomSwitchesKeepTheFirstPictureAndFollowTheActualFile() {
        val a = album("music/release/CD1/song.wav", "Collection CD1")
        val b = album("music/release/Disc 2/song.wav", "Collection [Disc 2]")
        val first = pixels(0xffff1111.toInt())
        var art = PlaybackArtwork(a, first)
        repeat(100) { n ->
            val next = if (n % 3 == 1) a else b
            val result = checkNotNull(art.continueOn(next, false))
            assertSame(first, result.pixels)
            assertSame(next, result.album)
            assertTrue(art.linksTo(result))
            art = result
        }
        assertNull(art.continueOn(a, true))
    }

    @Test fun aDifferentAlbumMustReplaceEvenAnIdenticalImage() {
        val a = PlaybackArtwork(album("music/a.wav"), pixels(1))
        for (next in listOf(album("music/b.wav", "Other"), album("music/b.wav", credit = "Other"))) {
            assertNull(a.continueOn(next, false))
            assertFalse(a.linksTo(PlaybackArtwork(next, pixels(1))))
        }
    }

    @Test fun noGuessFromFolderOrUnknownLabels() {
        val a = PlaybackArtwork(album("music/inbox/CD1/a.wav", null, null), pixels(1))
        val b = album("music/inbox/CD2/b.wav", "未知专辑", "未知艺术家")
        assertTrue(a.album.mayContinue(b))
        assertNull(a.continueOn(b, false))
        assertFalse(a.linksTo(PlaybackArtwork(b, pixels(2))))
        assertTrue(a.linksTo(PlaybackArtwork(b, pixels(1))))
        assertFalse(a.linksTo(PlaybackArtwork(album("elsewhere/a.wav", null, null), pixels(1))))
    }

    @Test fun sharedCueAndRealAlbumCreditWorkAcrossSeparateDiscDirectories() {
        val a = album("box/side one/a.wav", null, null, "box/all.cue")
        val b = album("box/side two/b.wav", null, null, "box/all.cue")
        assertTrue(a.matches(b))
        assertTrue(album("box/side one/a.wav").matches(album("box/side two/b.wav")))
        assertFalse(album("one/a.wav", credit = null).matches(album("two/b.wav", credit = null)))
        assertFalse(album("one/a.wav", "Concert 1").matches(album("two/b.wav", "Concert 2")))
    }

    @Test fun delayedDecoderClearCannotRestoreAnotherItem() {
        val transition = PlaybackCoverTransition<PlaybackArtwork>()
        val one = Any()
        val two = Any()
        val original = PlaybackArtwork(album("album/1.wav"), pixels(1))
        val next = checkNotNull(original.continueOn(album("album/2.wav"), false))
        val events = mutableListOf<PlaybackArtwork?>()
        assertTrue(transition.complete(one, one, original, false, publish = events::add))
        assertFalse(transition.complete(one, two, original, false, publish = events::add))
        assertTrue(transition.complete(two, two, next, false, publish = events::add))
        assertFalse(transition.restoreAfterNativeClear(one, events::add))
        assertTrue(transition.restoreAfterNativeClear(two, events::add))
        assertEquals(listOf(original, next, next), events)
        transition.reset()
        assertFalse(transition.restoreAfterNativeClear(two, events::add))
    }
}
