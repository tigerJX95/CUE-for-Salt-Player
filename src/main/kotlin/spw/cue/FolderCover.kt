package spw.cue

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream

internal object FolderCover {
    private const val MAX_COVER_BYTES = 32 * 1024 * 1024
    private val names = listOf("cover.png", "cover.jpg", "cover.jpeg", "folder.png", "folder.jpg", "folder.jpeg")

    // Used by the playback collector. Cache decoded files, not missing covers or library lookups.
    class DecodedCache {
        private data class Stamp(val size: Long, val modified: FileTime, val created: FileTime, val fileKey: Any?)
        private data class Entry(val stamp: Stamp, val image: BufferedImage)
        private val images = LinkedHashMap<Pair<Path, Int>, Entry>(8, 0.75f, true)

        fun invalidateSong(audio: Path) {
            val directory = audio.parent ?: return
            val shared = discAlbumDirectory(directory)
            images.keys.removeAll { (path, _) -> path.parent == directory || path.parent == shared }
        }

        fun read(path: Path, maxSize: Int, attrs: BasicFileAttributes): BufferedImage? {
            val key = path to maxSize
            val stamp = Stamp(attrs.size(), attrs.lastModifiedTime(), attrs.creationTime(), attrs.fileKey())
            images[key]?.takeIf { it.stamp == stamp }?.let { return it.image }
            images.remove(key)
            val image = readFile(path, maxSize) ?: return null
            if (images.size == 8) images.remove(images.keys.first())
            images[key] = Entry(stamp, image)
            return image
        }
    }

    fun load(audio: Path, maxSize: Int = 512): BufferedImage? {
        val directory = audio.parent ?: return null
        return loadDirectory(directory, maxSize)
    }

    fun loadSong(audio: Path, maxSize: Int = 512, cache: DecodedCache? = null, cueFile: Path? = null): BufferedImage? {
        val directory = audio.parent ?: return null
        val cueDirectory = cueFile?.parent?.takeIf { directory.startsWith(it) }
        return sequenceOf(directory, cueDirectory, discAlbumDirectory(directory))
            .filterNotNull().distinct().firstNotNullOfOrNull { loadDirectory(it, maxSize, cache) }
    }

    // A catalog thumbnail exposes only its representative audio, not the album's track list.
    // Only explicit disc folder names permit the one-level album-directory fallback.
    // Callers must first verify that the representative audio has a matching CUE.
    fun loadCatalog(audio: Path, maxSize: Int = 512): BufferedImage? {
        val directory = audio.parent ?: return null
        return discAlbumDirectory(directory)?.let { loadDirectory(it, maxSize) } ?: load(audio, maxSize)
    }

    fun loadAlbum(audioFiles: List<Path>, maxSize: Int = 512): BufferedImage? {
        val directories = audioFiles.mapNotNull { it.parent }.distinct()
        if (directories.size == 1) return loadSong(audioFiles.first { it.parent != null }, maxSize)
        val shared = directories.firstOrNull()?.parent?.takeIf { candidate ->
            directories.size > 1 && candidate.parent != null && directories.all { it.parent == candidate }
        }
        return (listOfNotNull(shared) + directories).firstNotNullOfOrNull { loadDirectory(it, maxSize) }
    }

    private fun loadDirectory(directory: Path, maxSize: Int, cache: DecodedCache? = null): BufferedImage? {
        for (name in names) loadCandidate(directory.resolve(name), maxSize, cache)?.let { return it }
        // Windows normally resolves case variants without a directory scan.
        // The second pass is for case-sensitive mounts and local filesystems.
        val variants = try {
            Files.newDirectoryStream(directory).use { entries ->
                entries.asSequence().filter { path ->
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val name = path.fileName.toString()
                    name !in names && name.lowercase() in names
                }.sortedWith(compareBy({ names.indexOf(it.fileName.toString().lowercase()) },
                    { it.fileName.toString() })).toList()
            }
        } catch (_: IOException) {
            return null
        } catch (_: DirectoryIteratorException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return variants.firstNotNullOfOrNull { loadCandidate(it, maxSize, cache) }
    }

    private fun loadCandidate(path: Path, maxSize: Int, cache: DecodedCache?): BufferedImage? = try {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.size() !in 1..MAX_COVER_BYTES.toLong()) null
        else if (cache == null) readFile(path, maxSize)
        else cache.read(path, maxSize, attrs)
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun readFile(path: Path, maxSize: Int): BufferedImage? =
        FileImageInputStream(path.toFile()).use { decode(it, maxSize, folderImage = true) }

    fun decodeEmbedded(bytes: ByteArray, maxSize: Int): BufferedImage? {
        if (bytes.size !in 1..MAX_COVER_BYTES) return null
        return MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { decode(it, maxSize, folderImage = false) }
    }

    private fun decode(input: ImageInputStream, maxSize: Int, folderImage: Boolean): BufferedImage? {
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        return try {
            if (folderImage && reader.formatName.lowercase() !in setOf("png", "jpeg")) return null
            reader.setInput(input, true, true)
            val size = maxOf(reader.getWidth(0), reader.getHeight(0))
            if (size !in 1..8_192) return null
            val sample = (size + maxSize - 1) / maxSize
            reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) })
        } finally {
            reader.dispose()
        }
    }
}
