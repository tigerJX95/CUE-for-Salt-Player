package spw.cue

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Files
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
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

    @Volatile private var hiddenUnavailable = false
    @Volatile private var removedUnavailable = false

    fun storageWarning(): String {
        val files = listOfNotNull(if (hiddenUnavailable) "隐藏" else null, if (removedUnavailable) "移除" else null)
        return if (files.isEmpty()) "" else "\n" + files.joinToString("、") +
            "记录读取失败，计数可能不完整。已保留原文件，请检查格式、大小和读取权限后重新识别。"
    }

    private inline fun <T> checkedRead(removed: Boolean, block: () -> T): T {
        var success = false
        return try {
            block().also { success = true }
        } finally {
            if (removed) removedUnavailable = !success else hiddenUnavailable = !success
        }
    }

    private fun readHidden() = checkedRead(false) { read(path) }

    // Old keys have no channel tag. Inherit them until the first local change.
    // An empty channel file is authoritative, including after a complete recovery.
    private fun read(path: Path) = VisibilityFile.read(path)?.entries.orEmpty()

    private fun readRemoved() = checkedRead(true) {
        if (removedPath == legacyPath) VisibilityFile(read(legacyPath))
        else VisibilityFile.read(removedPath, channel = true)
            ?: read(legacyPath).let { VisibilityFile(it, it) }
    }

    private var removedKeys = emptySet<String>()
    val albumRemoved: androidx.compose.runtime.MutableState<Set<String>>
    private val records = MutableStateFlow(SongVisibilityRecords())
    val recovery = records.asStateFlow()
    private val keys = MutableStateFlow(emptySet<String>())
    val hidden = keys.asStateFlow()

    // Close the gap between the user's confirmation and the serial background file write.
    // Keep this separate from persisted state so cancellation or an I/O failure rolls back.
    private val pending = mutableMapOf<Any, Set<String>>()
    @Volatile private var reserved: Set<String>? = null

    init {
        synchronized(storageLock) {
            observers.removeAll { it.get() == null }
            val previous = observers.mapNotNull { it.get() }.firstOrNull { it.path == this.path && it.removedPath == removedPath }
            // A bad preference file must not disable valid removals, or vice versa.
            val priorHidden = observers.mapNotNull { it.get() }.firstOrNull { it.path == this.path }
                ?.records?.value?.hiddenInSongs.orEmpty()
            val initialHidden = try { readHidden() }
                catch (_: java.io.IOException) { priorHidden }
                catch (_: SecurityException) { priorHidden }
            removedKeys = try { readRemoved().entries }
                catch (_: java.io.IOException) { previous?.records?.value?.removedFromLibrary ?: removedKeys }
                catch (_: SecurityException) { previous?.records?.value?.removedFromLibrary ?: removedKeys }
            albumRemoved = CueRemoval.albumState(removedKeys)
            observers.add(WeakReference(this))
            publishSnapshot(SongVisibilityRecords(initialHidden, removedKeys))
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
    private fun inherited(file: VisibilityFile): Set<String> {
        if (removedPath == legacyPath || file.entries.isEmpty()) return emptySet()
        return file.inherited ?: file.entries.intersect(checkedRead(true) { read(legacyPath) })
    }

    fun canRecoverLegacy(keys: Set<String>): Boolean = synchronized(storageLock) {
        keys.isNotEmpty() && reserved == null && inherited(readRemoved()).containsAll(keys)
    }

    fun recoverAlbum(plan: AlbumRecovery, automatic: Boolean = false) = update(
        automatic = if (automatic) plan.keys else null
    ) { current ->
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
        synchronized(storageLock) { publishSnapshot(SongVisibilityRecords(readHidden(), readRemoved().entries)) }
    }

    private fun update(
        explicit: Set<String> = emptySet(),
        automatic: Set<String>? = null,
        change: (SongVisibilityRecords) -> SongVisibilityRecords
    ) {
        synchronized(storageLock) {
            // Always merge against disk, never a previously loaded instance's cached sets.
            val file = readRemoved()
            val before = SongVisibilityRecords(readHidden(), file.entries)
            val legacy by lazy(LazyThreadSafetyMode.NONE) { inherited(file) }
            if (automatic != null) check(reserved == null && legacy.containsAll(automatic)) {
                "已有新的移除操作，已跳过自动恢复"
            }
            val after = change(before)
            var persisted = before
            if (after.hiddenInSongs != before.hiddenInSongs) {
                VisibilityFile.validateWrite(after.hiddenInSongs)
                write(path, after.hiddenInSongs)
                persisted = persisted.copy(hiddenInSongs = after.hiddenInSongs)
                publishSnapshot(persisted)
            }
            if (after.removedFromLibrary != before.removedFromLibrary ||
                (removedPath != legacyPath && explicit.isNotEmpty())) {
                VisibilityFile.validateWrite(after.removedFromLibrary)
                write(removedPath, after.removedFromLibrary,
                    inherited = if (removedPath == legacyPath) null else legacy, explicit = explicit)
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
        if (removedKeys != snapshot.removedFromLibrary) CueRemoval.publishAlbum(albumRemoved, snapshot.removedFromLibrary)
        removedKeys = snapshot.removedFromLibrary
        records.value = snapshot
        rebuildReservations()
        keys.value = snapshot.hiddenInSongs + snapshot.removedFromLibrary
    }

    private fun write(
        path: Path, updated: Set<String>, inherited: Set<String>? = null, explicit: Set<String> = emptySet()
    ) {
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, ".song-visibility-", ".tmp")
        try {
            // Sort only the keys. Provenance has the same order and can share the list.
            val sorted = updated.sorted()
            Files.newBufferedWriter(temp, Charsets.US_ASCII, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).use { out ->
                if (inherited != null) {
                    out.write(VisibilityFile.MARKER)
                    out.newLine()
                    if (inherited.isNotEmpty()) {
                        for (key in sorted) {
                            if (key !in inherited || key in explicit) continue
                            out.write(VisibilityFile.PREFIX)
                            out.write(key)
                            out.newLine()
                        }
                    }
                }
                for (key in sorted) {
                    out.write(key)
                    out.newLine()
                }
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        private val storageLock = Any()
        private val observers = mutableListOf<WeakReference<SongVisibility>>()

        fun key(track: CueTrack): String {
            val path = track.audio.toAbsolutePath().normalize().toUri().toASCIIString()
            val identity = "$path\n${track.number}\n${track.startFrame}"
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()))
        }
    }
}
