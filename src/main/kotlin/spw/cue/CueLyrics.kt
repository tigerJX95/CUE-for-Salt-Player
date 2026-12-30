package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale

internal object CueLyrics {
    private const val MAX_LRC_BYTES = 256 * 1024
    private const val MAX_TIMELINE_CHARS = 2 * 1024 * 1024
    private const val MAX_TIME_MS = 59_999_999L
    private const val TIME = """([0-9]{1,3}):([0-9]{1,2})(?:[.:]([0-9]{1,6}))?"""
    private val lineTime = Regex("""\[$TIME]""")
    private val wordTime = Regex("""([<\[])$TIME([>\]])""")
    private val offsetTag = Regex("""\[offset:\s*([+-]?[0-9]+)\s*]""", RegexOption.IGNORE_CASE)
    private val namedFile = Regex("""(?U)(?:(.+?)\s+[-–—]\s+)?([0-9]{1,3})(?:[.．、]\s*|\s+[-–—]\s+)(.+)""")
    private val spaces = Regex("""(?U)\s+""")
    private data class Line(val position: Long, val text: String)
    private data class TrackName(val number: Int, val title: String)
    private data class LyricFile(val path: Path, val number: Int, val title: String? = null, val artist: String? = null)

    fun load(media: MediaItem, selected: CueTrack? = null): String? {
        val audio = LibraryProbe.pathOf(media) ?: return null
        return try {
            load(audio, media.duration.takeIf { it > 0 }, selected)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        } catch (_: IllegalStateException) {
            // Ambiguous CUE or directory outside the existing discovery limits.
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun affects(track: CueTrack, path: Path): Boolean {
        val name = path.fileName.toString()
        if (path.parent != track.audio.parent || !name.endsWith(".lrc", ignoreCase = true)) return false
        val stem = track.audio.resolveSibling(track.audio.fileName.toString().substringBeforeLast('.'))
        val file = parseFileName(path, name.dropLast(4), stem) ?: return false
        return file.number == track.number && (file.title == null || file.title == normalize(track.title))
    }

    private fun load(audio: Path, duration: Long?, selected: CueTrack?): String? {
        if (Thread.currentThread().isInterrupted || !Files.isRegularFile(audio)) return null
        val audioStem = audio.resolveSibling(audio.fileName.toString().substringBeforeLast('.'))
        val files = mutableMapOf<Int, MutableList<LyricFile>>()
        val cue = CueDiscovery.findForLyrics(audio) { path ->
            val base = path.fileName.toString().dropLast(4)
            val file = parseFileName(path, base, audioStem) ?: return@findForLyrics false
            if (selected != null && file.number != selected.number) return@findForLyrics false
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@findForLyrics false
            files.getOrPut(file.number, ::mutableListOf).add(file)
        } ?: return null
        val tracks = cue.sheet.tracks.filter { it.audio.parent == audio.parent }
        val tracksByName by lazy(LazyThreadSafetyMode.NONE) {
            tracks.groupBy { TrackName(it.number, normalize(it.title)) }
        }
        val lines = mutableListOf<Line>()
        var timelineSize = 0
        for (track in tracks) {
            if (Thread.currentThread().isInterrupted) return null
            if (track.audio != audio || (selected != null && !track.matchesPlaybackTrack(selected))) continue
            val candidates = files[track.number] ?: continue
            val file = if (candidates.size == 1 && candidates[0].title == null) {
                candidates[0].path
            } else {
                val name = TrackName(track.number, normalize(track.title))
                matchLyrics(track, name.title, tracksByName.getValue(name), candidates) ?: continue
            }
            val window = CuePlaybackWindow.from(track, (duration ?: MAX_TIME_MS).coerceAtMost(MAX_TIME_MS))
                ?: continue
            val text = read(file) ?: continue
            val offset = if (!text.contains("[offset:", ignoreCase = true)) 0 else text.lineSequence().firstNotNullOfOrNull {
                offsetTag.matchEntire(it.trim())?.groupValues?.get(1)?.toIntOrNull()
            } ?: 0
            val before = lines.size
            // Reuse one buffer for the occasional line with several time tags.
            val positions = ArrayList<Long>(2)
            for (raw in text.lineSequence()) {
                if (Thread.currentThread().isInterrupted) return null
                val row = raw.trimStart()
                if (!row.startsWith('[')) continue
                var stamp = lineTime.matchAt(row, 0) ?: continue
                var cursor: Int
                positions.clear()
                while (true) {
                    time(stamp.groupValues, 1)?.let { positions.add(it - offset) }
                    cursor = stamp.range.last + 1
                    if (row.getOrNull(cursor) != '[') break
                    stamp = lineTime.matchAt(row, cursor) ?: break
                }
                val body = row.substring(cursor).trim()
                val hasWordTags = '<' in body || '[' in body
                for (local in positions) {
                    if (local !in 0 until window.durationMs) continue
                    timelineSize += body.length + 20
                    if (timelineSize > MAX_TIMELINE_CHARS) return null
                    val position = window.startMs + local
                    val adjusted = if (!hasWordTags) body else wordTime.replace(body) { token ->
                        val groups = token.groupValues
                        val open = groups[1]
                        val close = groups[5]
                        val word = time(groups, 2)
                        if (word == null || (open == "<") != (close == ">")) token.value
                        else open + format((window.startMs + word - offset).coerceIn(position, window.endMs)) + close
                    }
                    lines.add(Line(position, adjusted))
                }
            }
            if (lines.size > before && (track.endMs != null || duration != null)) {
                lines.add(Line(window.endMs, ""))
            }
        }
        if (lines.none { it.text.isNotBlank() }) return null
        // Stable sorting preserves primary and translation lines with the same timestamp.
        lines.sortBy { it.position }
        return buildString(timelineSize) {
            for (line in lines) {
                if (isNotEmpty()) append('\n')
                append('[')
                appendTime(line.position)
                append(']').append(line.text)
            }
        }
    }

    private fun matchLyrics(
        track: CueTrack,
        title: String,
        sameNameTracks: List<CueTrack>,
        candidates: List<LyricFile>
    ): Path? {
        val exact = candidates.filter { it.title == null }
        if (exact.isNotEmpty()) return exact.singleOrNull()?.path
        val named = candidates.filter { it.title == title }
        if (sameNameTracks.size == 1 && named.size == 1) return named.single().path
        val artist = track.performer.artistName()?.let(::normalize) ?: return null
        if (sameNameTracks.count { it.performer.artistName()?.let(::normalize) == artist } != 1) return null
        return named.singleOrNull { it.artist == artist }?.path
    }

    private fun parseFileName(path: Path, base: String, audioStem: Path): LyricFile? {
        val split = base.lastIndexOf('.')
        if (split > 0 && path.parent.resolve(base.substring(0, split)) == audioStem) {
            val suffix = base.substring(split + 1)
            val number = suffix.toIntOrNull()
            if (number != null && number in 1..254 && suffix == number.toString().padStart(2, '0')) {
                return LyricFile(path, number)
            }
        }
        val match = namedFile.matchEntire(base.trim()) ?: return null
        val (artist, digits, title) = match.destructured
        val number = digits.toInt().takeIf { it in 1..254 } ?: return null
        return LyricFile(path, number, normalize(title), artist.takeIf { it.isNotBlank() }?.let(::normalize))
    }

    private fun normalize(name: String): String =
        spaces.replace(Normalizer.normalize(name, Normalizer.Form.NFC).replace('’', '\''), " ").trim().lowercase(Locale.ROOT)

    private fun read(path: Path): String? {
        val bytes = try {
            Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_LRC_BYTES + 1) }
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (bytes.size > MAX_LRC_BYTES) return null
        return CueParser.decodeLocalText(bytes)?.second?.takeUnless { '\u0000' in it }
    }

    private fun time(groups: List<String>, from: Int): Long? {
        val minutes = groups[from].toLong()
        val seconds = groups[from + 1].toLong().takeIf { it < 60 } ?: return null
        val millis = groups[from + 2].take(3).padEnd(3, '0').toLong()
        return minutes * 60_000 + seconds * 1_000 + millis
    }

    private fun format(time: Long) = buildString(10) { appendTime(time) }

    private fun StringBuilder.appendTime(time: Long) {
        val minutes = time / 60_000
        val seconds = time / 1_000 % 60
        val millis = time % 1_000
        if (minutes < 10) append('0')
        append(minutes).append(':')
        if (seconds < 10) append('0')
        append(seconds).append('.')
        if (millis < 100) append('0')
        if (millis < 10) append('0')
        append(millis)
    }
}
