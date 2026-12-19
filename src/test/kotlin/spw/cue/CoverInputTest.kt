package spw.cue

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import javax.imageio.ImageIO
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoverInputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fileWindowAndLibraryBytesHandleSeekResetAndEof() {
        val data = ByteArray(180_003) { (it * 23 + it / 1000).toByte() }
        val file = temp.newFile("image").apply { writeBytes(data) }
        for (stream in listOf(CoverInput(file.toPath()), CoverInput(data))) stream.use {
            assertEquals(data.size.toLong(), it.length())
            assertEquals(data[0].toInt() and 255, it.read())
            it.seek(65_530)
            it.mark()
            val sample = ByteArray(70_001)
            it.readFully(sample)
            assertArrayEquals(data.copyOfRange(65_530, 135_531), sample)
            it.reset()
            assertEquals(data[65_530].toInt() and 255, it.read())
            it.seek(data.size.toLong() - 1)
            assertEquals(data.last().toInt() and 255, it.read())
            assertEquals(-1, it.read())
            assertEquals(0, it.read(sample, 1, 0))
            it.seek(0)
            assertEquals(data[0].toInt() and 255, it.read())
        }
    }

    @Test fun interruptionStopsEvenBufferedReadsAndDoesNotBecomeMissingArt() {
        val file = temp.newFile("cover.png")
        ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB), "png", file)
        val bytes = file.readBytes()
        for (stream in listOf(CoverInput(file.toPath()), CoverInput(bytes))) stream.use {
            assertEquals(137, it.read())
            Thread.currentThread().interrupt()
            try {
                assertThrows(InterruptedIOException::class.java) { it.read() }
                assertThrows(InterruptedException::class.java) { FolderCover.decodeEmbedded(bytes, 192) }
            } finally {
                Thread.interrupted()
            }
            assertEquals(80, it.read())
        }
    }

    @Test fun transparentPngMatchesOriginalImageIoSamplingAcrossWindows() {
        val file = temp.newFile("cover.png")
        val image = BufferedImage(1301, 817, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            image.setRGB(x, y, ((x + y) shl 24) or ((x * 193 + y * 137) and 0xffffff))
        }
        assertTrue(ImageIO.write(image, "png", file))
        assertTrue(file.length() > 65536)
        val external = checkNotNull(FolderCover.load(file.toPath().resolveSibling("audio.wav")))
        val embedded = checkNotNull(FolderCover.decodeEmbedded(file.readBytes(), 512))
        val expected = IntArray(434 * 273) { image.getRGB((it % 434) * 3, (it / 434) * 3) }
        for (result in listOf(external, embedded)) {
            assertEquals(434, result.width)
            assertEquals(273, result.height)
            assertArrayEquals(expected, result.getRGB(0, 0, 434, 273, null, 0, 434))
        }
    }

    @Test fun largeEmbeddedJpegIsScaledWithoutReplacingNativeArtworkOrKeepingOldBytes() {
        val file = temp.newFile("cover.png")
        ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB), "png", file)
        val audio = file.toPath().resolveSibling("disc.flac")
        fun encoded(color: Color): ByteArray {
            val image = BufferedImage(1601, 901, BufferedImage.TYPE_INT_RGB)
            val graphics = image.createGraphics()
            try {
                graphics.color = color
                graphics.fillRect(0, 0, image.width, image.height)
            } finally { graphics.dispose() }
            return ByteArrayOutputStream().use { assertTrue(ImageIO.write(image, "jpg", it)); it.toByteArray() }
        }
        val red = encoded(Color.RED)
        val thumb = checkNotNull(readSongThumbnail(audio, null, 192) { red })
        assertFalse(thumb.fromFolder)
        assertEquals(BufferedImage.TYPE_INT_ARGB, thumb.image.type)
        assertEquals(178, thumb.image.width)
        assertEquals(101, thumb.image.height)
        assertTrue(Color(thumb.image.getRGB(0, 0)).red > 250)
        val large = checkNotNull(FolderCover.decodeEmbedded(red, 512))
        assertEquals(401, large.width)
        assertEquals(226, large.height)
        val changed = checkNotNull(readSongThumbnail(audio, null, 192) { encoded(Color.BLUE) })
        assertTrue(Color(changed.image.getRGB(0, 0)).blue > 250)
        assertTrue(checkNotNull(readSongThumbnail(audio, null, 192) { byteArrayOf(0, 1) }).fromFolder)
    }
}
