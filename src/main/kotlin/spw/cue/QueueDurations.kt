package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path

// Native playback owns ordinary durations. Only CUE playback windows
// need a library duration. Preserve snapshot positions and repeated paths.
internal fun cueSourceDurations(
    sources: List<HostCueQueue.Source>, cuePaths: Set<Path>,
    active: () -> Boolean, loadLibrary: () -> Collection<MediaItem>
): LongArray {
    checkActive(0, active)
    if (cuePaths.isEmpty()) return LongArray(sources.size)
    val selected = ArrayList<HostCueQueue.Source>(minOf(sources.size, cuePaths.size))
    sources.forEachIndexed { i, source ->
        checkActive(i, active)
        if (source.audio != null && source.audio in cuePaths) selected.add(source)
    }
    if (selected.isEmpty()) return LongArray(sources.size)
    checkActive(0, active)
    val durations = queueDurations(selected, loadLibrary(), active)
    if (selected.size == sources.size) return durations
    val result = LongArray(sources.size)
    selected.forEachIndexed { i, source ->
        checkActive(i, active)
        result[source.index] = durations[i]
    }
    return result
}

// Indexes are local to one library snapshot. A drag or a reimport may retain the
// same ID but refer to a different audio file, so always verify its path.
internal fun queueDurations(
    sources: List<HostCueQueue.Source>, library: Collection<MediaItem>, active: () -> Boolean
): LongArray {
    if (sources.isEmpty()) return LongArray(0)
    val result = LongArray(sources.size)
    var matched = 0
    val byId = if (sources.size <= library.size / 4) {
        requestedIds(sources, library, active)
    } else {
        // A whole-library queue often follows the same order. While building
        // the index, fill the prefix whose IDs and absolute paths both agree.
        val ids = java.util.HashMap.newHashMap<String, MediaItem?>(library.size)
        val queue = if (sources.size == library.size) sources.iterator() else null
        library.forEachIndexed { i, item ->
            checkActive(i, active)
            ids[item.id] = item
            if (queue != null && matched == i) {
                val source = queue.next()
                if (source.id == item.id && source.audio != null && item.path == source.audio.toString()) {
                    result[i] = item.duration
                    matched++
                }
            }
        }
        // A later row with the same ID can invalidate any earlier value.
        // Re-evaluate every slot against the last occurrence in that case.
        if (ids.size != library.size) matched = 0
        if (matched == sources.size) return result
        ids
    }
    var missing: MissingDurations? = null
    val remaining = sources.listIterator(matched)
    while (remaining.hasNext()) {
        val index = remaining.nextIndex()
        checkActive(index, active)
        val source = remaining.next()
        val item = byId[source.id]
        val audio = source.audio
        if (item != null && ((audio != null && item.path == audio.toString()) ||
                LibraryProbe.pathOf(item) == audio)) {
            result[index] = item.duration
        } else {
            result[index] = 0L
            if (audio == null) continue
            val pending = missing ?: MissingDurations().also { missing = it }
            pending.add(index, audio)
        }
    }
    missing?.resolve(library, result, active)
    return result
}

private fun checkActive(index: Int, active: () -> Boolean) {
    if (index % 256 == 0 && (!active() || Thread.currentThread().isInterrupted)) throw InterruptedException()
}

private fun requestedIds(
    sources: List<HostCueQueue.Source>, library: Collection<MediaItem>, active: () -> Boolean
): HashMap<String, MediaItem?> {
    val byId = java.util.HashMap.newHashMap<String, MediaItem?>(sources.size)
    sources.forEachIndexed { i, source ->
        checkActive(i, active)
        byId[source.id] = null
    }
    if (library is List && byId.size == 1) {
        // A mixed queue often has only one CUE image. Compare its ID
        // directly and leave path validation to the common caller.
        val id = sources.first().id
        val rows = library.listIterator(library.size)
        var scanned = 0
        while (rows.hasPrevious()) {
            checkActive(scanned++, active)
            val item = rows.previous()
            if (item.id == id) {
                byId[id] = item
                break
            }
        }
    } else if (library is List && library is java.util.RandomAccess) {
        // An array-backed list can scan backwards without iterator checks.
        var remaining = byId.size
        val size = library.size
        var i = size
        while (i > 0) {
            checkActive(size - i, active)
            val item = library[--i]
            if (byId.replace(item.id, null, item)) {
                remaining--
                if (remaining == 0) break
            }
        }
    } else if (library is List) {
        // New imports frequently appear at the end. First hit in reverse
        // order is the last row for that ID, even when its duration is zero.
        var remaining = byId.size
        val rows = library.listIterator(library.size)
        var scanned = 0
        while (remaining > 0 && rows.hasPrevious()) {
            checkActive(scanned++, active)
            val item = rows.previous()
            if (byId.replace(item.id, null, item)) remaining--
        }
    } else {
        library.forEachIndexed { i, item ->
            checkActive(i, active)
            byId.replace(item.id, item)
        }
    }
    return byId
}

// Only unresolved positions participate in fallback. Two rows with the same
// path can still have distinct durations when one has an exact ID match.
private class MissingDurations {
    private val positions = ArrayList<Int>()
    private val files = ArrayList<Path>()
    private val matches = HashMap<Path, MediaItem?>()

    fun add(index: Int, path: Path) {
        positions.add(index)
        files.add(path)
        matches[path] = null
    }

    fun resolve(library: Collection<MediaItem>, result: LongArray, active: () -> Boolean) {
        val name = if (matches.size == 1) files.first().fileName?.toString() else null
        if (library is List) {
            // The last matching library row wins. A backwards iterator also works
            // for linked lists and stops as soon as all requested paths are found.
            val rows = library.listIterator(library.size)
            var remaining = matches.size
            var scanned = 0
            while (remaining > 0 && rows.hasPrevious()) {
                checkActive(scanned, active)
                scanned++
                val item = rows.previous()
                val path = candidate(item, name) ?: continue
                if (matches.replace(path, null, item)) remaining--
            }
        } else {
            library.forEachIndexed { index, item ->
                checkActive(index, active)
                candidate(item, name)?.let { matches.replace(it, item) }
            }
        }
        for (i in positions.indices) {
            checkActive(i, active)
            result[positions[i]] = matches[files[i]]?.duration ?: 0L
        }
    }

    // A plain path ending in a literal filename cannot normalize to a different
    // final component. Never use this hint to accept a match. URIs and trailing
    // separators/dot segments always go through the full platform parser.
    private fun candidate(item: MediaItem, name: String?): Path? {
        val raw = item.path
        if (name != null && raw.isNotEmpty() && raw.last().isLetterOrDigit() &&
            !raw.startsWith("file:", ignoreCase = true) && !raw.endsWith(name, ignoreCase = true) &&
            (literalNames || raw.all { it.code < 128 })) return null
        return LibraryProbe.pathOf(item)
    }

    private companion object {
        // Default Windows and UTF-8 Linux paths preserve literal Unicode components.
        // On providers that may normalize Unicode, keep the conservative ASCII filter.
        val literalNames = when (Path.of("").fileSystem.provider().javaClass.name) {
            "sun.nio.fs.WindowsFileSystemProvider" -> true
            "sun.nio.fs.LinuxFileSystemProvider" -> System.getProperty("sun.jnu.encoding").equals("UTF-8", true)
            else -> false
        }
    }
}
