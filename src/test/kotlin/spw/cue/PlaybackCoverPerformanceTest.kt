package spw.cue

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackCoverPerformanceTest {
    @get:Rule val temp = TemporaryFolder()

    private fun audio(): Path {
        val dir = temp.newFolder().toPath()
        Files.writeString(dir.resolve("album.cue"), "FILE album.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\n")
        return Files.createFile(dir.resolve("album.wav"))
    }

    @Test fun titleAndArtworkShareOneDiscoveryPerItemIncludingMisses() = runBlocking {
        val audio = audio()
        val calls = AtomicInteger()
        val caller = Thread.currentThread()
        val lookup = PlaybackCueLookup {
            assertNotSame(caller, Thread.currentThread())
            calls.incrementAndGet()
            CueDiscovery.find(it)
        }
        val item = Any()
        val found = List(2) { async { lookup.find(item, audio) } }.awaitAll()
        assertNotNull(found.first())
        assertSame(found.first(), found.last())
        assertEquals(1, calls.get())
        val plain = audio.resolveSibling("other.wav")
        val other = Any()
        assertFalse(lookup.ordinary(other, plain))
        assertTrue(List(2) { async { lookup.find(other, plain) } }.awaitAll().all { it == null })
        assertTrue(lookup.ordinary(other, plain))
        assertFalse(lookup.ordinary(item, plain))
        assertEquals(2, calls.get())
        assertNotNull(lookup.find(item, audio))
        assertEquals(3, calls.get())
    }

    @Test fun manualRediscoveryInvalidatesPositiveAndNegativeResults() = runBlocking {
        val path = audio()
        val sheet = path.resolveSibling("album.cue")
        val lookup = PlaybackCueLookup()
        val item = Any()
        assertNotNull(lookup.find(item, path))
        val text = Files.readString(sheet)
        Files.delete(sheet)
        lookup.invalidate()
        assertNull(lookup.find(item, path))
        assertTrue(lookup.ordinary(item, path))
        Files.writeString(sheet, text)
        lookup.invalidate()
        assertFalse(lookup.ordinary(item, path))
        assertNotNull(lookup.find(item, path))
    }

    @Test fun preparedPixelsMatchComposeIncludingTransparentAndPremultipliedSources() {
        for (type in listOf(BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_3BYTE_BGR, BufferedImage.TYPE_4BYTE_ABGR,
            BufferedImage.TYPE_INT_ARGB_PRE, BufferedImage.TYPE_BYTE_GRAY, BufferedImage.TYPE_BYTE_INDEXED)) {
            val input = BufferedImage(22, 15, type).getSubimage(2, 3, 17, 9)
            for (y in 0 until input.height) for (x in 0 until input.width) {
                input.setRGB(x, y, ((x * 15) shl 24) or (y shl 20) or (x shl 12) or 0x37)
            }
            val prepared = PlaybackCoverPixels.prepare(input)
            val original = input.toComposeImageBitmap().asSkiaBitmap()
            try {
                repeat(2) {
                    val copy = prepared.newBitmap()
                    try {
                        assertEquals(original.imageInfo, copy.imageInfo)
                        assertArrayEquals(original.readPixels(), copy.readPixels())
                    } finally { copy.close() }
                }
            } finally { original.close() }
        }
    }

    @Test fun alternatingPlaybackReusesConversionAndNeverSharesHostOwnership() {
        val path = audio()
        val cache = FolderCover.DecodedCache()
        val file = path.resolveSibling("cover.png").toFile()
        val source = BufferedImage(48, 48, BufferedImage.TYPE_INT_RGB)
        assertTrue(ImageIO.write(source, "png", file))
        fun prepare() = cache.pixels(checkNotNull(readPlaybackCover(path, cache)))
        val first = prepare()
        val transition = PlaybackCoverTransition<PlaybackCoverPixels>()
        repeat(50) {
            val cue = Any()
            val plain = Any()
            var publications = 0
            fun publish(pixels: PlaybackCoverPixels?) {
                assertSame(first, pixels)
                checkNotNull(pixels).newBitmap().close()
                publications++
            }
            if (it % 2 == 0) {
                assertTrue(transition.interceptMissing(cue, true, ::publish))
                transition.complete(cue, cue, prepare(), false, publish = ::publish)
            } else {
                transition.complete(cue, cue, prepare(), true, publish = ::publish)
                assertTrue(transition.interceptMissing(cue, true, ::publish))
            }
            transition.nativePublished()
            transition.complete(plain, plain, null, true, publish = ::publish)
            assertFalse(transition.complete(cue, plain, first, false, publish = ::publish))
            assertEquals(1, publications)
        }
        cache.invalidateSong(path)
        val refreshed = prepare()
        assertNotSame(first, refreshed)
        Files.delete(file.toPath())
        assertNull(readPlaybackCover(path, cache))
    }
}
