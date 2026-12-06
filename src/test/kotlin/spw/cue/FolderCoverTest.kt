package spw.cue

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderCoverTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun usesOnlyTheAudioFolderAndFallsBackPastCorruptArtwork() {
        val audio = temp.newFolder("醉拳").resolve("整轨.wav").toPath()
        writeImage(temp.root.resolve("cover.png"), "png", Color.RED)
        assertNull(FolderCover.load(audio))
        val dir = audio.parent.toFile()
        dir.resolve("cover.png").writeText("broken png")
        writeImage(dir.resolve("folder.jpg"), "jpg", Color.BLUE)
        assertNotNull(FolderCover.load(audio))
        writeImage(dir.resolve("cover.jpg"), "jpg", Color.RED)
        writeImage(dir.resolve("folder.png"), "png", Color.GREEN)
        assertTrue(Color(checkNotNull(FolderCover.load(audio)).getRGB(0, 0)).red >= 253)
    }

    @Test fun prefersSharedAlbumArtworkThenUsesTheDiscFoldersInHostOrder() {
        val album = temp.newFolder("Album")
        val cd1 = album.resolve("CD1").apply { mkdir() }
        val cd2 = album.resolve("CD2").apply { mkdir() }
        val files = listOf(cd1, cd2).map { it.resolve("disc.wav").toPath() }
        val shared = album.resolve("folder.png")
        writeImage(shared, "png", Color.RED)
        writeImage(cd2.resolve("cover.png"), "png", Color.BLUE)

        assertEquals(Color.RED.rgb, FolderCover.loadAlbum(files)?.getRGB(0, 0))
        shared.delete()
        assertEquals(Color.BLUE.rgb, FolderCover.loadAlbum(files)?.getRGB(0, 0))
        writeImage(cd1.resolve("cover.png"), "png", Color.GREEN)
        assertEquals(Color.GREEN.rgb, FolderCover.loadAlbum(files)?.getRGB(0, 0))
    }

    @Test fun doesNotUseArtworkAboveUnrelatedDiscFolders() {
        val other = temp.newFolder("Other", "CD2")
        val first = temp.newFolder("Album", "CD1")
        writeImage(temp.root.resolve("cover.png"), "png", Color.RED)

        assertNull(FolderCover.loadAlbum(listOf(first, other).map { it.resolve("disc.wav").toPath() }))
    }

    @Test fun albumWithOnlyOneMatchedDiscCanUseTheSharedJpeg() {
        val album = temp.newFolder("Braveheart")
        val disc = album.resolve("Disc 1").apply { mkdir() }
        val audio = disc.resolve("整轨.wav").toPath()
        writeImage(album.resolve("cover.jpg"), "jpg", Color.GREEN)

        assertTrue(Color(checkNotNull(FolderCover.loadAlbum(listOf(audio))).getRGB(0, 0)).green >= 253)

        writeImage(disc.resolve("cover.png"), "png", Color.BLUE)
        assertEquals(Color.BLUE.rgb, FolderCover.loadAlbum(listOf(audio))?.getRGB(0, 0))
    }

    @Test fun catalogThumbnailUsesSharedCoverForExplicitDiscFolders() {
        val album = temp.newFolder("双碟专辑")
        writeImage(album.resolve("folder.png"), "png", Color.RED)
        for (name in listOf("CD1", "cd02", "Disc 2", "光盘 1")) {
            val disc = album.resolve(name).apply { mkdir() }
            writeImage(disc.resolve("cover.png"), "png", Color.BLUE)
            assertEquals(Color.RED.rgb, FolderCover.loadCatalog(disc.resolve("disc.wav").toPath())?.getRGB(0, 0))
        }
    }

    @Test fun catalogThumbnailFallsBackToDiscCoverWhenSharedCoverIsCorrupt() {
        val album = temp.newFolder("Album")
        val disc = album.resolve("CD2").apply { mkdir() }
        album.resolve("cover.png").writeText("invalid png")
        writeImage(disc.resolve("folder.png"), "png", Color.GREEN)
        assertEquals(Color.GREEN.rgb, FolderCover.loadCatalog(disc.resolve("disc.wav").toPath())?.getRGB(0, 0))
    }

    @Test fun catalogThumbnailDoesNotSearchParentOfOrdinaryAudioFolder() {
        val album = temp.newFolder("Album")
        writeImage(temp.root.resolve("cover.png"), "png", Color.RED)
        assertNull(FolderCover.loadCatalog(album.resolve("disc.wav").toPath()))
        writeImage(album.resolve("folder.png"), "png", Color.BLUE)
        assertEquals(Color.BLUE.rgb, FolderCover.loadCatalog(album.resolve("disc.wav").toPath())?.getRGB(0, 0))
    }

    @Test fun songThumbnailUsesItsFolderThenTheSharedCoverForDiscFolders() {
        val album = temp.newFolder("多碟")
        val cd1 = album.resolve("CD1").apply { mkdir() }
        val cd2 = album.resolve("CD2").apply { mkdir() }
        val unrelated = album.resolve("其他音频").apply { mkdir() }
        writeImage(album.resolve("folder.png"), "png", Color.RED)
        writeImage(cd1.resolve("cover.png"), "png", Color.BLUE)
        cd2.resolve("cover.png").writeText("broken png")

        assertEquals(Color.BLUE.rgb, FolderCover.loadSong(cd1.resolve("整轨.wav").toPath())?.getRGB(0, 0))
        assertEquals(Color.RED.rgb, FolderCover.loadSong(cd2.resolve("整轨.wav").toPath())?.getRGB(0, 0))
        assertNull(FolderCover.loadSong(unrelated.resolve("整轨.wav").toPath()))
    }

    @Test fun confirmedWaveUsesTheSameFolderJpegBeforeAnyLibraryLookup() {
        val dir = temp.newFolder("Braveheart 原声带")
        val audio = dir.resolve("Braveheart.wav").apply { createNewFile() }.toPath()
        val cue = dir.resolve("Braveheart.cue").apply {
            writeText("FILE Braveheart.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00\n")
        }.toPath()
        writeImage(dir.resolve("cover.jpg"), "jpg", Color.RED)

        val match = checkNotNull(CueDiscovery.find(audio))
        assertEquals(cue, match.path)
        val thumbnail = checkNotNull(readSongThumbnail(audio, match.path, 192) {
            throw AssertionError("Read the confirmed local WAV cover before querying the library")
        })
        assertTrue(thumbnail.fromFolder)
        assertTrue(Color(thumbnail.image.getRGB(0, 0)).red >= 253)
    }

    @Test fun acceptsCaseVariantsAndLargeJpegsWithinTheWallpaperLimit() {
        val dir = temp.newFolder("专辑扫描图")
        val audio = dir.resolve("整轨.WAV").toPath()
        val cover = dir.resolve("COVER.JPEG")
        writeImage(cover, "jpg", Color.BLUE)
        // A JPEG with trailing padding still has valid image data. Exercise the size
        // checks without generating and storing a multi-megapixel scan in the test.
        java.io.RandomAccessFile(cover, "rw").use { it.setLength(17L * 1024 * 1024) }
        assertTrue(Color(checkNotNull(FolderCover.loadSong(audio)).getRGB(0, 0)).blue >= 253)
        java.io.RandomAccessFile(cover, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        assertNull(FolderCover.loadSong(audio))
    }

    @Test fun usesTheMatchedCueDirectoryWithoutSearchingUnrelatedParents() {
        val album = temp.newFolder("Album")
        val dir = album.resolve("Audio").apply { mkdir() }
        val audio = dir.resolve("disc.wav").toPath()
        val cue = album.resolve("disc.cue").toPath()
        val unrelated = temp.newFolder("Unrelated")
        writeImage(album.resolve("cover.jpg"), "jpg", Color.GREEN)
        writeImage(unrelated.resolve("cover.jpg"), "jpg", Color.BLUE)
        assertNull(FolderCover.loadSong(audio, cueFile = unrelated.resolve("other.cue").toPath()))
        assertTrue(Color(checkNotNull(FolderCover.loadSong(audio, cueFile = cue)).getRGB(0, 0)).green >= 253)
        writeImage(dir.resolve("cover.jpg"), "jpg", Color.RED)
        assertTrue(Color(checkNotNull(FolderCover.loadSong(audio, cueFile = cue)).getRGB(0, 0)).red >= 253)
    }

    @Test fun nonWaveThumbnailStillPrefersDecodableLibraryArtwork() {
        val dir = temp.newFolder("FLAC album")
        val audio = dir.resolve("album.flac").toPath()
        val embedded = dir.resolve("embedded.png")
        writeImage(embedded, "png", Color.BLUE)
        writeImage(dir.resolve("cover.jpg"), "jpg", Color.RED)
        val thumbnail = checkNotNull(readSongThumbnail(audio, null, 192, embedded::readBytes))
        assertTrue(!thumbnail.fromFolder)
        assertEquals(Color.BLUE.rgb, thumbnail.image.getRGB(0, 0))
    }

    @Test fun downsamplesLargeCoversBeforeDisplayingThem() {
        val cover = temp.newFile("cover.png")
        ImageIO.write(BufferedImage(2048, 1024, BufferedImage.TYPE_INT_RGB), "png", cover)
        val image = checkNotNull(FolderCover.load(temp.root.resolve("audio.wav").toPath()))
        assertEquals(512, image.width)
        assertEquals(256, image.height)
    }

    @Test fun formatsTheDisplayInWholeSeconds() {
        assertEquals("00:00", formatCueTime(999))
        assertEquals("53:58", formatCueTime(3_238_160))
        assertEquals("01:00:00", formatCueTime(3_600_000))
    }

    private fun writeImage(file: File, format: String, color: Color) {
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = color
            graphics.fillRect(0, 0, image.width, image.height)
        } finally {
            graphics.dispose()
        }
        ImageIO.write(image, format, file)
    }
}
