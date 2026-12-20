package spw.cue

import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import javax.imageio.ImageIO
import javax.imageio.stream.ImageInputStream

internal object FolderCover {
    private const val MAX_COVER_BYTES = 32 * 1024 * 1024
    private val names = listOf("cover.png", "cover.jpg", "cover.jpeg", "folder.png", "folder.jpg", "folder.jpeg")

    val shared = DecodedCache()

    // Bound directory hints separately from pixel data. Retain only complete, stable scans.
    internal class DirectoryHints(private val now: () -> Long = System::nanoTime) {
        private data class Stamp(val modified: FileTime, val key: Any?)
        private class Hint(val stamp: Stamp, val created: Long, val files: List<Path>)
        private val hints = LinkedHashMap<Path, Hint>(16, 0.75f, true)
        private var generation = 0L

        private fun stamp(path: Path): Stamp? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java).takeIf { it.isDirectory }
                ?.let { Stamp(it.lastModifiedTime(), it.fileKey()) }
        } catch (_: IOException) { null } catch (_: SecurityException) { null }

        fun invalidate(directory: Path? = null, album: Path? = null) = synchronized(hints) {
            generation++
            if (directory == null) hints.clear() else {
                hints.remove(directory)
                if (album != null) hints.remove(album)
            }
        }

        fun lookup(directory: Path): List<Path>? {
            val hint = synchronized(hints) { hints[directory] } ?: return null
            if (now() - hint.created < 750_000_000L && hint.stamp == stamp(directory)) return hint.files
            synchronized(hints) { hints.remove(directory, hint) }
            return null
        }

        fun scan(directory: Path, list: () -> List<Path>): List<Path> {
            val version = synchronized(hints) { generation }
            val time = now()
            val before = stamp(directory)
            val files = list()
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (before != null && files.size <= 32 && before == stamp(directory)) synchronized(hints) {
                if (version == generation) {
                    hints[directory] = Hint(before, time, files)
                    if (hints.size > 512) hints.remove(hints.keys.first())
                }
            }
            return files
        }
    }

    // Only external files have a reliable stamp. Never retain a native bitmap or a library response.
    class DecodedCache(private val decodeFile: (Path, Int) -> BufferedImage? = ::readFile) {
        private data class Stamp(val size: Long, val modified: FileTime, val created: FileTime, val fileKey: Any?)
        private class Entry(val image: BufferedImage) {
            val playbackPixels by lazy { PlaybackCoverPixels.prepare(image) }
            val thumbnail by lazy { fit(192) }

            fun fit(limit: Int): BufferedImage {
                val size = maxOf(image.width, image.height)
                if (size <= limit) return image
                return image.resizeCover(maxOf(1, image.width * limit / size), maxOf(1, image.height * limit / size))
            }
        }
        private class Slot(val stamp: Stamp) {
            val result = CompletableFuture<Entry?>()
        }
        val directories = DirectoryHints()
        private val images = LinkedHashMap<Pair<Path, Int>, Slot>(8, 0.75f, true)

        fun pixels(image: BufferedImage): PlaybackCoverPixels {
            val entry = synchronized(images) {
                images.values.firstNotNullOfOrNull { slot -> slot.result.getNow(null)?.takeIf { it.image === image } }
            }
            return entry?.playbackPixels ?: PlaybackCoverPixels.prepare(image)
        }

        fun clear() {
            directories.invalidate()
            synchronized(images) { images.clear() }
        }

        fun invalidateSong(audio: Path) {
            val directory = audio.parent ?: return
            val album = discAlbumDirectory(directory)
            directories.invalidate(directory, album)
            synchronized(images) {
                images.keys.removeAll { (path, _) -> path.parent == directory || path.parent == album }
            }
        }

        fun read(path: Path, maxSize: Int, attrs: BasicFileAttributes): BufferedImage? {
            val key = path to maxOf(512, maxSize)
            val stamp = Stamp(attrs.size(), attrs.lastModifiedTime(), attrs.creationTime(), attrs.fileKey())
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                var owner = false
                val slot = synchronized(images) {
                    images[key]?.takeIf { it.stamp == stamp } ?: Slot(stamp).also {
                        images[key] = it
                        owner = true
                    }
                }
                // One IO worker decodes. A cancelled waiter never cancels another page's read.
                if (owner) {
                    val entry = try {
                        val image = decodeFile(path, key.second)
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        image?.let(::Entry)
                    } catch (failure: Throwable) {
                        synchronized(images) { images.remove(key, slot) }
                        if (failure is InterruptedException) slot.result.cancel(false)
                        else slot.result.completeExceptionally(failure)
                        throw failure
                    }
                    synchronized(images) {
                        if (entry == null) images.remove(key, slot)
                        slot.result.complete(entry)
                        // Refresh can detach the slot during decoding. Never reinsert it.
                        if (images.values.count { it.result.isDone } > 8)
                            images.remove(images.entries.first { it.value.result.isDone }.key)
                    }
                }
                val entry = try {
                    slot.result.get() ?: return null
                } catch (_: CancellationException) {
                    continue // The owner was interrupted. A remaining reader can take over.
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
                return if (maxSize == 192) entry.thumbnail else entry.fit(maxSize)
            }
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
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val hints = (cache ?: shared).directories
        hints.lookup(directory)?.let { paths ->
            return paths.firstNotNullOfOrNull { loadCandidate(it, maxSize, cache) }
        }
        // Keep the direct path for common names. A fallback scan also records exact names
        // that failed to decode, so repairs are retried without waiting for the hint to expire.
        for (name in names) loadCandidate(directory.resolve(name), maxSize, cache)?.let { return it }
        val variants = try {
            hints.scan(directory) {
                Files.newDirectoryStream(directory).use { entries ->
                    entries.asSequence().filter { path ->
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        path.fileName.toString().lowercase() in names
                    }.sortedWith(compareBy({ it.fileName.toString() !in names },
                        { names.indexOf(it.fileName.toString().lowercase()) }, { it.fileName.toString() })).toList()
                }
            }
        } catch (_: IOException) {
            return null
        } catch (_: DirectoryIteratorException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return variants.firstNotNullOfOrNull {
            if (it.fileName.toString() in names) null else loadCandidate(it, maxSize, cache)
        }
    }

    private fun loadCandidate(path: Path, maxSize: Int, cache: DecodedCache?): BufferedImage? = try {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.size() !in 1..MAX_COVER_BYTES.toLong()) null
        else (cache ?: shared).read(path, maxSize, attrs)
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun readFile(path: Path, maxSize: Int): BufferedImage? =
        CoverInput(path).use { decode(it, maxSize) }

    fun decodeEmbedded(bytes: ByteArray, maxSize: Int): BufferedImage? {
        if (bytes.size !in 1..MAX_COVER_BYTES) return null
        return CoverInput(bytes).use { decode(it, maxSize, bytes) }
    }

    private fun decode(input: ImageInputStream, maxSize: Int, embedded: ByteArray? = null): BufferedImage? {
        try {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val image = readImage(input, maxSize, embedded)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            return image
        } catch (failure: IOException) {
            // ImageIO can wrap interrupted reads in IIOException. Let another page retry
            // instead of treating the cancellation as a broken or missing cover.
            if (Thread.currentThread().isInterrupted) throw InterruptedException().apply { initCause(failure) }
            throw failure
        }
    }

    private fun readImage(input: ImageInputStream, maxSize: Int, embedded: ByteArray?): BufferedImage? {
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        return try {
            if (embedded == null && reader.formatName.lowercase() !in setOf("png", "jpeg")) return null
            reader.setInput(input, embedded != null, true)
            val size = maxOf(reader.getWidth(0), reader.getHeight(0))
            if (size !in 1..8_192) return null
            val sample = (size + maxSize - 1) / maxSize
            if (size > 1024 && sample >= 2 && reader.formatName.equals("jpeg", true)) {
                ScaledJpeg.read(input, reader.getWidth(0), reader.getHeight(0), sample, embedded)?.let { return it }
            }
            reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) })
        } finally {
            reader.dispose()
        }
    }
}
