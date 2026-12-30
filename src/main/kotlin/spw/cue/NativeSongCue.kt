package spw.cue

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.internal.ComposableLambda
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.EventQueue
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.WeakHashMap

@OptIn(UnstableSpwWorkshopApi::class)
internal class NativeSongCue(
    private val target: SongHookTarget,
    private val hideWholeTrack: () -> Boolean,
    private val active: () -> Boolean,
    private val diagnostics: SongPageDiagnostics,
    private val visibility: SongVisibility?,
    private val currentTrack: @Composable () -> CueTrack?
) {
    private data class Song(
        val key: String,
        val visibilityKey: String,
        val source: AlbumHookTarget.Track,
        val track: CueTrack,
        val artist: String,
        val wholeArtist: String?,
        val album: String,
        val artwork: SongArtwork,
        val fileDuration: Long,
        val trackDuration: Long,
        val removalSource: CueRemovalSource
    )

    private data class FilterInput(
        val entities: List<*>,
        val original: Any,
        val sort: Any,
        val grouped: Boolean,
        val query: String
    )

    private data class ProjectedTrack(val entity: Any, val song: Song)

    private data class Indexed(
        val catalogue: CueSongSources,
        val sources: Map<Any, List<ProjectedTrack>>,
        val songs: Map<String, Song>,
        val cues: Map<Path, LocatedCue>,
        val matchedSources: Int,
        val matchedTracks: Int
    )
    private sealed interface RowPlan {
        data class Original(
            val index: Int, val artwork: SongArtwork?, val sourceId: String, val unprojectedWave: Any? = null
        ) : RowPlan
        data class Cue(val song: Song, val playbackIndex: Int) : RowPlan
    }
    private data class GroupPlan(val nativeCount: Int, val rows: List<RowPlan>)
    private data class LocateRow(val key: String, val track: CueTrack?)
    private class RenderingGroups(val projection: SongGroups, groups: List<Any>) : List<Any> by groups

    private class SongGroups(
        private val groups: List<Any>,
        nativeRows: List<Any>,
        val selectableGroups: List<Any>,
        val entries: List<GroupPlan>,
        val playbackRows: List<OrderedSong>,
        val playbackTracks: List<AlbumHookTarget.Track>,
        val artistPage: Boolean = false
    ) : List<Any> by groups {
        // The host's click callback retains this list, including the projection it actually rendered.
        val renderingGroups = RenderingGroups(this, nativeRows)
        val songOrder: CueSongOrder.Songs
        private val hasUnsplitImages: Boolean
        val visibleCueTracks: Map<String, List<CueTrack>>
        val selectionEntries: Map<String, String>
        val cueKeys: Set<String>
        private val locateRows: Map<String, List<LocateRow>>

        init {
            val tracks = mutableMapOf<String, MutableList<CueTrack>>()
            val selection = mutableMapOf<String, String>()
            val locations = mutableMapOf<String, MutableList<LocateRow>>()
            for (group in entries) {
                for (row in group.rows) {
                    when (row) {
                        is RowPlan.Cue -> {
                            val song = row.song
                            tracks.getOrPut(song.source.id, ::mutableListOf).add(song.track)
                            selection[song.key] = song.visibilityKey
                            locations.getOrPut(song.source.id, ::mutableListOf).add(LocateRow(song.key, song.track))
                        }
                        is RowPlan.Original -> if (row.artwork != null) {
                            // Remains a CUE image even when the last segment disappeared from this view.
                            tracks.getOrPut(row.sourceId, ::mutableListOf)
                            locations.getOrPut(row.sourceId, ::mutableListOf).add(LocateRow(row.sourceId, null))
                        }
                    }
                }
            }
            songOrder = CueSongOrder.Songs(playbackRows, tracks.keys)
            hasUnsplitImages = tracks.values.any { it.isEmpty() }
            visibleCueTracks = tracks
            selectionEntries = selection
            cueKeys = selection.keys
            locateRows = locations
        }

        private class FilteredQueue(val exclusions: Set<String>, val sources: List<AlbumHookTarget.Track>)
        @Volatile private var filtered: FilteredQueue? = null

        // A retained callback can outlive a removal. Keep the physical queue consistent
        // with playable segments without rebuilding it on every subsequent click.
        fun playbackScope(excluded: Set<String>): List<AlbumHookTarget.Track> {
            if (excluded.isEmpty()) return playbackTracks
            filtered?.takeIf { it.exclusions === excluded }?.let { return it.sources }
            if (!hasUnsplitImages && !songOrder.affectedBy(excluded)) return playbackTracks
            val allowed = hashSetOf<String>()
            for (song in playbackRows) {
                if (song.source.id in visibleCueTracks && !song.removed(excluded)) allowed.add(song.source.id)
            }
            val kept = playbackTracks.filter { it.id !in visibleCueTracks || it.id in allowed }
            val scope = if (kept.size == playbackTracks.size) playbackTracks else SongPlaybackList(kept)
            filtered = FilteredQueue(excluded, scope)
            return scope
        }

        fun locateKey(id: String, playing: CueTrack?): String? =
            locateRows[id]?.firstOrNull { if (playing == null) it.track == null else playing.matchesPlaybackTrack(it.track) }
                ?.key
        // Success uses structural equality. Searches with the same source file can show different rows.
        override fun equals(other: Any?): Boolean =
            other is SongGroups && groups == other.groups && entries == other.entries && artistPage == other.artistPage

        override fun hashCode(): Int = 31 * (31 * groups.hashCode() + entries.hashCode()) + artistPage.hashCode()
    }
    private data class ScopeCall(val method: Method, val args: Array<Any?>)
    private class LocateLayout(val groups: SongGroups, val rows: SongLocateLayout)

    private var indexed: WeakReference<List<*>> = WeakReference(null)
    @Volatile private var indexedCues: Indexed? = null
    private val parsedCues = CueDiscovery.ParsedCueCache()
    private data class ArtistIndex(val entities: List<*>, val revision: Long, val library: Indexed)
    @Volatile private var artistIndex: ArtistIndex? = null
    // Preserve rapid off/on requests even when a StateFlow collector skips the intermediate value.
    private data class Activation(val enabled: Boolean, val revision: Long = 0)
    private val mount = MutableStateFlow(Activation(false))
    private val automaticEnabled = MutableStateFlow(Activation(false))
    @Volatile private var diagnosing = false
    @Volatile private var callbacksVerified = false
    private class CallbackCheck {
        var filter = false
        var list = false
    }
    private val callbackCheck = ThreadLocal<CallbackCheck>()
    private val latestInput = MutableStateFlow<FilterInput?>(null)
    @Volatile private var observedSource = WeakReference<StateFlow<*>>(null)
    private val pageState = MutableStateFlow<MutableStateFlow<Any>?>(null)
    private data class Publication(
        val flow: MutableStateFlow<Any>, val input: FilterInput, val hideWhole: Boolean,
        val excluded: Set<String>, val revision: Long, val value: Any
    )
    private val publishLock = Any()
    private val refreshRevision = MutableStateFlow(0L)
    private val pendingRefresh = mutableSetOf<String>()
    private var publication: Publication? = null
    @Volatile private var bookletSongs: SongGroups? = null
    private val songsOwner = Any()
    private fun FilterInput.view(queryText: String = query) = CueSongOrder.View(songsOwner, sort, grouped, queryText)

    // Protected by publishLock. An explicit drag can finish before or after the host updates its
    // list. Wait for a committed projection containing the restored keys, not a timer or row count.
    private val awaitingImport = hashSetOf<String>()
    private var restoredRevision = -1L
    private var rawRows = WeakReference<Any>(null)
    private var rawOrder: SongGroups? = null
    private var rawView: CueSongOrder.View? = null

    private fun publishedSongs(groups: SongGroups) {
        rawOrder = null
        if (awaitingImport.isEmpty()) return
        val restored = awaitingImport.filterTo(hashSetOf(), groups.songOrder::includes)
        if (restored.isEmpty()) return
        awaitingImport.removeAll(restored)
        restoredRevision = groups.songOrder.revision
        val play = playVisibleSong(groups)
        val summary = "歌曲页 ${groups.playbackRows.size} 首 · 音源 ${groups.playbackTracks.size} 个"
        // Reuse paths already resolved by the scanner, including SPW file addresses
        // with unescaped spaces and brackets. Do not resolve filesystem paths on audio callbacks.
        val paths = indexedCues?.catalogue?.all.orEmpty().associate { it.id to it.audio }
        CueSongOrder.watchImport(groups.songOrder, restored, { active() && mount.value.enabled },
            { track -> paths[track.id] }, play) { status ->
            diagnostics.reimport = "$summary · $status"
            CueSessionTrace.add(status)
        }
        val linked = CueSongOrder.reconnect(groups.songOrder, visibility?.playbackExclusions().orEmpty(), play, restored)
        val status = when {
            linked -> "已同步当前播放列表"
            recoverRandomQueue(groups, restored, paths) -> "已接回原生随机队列"
            else -> "已恢复歌曲页，未改动当前播放范围"
        }
        diagnostics.reimport = "$summary · $status"
        CueSessionTrace.add("$summary · $status", CueSessionTrace.Mark.RESTORE)
    }

    private fun recoverRandomQueue(groups: SongGroups, restored: Set<String>, paths: Map<String, Path>): Boolean {
        if (groups.songOrder.view?.query?.isBlank() != true || CueSongOrder.inSongs()) return false
        return try {
            val snapshot = target.playback.randomQueue() ?: return false
            val now = LibraryProbe.current() ?: return false
            val ids = snapshot.sources.mapTo(hashSetOf()) { it.id }
            if (ids.size != snapshot.sources.size || ids.size >= groups.playbackTracks.size) return false
            val item = snapshot.sources.singleOrNull { it.id == now.id } ?: return false
            if (item.audio == null || item.audio != LibraryProbe.pathOf(now)) return false
            val index = groups.songOrder.startIndex(now.id, null, emptySet()) ?: return false
            if (paths[groups.playbackRows[index].source.id] != item.audio ||
                snapshot.sources.any { it.audio == null || paths[it.id] != it.audio }) return false
            CueSongOrder.recoverNativeShuffle(groups.songOrder, restored, ids, now.id, active, playVisibleSong(groups))
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    private fun playbackGroups(input: Any?): SongGroups? {
        val displayed = songStartGroups(groupsForDrawing(input))
        if (input == null || displayed?.artistPage == true) return displayed
        return synchronized(publishLock) {
            val raw = input === rawRows.get()
            val prior = displayed ?: rawOrder?.takeIf { raw }
            val view = prior?.songOrder?.view ?: rawView?.takeIf { raw } ?: return@synchronized prior
            val latest = publication?.takeIf { it.flow.value === it.value && it.flow === pageState.value }
                ?.let { songStartGroups(target.groupEntities(it.value)) }
            // A retained toolbar can still hold the two ordinary rows after the new list is visible.
            if (latest != null && latest.songOrder.view == view && restoredRevision >= 0 &&
                latest.songOrder.revision == restoredRevision &&
                (prior == null || prior.songOrder.revision < restoredRevision)) latest else prior
        }
    }

    fun bookletLibraryIds(): List<String>? = bookletSongs?.takeIf { active() && mount.value.enabled }
        ?.playbackScope(visibility?.playbackExclusions().orEmpty())?.map { it.id }

    fun resumeBookletLibrary(id: String, frame: Long?) {
        val songs = bookletSongs?.takeIf { active() && mount.value.enabled } ?: return
        val index = CueBookletLink.indexOf(songs.playbackRows, id, frame)
        if (index >= 0 && !songs.playbackRows[index].removed(visibility?.playbackExclusions().orEmpty())) {
            CueSongOrder.resumeSongs(songs.songOrder, index, active, playVisibleSong(songs))
        }
    }

    private val failedProjection = mutableStateOf<FilterInput?>(null)
    private val locateLayouts = WeakHashMap<LazyListState, MutableStateFlow<LocateLayout?>>()
    @Volatile private var locateBinding: NativeSongLocate? = null
    private val previewScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var observedGroups = WeakReference<List<*>>(null)
    private val seekLock = Mutex()
    private val visibilityWrites = Dispatchers.IO.limitedParallelism(1)

    fun refreshAlbum(trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        synchronized(publishLock) {
            pendingRefresh.addAll(trackIds)
            refreshRevision.value++
        }
    }

    fun restoreHiddenSongs(entries: Set<String>?) {
        val store = visibility ?: return
        changeVisibility {
            store.restoreHidden(entries)
        }
    }

    @Volatile private var importReady = false

    // Review only actual physical rows in the Songs catalogue, never the filtered result.
    // A cached split alone cannot authorize removal after a CUE was edited or moved.
    private fun exhaustedSources(): Map<Path, CueRemovalSource> {
        val library = checkNotNull(indexedCues) { "请先打开歌曲页并等待分轨显示" }
        val removed = visibility?.recovery?.value?.removedFromLibrary.orEmpty()
        val candidates = linkedMapOf<Path, CueRemovalSource>()
        val duplicates = hashSetOf<Path>()
        for ((_, rows) in library.sources) {
            val song = rows.first().song
            val path = song.track.audio
            if (song.removalSource.exhausted(removed) && candidates.put(path, song.removalSource) != null)
                duplicates.add(path)
        }
        candidates.keys.removeAll(duplicates)
        if (candidates.isEmpty()) return emptyMap()
        val fresh = CueDiscovery.findAll(candidates.keys, active = active)
        return candidates.filter { (path, source) ->
            Files.isRegularFile(path) && Files.isReadable(path) &&
                fresh[path]?.sheet?.tracks?.filter { it.audio == path }?.map(SongVisibility::key) == source.keys
        }
    }

    suspend fun reviewCleanup(previous: CueCleanup? = null): CueCleanup {
        val menu = checkNotNull(target.selection?.songMenu?.takeIf { importReady && selectionReady }) {
            "椒盐移除或重新导入接口不可用，未修改曲库"
        }
        val input = checkNotNull(latestInput.value) { "请先打开歌曲页并等待分轨显示" }
        val revision = refreshRevision.value
        val removed = visibility?.recovery?.value?.removedFromLibrary
        val index = indexedCues
        val review = withContext(Dispatchers.IO) { CueCleanup(exhaustedSources()) }
        check(active() && mount.value.enabled && importReady && target.selection.songMenu === menu &&
            input === latestInput.value && indexed.get() === input.entities && index === indexedCues &&
            revision == refreshRevision.value && removed === visibility?.recovery?.value?.removedFromLibrary) {
            "歌曲页正在更新，请等待分轨显示后重新检查"
        }
        if (previous != null) previous.submit(review, menu::removeReviewedSources)
        return review
    }

    fun restoreImportedTracks(tracks: List<Any>) {
        val store = visibility ?: return
        CueSessionTrace.add("导入回调 音源=${tracks.size}")
        changeVisibility {
            val removed = store.recovery.value.removedFromLibrary
            if (removed.isEmpty()) return@changeVisibility
            val sources = catalogue(tracks).all
            val audio = sources.map { it.audio }.distinct()
                .filter { Files.isRegularFile(it) && Files.isReadable(it) }
            val matches = CueDiscovery.findAll(audio, active = active)
            val keys = hashSetOf<String>()
            val rowKeys = hashSetOf<String>()
            for ((_, id, path) in sources) {
                for (segment in matches[path]?.sheet?.tracks.orEmpty()) {
                    if (segment.audio != path) continue
                    val key = SongVisibility.key(segment)
                    if (key in removed) {
                        keys.add(key)
                        rowKeys.add(cueRowKey(id, segment.number))
                    }
                }
            }
            CueSessionTrace.add("导入匹配 分轨=${keys.size} 移除记录=${removed.size}", CueSessionTrace.Mark.IMPORT)
            if (keys.isNotEmpty() && active()) {
                publishRecovery(store, keys, rowKeys, audio) { store.restoreRemoved(keys) }
                refreshAlbum(tracks.map(target::id))
            }
        }
    }

    // Called from album inspection or the management worker, never the AWT event thread.
    @JvmOverloads
    fun recoverAlbum(plan: AlbumRecovery, automatic: Boolean = false) {
        val store = checkNotNull(visibility) { "尚未读取移除记录" }
        kotlinx.coroutines.runBlocking(visibilityWrites) {
            check(active()) { "会话已结束" }
            publishRecovery(store, plan.keys, plan.rows.values.toSet(), plan.files.keys) {
                store.recoverAlbum(plan, automatic)
            }
            val action = if (automatic) "旧记录自动恢复" else "专辑恢复"
            CueSessionTrace.add("$action 音源=${plan.files.size} 分轨=${plan.keys.size}", CueSessionTrace.Mark.IMPORT)
        }
    }

    private fun publishRecovery(
        store: SongVisibility, keys: Set<String>, rowKeys: Set<String>, audio: Collection<java.nio.file.Path>,
        commit: () -> Unit
    ) {
        clearCueSelection(rowKeys)
        check(active()) { "会话已结束" }
        audio.forEach(FolderCover.shared::invalidateSong)
        // Register the import before publishing visibility. A fast collector can
        // otherwise commit all restored rows before it learns that they were imported.
        val visibleKeys = keys - store.recovery.value.hiddenInSongs
        synchronized(publishLock) {
            awaitingImport.addAll(visibleKeys)
            diagnostics.reimport = "已恢复 ${keys.size} 条分轨记录，等待歌曲页更新"
        }
        try {
            commit()
        } catch (failure: Throwable) {
            synchronized(publishLock) { awaitingImport.removeAll(visibleKeys) }
            throw failure
        }
    }

    private fun clearCueSelection(rowKeys: Set<String>) {
        val selection = target.selection ?: return
        if (!selectionReady || rowKeys.isEmpty()) return
        // Clear the host selection before a reimport can publish the same row keys again.
        EventQueue.invokeAndWait {
            if (selectionReady && active()) selection.deselectCueRows(rowKeys)
        }
    }

    private fun changeVisibility(change: () -> Unit) =
        previewScope.launch(visibilityWrites) {
            if (!active()) return@launch
            try {
                change()
            } catch (error: Exception) {
                if (active()) WorkshopApi.ui.toast(error.message ?: "无法保存歌曲页隐藏记录", WorkshopApi.Ui.ToastType.Warning)
            }
        }

    @Volatile private var selectionReady = false
    private val cueMenuEntries = WeakHashMap<Any, CueMenuEntry>()
    private val keyboardKeys by lazy { NativeSongKeyboardKeys(target.itemBatch) }
    private val rangeSelection by lazy {
        target.selection?.let { NativeSongRange.resolve(target.listBuilder, it.stateType) }
    }

    fun startDiagnostics(onUpdated: () -> Unit) {
        stopMount()
        diagnosing = false
        verifyCallbacks()
        diagnostics.registration = if (callbacksVerified) {
            "只读诊断已开启"
        } else {
            "只读诊断已开启 · 自检未通过 · 试挂载关闭"
        }

        latestInput.value?.let { diagnostics.pendingCachedInput(it.entities.size) }
        diagnosing = true
        synchronized(publishLock) {
            if (automaticEnabled.value.enabled && callbacksVerified) {
                diagnostics.registration = "歌曲页分轨自动显示已启用"
                mount.value = Activation(true, mount.value.revision + 1)
                onUpdated()
                return
            }
        }
        val input = latestInput.value
        if (input != null) {
            previewScope.launch {
                inspect(input, hideWholeTrack(), apply = false, cached = true)
                onUpdated()
            }
        }
    }

    private fun verifyCallbacks() {
        val sample = CallbackCheck()
        callbackCheck.set(sample)
        try {
            val filter = checkCallback("筛选") { target.probeFilter(); sample.filter }
            val list = checkCallback("列表") { target.probeList(); sample.list }
            callbacksVerified = filter.first && list.first
            diagnostics.selfCheck = "${filter.second} · ${list.second}"
        } finally {
            callbackCheck.remove()
        }
    }

    fun setAutomatic(enabled: Boolean) {
        synchronized(publishLock) {
            if (automaticEnabled.value.enabled == enabled) return
            automaticEnabled.value = Activation(enabled, automaticEnabled.value.revision + 1)
            if (enabled) {
                diagnostics.registration = "已启用歌曲页自动显示 · 等待歌曲页数据"
            } else {
                stopMount()
                diagnosing = false
                diagnostics.automaticStopped()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun watchAutomatic() {
        automaticEnabled.flatMapLatest { request ->
            if (!request.enabled) {
                emptyFlow()
            } else {
                combine(pageState.filterNotNull(), latestInput.filterNotNull()) { _, _ -> request }.take(1)
            }
        }.collect { request ->
            if (!active() || automaticEnabled.value !== request) return@collect
            verifyCallbacks()
            if (!callbacksVerified) {
                diagnostics.registration = "歌曲页自动显示自检未通过"
                return@collect
            }
            synchronized(publishLock) {
                if (!active() || automaticEnabled.value !== request) return@collect
                diagnosing = true
                diagnostics.registration = "歌曲页分轨自动显示已启用"
                diagnostics.awaitingMount()
                mount.value = Activation(true, mount.value.revision + 1)
            }
        }
    }

    private fun checkCallback(name: String, check: () -> Boolean): Pair<Boolean, String> = try {
        if (check()) true to "$name 已收到回调" else false to "$name 未收到回调"
    } catch (error: Exception) {
        false to "$name 自检失败（${error.cause?.message ?: error.message ?: error.javaClass.simpleName}）"
    } catch (error: LinkageError) {
        false to "$name 自检不兼容（${error.javaClass.simpleName}）"
    }

    fun enableMount() {
        check(callbacksVerified) { "筛选和列表的空输入自检都通过后才能试挂载" }
        check(diagnostics.canMount) { "请先等诊断记录到可用分轨" }
        check(observedSource.get() == null || pageState.value != null) { "宿主歌曲页状态流不兼容" }
        diagnostics.awaitingMount()
        mount.value = Activation(true, mount.value.revision + 1)
    }

    fun install(): AutoCloseable {
        val registrar = WorkshopApi.hookRegistrar
        val builder = target.listBuilder
        val list = registrar.hookMethod(builder.declaringClass.name, builder.name, builder.parameterTypes.map { it.name }, 50) {
            before { beforeList(it) }
        }
        val filter = try {
            val method = target.filter
            registrar.hookMethod(method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, 50) {
                before {
                    if (active() && callbackCheck.get() == null) diagnostics.filterEntered()
                }
                after { afterFilter(it) }
            }
        } catch (error: Throwable) {
            list.close()
            throw error
        }
        val state = try {
            val method = target.stateFlow
            registrar.hookMethod(method.declaringClass.name, method.name, emptyList(), 50) {
                after { call ->
                    if (active() && !call.isOriginalSkipped && call.throwable == null) {
                        val source = call.result as? StateFlow<*>
                        if (source != null) observePageState(source)
                    }
                }
            }
        } catch (error: Throwable) {
            try { filter.close() } finally { list.close() }
            throw error
        }
        val locate = target.selection?.let {
            try {
                NativeSongLocate.resolve(target.nativeList)
            } catch (error: Exception) {
                diagnostics.failed("接入歌曲页定位", error)
                null
            } catch (error: LinkageError) {
                diagnostics.failed("接入歌曲页定位", error)
                null
            }
        }
        val selection = target.selection?.let { binding ->
            try {
                installSelection(binding, locate)
            } catch (error: Exception) {
                diagnostics.failed("接入歌曲页选择", error)
                null
            } catch (error: LinkageError) {
                diagnostics.failed("接入歌曲页选择", error)
                null
            }
        }
        val orderedStarts = try {
            installOrderedStarts()
        } catch (error: Exception) {
            diagnostics.failed("接入歌曲页点播", error)
            null
        } catch (error: LinkageError) {
            diagnostics.failed("接入歌曲页点播", error)
            null
        }
        val locateHook = try {
            if (selection != null && locate != null) installLocate(locate).also { locateBinding = locate } else null
        } catch (error: Exception) {
            diagnostics.failed("接入歌曲页定位", error)
            null
        } catch (error: LinkageError) {
            diagnostics.failed("接入歌曲页定位", error)
            null
        }
        val importHook = if (visibility == null) null else try {
            NativeSongImport.install(::restoreImportedTracks)
        } catch (error: Exception) {
            diagnostics.failed("接入曲库重新导入", error)
            null
        } catch (error: LinkageError) {
            diagnostics.failed("接入曲库重新导入", error)
            null
        }
        var creditHook: AutoCloseable? = null
        val artist = try {
            val binding = ArtistSongTarget.resolve(target.nativeList)
            val artistSongs = NativeArtistSongs(
                binding, active,
                automaticEnabled.map { it.enabled }, hideWholeTrack,
                visibility?.hidden ?: flowOf(emptySet()), refreshRevision,
                { groups, hide, excluded, search ->
                    if (search != null && binding.search != null) projectArtistSearch(binding.search, search, hide, excluded)
                    else projectArtistGroups(groups, hide, excluded)
                },
                { diagnostics.artistPage = it }
            )
            artistSongs.install().also {
                diagnostics.artistPage = "已注册，等待艺术家歌曲列表"
                if (binding.search?.byResult == true) {
                    creditHook = try {
                        val credits = ArtistCreditBinding.resolve(binding.stateGetter.declaringClass)
                        NativeArtistCredits(credits, target, previewScope, automaticEnabled.map { it.enabled },
                            visibility?.hidden ?: flowOf(emptySet()), refreshRevision, active,
                            { diagnostics.artistCredits = it }).let { panel ->
                            panel.install().also { artistSongs.credits = panel }
                        }
                    } catch (e: Exception) {
                        diagnostics.artistCredits = "注册失败 · ${e.javaClass.simpleName}"
                        null
                    } catch (e: LinkageError) {
                        diagnostics.artistCredits = "宿主接口不兼容 · ${e.javaClass.simpleName}"
                        null
                    }
                }
            }
        } catch (error: Exception) {
            diagnostics.artistPage = "注册失败：${error.message ?: error.javaClass.simpleName}"
            null
        } catch (error: LinkageError) {
            diagnostics.artistPage = "宿主接口不兼容：${error.javaClass.simpleName}"
            null
        }
        importReady = importHook != null
        previewScope.launch { watchMount() }
        previewScope.launch { watchAutomatic() }
        previewScope.launch { watchExistingSongState() }
        return AutoCloseable {
            runCatching { creditHook?.close() }
            runCatching { artist?.close() }
            importReady = false
            runCatching { importHook?.close() }
            locateBinding = null
            runCatching { locateHook?.close() }
            runCatching { orderedStarts?.close() }
            stopMount()
            previewScope.cancel()
            latestInput.value = null
            pageState.value = null
            try {
                selection?.close()
            } finally {
                try { state.close() } finally {
                    try { filter.close() } finally { list.close() }
                }
            }
        }
    }

    private fun installLocate(locate: NativeSongLocate): AutoCloseable {
        val host = HostCurrentPlayback()
        val bar = locate.scrollbar
        return WorkshopApi.hookRegistrar.afterComposable(
            bar.declaringClass.name, bar.name, locate.caller.name,
            bar.parameterTypes.takeWhile { it != Composer::class.java }.map { it.name }, 50
        ) { call ->
            val scope = call.arguments[0] as? BoxScope
            val state = call.arguments[1] as? LazyListState
            if (active() && state != null && scope != null) {
                val layouts = remember(state) { layoutFor(state) }
                val padding = call.arguments[2] as? Modifier ?: Modifier
                CueLocateButton(layouts, state, locate, host, with(scope) {
                    Modifier.align(Alignment.BottomEnd).then(padding).padding(end = 16.dp, bottom = 16.dp)
                })
            }
        }
    }

    private fun layoutFor(state: LazyListState): MutableStateFlow<LocateLayout?> =
        synchronized(locateLayouts) { locateLayouts.getOrPut(state) { MutableStateFlow(null) } }

    private fun groupsForDrawing(groups: Any?): Any? {
        if (groups is SongGroups || !active() || !mount.value.enabled) return groups
        val input = latestInput.value ?: return groups
        // The host can publish its raw groups before the background CUE projection is ready.
        if (failedProjection.value === input || target.groupEntities(input.original) !== groups) return groups
        val previous = synchronized(publishLock) { publication } ?: return groups
        // Two imports can have the same native count but refer to entirely different discs.
        // Reuse rows (and their selection keys) only for an unchanged source list and CUE revision.
        if (previous.flow !== pageState.value || previous.revision != refreshRevision.value ||
            previous.input.sort != input.sort ||
            previous.input.grouped != input.grouped || previous.input.query != input.query ||
            previous.hideWhole != hideWholeTrack() || previous.excluded != visibility?.hidden?.value.orEmpty() ||
            target.count(previous.input.original) != target.count(input.original) ||
            previous.input.entities != input.entities
        ) return groups
        return target.groupEntities(previous.value)
    }

    @Composable
    private fun CueLocateButton(
        layouts: StateFlow<LocateLayout?>, state: LazyListState, locate: NativeSongLocate,
        host: HostCurrentPlayback, modifier: Modifier
    ) {
        val item = host.current.collectAsState().value ?: return
        val id = host.id.invoke(item) as? String ?: return
        val playing = currentTrack()
        val layout = layouts.collectAsState().value
        val key = remember(layout, id, playing) { layout?.groups?.locateKey(id, playing) }
        var requestedKey by remember(state, item, playing) { mutableStateOf<String?>(null) }
        val request = requestedKey
        val offset = with(LocalDensity.current) { -36.dp.roundToPx() }
        LaunchedEffect(state, item, playing, request, offset) {
            if (request != null) {
                locateSong(layouts, state, request, offset) { active() && host.current.value === item }
                requestedKey = null
            }
        }
        if (key != null) locate.Button(modifier) { requestedKey = key }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun locateSong(
        layouts: StateFlow<LocateLayout?>, state: LazyListState, key: String, offset: Int, stillPlaying: () -> Boolean
    ) {
        withTimeoutOrNull(2_000L) {
            layouts.transformLatest { layout ->
                val index = layout?.rows?.indexOf(key) ?: return@transformLatest
                snapshotFlow { !state.isScrollInProgress && layout.rows.matches(state.layoutInfo) }.first { it }
                val measured = state.layoutInfo
                if (layouts.value !== layout || !stillPlaying() ||
                    state.isScrollInProgress || !layout.rows.matches(measured)
                ) return@transformLatest
                val delta = layout.rows.visibleRevealDelta(measured, key, -offset)
                // Relative scrolling keeps the measured row and its neighbors composed.
                when (delta) {
                    null -> state.scrollToItem(index, offset)
                    0 -> Unit
                    else -> state.scrollBy(delta.toFloat())
                }
                emit(Unit)
            }.first()
        }
    }

    private fun installOrderedStarts(): AutoCloseable {
        val hooks = mutableListOf<AutoCloseable>()
        try {
            for (method in target.orderedStartCallbacks()) {
                hooks += WorkshopApi.hookRegistrar.hookMethod(
                    method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, 50
                ) { before { beforeOrderedStart(it) } }
            }
        } catch (error: Throwable) {
            hooks.asReversed().forEach { runCatching { it.close() } }
            throw error
        }
        return AutoCloseable { hooks.asReversed().forEach { runCatching { it.close() } } }
    }

    private fun beforeOrderedStart(call: MethodHookParam) {
        if (!active() || call.isOriginalSkipped) return
        try {
            // The newer Alpha captures the add-to-play flag before the clicked track.
            // Two-argument toolbar calls still carry the playback mode at index 1.
            val flagFirst = call.args.size == 3 && call.args[1] is Boolean
            val selection = call.args[if (flagFirst) 2 else 1]
            val mode = selection as? Enum<*>
            val displayed = playbackGroups(call.args.firstOrNull())
            val excluded = visibility?.playbackExclusions().orEmpty()
            val wholeIndex = if (mode == null) {
                val entity = checkNotNull(selection)
                val source = AlbumHookTarget.Track(target.id(entity), entity)
                val index = displayed?.songOrder?.startIndex(source.id, null, excluded)
                val row = index?.let { displayed.playbackRows[it] }
                if (row?.removed(excluded) == true) {
                    // Reject a stale click before it can replace the current playback cursor.
                    call.setResult(Unit)
                    return
                }
                CueAlbumSequence.clear()
                CueSongOrder.startWholeFile(source, row?.wholeArtist, active)
                index
            } else {
                CueAlbumSequence.clear()
                null
            }
            if (call.args.getOrNull(if (flagFirst) 1 else 2) == true) return
            val random = mode?.name == "Random"
            val ordered = CueSongOrder.isOrdered(mode?.name)
            if ((random || ordered) && displayed == null && excluded.isNotEmpty() && mount.value.enabled) {
                // A raw host refresh can temporarily expose only the physical images.
                val input = latestInput.value
                if (input != null && target.groupEntities(input.original) === call.args.firstOrNull() &&
                    synchronized(publishLock) { publication?.input !== input } && indexedCues?.songs?.isNotEmpty() != false) {
                    call.setResult(null)
                    WorkshopApi.ui.toast("正在更新分轨，请稍后再试", WorkshopApi.Ui.ToastType.Warning)
                    return
                }
            }
            // When the final disc disappears the native page has only ordinary songs. Keep
            // their Songs origin so a successful reimport can reconnect the active shuffle.
            val recovering = displayed?.songOrder?.view != null && excluded.isNotEmpty() &&
                (mode == null || random || ordered)
            val visible = orderedStartGroups(displayed) ?: displayed?.takeIf { recovering } ?: displayed?.takeIf {
                (random || ordered && excluded.isNotEmpty()) && !it.artistPage && (it.visibleCueTracks.isNotEmpty() ||
                    it.playbackRows.isEmpty() && excluded.isNotEmpty())
            }
            if (visible == null) {
                if (mode != null) CueSongOrder.clear()
                return
            }
            // Native groups deliberately omit virtual rows. Passing them to the host for Random
            // would start only ordinary files (or leave the previous album running for an empty list).
            // Consume Random before starting. Neither an empty draw nor a failed seek may
            // fall through to SPW's unfiltered, physical-file-only shuffle.
            val consume = random || ordered && excluded.isNotEmpty()
            if (consume) call.setResult(null)
            val index = if (mode == null) wholeIndex ?: return
                else visible.songOrder.startIndex(null, mode.name, excluded) ?: return
            mode?.let(target.playback::changeMode)
            beginOrderedPlayback(visible, index)
            if (!consume) call.setResult(if (mode == null) Unit else null)
        } catch (error: Exception) {
            diagnostics.failed("歌曲页点播", error)
        } catch (error: LinkageError) {
            diagnostics.failed("歌曲页点播", error)
        }
    }

    private fun songStartGroups(input: Any?): SongGroups? =
        (input as? SongGroups) ?: (input as? RenderingGroups)?.projection

    private fun orderedStartGroups(input: Any?): SongGroups? =
        songStartGroups(input)?.takeIf { !it.artistPage && it.cueKeys.isNotEmpty() }

    private fun beginOrderedPlayback(groups: SongGroups, index: Int) {
        CueAlbumSequence.clear()
        CueSongOrder.startSongs(groups.songOrder, index, active, play = playVisibleSong(groups))
    }

    private fun playVisibleSong(groups: SongGroups): (OrderedSong, Boolean, Boolean) -> Unit = { row, change, first ->
        val excluded = visibility?.playbackExclusions().orEmpty()
        if (!row.removed(excluded)) {
            target.playback.playAt(row.source, row.cue?.startMs ?: 0L, change, groups.playbackScope(excluded),
                replaceQueue = first, followSongs = true)
        }
    }

    // The host submits an unexpanded list while a new projection is being prepared. It is
    // not an instruction to deselect every CUE row. Never replay a saved set of checkboxes:
    // a manual deselection made during that gap must win.
    private fun selectionProjection(argument: Any?, previous: SongGroups?): SongGroups? {
        songStartGroups(groupsForDrawing(argument))?.let { incoming ->
            if (previous != null && previous !== incoming && !previous.artistPage &&
                previous.songOrder.view != null && previous.songOrder.view == incoming.songOrder.view) {
                // A delayed side effect from the two-row page can run after the user
                // has already started selecting on the restored twelve-row page.
                val latest = synchronized(publishLock) { publication }
                if (latest != null && latest.flow.value === latest.value &&
                    latest.flow === pageState.value &&
                    songStartGroups(target.groupEntities(latest.value)) === previous) return previous
            }
            return incoming
        }
        if (previous == null || !active() || !mount.value.enabled) return null
        if (argument === previous.selectableGroups) return previous
        if (previous.artistPage) return null
        val input = latestInput.value ?: return null
        if (failedProjection.value === input) return null
        // A retained Compose SideEffect can submit a fresh List instance or the native
        // backing of the rendered projection. Its identity is not a visibility signal.
        val native = target.groupEntities(input.original)
        if (argument !is List<*> || (argument !== native && argument != native &&
                argument != previous.selectableGroups && argument != previous.renderingGroups &&
                argument != previous)) return null
        val prior = synchronized(publishLock) { publication } ?: return null
        if (prior.flow !== pageState.value || prior.input.query != input.query ||
            songStartGroups(target.groupEntities(prior.value)) !== previous ||
            prior.excluded != visibility?.hidden?.value.orEmpty() || prior.hideWhole != hideWholeTrack()) return null
        // The selector needs the virtual entities even if the host re-sorts or updates
        // playback metadata. Do not carry them across a changed library or replacement file.
        if (prior.input.entities !== input.entities) {
            val old = prior.input.entities
            if (old.size != input.entities.size) return null
            val paths = old.filterNotNull().associate { target.id(it) to target.path(it) }
            if (paths.size != old.size || input.entities.any {
                    it == null || !paths.containsKey(target.id(it)) || paths[target.id(it)] != target.path(it)
                }) return null
        }
        return previous
    }

    private fun updateSelection(binding: NativeSongSelection, selector: Any, previous: SongGroups?, argument: Any?): SongGroups? {
        val projected = selectionProjection(argument, previous)
        if (projected == null) {
            // An interim raw list has no CUE entities by design. Defer pruning until
            // the real projection is ready. Removal and hide have their own committed state.
            if (previous != null && !previous.artistPage && mount.value.enabled && active() &&
                latestInput.value?.query == previous.songOrder.view?.query) {
                val blocked = visibility?.hidden?.value.orEmpty()
                if (blocked.isNotEmpty()) {
                    val available = previous.selectionEntries.filterValues { it !in blocked }
                    binding.reconcileCueKeys(selector, previous.selectionEntries, available)
                }
                return null
            }
            if (previous == null) return null
        }
        binding.reconcileCueKeys(selector, previous?.selectionEntries.orEmpty(), projected?.selectionEntries.orEmpty())
        return projected
    }

    private fun installSelection(binding: NativeSongSelection, locate: NativeSongLocate?): AutoCloseable {
        val menu = binding.guardBatchMenu(
            target::id,
            { track ->
                val store = visibility
                if (store == null || !active()) null else synchronized(cueMenuEntries) {
                    cueMenuEntries[track]?.takeUnless { it.key in store.hidden.value }
                }
            },
            { visibility?.playbackExclusions().orEmpty() },
            { entries -> visibility?.let { hideSelectedEntries(it, entries) } },
            { entries -> visibility?.let { removeSelectedEntries(it, entries) } }
        )
        val nativeGroups = WeakHashMap<Any, SongGroups>()
        val setter = binding.groupSetter
        val groups = try {
            WorkshopApi.hookRegistrar.hookMethod(setter.declaringClass.name, setter.name, listOf(List::class.java.name), 50) {
                before { call ->
                    val selector = call.thisObject ?: return@before
                    val argument = call.args[0]
                    synchronized(nativeGroups) {
                        if (call.isOriginalSkipped || !selectionReady) return@synchronized
                        val previous = nativeGroups[selector]
                        val projected = updateSelection(binding, selector, previous, argument)
                        if (projected == null && previous == null) return@synchronized
                        val layout = locate?.scrollState(selector)?.let(::layoutFor)
                        if (layout?.value?.groups != projected) layout?.value = null
                        if (projected == null) {
                            binding.state(selector)?.let { rangeSelection?.update(it, null) }
                            if (previous?.artistPage != false || !mount.value.enabled ||
                                previous.songOrder.view?.query != latestInput.value?.query) nativeGroups.remove(selector)
                        } else {
                            try {
                                call.args[0] = projected.selectableGroups
                                call.setResult(call.invokeOriginal())
                                nativeGroups[selector] = projected
                            } finally {
                                call.args[0] = argument
                            }
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            menu.close()
            throw error
        }
        selectionReady = true
        return AutoCloseable {
            synchronized(nativeGroups) {
                selectionReady = false
                try {
                    for ((selector, original) in nativeGroups) {
                        binding.state(selector)?.let { rangeSelection?.update(it, null) }
                        binding.removeHiddenCueKeys(selector, emptySet())
                        setter.invoke(selector, original.renderingGroups)
                    }
                } finally {
                    synchronized(locateLayouts) {
                        locateLayouts.values.forEach { it.value = null }
                        locateLayouts.clear()
                    }
                    try { groups.close() } finally { menu.close() }
                }
            }
        }
    }

    private fun observePageState(source: StateFlow<*>) {
        if (observedSource.get() === source) return
        try {
            val flow = source.mutableHostState()
            synchronized(publishLock) {
                if (!active()) return
                observedSource = WeakReference(source)
                if (pageState.value !== flow) {
                    restorePublication(resetImport = false)
                    pageState.value = flow
                }
            }
            if (flow == null) diagnostics.stateUnavailable()
        } catch (error: Exception) {
            diagnostics.failed("连接歌曲页状态", error)
        } catch (error: LinkageError) {
            diagnostics.failed("连接歌曲页状态", error)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun watchExistingSongState() {
        pageState.filterNotNull().flatMapLatest { flow -> flow.map { state -> flow to state } }
            .collect { (flow, state) -> adoptExistingSongState(flow, state) }
    }

    private fun adoptExistingSongState(flow: MutableStateFlow<Any>, state: Any) {
        if (!active() || latestInput.value != null) return
        try {
            val loaded = target.loadedUnfilteredSongs(state) ?: return
            synchronized(publishLock) {
                if (!active() || pageState.value !== flow || flow.value !== state || latestInput.value != null) return
                observedGroups = WeakReference(target.groupEntities(state))
                latestInput.value = FilterInput(loaded.tracks, state, loaded.sort, loaded.descending, "")
            }
        } catch (error: Exception) {
            diagnostics.failed("接手已有歌曲列表", error)
        } catch (error: LinkageError) {
            diagnostics.failed("接手已有歌曲列表", error)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun watchMount() {
        mount.flatMapLatest { request ->
            if (!request.enabled) emptyFlow() else pageState.filterNotNull().flatMapLatest { flow ->
                combine(
                    flow, latestInput, snapshotFlow(hideWholeTrack), visibility?.hidden ?: flowOf(emptySet()), refreshRevision
                ) { state, input, hideWhole, excluded, revision ->
                    if (input != null) mountCurrent(flow, state, input, hideWhole, excluded, revision)
                }
            }
        }.collect {}
    }

    private fun mountCurrent(
        flow: MutableStateFlow<Any>, state: Any, input: FilterInput, hideWhole: Boolean, excluded: Set<String>,
        revision: Long
    ) {
        val current = synchronized(publishLock) { publication }
        val ownsState = current?.flow === flow && current.value === state
        if (ownsState && current.input === input && current.hideWhole == hideWhole && current.excluded == excluded &&
            current.revision == revision
        ) return
        if (state != input.original && (!ownsState || current.input.original != input.original)) return

        val projected = inspect(input, hideWhole, apply = true, cached = false, excluded, revision)
        // Prepare a native-only fallback off the UI thread and outside the publication lock.
        val nativeOrder = if (projected === input.original && input.entities.isNotEmpty() &&
            visibility?.recovery?.value?.removedFromLibrary?.isNotEmpty() == true) {
            remap(input.original, emptyMap(), input.view(), revision)
        } else null
        synchronized(publishLock) {
            if (!active() || !mount.value.enabled || pageState.value !== flow || latestInput.value !== input ||
                hideWholeTrack() != hideWhole || visibility?.hidden?.value.orEmpty() != excluded || flow.value !== state ||
                refreshRevision.value != revision
            ) return
            if (projected == null) {
                failedProjection.value = input
                return
            }
            failedProjection.value = null
            if (!flow.compareAndSet(state, projected)) return
            if (projected === input.original) {
                publication = null
                // A completed scan that actually lost the disc retires its old keys.
                // Do not use a transient empty raw list or a stale queued callback as proof.
                if (current != null && input.entities.isNotEmpty()) {
                    val previous = songStartGroups(target.groupEntities(current.value))
                    if (previous != null && previous.cueKeys.isNotEmpty()) EventQueue.invokeLater {
                        if (active() && selectionReady && latestInput.value === input &&
                            pageState.value === flow && flow.value === projected &&
                            refreshRevision.value == revision && mount.value.enabled) {
                            target.selection?.deselectCueRows(previous.cueKeys)
                        }
                    }
                }
                if (nativeOrder != null) {
                    rawRows = WeakReference(target.groupEntities(input.original))
                    rawView = input.view()
                    rawOrder = nativeOrder
                } else {
                    rawOrder = null
                }
                diagnostics.restored()
                return
            }
            val actual = flow.value
            if (actual === projected || (ownsState && actual === state && state == projected)) {
                publication = Publication(flow, input, hideWhole, excluded, revision, actual)
                songStartGroups(target.groupEntities(actual))?.let(::publishedSongs)
                diagnostics.published(target.count(projected))
            }
        }
    }

    private fun stopMount() {
        synchronized(publishLock) {
            mount.value = Activation(false, mount.value.revision + 1)
            restorePublication()
        }
    }

    private fun restorePublication(resetImport: Boolean = true) {
        publication?.let { previous ->
            if (previous.flow.value === previous.value) {
                previous.flow.compareAndSet(previous.value, previous.input.original)
            }
        }
        publication = null
        rawRows.clear()
        rawView = null
        rawOrder = null
        if (resetImport) {
            CueSongOrder.forgetImport(songsOwner)
            awaitingImport.clear()
            restoredRevision = -1L
        }
        failedProjection.value = null
    }

    fun afterFilter(call: MethodHookParam) {
        if (!active()) return
        callbackCheck.get()?.let {
            it.filter = !call.isOriginalSkipped && call.throwable == null && call.result != null
            return
        }
        diagnostics.filterReturned()
        if (call.isOriginalSkipped || call.throwable != null) {
            diagnostics.filterIgnored(if (call.isOriginalSkipped) "宿主调用被提前结束" else "宿主筛选抛出异常")
            return
        }
        try {
            val entities = call.args.firstOrNull() as? List<*>
            val sort = call.args.getOrNull(1)
            val grouped = call.args.getOrNull(2) as? Boolean
            val query = call.args.getOrNull(3) as? String
            val state = call.result
            if (entities == null || sort == null || grouped == null || query == null || state == null) {
                diagnostics.filterIgnored("回调没有提供完整的曲目列表或筛选状态")
                return
            }
            val input = FilterInput(entities, state, sort, grouped, query)
            observedGroups = WeakReference(target.groupEntities(state))
            synchronized(publishLock) {
                val previous = publication
                if (diagnosing && mount.value.enabled && previous != null &&
                    previous.flow === pageState.value && previous.flow.value === previous.value &&
                    previous.input == input && previous.revision == refreshRevision.value &&
                    previous.hideWhole == hideWholeTrack() && previous.excluded == visibility?.hidden?.value.orEmpty()
                ) {
                    // Keep the native StateFlow on the existing projection for an equivalent result.
                    call.setResult(previous.value)
                }
                latestInput.value = input
            }
            if (diagnosing && !mount.value.enabled) latestInput.value?.let { current ->
                previewScope.launch { inspect(current, hideWholeTrack(), apply = false, cached = false) }
            }
        } catch (error: Exception) {
            diagnostics.failed("读取宿主筛选状态", error)
        } catch (error: LinkageError) {
            diagnostics.failed("读取宿主筛选状态", error)
        }
    }

    @Synchronized
    private fun inspect(
        input: FilterInput, hide: Boolean, apply: Boolean, cached: Boolean,
        excluded: Set<String> = visibility?.hidden?.value.orEmpty(),
        revision: Long = refreshRevision.value
    ): Any? {
        if (!active() || !diagnosing || latestInput.value !== input || mount.value.enabled != apply) return null
        return try {
            val entities = input.entities
            diagnostics.begin(entities.size, target.count(input.original), hide, input.query.isNotBlank(), cached, apply)
            val refreshIds = synchronized(publishLock) {
                if (refreshRevision.value != revision) return null
                pendingRefresh.toSet()
            }
            val library = index(entities, refreshIds)
            synchronized(publishLock) {
                if (refreshRevision.value != revision) return null
                pendingRefresh.removeAll(refreshIds)
            }
            diagnostics.scanned(library.catalogue.all.size, library.matchedSources, library.matchedTracks, library.songs.size)
            if (!active()) return null
            if (library.songs.isEmpty()) {
                if (latestInput.value === input) bookletSongs = null
                // A successful empty/native-only scan retires any older publication, even
                // when the host has already replaced it with its own raw state.
                return input.original
            }
            val removedKeys = visibility?.recovery?.value?.removedFromLibrary.orEmpty()
            var hidden = 0
            var removed = 0
            val expanded = buildList {
                for (entity in entities) {
                    if (entity == null) continue
                    val split = library.sources[entity]
                    if (split == null || !hide && !split.first().song.removalSource.exhausted(removedKeys)) add(entity)
                    split?.forEach { track ->
                        val key = track.song.visibilityKey
                        when {
                            key !in excluded -> add(track.entity)
                            key in removedKeys -> removed++
                            else -> hidden++
                        }
                    }
                }
            }
            callbackCheck.set(CallbackCheck())
            val preview = try {
                target.filterTracks(expanded, input.sort, input.grouped, input.query)
            } finally {
                callbackCheck.remove()
            }
            val groups = remap(preview, library.songs, input.view(), revision)
            if (apply && active() && latestInput.value === input) {
                val full = if (input.query.isBlank()) groups else {
                    callbackCheck.set(CallbackCheck())
                    try { remap(target.filterTracks(expanded, input.sort, input.grouped, ""), library.songs, input.view(""), revision) }
                    finally { callbackCheck.remove() }
                }
                if (latestInput.value === input && refreshRevision.value == revision) bookletSongs = full
            }
            val count = target.count(preview)
            val rows = groups.entries.sumOf { it.rows.size }
            check(count == rows) { "歌曲页原生计数与列表计划不一致（$count / $rows）" }
            val cueCount = groups.entries.sumOf { group -> group.rows.count { it is RowPlan.Cue } }
            diagnostics.preview(count, cueCount, hidden, removed, input.query.isNotBlank())
            if (apply && mount.value.enabled && callbacksVerified && active() && latestInput.value === input) {
                target.projection(preview, groups, count)
            } else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (error: Exception) {
            diagnostics.failed("筛选／挂载", error)
            null
        } catch (error: LinkageError) {
            diagnostics.failed("筛选／挂载", error)
            null
        }
    }

    private fun index(entities: List<*>, refreshIds: Set<String>): Indexed {
        val previous = indexedCues
        val cached = previous?.takeIf { indexed.get() === entities }
        if (cached != null && refreshIds.isEmpty()) return cached
        val catalogue = cached?.catalogue ?: catalogue(entities)
        val refreshedPaths = catalogue.pathsForRefresh(refreshIds)
        if (cached != null && refreshedPaths.isEmpty()) return cached
        parsedCues.invalidateFolders(refreshedPaths.mapNotNullTo(mutableSetOf()) { it.parent })
        val cues = if (cached == null) {
            CueDiscovery.findAll(catalogue.all.map(CueSongSource::audio), parsedCues, active = active)
        } else {
            CueDiscovery.refreshMatches(cached.cues, refreshedPaths, active)
        }
        // Duplicate native IDs can compete for the same synthetic ID. Rebuild in host order then.
        val reusable = cached?.takeIf { catalogue.hasUniqueIds }
        val updated = if (reusable == null) {
            // A fresh Track list can still describe the same songs and already decoded covers.
            val artwork = previous?.songs?.values.orEmpty()
                .filterNot { it.track.audio in refreshedPaths }
                .associate { it.source.entity to it.artwork }
            buildIndex(catalogue, cues, artwork)
        } else {
            updateIndex(reusable, cues, refreshedPaths)
        }
        indexed = WeakReference(entities)
        indexedCues = updated
        return updated
    }

    private fun catalogue(entities: List<*>): CueSongSources {
        val tracks = entities.filterNotNull()
        val ids = tracks.associateWith(target::id)
        val paths = tracks.mapNotNull { entity -> target.audioPath(entity)?.let { entity to it } }.toMap()
        return CueSongSources(
            paths.map { (entity, audio) -> CueSongSource(entity, ids.getValue(entity), audio) },
            ids.values.toSet()
        )
    }

    private fun buildIndex(
        catalogue: CueSongSources, cues: Map<Path, LocatedCue>, artwork: Map<Any, SongArtwork> = emptyMap()
    ): Indexed {
        val songs = mutableMapOf<String, Song>()
        val sources = mutableMapOf<Any, List<ProjectedTrack>>()
        var matchedSources = 0
        var matchedTracks = 0
        for (source in catalogue.all) {
            if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val cue = cues[source.audio] ?: continue
            val segments = cue.sheet.tracks.filter { it.audio == source.audio }
            if (segments.isEmpty()) continue
            matchedSources++
            matchedTracks += segments.size
            projectSource(source, cue, segments, catalogue.originalIds, songs, sources, artwork[source.entity])
        }
        return Indexed(catalogue, sources, songs, cues, matchedSources, matchedTracks)
    }

    private fun updateIndex(cached: Indexed, cues: Map<Path, LocatedCue>, paths: Set<Path>): Indexed {
        val songs = cached.songs.toMutableMap()
        val sources = cached.sources.toMutableMap()
        var matchedSources = cached.matchedSources
        var matchedTracks = cached.matchedTracks
        for ((audio, affected) in cached.catalogue.sourcesFor(paths)) {
            if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val oldCount = cached.cues[audio]?.sheet?.tracks?.count { it.audio == audio } ?: 0
            val cue = cues[audio]
            val segments = cue?.sheet?.tracks?.filter { it.audio == audio }.orEmpty()
            if (oldCount > 0) matchedSources -= affected.size
            if (segments.isNotEmpty()) matchedSources += affected.size
            matchedTracks += (segments.size - oldCount) * affected.size
            for (source in affected) {
                sources.remove(source.entity)?.forEach { songs.remove(it.song.key) }
                if (cue != null && segments.isNotEmpty()) {
                    projectSource(source, cue, segments, cached.catalogue.originalIds, songs, sources)
                }
            }
        }
        return Indexed(cached.catalogue, sources, songs, cues, matchedSources, matchedTracks)
    }

    private fun projectSource(
        input: CueSongSource, cue: LocatedCue, segments: List<CueTrack>, originalIds: Set<String>,
        songs: MutableMap<String, Song>, sources: MutableMap<Any, List<ProjectedTrack>>, cachedArtwork: SongArtwork? = null
    ) {
        val (entity, id, audio) = input
        val sheet = cue.sheet
        if (id.isBlank() || !Files.isRegularFile(audio) || !Files.isReadable(audio)) return
        val fileDuration = target.duration(entity)
        val source = AlbumHookTarget.Track(id, entity)
        val sourceArtist = target.artist(entity)
        val wholeArtist = sourceArtist ?: sheet.albumPerformer ?: LibraryProbe.releaseNameArtist(audio, target.title(entity))
        val album = target.album(entity) ?: sheet.title.orEmpty()
        val artwork = cachedArtwork?.takeIf { it.cueFile == cue.path } ?: SongArtwork(id, audio, cue.path)
        val removalSource = CueRemovalSource(source, segments.map(SongVisibility::key))
        val split = buildList {
            for ((offset, segment) in segments.withIndex()) {
                val window = CuePlaybackWindow.from(segment, fileDuration) ?: continue
                val key = cueRowKey(id, segment.number)
                if (key in originalIds || key in songs) continue
                val artist = segment.performer ?: sourceArtist.orEmpty()
                val row = target.trackForFilter(entity, key, segment, artist, window.durationMs)
                val song = Song(key, removalSource.keys[offset], source, segment, artist, wholeArtist, album, artwork,
                    fileDuration, window.durationMs, removalSource)
                synchronized(cueMenuEntries) { cueMenuEntries[row] = CueMenuEntry(song.visibilityKey, removalSource) }
                add(ProjectedTrack(row, song))
                songs[key] = song
            }
        }
        if (split.isNotEmpty()) sources[entity] = split
    }

    private fun remap(state: Any, songs: Map<String, Song>, view: CueSongOrder.View, revision: Long): SongGroups =
        remapGroups(target.groupEntities(state).filterNotNull(), songs).also { it.songOrder.attach(view, revision) }

    // Artist details have their own state and filter; never publish into the main Songs state.
    fun projectArtistGroups(groups: List<*>, hide: Boolean, excluded: Set<String>): ArtistSongProjection? {
        if (!active()) return null
        val originals = groups.filterNotNull()
        val entities = originals.flatMap { target.tracksIn(it).filterNotNull() }
        val catalogue = catalogue(entities)
        val matches = CueDiscovery.findAll(catalogue.all.map(CueSongSource::audio), active = active)
        val library = buildIndex(catalogue, matches)
        if (library.songs.isEmpty()) return null
        val expanded = originals.map { group ->
            val rows = artistRows(target.tracksIn(group), library, hide, excluded)
            target.replaceTracks(group, rows)
        }
        return artistProjection(expanded, library)
    }

    fun projectArtistSearch(
        binding: ArtistSongSearchBinding, search: ArtistSongSearch, hide: Boolean, excluded: Set<String>
    ): ArtistSongProjection? {
        if (!active()) return null
        val revision = refreshRevision.value
        val library = artistIndex?.takeIf { it.entities == search.tracks && it.revision == revision }?.library
            ?: catalogue(search.tracks).let { catalogue ->
                val matches = CueDiscovery.findAll(catalogue.all.map(CueSongSource::audio), active = active)
                buildIndex(catalogue, matches).also { artistIndex = ArtistIndex(search.tracks, revision, it) }
            }
        if (library.songs.isEmpty()) return null
        val rows = artistRows(search.tracks, library, hide, excluded).filter {
            target.matchesArtistSearch(it, search.query)
        }
        val expanded = binding.group(rows).map { (key, tracks) -> target.groupOf(key, tracks as List<*>) }
        return artistProjection(expanded, library)
    }

    private fun artistRows(tracks: List<*>, library: Indexed, hide: Boolean, excluded: Set<String>): List<Any> =
        buildList {
            for (entity in tracks.filterNotNull()) {
                val split = library.sources[entity]
                if (split == null || !hide && !split.first().song.removalSource.exhausted(
                        visibility?.recovery?.value?.removedFromLibrary.orEmpty())) add(entity)
                split?.forEach { if (it.song.visibilityKey !in excluded) add(it.entity) }
            }
        }

    private fun artistProjection(expanded: List<Any>, library: Indexed): ArtistSongProjection? {
        val songs = remapGroups(expanded, library.songs, artistPage = true)
        return ArtistSongProjection(songs, songs.entries.sumOf { it.rows.size }).takeIf { active() }
    }

    private fun remapGroups(groups: List<Any>, songs: Map<String, Song>, artistPage: Boolean = false): SongGroups {
        val rowPlans = mutableListOf<GroupPlan>()
        val playbackRows = mutableListOf<OrderedSong>()
        val playbackTracks = mutableListOf<AlbumHookTarget.Track>()
        val queued = PositionIndex<String>(groups.sumOf { target.tracksIn(it).size })
        val cueSources = mutableMapOf<String, SongArtwork>()
        val wholeSongs = mutableMapOf<Any, Song>()
        for (song in songs.values) {
            cueSources[song.source.id] = song.artwork
            wholeSongs[song.source.entity] = song
        }
        val nativeGroups = mutableListOf<Any>()
        val renderingGroups = groups.map { group ->
            val originals = mutableListOf<Any>()
            val ordinary = mutableListOf<Any>()
            val rows = mutableListOf<RowPlan>()
            // Preserve the host's filtered order for rendering, Shift selection and playback together.
            for (entity in target.tracksIn(group)) {
                if (entity == null) continue
                val id = target.id(entity)
                val song = songs[id]
                if (song == null) {
                    val artwork = cueSources[id]
                    rows.add(RowPlan.Original(originals.size, artwork, id))
                    originals.add(entity)
                    if (artwork == null) ordinary.add(entity)
                } else {
                    rows.add(RowPlan.Cue(song, playbackRows.size))
                }
                val source = song?.source ?: AlbumHookTarget.Track(id, entity)
                val whole = if (song == null) wholeSongs[entity] else null
                playbackRows.add(OrderedSong(source, song?.track, whole?.wholeArtist, song?.visibilityKey, whole?.removalSource))
                if (queued.put(source.id, playbackTracks.size) < 0) playbackTracks.add(source)
            }
            rowPlans.add(GroupPlan(originals.size, rows))
            // The backing list must change even when the source row is kept. The host can otherwise
            // compare it equal to its previous native list and skip the CUE content callbacks.
            nativeGroups.add(target.replaceTracks(group, ordinary))
            target.replaceTracks(group, originals)
        }
        val sources = if (artistPage) playbackTracks else SongPlaybackList.fromProjection(playbackTracks, queued)
        return SongGroups(nativeGroups, renderingGroups, groups, rowPlans, playbackRows, sources, artistPage)
    }

    private fun unprojectedCoverRows(groups: List<*>): List<GroupPlan>? {
        var hasWave = false
        val plans = groups.map { group ->
            val tracks = target.tracksIn(checkNotNull(group))
            val rows = tracks.mapIndexed { index, track ->
                val wave = track?.takeIf { target.path(it)?.isWaveAudio() == true }
                if (wave != null) hasWave = true
                RowPlan.Original(index, null, wave?.let(target::id).orEmpty(), wave)
            }
            GroupPlan(tracks.size, rows)
        }
        return plans.takeIf { hasWave }
    }

    fun beforeList(call: MethodHookParam) {
        if (!active()) return
        callbackCheck.get()?.let {
            it.list = !call.isOriginalSkipped
            return
        }
        diagnostics.listEntered()
        if (call.isOriginalSkipped) return
        val candidate = call.args.firstOrNull()
        val groups = (groupsForDrawing(candidate) as? SongGroups)?.takeIf { diagnosing || it.artistPage }
        val selection = target.selection.takeIf { selectionReady }
        val selector = selection?.let { binding ->
            call.args.firstOrNull { binding.groupSetter.declaringClass.isInstance(it) }
        }
        val locateState = if (groups?.artistPage == true || selector == null) null else {
            runCatching { locateBinding?.scrollState(selector) }.getOrNull()
        }
        try {
            val selectionState = selection?.state(selector)
            if (groups != null && selectionState != null) selection.rememberProjectedState(selectionState)
            val listFocus = call.args.filterIsInstance<FocusRequester>().singleOrNull().takeIf { selectionState != null }
            val plans = groups?.entries ?: (candidate as? List<*>)
                ?.takeUnless { it is SongGroups || it is RenderingGroups }?.let(::unprojectedCoverRows)
            if (groups == null) {
                locateState?.let(::clearLocateLayout)
                if (diagnosing && candidate != null && candidate === observedGroups.get()) {
                    diagnostics.observedNativeList()
                }
            }
            if (plans == null) return
            val scope = call.args.lastOrNull() ?: return
            val entries = mutableListOf<ScopeCall>()
            val scopeType = target.listBuilder.parameterTypes.last()
            val menuRequest = if (groups != null && selection != null && selector != null) {
                selection.cueMenuRequest(target.listBuilder, call.args, selector)
            } else null
            var capturing = true
            val proxy = Proxy.newProxyInstance(scopeType.classLoader, arrayOf(scopeType)) { _, method, args ->
                val values = args ?: emptyArray<Any?>()
                if (capturing && method.returnType == Void.TYPE) {
                    entries.add(ScopeCall(method, values))
                    null
                } else {
                    invoke(method, scope, values)
                }
            }
            val result = try {
                call.args[0] = groups?.renderingGroups ?: candidate
                call.args[call.args.lastIndex] = proxy
                call.invokeOriginal()
            } finally {
                capturing = false
                call.args[0] = candidate
                call.args[call.args.lastIndex] = scope
            }
            if (!active()) return
            var group = 0
            var renderedCount = 0
            val render = entries.map { entry ->
                if (entry.method == target.itemBatch) {
                    val items = plans.getOrNull(group++) ?: error("歌曲列表批次与分组不匹配")
                    check(entry.args.first() == items.nativeCount) { "歌曲列表曲目数量不匹配" }
                    val offset = renderedCount
                    renderedCount += items.rows.size
                    ScopeCall(entry.method, withCueRows(entry.args, items.rows, groups, selection, selectionState, menuRequest, listFocus, offset))
                } else {
                    renderedCount++
                    entry
                }
            }
            check(group == plans.size) { "歌曲列表批次缺失" }
            // The host ignores the Unit returned by this list-content lambda.
            call.setResult(result)
            for (entry in render) invoke(entry.method, scope, entry.args)
            if (groups != null) {
                if (selectionState != null) {
                    val rows = if (groups.cueKeys.isEmpty()) null else keyboardKeys.include(scope, groups.cueKeys)
                    rangeSelection?.update(selectionState, rows)
                }
                locateState?.let { publishLocateLayout(it, groups, render) }
                diagnostics.submitted(plans.sumOf { it.rows.size })
            }
        } catch (error: Exception) {
            locateState?.let(::clearLocateLayout)
            diagnostics.failed("列表提交", error)
        } catch (error: LinkageError) {
            locateState?.let(::clearLocateLayout)
            diagnostics.failed("列表提交", error)
        }
    }

    private fun clearLocateLayout(state: LazyListState) {
        synchronized(locateLayouts) { locateLayouts[state]?.value = null }
    }

    private fun publishLocateLayout(state: LazyListState, groups: SongGroups, render: List<ScopeCall>) {
        val layout = layoutFor(state)
        if (layout.value?.groups == groups) return
        val beforeMeasure = Snapshot.withoutReadObservation { state.layoutInfo }
        layout.value = locateLayout(render, beforeMeasure)?.let { LocateLayout(groups, it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun locateLayout(render: List<ScopeCall>, beforeMeasure: LazyListLayoutInfo): SongLocateLayout? {
        val keys = mutableListOf<Any>()
        for (entry in render) {
            if (entry.method == target.itemBatch) {
                val count = entry.args[0] as Int
                val key = entry.args[1] as? (Int) -> Any? ?: return null
                repeat(count) { keys.add(key(it) ?: return null) }
            } else {
                if (entry.args.size != 3) return null
                keys.add(entry.args[0] ?: return null)
            }
        }
        return SongLocateLayout(keys, beforeMeasure)
    }

    @Suppress("UNCHECKED_CAST")
    private fun withCueRows(
        original: Array<Any?>, rows: List<RowPlan>, groups: SongGroups?,
        selection: NativeSongSelection?, selectionState: Any?, menuRequest: NativeCueMenuRequest?, listFocus: FocusRequester?, offset: Int
    ): Array<Any?> {
        if (rows.all { it is RowPlan.Original && it.artwork == null && it.unprojectedWave == null }) return original
        val key = original[1] as (Int) -> Any?
        val type = original[2] as (Int) -> Any?
        val flag = original[3] as (Int) -> Boolean
        // Host Compose callbacks can implement several arities on the same object.
        val overlay = original[4] as ComposableLambda
        val content = original[5] as ComposableLambda
        val rowKey: (Int) -> Any? = { i ->
            when (val row = rows[i]) {
                is RowPlan.Original -> key(row.index)
                is RowPlan.Cue -> row.song.key
            }
        }
        val rowType: (Int) -> Any? = { i -> (rows[i] as? RowPlan.Original)?.let { type(it.index) } ?: "spw.cue.song" }
        val rowFlag: (Int) -> Boolean = { i -> (rows[i] as? RowPlan.Original)?.let { flag(it.index) } ?: false }
        // SelectableLazyColumn places the first callback in a matchParentSize overlay.
        val rowOverlay: @Composable (Any, Int) -> Unit = { scope, i ->
            (rows[i] as? RowPlan.Original)?.let { overlay(scope, it.index, currentComposer, 0) }
        }
        val rowContent: @Composable (Any, Int) -> Unit = { scope, i ->
            when (val row = rows[i]) {
                is RowPlan.Original -> {
                    val tracks = groups?.visibleCueTracks?.get(row.sourceId)
                    val playing = if (tracks != null) currentTrack() else null
                    val suppress = tracks?.any { it.matchesPlaybackTrack(playing) } == true
                    val wave = row.artwork?.takeIf { it.isWave } ?: row.unprojectedWave?.let { track ->
                        val revision by refreshRevision.collectAsState()
                        remember(track, revision) { SongArtwork(row.sourceId) { target.audioPath(track) } }
                    }
                    if (wave != null && active()) {
                        WholeWaveRow(wave) {
                            NeutralNativeRowAccent(suppress) {
                                content(scope, row.index, currentComposer, 0)
                            }
                        }
                    } else {
                        CompositionLocalProvider(LocalCueSongArtwork provides row.artwork) {
                            NeutralNativeRowAccent(suppress) {
                                content(scope, row.index, currentComposer, 0)
                            }
                        }
                    }
                }
                is RowPlan.Cue -> SongRowMenu(row, selection, selectionState, checkNotNull(groups), menuRequest, listFocus, offset + i)
            }
        }
        return arrayOf(rows.size, rowKey, rowType, rowFlag, rowOverlay, rowContent)
    }

    @Composable
    private fun WholeWaveRow(artwork: SongArtwork, native: @Composable () -> Unit) {
        val cover = artwork.cover()
        Box(Modifier.fillMaxWidth()) {
            native()
            cover?.image?.let { image ->
                // Native TrackItemContent centers its leading 48 dp thumbnail inside the row.
                val inset = nativeSongRowTheme().gap.dp
                Image(image, null, Modifier.align(Alignment.CenterStart).offset(x = inset)
                    .size(48.dp).clip(RoundedCornerShape(4.dp)), contentScale = ContentScale.Crop)
            }
        }
        SideEffect { diagnostics.wholeCover(cover?.status, cover?.image != null) }
    }

    @Composable
    private fun SongRowMenu(
        row: RowPlan.Cue, selection: NativeSongSelection?, selectionState: Any?, groups: SongGroups,
        menuRequest: NativeCueMenuRequest?, listFocus: FocusRequester?, renderedIndex: Int
    ) {
        val song = row.song
        val focusOnPress = Modifier.cueSongListFocus(listFocus, active) { shift ->
            selectionReady && selectionState != null && rangeSelection?.press(selectionState, song.key, shift, renderedIndex) == true
        }
        val store = visibility
        if (store == null) {
            SongRow(row, selection, selectionState, groups, focusOnPress)
        } else {
            val items = CueRemoval.menu(
                { changeVisibility { store.hide(song.visibilityKey) } },
                { removeSelectedEntries(store, setOf(song.visibilityKey)) },
                {
                    if (selection == null || selectionState == null || song.key !in selection.keys(selectionState)) emptySet()
                    else selectedRemovalEntries(selection, selectionState, groups.selectionEntries)
                },
                { removeSelectedEntries(store, it) },
                { hideSelectedEntries(store, it) }
            )
            SongContextMenu(items, song.key, song.visibilityKey, song.removalSource, menuRequest, selection?.songMenu) { input ->
                SongRow(row, selection, selectionState, groups, focusOnPress.then(input))
            }
        }
    }

    private fun selectedRemovalEntries(selection: NativeSongSelection?, state: Any?, entries: Map<String, String>): Set<String> {
        val store = visibility ?: return emptySet()
        if (selection == null || state == null) return emptySet()
        return CueRemoval.selectedEntries(entries, selection.keys(state), store)
    }

    private fun removeSelectedEntries(store: SongVisibility, entries: Set<String>) {
        CueSessionTrace.add("移除请求 分轨=${entries.size}", CueSessionTrace.Mark.REMOVE)
        val reservation = store.reserveRemoval(entries)
        changeVisibility {
            store.remove(entries)
            val rowKeys = synchronized(cueMenuEntries) {
                cueMenuEntries.entries.filter { it.value.key in entries }.mapTo(hashSetOf()) { target.id(it.key) }
            }
            clearCueSelection(rowKeys)
        }.invokeOnCompletion { reservation.close() }
    }

    private fun hideSelectedEntries(store: SongVisibility, entries: Set<String>) =
        changeVisibility { store.hide(entries) }

    private fun invoke(method: Method, scope: Any, args: Array<Any?>): Any? = try {
        method.invoke(scope, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    @Composable
    private fun SongRow(
        row: RowPlan.Cue, selection: NativeSongSelection?, selectionState: Any?, groups: SongGroups,
        input: Modifier = Modifier
    ) {
        val song = row.song
        var seeking by remember(song.key) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val hostTheme = nativeSongRowTheme()
        val playing = song.track.matchesPlaybackTrack(currentTrack())
        val accent = hostTheme.accentColor
        val theme = if (playing) hostTheme.copy(titleColor = accent, detailColor = accent) else hostTheme
        val gap = theme.gap.dp
        val canSelect = selection != null && selectionState != null
        val selectedKeys = if (canSelect) selection.keys(selectionState) else emptySet<Any>()
        val checked = song.key in selectedKeys
        val hoverSource = remember(song.key) { MutableInteractionSource() }
        val hovered by hoverSource.collectIsHoveredAsState()
        val selectionColor = Color(accent.toULong())
        val play: () -> Unit = {
            if (active() && !seeking) {
                seeking = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val context = currentCoroutineContext()
                            seekLock.withLock {
                                LibraryProbe.playAlbumTrack(song.track, song.fileDuration, { active() && context.isActive }) { at, change ->
                                    // The logical index belongs to this exact projection and excludes headings.
                                    val index = row.playbackIndex
                                    val excluded = visibility?.playbackExclusions().orEmpty()
                                    check(!groups.playbackRows[index].removed(excluded)) { "该分轨已从音乐库移除" }
                                    if (!groups.artistPage) {
                                        beginOrderedPlayback(groups, index)
                                    } else {
                                        CueAlbumSequence.clear()
                                        CueSongOrder.clear()
                                        target.playback.playAt(song.source, at, change, groups.playbackScope(excluded), replaceQueue = excluded.isNotEmpty())
                                    }
                                }
                            }
                        }
                        diagnostics.playback = "已请求第 ${song.track.number} 轨 · ${formatCueTime(song.track.startMs)}"
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        diagnostics.failed("分轨点播", error)
                        if (active()) WorkshopApi.ui.toast(error.cause?.message ?: error.message ?: "分轨定位失败",
                            WorkshopApi.Ui.ToastType.Warning)
                    } finally {
                        seeking = false
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().then(input).onSizeChanged { size ->
                if (size.width > 0 && size.height > 0) {
                    diagnostics.laidOutCue(song.track.number, song.track.title, size.height)
                }
            }.hoverable(hoverSource, enabled = canSelect)
                .cueSongRowInput(checked, selectionColor, hoverSource, enabled = !seeking, play = play)
                .padding(horizontal = gap, vertical = gap * 0.5f + 1.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SongCover(song.artwork)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                NativeAlbumText(song.track.title, singleLine = true, color = theme.titleColor)
                Spacer(Modifier.height(2.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(3f), verticalAlignment = Alignment.CenterVertically) {
                        NativeSongQualityBadge(song.source.entity)
                        if (song.artist.isNotBlank()) {
                            SongDetail(song.artist, theme, Modifier.weight(1f))
                        }
                    }
                    Spacer(Modifier.width(gap))
                    SongDetail(song.album, theme, Modifier.weight(3f))
                    Spacer(Modifier.width(gap))
                    SongDetail(formatCueTime(song.trackDuration), theme, Modifier.width(48.dp))
                }
            }
            Box(Modifier.width(gap * 2), contentAlignment = Alignment.Center) {
                if (canSelect) {
                    // The native 20 dp button is inset 22 dp from the end of the whole row.
                    val offset = gap * 2 - 32.dp
                    SelectionIndicator(
                        checked, selectedKeys.isNotEmpty() || hovered, selectionColor, theme.detailColor,
                        Modifier.offset(x = offset)
                    ) {
                        if (active()) selection.toggle(selectionState, song.key)
                    }
                }
            }
        }
    }

    @Composable
    private fun SelectionIndicator(
        checked: Boolean, visible: Boolean, accent: Color, detailColor: Long?, modifier: Modifier, onToggle: () -> Unit
    ) {
        var focused by remember { mutableStateOf(false) }
        Canvas(
            modifier.size(16.dp).onFocusChanged { focused = it.isFocused }
                .toggleable(value = checked, role = Role.Checkbox) { onToggle() }
        ) {
            if (!visible && !focused) return@Canvas
            val stroke = 1.5.dp.toPx()
            if (checked) {
                drawCircle(accent)
                val checkColor = if (accent.red + accent.green + accent.blue > 1.5f) Color.Black else Color.White
                val bend = Offset(size.width * 0.43f, size.height * 0.64f)
                drawLine(checkColor, Offset(size.width * 0.28f, size.height * 0.50f), bend, stroke, StrokeCap.Round)
                drawLine(checkColor, bend, Offset(size.width * 0.73f, size.height * 0.35f), stroke, StrokeCap.Round)
            } else {
                val outline = detailColor?.let { Color(it.toULong()) } ?: Color.Gray
                drawCircle(outline, radius = size.minDimension / 2 - stroke / 2, style = Stroke(stroke))
            }
        }
    }

    @Composable
    private fun SongDetail(label: String, theme: SongRowTheme, modifier: Modifier = Modifier) {
        NativeAlbumText(label, modifier, singleLine = true, style = theme.detailStyle, color = theme.detailColor)
    }

    @Composable
    private fun SongCover(artwork: SongArtwork) {
        val cover = artwork.image()
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(4.dp)).background(Color.Gray.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            if (cover != null) {
                Image(cover, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                NativeAlbumText("♪", singleLine = true)
            }
        }
    }
}

internal fun cueRowKey(sourceId: String, number: Int): String =
    "$CUE_SONG_KEY_PREFIX${sourceId.length}:$sourceId:$number"

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.cueSongListFocus(
    requester: FocusRequester?, active: () -> Boolean, select: (Boolean) -> Boolean
): Modifier = onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
    if (!active()) return@onPointerEvent
    requester?.requestFocus()
    if (!event.buttons.isPrimaryPressed || event.buttons.isSecondaryPressed) return@onPointerEvent
    val down = event.changes.firstOrNull { it.type == PointerType.Mouse && it.changedToDown() }
        ?: return@onPointerEvent
    // Consume before combinedClickable and the checkbox see the press, even if Shift is
    // released before the mouse button or before double-click detection completes.
    if (select(event.keyboardModifiers.isShiftPressed)) down.consume()
}

internal fun Modifier.cueSongRowInput(
    checked: Boolean, selectionColor: Color, interactionSource: MutableInteractionSource, enabled: Boolean, play: () -> Unit
): Modifier {
    val styled = if (checked) semantics { selected = true }.background(selectionColor.copy(alpha = 0.25f)) else this
    // Native keyboard navigation and existing checkboxes never change the song body's action.
    return styled.combinedClickable(enabled = enabled, role = Role.Button, interactionSource = interactionSource,
        onClick = play, onDoubleClick = play)
}
