package spw.cue

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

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

    // Only lexical facts belong here. Even a queue with identical paths must see
    // newly created, deleted or conflicting sidecars on the next scan.
    internal class AudioFolder(val parent: Path?, val retained: Boolean) {
        val files = ArrayList<Path>()
        private var flacs: List<Path>? = null

        fun flacFiles(active: () -> Boolean): List<Path> {
            flacs?.let { return it }
            val result = files.filterIndexed { index, audio ->
                if (index % 256 == 0) checkActive(active)
                EmbeddedFlacCue.supports(audio)
            }
            flacs = result
            return result
        }
    }

    internal class AudioLayout(
        audio: Collection<Path>, val reusable: Boolean, active: () -> Boolean,
        base: AudioLayout? = null
    ) {
        // Discovery is keyed by unique paths. Playback order and duplicate slots
        // always come from the live HostCueQueue snapshot in prepareNativeQueue.
        private val indexByPath = if (reusable) java.util.HashMap.newHashMap<Path, Int>(audio.size) else null
        val inputSize = audio.size
        val folders: LinkedHashMap<Path, AudioFolder> = if (base == null) linkedMapOf() else LinkedHashMap(base.folders)
        val sharedRoots: HashSet<Path> = if (base == null) hashSetOf() else HashSet(base.sharedRoots)

        init {
            audio.forEachIndexed { index, path ->
                if (index % 256 == 0) checkActive(active)
                if (indexByPath != null && indexByPath.putIfAbsent(path, indexByPath.size) != null)
                    return@forEachIndexed
                val dir = path.parent ?: return@forEachIndexed
                var group = folders[dir]
                if (group == null) {
                    val parent = discAlbumDirectory(dir)
                    if (parent != null) sharedRoots.add(parent)
                    group = AudioFolder(parent, reusable)
                    folders[dir] = group
                } else if (base != null && group.retained) {
                    // A folder can straddle the limit. Combine it once, without
                    // keeping the transient paths or its FLAC list in the base.
                    val combined = AudioFolder(group.parent, false)
                    combined.files.addAll(group.files)
                    folders[dir] = combined
                    group = combined
                }
                group.files.add(path)
            }
        }

        fun matches(audio: Collection<Path>, active: () -> Boolean, extra: MutableList<Path>? = null): Boolean {
            val previous = indexByPath ?: return false
            if (audio.size < previous.size) return false
            // Check both directions. Looking up each incoming path alone would let
            // [A,A] incorrectly reuse the grouping for [A,B].
            val seen = BooleanArray(previous.size)
            var remaining = previous.size
            audio.forEachIndexed { index, path ->
                if (index % 256 == 0) checkActive(active)
                val slot = previous[path]
                if (slot == null) {
                    if (extra == null || remaining > audio.size - index - 1) return false
                    extra.add(path)
                } else if (!seen[slot]) {
                    seen[slot] = true
                    remaining--
                }
            }
            return remaining == 0
        }
    }

    internal class ParsedCueCache(
        private val reusePlainFlac: Boolean = false,
        private val nanoTime: () -> Long = System::nanoTime
    ) {
        // Compare against the current attributes directly. Do not allocate a new
        // stamp on a hit or keep the platform's full attribute object alive.
        private class Stamp(attrs: BasicFileAttributes, val checkedAt: Long = 0L) {
            private val size = attrs.size()
            private val modified = attrs.lastModifiedTime()
            private val identity = attrs.fileKey() ?: attrs.creationTime()
            var batch: Any? = null

            fun matches(current: BasicFileAttributes): Boolean =
                size == current.size() && modified == current.lastModifiedTime() &&
                    identity == (current.fileKey() ?: current.creationTime())
        }
        private data class Entry(val stamp: Stamp, val cue: LocatedCue)

        private val entries = mutableMapOf<Path, Entry>()
        private var trackCount = 0
        // Separate budget so a large ordinary queue cannot evict parsed CUE tracks.
        private val plain = mutableMapOf<Path, Stamp>()
        private var lastLayout: AudioLayout? = null

        // One snapshot per playback worker. Do not retain the caller's list,
        // the whole library on the Songs page, or arbitrarily large queues.
        fun layout(audio: Collection<Path>, active: () -> Boolean): AudioLayout {
            if (reusePlainFlac && audio.size > MAX_PLAIN_FILES) return largeLayout(audio, active)
            val remember = reusePlainFlac && audio.size in 64..MAX_PLAIN_FILES
            if (remember) lastLayout?.let { if (it.matches(audio, active)) return it }
            val current = AudioLayout(audio, remember, active)
            lastLayout = current.takeIf { remember }
            return current
        }

        // Keep at most one bounded path index. Always group the remainder from
        // the current snapshot, including after a reorder or partial reimport.
        private fun largeLayout(audio: Collection<Path>, active: () -> Boolean): AudioLayout {
            val extra = ArrayList<Path>()
            val previous = lastLayout
            val base = if (previous != null && previous.inputSize == MAX_PLAIN_FILES &&
                previous.matches(audio, active, extra)) {
                previous
            } else {
                extra.clear()
                val head = ArrayList<Path>(MAX_PLAIN_FILES)
                audio.forEachIndexed { index, path ->
                    if (index % 256 == 0) checkActive(active)
                    if (index < MAX_PLAIN_FILES) head.add(path) else extra.add(path)
                }
                AudioLayout(head, true, active)
            }
            val combined = AudioLayout(extra, false, active, base)
            lastLayout = base
            return combined
        }

        var plainFlacHits = 0
            private set
        var plainFlacOverflow = 0
            private set

        fun beginScan() {
            plainFlacHits = 0
            plainFlacOverflow = 0
        }
        fun hasPlainFlac(path: Path) = plain.containsKey(path)

        // Keep the order of first occurrence without rebuilding a second hash
        // index for thousands of known paths. A cancelled pass only leaves
        // inert tokens, never a reference to the queue or the next pass.
        class EmbeddedBatch(cache: ParsedCueCache?, sourceCount: Int) {
            private val token = Any()
            private val known = cache?.plain?.takeIf { it.isNotEmpty() }
            private val ordered = known?.let { ArrayList<Path>(minOf(it.size, sourceCount)) }
            private val newPaths = if (known == null) linkedSetOf<Path>() else hashSetOf<Path>()
            private var retained = 0

            fun add(path: Path) {
                val stamp = known?.get(path)
                if (stamp != null) {
                    if (stamp.batch === token) return
                    stamp.batch = token
                    retained++
                } else if (!newPaths.add(path)) return
                ordered?.add(path)
            }

            // Release old slots only after the sidecar pass is fully complete.
            fun finish(diagnostic: Boolean): Collection<Path> {
                if (known != null) {
                    if (diagnostic || retained == 0) known.clear()
                    else if (retained < known.size) known.values.removeIf { it.batch !== token }
                }
                return ordered ?: newPaths
            }
        }

        fun load(path: Path, flac: EmbeddedFlacCue.Scanner? = null): LocatedCue? {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val cached = entries[path]
            if (cached == null && (flac == null || !reusePlainFlac) &&
                (entries.size >= MAX_CACHED_FILES || trackCount >= MAX_CACHED_TRACKS)) {
                return if (flac == null) read(path) else flac.find(path)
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
            if (cached != null && cached.stamp.matches(attrs)) return cached.cue
            if (flac != null && reusePlainFlac) {
                val previous = plain[path]
                if (previous != null && previous.matches(attrs) &&
                    nanoTime() - previous.checkedAt in 0L until PLAIN_TTL_NS) {
                    plainFlacHits++
                    return null // Do not extend the lifetime on a hit.
                }
            }
            remove(path)
            val cue = if (flac != null) flac.readRegularFile(path) else read(path)
            if (cue == null) {
                if (reusePlainFlac && flac?.confirmedPlain == true) {
                    if (plain.size < MAX_PLAIN_FILES) plain[path] = Stamp(attrs, nanoTime())
                    else plainFlacOverflow++
                }
                return null
            }
            val tracks = cue.sheet.tracks.size
            // Keep cached entries at capacity so repeated full-library scans can still reuse them.
            if (entries.size < MAX_CACHED_FILES && tracks <= MAX_CACHED_TRACKS - trackCount) {
                entries[path] = Entry(Stamp(attrs), cue)
                trackCount += tracks
            }
            return cue
        }

        fun invalidateFolders(folders: Set<Path>) {
            if (folders.isEmpty()) return
            val affected = folders + folders.mapNotNull(::discAlbumDirectory)
            entries.keys.filter { it.parent in affected }.forEach(::remove)
            plain.keys.removeAll { it.parent in affected }
        }

        fun retainScanned(paths: Set<Path>) {
            entries.keys.filter { it !in paths }.forEach(::remove)
        }

        private fun remove(path: Path) {
            plain.remove(path)
            val entry = entries.remove(path) ?: return
            trackCount -= entry.cue.sheet.tracks.size
        }

        private companion object {
            const val MAX_CACHED_FILES = 4_096
            const val MAX_CACHED_TRACKS = 65_536
            const val MAX_PLAIN_FILES = 8_192
            const val PLAIN_TTL_NS = 30_000_000_000L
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
    private val noSidecar = FolderScan(emptyList(), CueDiscoveryIssue.NoCue)

    fun findAll(
        audioFiles: Collection<Path>, cache: ParsedCueCache? = null,
        issues: MutableMap<Path, CueDiscoveryIssue>? = null,
        onCueProblem: (() -> Unit)? = null, active: () -> Boolean
    ): Map<Path, LocatedCue> = buildMap {
        cache?.beginScan()
        val scanned = cache?.let { mutableSetOf<Path>() }
        val embedded = ParsedCueCache.EmbeddedBatch(cache, audioFiles.size)
        val parentGroups = linkedMapOf<Path, MutableList<Path>>()

        fun record(audio: Path, issue: CueDiscoveryIssue) {
            if (issues != null && issue > (issues[audio] ?: CueDiscoveryIssue.NoCue)) issues[audio] = issue
        }

        fun scan(folder: Path): FolderScan {
            val paths = candidatesOrNull(folder, active)
                ?: return FolderScan(emptyList(), CueDiscoveryIssue.UnavailableDirectory)
            if (paths.isEmpty()) return noSidecar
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

        // Only disc directories need a second pass. Ordinary non-FLAC files can
        // leave discovery here, but their positions remain in the physical queue.
        fun unmatched(files: Collection<Path>, parent: Path?, issue: CueDiscoveryIssue) {
            if (files.isEmpty()) return
            val pending = parent?.let { parentGroups.getOrPut(it, ::mutableListOf) }
            files.forEachIndexed { index, audio ->
                if (index % 256 == 0) checkActive(active)
                if (issues != null) record(audio, issue)
                if (pending != null) pending.add(audio)
                else if (EmbeddedFlacCue.supports(audio)) embedded.add(audio)
            }
        }

        fun resolve(scan: FolderScan, files: List<Path>, parent: Path? = null) {
            if (scan.sheets.isEmpty()) {
                unmatched(files, parent, scan.unmatchedIssue)
                return
            }
            val available = files.toHashSet()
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
            available.removeAll(byAudio.keys)
            // A same-name sidecar with a broken FILE line is repairable. A
            // different, valid album sharing this directory does not qualify.
            if (onCueProblem != null && available.isNotEmpty()) {
                val names = scan.sheets.mapTo(hashSetOf()) { stem(it.path) }
                if (available.any { stem(it) in names }) onCueProblem()
            }
            unmatched(available, parent, scan.unmatchedIssue)
        }

        // A folder with bonus audio can also serve its disc subfolders. Reuse only these
        // intersections, and only for this snapshot, without changing local CUE precedence.
        val diagnostic = issues != null || onCueProblem != null
        val layout = if (cache != null && !diagnostic) cache.layout(audioFiles, active)
            else AudioLayout(audioFiles, false, active)
        val rootScans = mutableMapOf<Path, FolderScan>()
        for ((folder, group) in layout.folders) {
            checkActive(active)
            val local = scan(folder)
            if (folder in layout.sharedRoots) rootScans[folder] = local
            if (local.unmatchedIssue == CueDiscoveryIssue.UnavailableDirectory) {
                if (issues != null) group.files.forEach { record(it, local.unmatchedIssue) }
                continue
            }
            if (group.retained && group.parent == null && local.sheets.isEmpty()) {
                group.flacFiles(active).forEachIndexed { index, audio ->
                    if (index % 256 == 0) checkActive(active)
                    embedded.add(audio)
                }
            } else resolve(local, group.files, group.parent)
        }

        for ((folder, files) in parentGroups) {
            checkActive(active)
            resolve(rootScans[folder] ?: scan(folder), files)
        }
        // Only a real CUESHEET tag/block is evidence of an embedded CUE. The
        // successful matches below remove this provisional issue, including fallbacks.
        checkActive(active)
        val candidates = embedded.finish(diagnostic)
        val flac = if (!diagnostic) EmbeddedFlacCue.Scanner() else EmbeddedFlacCue.Scanner { audio ->
            record(audio, CueDiscoveryIssue.UnreadableEmbeddedCue)
            onCueProblem?.invoke()
        }
        for (audio in candidates) {
            checkActive(active)
            val cue = if (cache == null || diagnostic) flac.find(audio) else cache.load(audio, flac)
            if (cue != null) {
                if (!diagnostic) scanned?.add(audio)
                put(audio, cue)
            }
        }
        issues?.keys?.removeAll(keys)
        if (scanned != null) cache.retainScanned(scanned)
    }

    private fun checkActive(active: () -> Boolean) {
        if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun candidatesOrNull(folder: Path, active: (() -> Boolean)? = null): List<Path>? = try {
        candidates(folder, active)
    } catch (_: IOException) {
        null
    } catch (_: DirectoryIteratorException) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun candidates(
        folder: Path, active: (() -> Boolean)? = null, onLyric: ((Path) -> Unit)? = null
    ): List<Path> {
        val candidates = mutableListOf<Path>()
        Files.newDirectoryStream(folder).use { entries ->
            for ((index, path) in entries.withIndex()) {
                if (active != null && index % 256 == 0) checkActive(active)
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
