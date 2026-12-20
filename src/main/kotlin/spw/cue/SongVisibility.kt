package spw.cue

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.lang.ref.WeakReference

internal data class SongVisibilityRecords(
    val hiddenInSongs: Set<String> = emptySet(),
    val removedFromLibrary: Set<String> = emptySet()
) {
    fun label(key: String): String? = when {
        key in hiddenInSongs && key in removedFromLibrary -> "已隐藏 · 已移除"
        key in removedFromLibrary -> "已从曲库移除"
        key in hiddenInSongs -> "已从歌曲页隐藏"
        else -> null
    }
}

// Only this immutable snapshot may be reused by identity between playback callbacks.
internal class RemovedSnapshot(keys: Set<String>) : AbstractSet<String>() {
    private val values = java.util.Set.copyOf(keys)
    override val size get() = values.size
    override fun contains(element: String) = values.contains(element)
    override fun iterator() = values.iterator()
}

internal class SongVisibility @JvmOverloads constructor(path: Path, channel: com.xuncorp.spw.workshop.api.Channel? = null) {
    private val path = path.toAbsolutePath().normalize()
    private val legacyPath = this.path.resolveSibling("removed-cue-tracks.txt")
    private val removedPath = if (channel == null) legacyPath
        else this.path.resolveSibling("removed-cue-tracks-${channel.name.lowercase()}.txt")

    // Old keys have no channel tag. Inherit them until the first local change.
    // An empty channel file is authoritative, including after a complete recovery.
    private fun readRemoved() =
        read(if (removedPath != legacyPath && Files.notExists(removedPath)) legacyPath else removedPath)

    private var hiddenKeys = read(this.path)
    private var removedKeys = try {
        readRemoved()
    } catch (_: java.io.IOException) {
        emptySet()
    } catch (_: SecurityException) {
        emptySet()
    }
    val albumRemoved = CueRemoval.albumState(removedKeys)
    private val records = MutableStateFlow(SongVisibilityRecords(hiddenKeys, removedKeys))
    val recovery = records.asStateFlow()
    private val keys = MutableStateFlow(hiddenKeys + removedKeys)
    val hidden = keys.asStateFlow()

    // Close the gap between the user's confirmation and the serial background file write.
    // Keep this separate from persisted state so cancellation or an I/O failure rolls back.
    private val pending = mutableMapOf<Any, Set<String>>()
    @Volatile private var reserved: Set<String>? = null

    init {
        synchronized(storageLock) {
            observers.removeAll { it.get() == null }
            val previous = observers.mapNotNull { it.get() }.firstOrNull { it.path == this.path && it.removedPath == removedPath }
            observers.add(WeakReference(this))
            // Another instance may have written while this instance was being constructed.
            val latestRemoved = try { readRemoved() }
                catch (_: java.io.IOException) { previous?.records?.value?.removedFromLibrary ?: removedKeys }
                catch (_: SecurityException) { previous?.records?.value?.removedFromLibrary ?: removedKeys }
            publishSnapshot(SongVisibilityRecords(read(this.path), latestRemoved))
        }
    }

    fun playbackExclusions(): Set<String> = reserved ?: recovery.value.removedFromLibrary

    @Synchronized
    fun reserveRemoval(entries: Set<String>): AutoCloseable {
        val token = Any()
        pending[token] = entries.toSet()
        rebuildReservations()
        return AutoCloseable {
            synchronized(this) {
                if (pending.remove(token) != null) rebuildReservations()
            }
        }
    }

    @Synchronized
    private fun rebuildReservations() {
        reserved = if (pending.isEmpty()) null else RemovedSnapshot(buildSet {
            addAll(recovery.value.removedFromLibrary)
            pending.values.forEach { addAll(it) }
        })
    }

    fun hide(key: String) = hide(setOf(key))

    fun hide(entries: Set<String>) = update { it.copy(hiddenInSongs = it.hiddenInSongs + entries) }

    fun remove(key: String) = remove(setOf(key))

    fun remove(entries: Set<String>) = update(explicit = entries) { it.copy(removedFromLibrary = it.removedFromLibrary + entries) }

    fun restoreRemoved(entries: Set<String>) =
        update { it.copy(removedFromLibrary = it.removedFromLibrary - entries) }

    // Before channels were separated, removals carried no library identity. The first
    // channel-specific build copied all surviving keys verbatim. A tagged snapshot
    // freezes their provenance so a later intentional removal never becomes inherited.
    private fun inherited(removed: Set<String>): Set<String> {
        if (removedPath == legacyPath || removed.isEmpty()) return emptySet()
        if (Files.notExists(removedPath)) return removed
        val lines = Files.readAllLines(removedPath, ISO_8859_1)
        if (scopeMarker in lines) return lines.asSequence().filter { it.startsWith(inheritedPrefix) }
            .map { it.removePrefix(inheritedPrefix) }.filter { it in removed }.toSet()
        return removed.intersect(read(legacyPath))
    }

    fun canRecoverLegacy(keys: Set<String>): Boolean = synchronized(storageLock) {
        keys.isNotEmpty() && reserved == null && inherited(readRemoved()).containsAll(keys)
    }

    fun recoverAlbum(plan: AlbumRecovery, automatic: Boolean = false) = update { current ->
        if (automatic) check(reserved == null && inherited(current.removedFromLibrary).containsAll(plan.keys)) {
            "已有新的移除操作，已跳过自动恢复"
        }
        check(plan.keys.isNotEmpty() && current.removedFromLibrary.containsAll(plan.keys)) {
            "移除记录已变化，请重新识别后再恢复"
        }
        current.copy(removedFromLibrary = current.removedFromLibrary - plan.keys)
    }

    fun restoreHidden(entries: Set<String>?) = update { current ->
        val requested = entries ?: current.hiddenInSongs
        current.copy(hiddenInSongs = current.hiddenInSongs - (requested - current.removedFromLibrary))
    }

    fun refresh() {
        synchronized(storageLock) { publishSnapshot(readSnapshot()) }
    }

    private fun readSnapshot() = SongVisibilityRecords(read(path), readRemoved())

    private fun update(
        explicit: Set<String> = emptySet(), change: (SongVisibilityRecords) -> SongVisibilityRecords
    ) {
        synchronized(storageLock) {
            // Always merge against disk, never a previously loaded instance's cached sets.
            val before = readSnapshot()
            val after = change(before)
            var persisted = before
            if (after.hiddenInSongs != before.hiddenInSongs) {
                write(path, after.hiddenInSongs)
                persisted = persisted.copy(hiddenInSongs = after.hiddenInSongs)
                publishSnapshot(persisted)
            }
            if (after.removedFromLibrary != before.removedFromLibrary ||
                (removedPath != legacyPath && explicit.isNotEmpty())) {
                val disk = if (removedPath == legacyPath) after.removedFromLibrary else buildSet {
                    add(scopeMarker)
                    addAll(after.removedFromLibrary)
                    for (key in inherited(before.removedFromLibrary)) {
                        if (key in after.removedFromLibrary && key !in explicit) add(inheritedPrefix + key)
                    }
                }
                write(removedPath, disk)
                persisted = persisted.copy(removedFromLibrary = after.removedFromLibrary)
            }
            publishSnapshot(persisted)
        }
    }

    private fun publishSnapshot(snapshot: SongVisibilityRecords) {
        observers.removeAll { it.get() == null }
        val targets = observers.mapNotNull { it.get() }.filter { it.path == path }
        val frozen = if (snapshot.removedFromLibrary.isEmpty()) snapshot
            else snapshot.copy(removedFromLibrary = RemovedSnapshot(snapshot.removedFromLibrary))
        targets.forEach {
            // Hidden preferences remain shared. Never broadcast one library's removals to another.
            it.acceptSnapshot(if (it.removedPath == removedPath) frozen
                else it.records.value.copy(hiddenInSongs = frozen.hiddenInSongs))
        }
    }

    private fun acceptSnapshot(snapshot: SongVisibilityRecords) {
        hiddenKeys = snapshot.hiddenInSongs
        if (removedKeys != snapshot.removedFromLibrary) CueRemoval.publishAlbum(albumRemoved, snapshot.removedFromLibrary)
        removedKeys = snapshot.removedFromLibrary
        records.value = snapshot
        rebuildReservations()
        keys.value = snapshot.hiddenInSongs + snapshot.removedFromLibrary
    }

    private fun write(path: Path, updated: Set<String>) {
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, ".song-visibility-", ".tmp")
        try {
            Files.write(temp, updated.sorted())
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun read(path: Path): Set<String> = try {
        val reader = Files.newBufferedReader(path, ISO_8859_1)
        try {
            val result = linkedSetOf<String>()
            while (true) {
                val key = reader.readLine() ?: break
                if (key.matches(keyPattern)) result.add(key)
            }
            result
        } finally {
            reader.close()
        }
    } catch (_: NoSuchFileException) {
        emptySet()
    }

    companion object {
        private const val scopeMarker = "#cue-scope-v1"
        private const val inheritedPrefix = "#inherited "
        private val keyPattern = Regex("[0-9a-f]{64}")
        private val storageLock = Any()
        private val observers = mutableListOf<WeakReference<SongVisibility>>()

        fun key(track: CueTrack): String {
            val path = track.audio.toAbsolutePath().normalize().toUri().toASCIIString()
            val identity = "$path\n${track.number}\n${track.startFrame}"
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()))
        }
    }
}
