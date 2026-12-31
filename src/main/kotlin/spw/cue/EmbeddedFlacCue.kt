package spw.cue

import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal object EmbeddedFlacCue {
    private const val MAX_SAMPLES = 0xF_FFFF_FFFFL
    private val cueTag = "CUESHEET=".toByteArray(Charsets.US_ASCII)

    fun supports(audio: Path) = audio.fileName.toString().endsWith(".flac", ignoreCase = true)

    fun find(audio: Path): LocatedCue? = if (supports(audio)) Scanner().find(audio) else null

    // Owned by one sequential scan. Only the scratch bytes are reused, never a file cursor.
    class Scanner(private val onCue: ((Path) -> Unit)? = null) {
        private val window by lazy(LazyThreadSafetyMode.NONE) { ByteBuffer.allocate(1024) }
        var confirmedPlain = false
            private set

        fun find(audio: Path): LocatedCue? {
            confirmedPlain = false
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            return try {
                if (Files.isRegularFile(audio)) readRegularFile(audio) else null
            } catch (_: SecurityException) {
                null
            }
        }

        // The batch scanner has already obtained the file type together with the cache stamp.
        fun readRegularFile(audio: Path): LocatedCue? {
            confirmedPlain = false
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            return try {
                val metadata: Metadata
                val sheet = FileChannel.open(audio, READ).use { file ->
                    metadata = Metadata(file, window, onCue)
                    read(metadata, audio)
                }
                // A null result alone includes partial reads and malformed CUESHEET data.
                confirmedPlain = metadata.complete && metadata.plain && sheet == null
                sheet?.let { LocatedCue(audio, it) }
            } catch (error: IOException) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: BufferUnderflowException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    private fun read(file: Metadata, audio: Path): CueSheet? {
        if (file.int() != 0x664C6143) return null
        val streamInfoHeader = file.int()
        if ((streamInfoHeader ushr 24 and 0x7F) != 0 || (streamInfoHeader and 0xFFFFFF) != 34) return null
        val streamInfo = file.streamInfo()
        val sampleRate = streamInfo ushr 44
        val totalSamples = streamInfo and MAX_SAMPLES
        if (sampleRate == 0L) return null
        if (streamInfoHeader < 0) {
            file.complete = true
            return null
        }

        var binary: CueSheet? = null
        val fileSize = file.length
        var remainingBlocks = 4096
        do {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (remainingBlocks-- == 0) return binary
            val header = file.int()
            val size = header and 0xFFFFFF
            val end = file.position + size
            val type = header ushr 24 and 0x7F
            if (type == 5) {
                file.plain = false
                file.onCue?.invoke(audio)
            }
            if (end > fileSize) return null
            try {
                when (type) {
                    0, 127 -> file.plain = false
                    4 -> {
                        readComment(file, end, audio)?.let { return it }
                        if (file.position != end) file.plain = false
                    }
                    // Header, then at most 255 tracks with at most 255 index points each.
                    5 -> if (binary == null && size in 396..(396 + 255 * (36 + 255 * 12))) {
                        if (file.reserveCue(size)) binary = readCuesheet(file.block(size), audio, sampleRate, totalSamples)
                    }
                }
            } catch (_: IllegalArgumentException) {
                // A malformed metadata block does not prevent using the other CUE representation.
                file.plain = false
            } catch (_: BufferUnderflowException) {
                file.plain = false
            }
            file.position = end
        } while (header >= 0)
        file.complete = true
        return binary
    }

    // Only the prefix of each Vorbis comment is needed to decide whether to read its value.
    // Keep all lengths local to this block so a corrupt comment cannot consume the next block.
    private fun readComment(file: Metadata, end: Long, audio: Path): CueSheet? {
        fun length(): Int {
            require(end - file.position >= Int.SIZE_BYTES)
            return Integer.reverseBytes(file.int())
        }
        val vendorSize = length()
        require(vendorSize >= 0 && vendorSize <= end - file.position)
        file.position += vendorSize
        val comments = length()
        require(comments >= 0 && comments <= (end - file.position) / Int.SIZE_BYTES)
        repeat(minOf(comments, file.commentsLeft)) {
            file.commentsLeft--
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val size = length()
            require(size >= 0 && size <= end - file.position)
            val next = file.position + size
            val valueSize = size - cueTag.size
            if (valueSize >= 0) {
                if (file.hasCueTag()) {
                    file.plain = false
                    file.onCue?.invoke(audio)
                    if (valueSize !in 1..(1024 * 1024)) {
                        file.position = next
                        return@repeat
                    }
                    if (!file.reserveCue(valueSize)) return null
                    val value = file.bytes(valueSize)
                    try {
                        return CueParser.readEmbedded(audio, value)
                    } catch (_: IllegalArgumentException) {
                        // A later text tag or binary CUESHEET can still be usable.
                    } catch (_: CharacterCodingException) {
                    }
                }
            }
            file.position = next
        }
        return null
    }

    private data class Index(val number: Int, val sample: Long)
    private data class Track(val number: Int, val start: Long, val pregap: Long?, val audio: Boolean)

    private fun readCuesheet(block: ByteBuffer, audio: Path, rate: Long, totalSamples: Long): CueSheet? {
        // Catalog number (128 bytes), lead-in (8 bytes), flags, and reserved bytes.
        if (block.remaining() < 396) return null
        val cd = block.get(136).toInt() and 0x80 != 0
        block.position(395)
        val count = block.u8()
        require(count >= 2)
        val tracks = ArrayList<Track>(count - 1)
        repeat(count) { index ->
            require(block.remaining() >= 36)
            val offset = block.long
            val number = block.u8()
            val isAudio = block.get(block.position() + 12).toInt() and 0x80 == 0
            block.position(block.position() + 26)
            val indexCount = block.u8()
            require(indexCount <= block.remaining() / 12)
            require(offset in 0..(totalSamples.takeIf { it > 0 } ?: MAX_SAMPLES))
            if (index == count - 1) {
                require(number == (if (cd) 170 else 255) && indexCount == 0)
                require(offset > tracks.last().start)
                tracks.add(Track(number, offset, null, false))
            } else {
                require(number in 1 until (if (cd) 100 else 255) && number > (tracks.lastOrNull()?.number ?: 0))
                val indexes = List(indexCount) {
                    val relative = block.long
                    require(relative in 0..(MAX_SAMPLES - offset))
                    val point = Index(block.u8(), offset + relative)
                    block.position(block.position() + 3)
                    point
                }
                val start = requireNotNull(indexes.firstOrNull { it.number == 1 }?.sample)
                val pregap = indexes.firstOrNull { it.number == 0 }?.sample
                require(start > (tracks.lastOrNull()?.start ?: -1L) && (pregap == null || pregap <= start))
                require(totalSamples == 0L || start < totalSamples)
                tracks.add(Track(number, start, pregap, isAudio))
            }
        }
        require(!block.hasRemaining())

        fun units(samples: Long, unitsPerSecond: Long) =
            samples / rate * unitsPerSecond + samples % rate * unitsPerSecond / rate

        val segments = tracks.zipWithNext().mapNotNull { (track, next) ->
            if (!track.audio) return@mapNotNull null
            CueTrack(
                track.number, "TRACK %02d".format(track.number), null, audio,
                units(track.start, 75), units(next.start, 75), track.pregap?.let { units(it, 75) }, null,
                startMs = units(track.start, 1000), endMs = units(next.start, 1000)
            )
        }
        return segments.takeIf { it.isNotEmpty() }?.let { CueSheet("FLAC 内嵌 CUESHEET 块", null, it) }
    }

    // One small read usually covers STREAMINFO and the comment headers. A large picture
    // or unrelated tag is skipped by changing the logical offset, without reading its body.
    private class Metadata(private val file: FileChannel, private val window: ByteBuffer, val onCue: ((Path) -> Unit)?) {
        var complete = false
        var plain = true
        // Budgets belong to one file, even when the scanner is reused across the library.
        var commentsLeft = 65_536
        private var cueBytesLeft = 4 * 1024 * 1024
        fun reserveCue(size: Int): Boolean {
            if (size > cueBytesLeft) return false
            cueBytesLeft -= size
            return true
        }

        val length = file.size()
        var position = 0L
        private var start = 0L

        init {
            window.clear().limit(0)
        }

        private fun readFully(buffer: ByteBuffer) {
            while (buffer.hasRemaining()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (file.read(buffer, position + buffer.position()) <= 0) throw IOException("FLAC 元数据不完整")
            }
            buffer.flip()
        }

        // Absolute reads leave the shared window's cursor and byte order intact.
        // Only the binary sheet parser needs a separate view for relative reads.
        private fun offset(size: Int): Int {
            require(size in 0..window.capacity() && size <= length - position)
            if (position < start || position - start > window.limit() - size) {
                start = position
                window.clear().limit(minOf(window.capacity().toLong(), length - position).toInt())
                readFully(window)
            }
            val index = (position - start).toInt()
            position += size
            return index
        }

        fun int(): Int = window.getInt(offset(Int.SIZE_BYTES))

        fun streamInfo(): Long = window.getLong(offset(34) + 10)

        fun hasCueTag(): Boolean {
            val index = offset(cueTag.size)
            return cueTag.indices.all { i ->
                window.get(index + i).toInt().toChar().uppercaseChar() == cueTag[i].toInt().toChar()
            }
        }

        fun block(size: Int): ByteBuffer {
            if (size <= window.capacity()) return window.slice(offset(size), size)
            require(size <= length - position)
            val data = ByteBuffer.allocate(size).also(::readFully)
            position += size
            return data
        }

        fun bytes(size: Int): ByteArray {
            if (size > window.capacity()) return block(size).array()
            val index = offset(size)
            return ByteArray(size).also { window.get(index, it) }
        }
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
}
