package spw.cue

import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedCoverTest {
    @get:Rule val temp = TemporaryFolder()

    private fun image(w: Int = 512, h: Int = 256, color: Color = Color.RED): BufferedImage {
        val result = BufferedImage(w, h, if (color.alpha == 255) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB)
        val g = result.createGraphics()
        try {
            g.color = color
            g.fillRect(0, 0, w, h)
        } finally { g.dispose() }
        return result
    }

    @Test fun nativeJpegReductionHonorsOddDimensionsAndChannelOrder() {
        val file = temp.newFile("cover.jpg")
        assertTrue(ImageIO.write(image(1501, 901), "jpg", file))
        val input = FileImageInputStream(file)
        input.use {
            it.seek(17)
            val cover = checkNotNull(ScaledJpeg.read(it, 1501, 901, 3))
            assertEquals(17L, it.streamPosition)
            assertEquals(501, cover.width)
            assertEquals(301, cover.height)
            val pixel = Color(cover.getRGB(100, 100), true)
            assertTrue(pixel.red >= 250 && pixel.blue < 5 && pixel.alpha == 255)
        }
        val result = checkNotNull(FolderCover.load(file.toPath().resolveSibling("album.wav")))
        assertEquals(BufferedImage.TYPE_INT_ARGB, result.type)
        assertEquals(501, result.width)
        assertEquals(301, result.height)
    }

    @Test fun unavailableFastPathPreservesTheImageIoReader() {
        val file = temp.newFile("cover.jpg")
        assertTrue(ImageIO.write(image(1500, 900, Color.BLUE), "jpg", file))
        FileImageInputStream(file).use {
            it.seek(23)
            assertNull(ScaledJpeg.read(it, 1499, 900, 3))
            assertEquals(23L, it.streamPosition)
        }
        // An oversized compressed stream stays on ImageIO without allocating the entire file.
        java.io.RandomAccessFile(file, "rw").use { it.setLength(17L * 1024 * 1024) }
        val cover = checkNotNull(FolderCover.load(file.toPath().resolveSibling("album.wav")))
        assertEquals(500, cover.width)
        assertTrue(Color(cover.getRGB(200, 100)).blue >= 250)
    }

    @Test fun songsAlbumsAndPlaybackShareTheFileButKeepDifferentSizes() {
        val audio = temp.newFile("album.wav").toPath()
        val sheet = temp.newFile("album.cue")
        sheet.writeText("FILE \"album.wav\" WAVE\n TRACK 01 AUDIO\n INDEX 01 00:00:00\n TRACK 02 AUDIO\n INDEX 01 03:00:00\n")
        val file = temp.newFile("cover.png")
        assertTrue(ImageIO.write(image(color = Color(255, 0, 0, 128)), "png", file))
        fun song() = checkNotNull(readSongThumbnail(audio, sheet.toPath(), 192) { error("WAV uses the folder") }).image
        val thumb = song()
        assertSame(thumb, song())
        assertEquals(192, thumb.width)
        assertEquals(96, thumb.height)
        assertEquals(128, thumb.getRGB(4, 4) ushr 24)
        val full = checkNotNull(FolderCover.loadAlbum(listOf(audio)))
        assertEquals(512, full.width)
        assertSame(full, readPlaybackCover(audio))
        assertSame(full, FolderCover.loadCatalog(audio))
        FolderCover.shared.clear()
        assertNotSame(full, readPlaybackCover(audio))
        assertNotSame(thumb, song())
        assertTrue(ImageIO.write(image(32, 32, Color.BLUE), "png", file))
        assertEquals(Color.BLUE.rgb, song().getRGB(0, 0))
        assertEquals(32, song().width)
    }

    @Test fun concurrentDifferentSizesDecodeOnlyOnce() {
        val path = temp.newFile("cover.jpg").toPath()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        val calls = AtomicInteger()
        val started = CountDownLatch(6)
        val cache = FolderCover.DecodedCache { _, size ->
            calls.incrementAndGet()
            assertEquals(512, size)
            assertTrue(started.await(5, SECONDS))
            image()
        }
        val pool = Executors.newFixedThreadPool(6)
        try {
            val results = List(6) { i -> pool.submit<BufferedImage> {
                started.countDown()
                checkNotNull(cache.read(path, if (i % 2 == 0) 192 else 512, attrs))
            } }.map { it.get(5, SECONDS) }
            assertEquals(1, calls.get())
            results.forEachIndexed { i, value -> assertSame(results[i % 2], value) }
            assertEquals(192, results[0].width)
            assertEquals(512, results[1].width)
        } finally { pool.shutdownNow() }
    }

    @Test fun refreshDuringDecodeDoesNotRepopulateWithStaleArt() {
        val path = temp.newFile("cover.jpg").toPath()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val cache = FolderCover.DecodedCache { _, _ ->
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                assertTrue(release.await(5, SECONDS))
                image()
            } else image(color = Color.BLUE)
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val old = pool.submit<BufferedImage?> { cache.read(path, 512, attrs) }
            assertTrue(entered.await(5, SECONDS))
            cache.invalidateSong(path.resolveSibling("disc.wav"))
            val fresh = cache.read(path, 512, attrs)
            release.countDown()
            assertNotSame(old.get(5, SECONDS), fresh)
            assertSame(fresh, cache.read(path, 512, attrs))
            assertEquals(2, calls.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun interruptedOwnerDoesNotPoisonTheRemainingReader() {
        val path = temp.newFile("cover.jpg").toPath()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        val entered = CountDownLatch(1)
        val calls = AtomicInteger()
        val cache = FolderCover.DecodedCache { _, _ ->
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                CountDownLatch(1).await(10, SECONDS)
            }
            image()
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val owner = pool.submit { cache.read(path, 192, attrs) }
            assertTrue(entered.await(5, SECONDS))
            val next = pool.submit<BufferedImage?> { cache.read(path, 512, attrs) }
            assertTrue(owner.cancel(true))
            assertEquals(512, next.get(5, SECONDS)?.width)
            assertEquals(2, calls.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun failedReadsAreRetriedAndOnlyEightSuccessfulFilesStayCached() {
        val paths = List(9) { temp.newFile("art$it.jpg").toPath() }
        val calls = AtomicInteger()
        val cache = FolderCover.DecodedCache { _, _ -> if (calls.incrementAndGet() == 1) null else image() }
        fun read(i: Int) = cache.read(paths[i], 512, Files.readAttributes(paths[i], BasicFileAttributes::class.java))
        assertNull(read(0))
        val first = checkNotNull(read(0))
        for (i in 1..7) assertNotNull(read(i))
        assertSame(first, read(0))
        assertNotNull(read(8))
        assertSame(first, read(0))
        assertNotNull(read(1))
        assertEquals(11, calls.get())
    }
}
