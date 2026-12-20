package spw.cue

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class OrderedSong(
    val source: AlbumHookTarget.Track, val cue: CueTrack?, val wholeArtist: String? = null,
    val visibilityKey: String? = cue?.let(SongVisibility::key),
    // Only whole CUE images need this reference. Search and hiding can omit siblings.
    val wholeSource: CueRemovalSource? = null
) {
    fun removed(excluded: Set<String>): Boolean = excluded.isNotEmpty() &&
        (if (visibilityKey != null) visibilityKey in excluded else wholeSource?.exhausted(excluded) == true)
}

/** Keep the visible song order separately from the native queue of whole audio files. */
internal object CueSongOrder {
    // Distinguish an import into the same view from a search, a different sort or another page.
    data class View(val owner: Any, val sort: Any, val descending: Boolean, val query: String)

    // Only the main Songs page supplies this projection. The booklet and album keep their own scope.
    class Songs(
        val rows: List<OrderedSong>,
        split: Set<String> = rows.mapNotNullTo(hashSetOf()) { if (it.cue != null) it.source.id else null }
    ) {
        // Assigned during construction of the page, before publication. Never retain the input list here.
        var view: View? = null
            private set
        var revision: Long = 0
            private set

        fun attach(view: View, revision: Long) {
            check(this.view == null)
            this.view = view
            this.revision = revision
        }

        fun indexFor(row: OrderedSong): Int? {
            val key = row.visibilityKey
            if (key == null) return wholeRows[row.source.id].takeIf { it >= 0 }
            return candidates.rowForKey(key)
        }

        fun includes(key: String): Boolean = candidates.rowForKey(key) != null

        // Prepare indices with the projection so the first skip never has to scan the library for CUE.
        private val candidates: ShuffleIndices
        private val wholeRows: PositionIndex<String>
        init {
            // A row belongs to exactly one index. Count once at publication, never at click time.
            val segments = rows.count { it.visibilityKey != null }
            wholeRows = PositionIndex(rows.size - segments)
            val cueRanks = PositionIndex<String>(segments)
            val indices = IntArray(rows.size)
            var count = 0
            for ((index, row) in rows.withIndex()) {
                val unique = if (row.visibilityKey != null) cueRanks.put(row.visibilityKey, count) < 0
                    else wholeRows.put(row.source.id, index) < 0 && row.source.id !in split
                if (unique) indices[count++] = index
            }
            candidates = ShuffleIndices(if (count == indices.size) indices else indices.copyOf(count), cueRanks)
        }

        fun startIndex(source: String?, mode: String?, excluded: Set<String>): Int? = when {
            source != null -> wholeRows[source].takeIf { it >= 0 }
            mode == "Random" -> choose(-1, excluded)
            else -> rows.indices.firstOrNull { excluded.isEmpty() || !rows[it].removed(excluded) }
        }

        fun available(index: Int, current: Int, excluded: Set<String>): Boolean {
            return index != current && isCandidate(index, excluded)
        }

        fun candidateCount(excluded: Set<String>) = candidates.playable(excluded).size

        fun affectedBy(excluded: Set<String>) =
            candidates.playable(excluded) !== candidates.playable(emptySet())

        fun isCandidate(index: Int, excluded: Set<String>) =
            candidates.playable(excluded).binarySearch(index) >= 0

        fun choose(current: Int, excluded: Set<String>, random: Random = Random.Default): Int? {
            return candidates.playable(excluded).drawExcept(current, random)
        }
    }

    internal class Cursor(
        val rows: List<OrderedSong>,
        val index: Int,
        val active: () -> Boolean,
        val play: ((OrderedSong, Boolean, Boolean) -> Unit)?,
        val songs: Songs? = null,
        val history: List<Int> = emptyList()
    ) {
        val row: OrderedSong get() = rows[index]
        fun handles(mode: String?) = play != null && (isOrdered(mode) || mode == "Random" && songs != null)
        @Volatile private var reachedSource = false

        fun matches(id: String?, audio: Path?): Boolean =
            id == row.source.id || audio != null && audio == row.cue?.audio

        fun hasReachedSource(matches: Boolean): Boolean {
            if (matches) reachedSource = true
            return reachedSource
        }
    }

    private val selected = MutableStateFlow<Cursor?>(null)

    val wholeSourceId = selected.map { it?.wholeSourceId() }.distinctUntilChanged()

    private fun Cursor.wholeSourceId(): String? = row.source.id.takeIf { row.cue == null && active() }

    fun isWholeFile(id: String?): Boolean = id != null && id == selected.value?.wholeSourceId()

    fun wholeFileArtist(id: String?): String? {
        val cursor = selected.value ?: return null
        return cursor.row.wholeArtist.takeIf { id != null && id == cursor.wholeSourceId() }
    }

    // Import, current media and playback queue can arrive in any order. A request to
    // advance is not evidence that SPW has accepted the full queue.
    private class Import(
        val songs: Songs, restored: Set<String>, val active: () -> Boolean,
        path: (AlbumHookTarget.Track) -> Path?, val play: (OrderedSong, Boolean, Boolean) -> Unit,
        val report: (String) -> Unit
    ) {
        val sources = HashMap<String, Path?>()
        val remaining = HashSet<String>()
        init {
            for (row in songs.rows) {
                val id = row.source.id
                if (id !in sources) sources[id] = path(row.source)
                if (row.wholeSource == null && row.visibilityKey !in restored) remaining.add(id)
            }
        }
        fun matches(actual: List<HostCueQueue.Source>, expected: Set<String>): Boolean {
            if (actual.size != expected.size || expected.isEmpty()) return false
            val seen = HashSet<String>()
            return actual.all { it.id in expected && seen.add(it.id) && it.audio != null && sources[it.id] == it.audio }
        }
    }
    private val pendingImport = AtomicReference<Import?>()
    private val importVersion = MutableStateFlow(0L)
    val importChanges: kotlinx.coroutines.flow.StateFlow<Long> get() = importVersion
    fun awaitingQueue() = pendingImport.get() != null

    fun watchImport(
        songs: Songs, restored: Set<String>, active: () -> Boolean,
        path: (AlbumHookTarget.Track) -> Path?, play: (OrderedSong, Boolean, Boolean) -> Unit,
        report: (String) -> Unit
    ) {
        if (songs.view?.query?.isBlank() != true || restored.isEmpty()) return
        pendingImport.set(Import(songs, restored, active, path, play, report))
        importVersion.value++
    }

    fun forgetImport(owner: Any) {
        pendingImport.get()?.let { if (it.songs.view?.owner === owner) pendingImport.compareAndSet(it, null) }
    }

    fun beforeNavigation(
        mode: String?, id: String?, audio: Path?, action: String, snapshot: () -> HostCueQueue.Snapshot?
    ) {
        val pending = pendingImport.get() ?: return
        if (mode != "Random" || id == null || audio == null) return
        val songs = pending.songs
        val prior = selected.value
        if (!pending.active() || CueAlbumSequence.hasSelection() ||
            prior != null && prior.songs !== songs && (prior.play != null || prior.row.source.id != id)) {
            // An import signal can race the initial same-view reconnect.
            if (prior?.songs?.view == songs.view && pending.active() && !CueAlbumSequence.hasSelection()) return
            pendingImport.compareAndSet(pending, null)
            return
        }
        val monitoring = action == "队列更新"
        val attached = prior != null && prior.songs === songs && prior.matches(id, audio)
        if (attached && !monitoring) {
            pending.report("$action · 已沿用 ${songs.rows.size} 首")
            return
        }
        if (pending.sources[id] != audio) {
            pending.report("$action · 当前音源不匹配")
            return
        }
        val actual = try { snapshot()?.sources } catch (_: Exception) { null } catch (_: LinkageError) { null }
        if (actual.isNullOrEmpty()) {
            pending.report("$action · 等待宿主队列")
            return
        }
        val full = pending.matches(actual, pending.sources.keys)
        if (!full && (!pending.matches(actual, pending.remaining) || id !in pending.remaining)) {
            pending.report("$action · 宿主 ${actual.size} 个音源，播放范围不匹配")
            // A partial asynchronous update can precede the final list. Never adopt
            // an unrelated playlist or keep waiting across an explicit scope change.
            if (actual.any { it.id !in pending.sources || it.audio != pending.sources[it.id] })
                pendingImport.compareAndSet(pending, null)
            return
        }
        if (pendingImport.get() !== pending || !pending.active() || CueAlbumSequence.hasSelection()) return
        if (!attached) {
            // A monitor event may refer to the old file during an intentional seek.
            if (monitoring && prior != null && prior.songs === songs && !prior.hasReachedSource(false)) return
            val index = songs.startIndex(id, null, emptySet()) ?: return
            if (songs.rows[index].wholeSource != null) return
            val next = Cursor(songs.rows, index, pending.active, pending.play, songs)
            next.hasReachedSource(true)
            if (!selected.compareAndSet(prior, next)) return
            pending.report("$action · 从宿主 ${actual.size} 个音源接回 ${songs.rows.size} 首")
        }
        if (monitoring && full && pendingImport.compareAndSet(pending, null)) {
            pending.report("已核对宿主 ${actual.size} 个音源 · ${songs.rows.size} 首")
        }
    }

    fun clear() { pendingImport.set(null); selected.value = null }

    fun isOrdered(mode: String?): Boolean = mode == "Circle" || mode == "CircleEnd"

    fun start(
        rows: List<OrderedSong>, index: Int, active: () -> Boolean,
        replaceQueue: Boolean = true, switchSource: Boolean = true,
        play: (OrderedSong, Boolean, Boolean) -> Unit
    ) {
        begin(Cursor(rows, index, active, play), switchSource, replaceQueue)
    }

    fun startSongs(songs: Songs, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        begin(Cursor(songs.rows, index, active, play, songs), switchSource = true, replaceQueue = true)
    }

    fun resumeSongs(songs: Songs, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        pendingImport.set(null)
        selected.value = Cursor(songs.rows, index, active, play, songs)
    }

    // Reconnect the existing Songs cursor silently. The next real skip submits the new physical
    // sources. A later click, album, booklet or different search must keep its own navigation.
    fun reconnect(
        songs: Songs, excluded: Set<String>, play: (OrderedSong, Boolean, Boolean) -> Unit,
        restored: Set<String> = emptySet()
    ): Boolean {
        val view = songs.view ?: return false
        val cursor = selected.value ?: return false
        val previous = cursor.songs ?: return false
        if (previous.view != view || previous === songs || previous.revision > songs.revision || !cursor.active()) return false
        val index = songs.indexFor(cursor.row) ?: return false
        if (songs.rows[index].removed(excluded)) return false
        // A newly restored scope starts fresh. The previous cursor can still hold twelve
        // rows even though only the two ordinary files were playable during removal.
        val newScope = restored.any(songs::includes)
        val history = if (newScope) emptyList() else cursor.history.mapNotNull { old ->
            songs.indexFor(cursor.rows[old])?.takeIf { songs.isCandidate(it, excluded) }
        }
        val next = Cursor(songs.rows, index, cursor.active, play, songs, history)
        if (cursor.hasReachedSource(false)) next.hasReachedSource(true)
        if (!selected.compareAndSet(cursor, next)) return false
        if (newScope) CueSessionTrace.add("重新导入 · 随机历史=${cursor.history.size}→0")
        return true
    }

    // SPW can take over when the playing image is removed. Adopt only an exact match for
    // the unfiltered remainder, never a subset such as a different album or playlist.
    fun recoverNativeShuffle(
        songs: Songs, restored: Set<String>, remaining: Set<String>, currentId: String,
        active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit
    ): Boolean {
        if (songs.view?.query?.isBlank() != true || currentId !in remaining || !active() ||
            selected.value != null || CueAlbumSequence.hasSelection()) return false
        val index = songs.startIndex(currentId, null, emptySet()) ?: return false
        if (songs.rows[index].wholeSource != null) return false
        val expected = hashSetOf<String>()
        var expanded = false
        for (row in songs.rows) {
            if (row.visibilityKey != null && row.visibilityKey in restored) expanded = true
            else if (row.wholeSource == null) expected.add(row.source.id)
        }
        if (!expanded || expected != remaining) return false
        val cursor = Cursor(songs.rows, index, active, play, songs)
        cursor.hasReachedSource(true)
        return selected.compareAndSet(null, cursor)
    }

    fun inSongs(): Boolean = selected.value?.let { it.songs != null && it.active() } == true

    private fun begin(cursor: Cursor, switchSource: Boolean, replaceQueue: Boolean) {
        pendingImport.set(null)
        selected.value = cursor
        try {
            checkNotNull(cursor.play)(cursor.row, switchSource, replaceQueue)
        } catch (error: Throwable) {
            selected.compareAndSet(cursor, null)
            throw error
        }
    }

    fun remember(rows: List<OrderedSong>, index: Int, active: () -> Boolean, play: (OrderedSong, Boolean, Boolean) -> Unit) {
        pendingImport.set(null)
        selected.value = Cursor(rows, index, active, play)
    }

    fun startWholeFile(source: AlbumHookTarget.Track, artist: String? = null, active: () -> Boolean) {
        pendingImport.set(null)
        selected.value = Cursor(listOf(OrderedSong(source, null, artist)), 0, active, play = null)
    }

    fun sourceChanged(id: String?, audio: Path?) {
        // Rebuilding the host queue can briefly emit no current media.
        if (id == null && audio == null) return
        matchingCursor(id, audio)
    }

    private fun matchingCursor(id: String?, audio: Path?): Cursor? {
        val cursor = selected.value ?: return null
        if (!cursor.active()) return null
        val matches = cursor.matches(id, audio)
        if (cursor.hasReachedSource(matches) && !matches && (id != null || audio != null)) {
            if (selected.compareAndSet(cursor, null) && cursor.songs != null)
                CueSessionTrace.add("宿主换源 · 离开歌曲页队列 ${cursor.rows.size} 首")
        }
        return cursor.takeIf { matches }
    }

    fun current(mode: String?, id: String?, audio: Path?): Cursor? =
        matchingCursor(id, audio)?.takeIf { it.handles(mode) }

    fun ownsNavigation(mode: String?): Boolean =
        selected.value?.let { it.handles(mode) && it.active() } == true

    fun step(
        mode: String?, id: String?, audio: Path?, direction: Int,
        excluded: Set<String>, stop: () -> Unit
    ): Boolean {
        val cursor = current(mode, id, audio)
        if (!ownsNavigation(mode)) return false
        // During a source switch and at the first row, there is no native CUE mark to step to.
        if (cursor != null) advance(cursor, mode, direction, excluded, stop)
        return true
    }

    @JvmOverloads
    fun advance(
        cursor: Cursor, mode: String?, direction: Int,
        excluded: Set<String>, stop: () -> Unit, segmentEnded: Boolean = false, atFileEnd: Boolean = false,
        random: Random = Random.Default
    ): Boolean {
        val play = cursor.play ?: return false
        if (!cursor.active() || selected.value !== cursor || !cursor.handles(mode)) return false
        val shuffle = cursor.songs?.takeIf { mode == "Random" }
        val previous = if (shuffle != null && direction < 0) cursor.history.indexOfLast {
            shuffle.available(it, cursor.index, excluded)
        } else -1
        val next = when {
            shuffle == null -> nextOrderedSong(cursor.rows, cursor.index, direction, mode == "Circle", excluded)
            previous >= 0 -> cursor.history[previous]
            else -> shuffle.choose(cursor.index, excluded, random)
                ?: cursor.index.takeIf { shuffle.isCandidate(it, excluded) }
        }
        if (next == null) {
            if (direction < 0) return false
            stop()
            return true
        }
        val history = when {
            shuffle == null -> emptyList()
            previous >= 0 -> cursor.history.take(previous)
            // A reverse draw must not manufacture a new Previous entry pointing back
            // at the song we just left. Also discard any unreachable history tail.
            direction < 0 -> emptyList()
            else -> cursor.history.takeLast(127) + cursor.index
        }
        val target = Cursor(cursor.rows, next, cursor.active, play, cursor.songs, history)
        if (!selected.compareAndSet(cursor, target)) return false
        val sameSource = target.row.source.id == cursor.row.source.id
        val nextCue = target.row.cue
        val contiguous = segmentEnded && sameSource && nextCue != null && cursor.row.cue?.endMs == nextCue.startMs
        try {
            if (!contiguous) play(target.row, atFileEnd || !sameSource, false)
            if (shuffle != null) {
                val kind = if (target.row.cue == null) "普通" else "分轨"
                val action = when {
                    atFileEnd || segmentEnded -> "自然结束"
                    direction < 0 -> "上一首"
                    else -> "下一首"
                }
                val choice = if (previous >= 0) "历史回退" else "随机抽取"
                val mark = when {
                    atFileEnd -> CueSessionTrace.Mark.FILE_END
                    segmentEnded -> CueSessionTrace.Mark.SEGMENT_END
                    else -> null
                }
                val detail = when (mark) {
                    CueSessionTrace.Mark.FILE_END -> if (cursor.row.cue == null) " 来源=普通文件结束" else " 来源=分轨文件结束"
                    CueSessionTrace.Mark.SEGMENT_END -> if (contiguous) " 来源=分轨边界 衔接=连续" else " 来源=分轨边界 衔接=切换"
                    else -> ""
                }
                CueSessionTrace.add("$action · $choice 候选=${shuffle.candidateCount(excluded)} 目标=$kind 历史=${history.size}$detail", mark)
            }
        } catch (error: Throwable) {
            selected.compareAndSet(target, cursor)
            throw error
        }
        return true
    }
}

internal fun nextOrderedSong(
    rows: List<OrderedSong>, current: Int, direction: Int, loop: Boolean, excluded: Set<String>
): Int? {
    if (current !in rows.indices || direction !in listOf(-1, 1)) return null
    var index = current
    repeat(rows.size) {
        index += direction
        if (index !in rows.indices) {
            if (!loop) return null
            index = if (direction > 0) 0 else rows.lastIndex
        }
        if (!rows[index].removed(excluded)) return index
    }
    return null
}
