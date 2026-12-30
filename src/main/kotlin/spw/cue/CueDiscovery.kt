package spw.cue

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal data class LocatedCue(val path: Path, val sheet: CueSheet)

internal enum class CueDiscoveryIssue(val label: String) {
    NoCue("没有找到外置或可用的内嵌 CUE"),
    UnreadableCue("候选 CUE 无法读取或解析"),
    NoMatchingTracks("候选 CUE 没有引用此音频的有效分轨，请检查 FILE 行"),
    UnreadableEmbeddedCue("FLAC 内嵌 CUE 无法解析"),
    UnavailableDirectory("无法扫描音频目录或专辑父目录，可能超出扫描上限"),
    AmbiguousCue("有多份 CUE 同时指向此音频，请手动打开要查看的 CUE")
}

private val discDirectory = Regex("(?:cd|disc|disk|光盘|碟片)[\\s._-]*[0-9]{1,3}", RegexOption.IGNORE_CASE)

internal fun discAlbumDirectory(directory: Path): Path? = directory.parent?.takeIf {
    it.parent != null && discDirectory.matches(directory.fileName?.toString().orEmpty())
}

internal object CueDiscovery {
    private const val MAX_DIRECTORY_ENTRIES = 4096
    private const val MAX_CUE_FILES = 16

    internal class ParsedCueCache {
        private data class Stamp(val size: Long, val modified: FileTime, val fileKey: Any?)
        private data class Entry(val stamp: Stamp, val cue: LocatedCue)

        private val entries = mutableMapOf<Path, Entry>()
        private var trackCount = 0

        fun load(path: Path, flac: EmbeddedFlacCue.Scanner? = null): LocatedCue? {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val cached = entries[path]
            if (cached == null && (entries.size >= MAX_CACHED_FILES || trackCount >= MAX_CACHED_TRACKS)) {
                return if (flac != null) flac.find(path) else read(path)
            }
            // Audio may be a link. Stamp its target, while preserving NOFOLLOW_LINKS for sidecars.
            val attrs = try {
                if (flac != null) Files.readAttributes(path, BasicFileAttributes::class.java)
                else Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            if (attrs?.isRegularFile != true) {
                remove(path)
                return null
            }
            val stamp = Stamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
            if (cached?.stamp == stamp) return cached.cue
            remove(path)
            val cue = (if (flac != null) flac.readRegularFile(path) else read(path)) ?: return null
            val tracks = cue.sheet.tracks.size
            // Keep cached entries at capacity so repeated full-library scans can still reuse them.
            if (tracks <= MAX_CACHED_TRACKS - trackCount) {
                entries[path] = Entry(stamp, cue)
                trackCount += tracks
            }
            return cue
        }

        fun invalidateFolders(folders: Set<Path>) {
            if (folders.isEmpty()) return
            val affected = folders + folders.mapNotNull(::discAlbumDirectory)
            entries.keys.filter { it.parent in affected }.forEach(::remove)
        }

        fun retainScanned(paths: Set<Path>) = entries.keys.filter { it !in paths }.forEach(::remove)

        private fun remove(path: Path) {
            val entry = entries.remove(path) ?: return
            trackCount -= entry.cue.sheet.tracks.size
        }

        private companion object {
            const val MAX_CACHED_FILES = 4_096
            const val MAX_CACHED_TRACKS = 65_536
        }
    }

    fun find(audio: Path): LocatedCue? {
        val folder = audio.parent ?: return null
        return resolve(audio, folder, candidates(folder))
    }

    // Collect local lyrics while enumerating CUE candidates. Never collect lyrics from a shared parent.
    fun findForLyrics(audio: Path, acceptLyric: (Path) -> Boolean): LocatedCue? {
        val folder = audio.parent ?: return null
        var hasLyrics = false
        val local = candidates(folder) { path ->
            if (acceptLyric(path)) hasLyrics = true
        }
        if (!hasLyrics) return null
        return resolve(audio, folder, local)
    }

    private fun resolve(audio: Path, folder: Path, local: List<Path>): LocatedCue? {
        findIn(local, audio)?.let { return it }
        val shared = discAlbumDirectory(folder)
        if (shared != null) findIn(candidatesOrNull(shared).orEmpty(), audio)?.let { return it }
        return EmbeddedFlacCue.find(audio)
    }

    private fun findIn(candidates: List<Path>, audio: Path): LocatedCue? {
        val sameName = candidates.filter { stem(it) == stem(audio) }
        val preferred = matches(sameName, audio)
        if (preferred.isNotEmpty()) return unique(preferred)

        return matches(candidates - sameName.toSet(), audio).takeIf { it.isNotEmpty() }?.let(::unique)
    }

    // Group direct and shared-directory matches so discs can reuse the same parsed CUE.
    fun refreshMatches(
        cached: Map<Path, LocatedCue>, sources: Set<Path>, active: () -> Boolean
    ): Map<Path, LocatedCue> = (cached - sources) + findAll(sources, active = active)

    private data class FolderScan(val sheets: List<LocatedCue>, val unmatchedIssue: CueDiscoveryIssue)

    fun findAll(
        audioFiles: Collection<Path>, cache: ParsedCueCache? = null,
        issues: MutableMap<Path, CueDiscoveryIssue>? = null,
        onCueProblem: (() -> Unit)? = null, active: () -> Boolean
    ): Map<Path, LocatedCue> = buildMap {
        val scanned = cache?.let { mutableSetOf<Path>() }
        val remaining = mutableListOf<Path>()

        fun record(audio: Path, issue: CueDiscoveryIssue) {
            if (issues != null && issue > (issues[audio] ?: CueDiscoveryIssue.NoCue)) issues[audio] = issue
        }

        fun scan(folder: Path): FolderScan {
            val paths = candidatesOrNull(folder)
                ?: return FolderScan(emptyList(), CueDiscoveryIssue.UnavailableDirectory)
            val sheets = paths.mapNotNull { path ->
                checkActive(active)
                scanned?.add(path)
                if (cache == null) read(path) else cache.load(path)
            }
            if (sheets.size < paths.size) onCueProblem?.invoke()
            val issue = when {
                sheets.isNotEmpty() -> CueDiscoveryIssue.NoMatchingTracks
                paths.isNotEmpty() -> CueDiscoveryIssue.UnreadableCue
                else -> CueDiscoveryIssue.NoCue
            }
            return FolderScan(sheets, issue)
        }

        fun resolve(scan: FolderScan, available: Set<Path>) {
            if (scan.sheets.isEmpty()) {
                remaining.addAll(available)
                if (issues != null) available.forEach { record(it, scan.unmatchedIssue) }
                return
            }
            val byAudio = mutableMapOf<Path, MutableList<LocatedCue>>()
            for (cue in scan.sheets) {
                for (audio in cue.sheet.tracks.map { it.audio }.distinct()) {
                    if (audio in available) byAudio.getOrPut(audio, ::mutableListOf).add(cue)
                }
            }
            for ((audio, matches) in byAudio) {
                val preferred = matches.filter { stem(it.path) == stem(audio) }.ifEmpty { matches }
                val cue = preferred.singleOrNull()
                if (cue == null) {
                    onCueProblem?.invoke()
                    record(audio, CueDiscoveryIssue.AmbiguousCue)
                } else put(audio, cue)
            }
            // A conflict at this level needs manual selection rather than a different source.
            val unmatched = available - byAudio.keys
            // A same-name sidecar with a broken FILE line is repairable. A
            // different, valid album sharing this directory does not qualify.
            if (onCueProblem != null && unmatched.isNotEmpty() && scan.sheets.isNotEmpty()) {
                val names = scan.sheets.mapTo(hashSetOf()) { stem(it.path) }
                if (unmatched.any { stem(it) in names }) onCueProblem()
            }
            remaining.addAll(unmatched)
            if (issues != null) unmatched.forEach { record(it, scan.unmatchedIssue) }
        }

        // A folder with bonus audio can also serve its disc subfolders. Reuse only these
        // intersections, and only for this snapshot, without changing local CUE precedence.
        val groups = audioFiles.groupBy { it.parent }
        val parentByDisc = mutableMapOf<Path, Path>()
        for (folder in groups.keys) {
            checkActive(active)
            if (folder != null) discAlbumDirectory(folder)?.let { parentByDisc[folder] = it }
        }
        val sharedRoots = parentByDisc.values.toHashSet()
        val rootScans = mutableMapOf<Path, FolderScan>()
        for ((folder, files) in groups) {
            checkActive(active)
            if (folder == null) continue
            val local = scan(folder)
            if (folder in sharedRoots) rootScans[folder] = local
            if (local.unmatchedIssue == CueDiscoveryIssue.UnavailableDirectory) {
                if (issues != null) files.forEach { record(it, local.unmatchedIssue) }
                continue
            }
            resolve(local, files.toHashSet())
        }

        val parentGroups = remaining.groupBy { parentByDisc[it.parent] }
        remaining.clear()
        for ((folder, files) in parentGroups) {
            checkActive(active)
            if (folder == null) remaining.addAll(files)
            else resolve(rootScans[folder] ?: scan(folder), files.toHashSet())
        }
        // Only a real CUESHEET tag/block is evidence of an embedded CUE. The
        // successful matches below remove this provisional issue, including fallbacks.
        val flac = if (issues == null && onCueProblem == null) EmbeddedFlacCue.Scanner() else EmbeddedFlacCue.Scanner { audio ->
            record(audio, CueDiscoveryIssue.UnreadableEmbeddedCue)
            onCueProblem?.invoke()
        }
        for (audio in remaining) {
            checkActive(active)
            if (!EmbeddedFlacCue.supports(audio)) continue
            val cue = if (cache == null) flac.find(audio) else cache.load(audio, flac)
            if (cue != null) {
                scanned?.add(audio)
                put(audio, cue)
            }
        }
        issues?.keys?.removeAll(keys)
        if (scanned != null) cache.retainScanned(scanned)
    }

    private fun checkActive(active: () -> Boolean) {
        if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun candidatesOrNull(folder: Path): List<Path>? = try {
        candidates(folder)
    } catch (_: IOException) {
        null
    } catch (_: DirectoryIteratorException) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun candidates(folder: Path, onLyric: ((Path) -> Unit)? = null): List<Path> {
        val candidates = mutableListOf<Path>()
        Files.newDirectoryStream(folder).use { entries ->
            for ((index, path) in entries.withIndex()) {
                check(index < MAX_DIRECTORY_ENTRIES) { "目录项目超过 4096 个，请手动打开 CUE" }
                val name = path.fileName.toString()
                if (onLyric != null) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (name.endsWith(".lrc", ignoreCase = true)) onLyric(path)
                }
                if (name.endsWith(".cue", ignoreCase = true) &&
                    Files.isRegularFile(path, NOFOLLOW_LINKS)
                ) {
                    candidates.add(path)
                    check(candidates.size <= MAX_CUE_FILES) { "目录内有超过 16 个 CUE，请手动打开" }
                }
            }
        }
        return candidates
    }

    private fun matches(candidates: List<Path>, audio: Path): List<LocatedCue> =
        candidates.mapNotNull { file -> read(file)?.takeIf { it.sheet.tracks.any { track -> track.audio == audio } } }

    private fun read(file: Path): LocatedCue? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        return try {
            LocatedCue(file, CueParser.read(file))
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun unique(matches: List<LocatedCue>): LocatedCue {
        check(matches.size == 1) { "有多个 CUE 指向当前音频，请手动选择" }
        return matches.single()
    }

    private fun stem(path: Path): Path =
        path.resolveSibling(path.fileName.toString().substringBeforeLast('.'))
}
