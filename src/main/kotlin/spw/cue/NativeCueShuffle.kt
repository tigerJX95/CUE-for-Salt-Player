package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@OptIn(UnstableSpwWorkshopApi::class)
internal class NativeCueShuffle(
    private val host: HostCurrentPlayback,
    private val active: () -> Boolean,
    private val removed: () -> Set<String>,
    private val report: (String) -> Unit
) : AutoCloseable {
    private val queue = HostCueQueue()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val revision = MutableStateFlow(0L)
    private var appliedRevision = 0L
    private val parsed = CueDiscovery.ParsedCueCache()
    private val boundary = CueShuffleBoundary()
    private val orderedBoundary = CueShuffleBoundary()
    private val hooks = mutableListOf<AutoCloseable>()
    private data class Pool(
        val queue: HostCueQueue.Snapshot, val candidates: CueShuffleCandidates, val timelines: Map<Path, AlbumCue>
    )
    @Volatile private var pool: Pool? = null
    private var pending: CuePendingTransition? = null
    private val history = ArrayDeque<CueShuffleEntry>()
    private var historyVersion = CueSongOrder.importChanges.value
    @Volatile private var closed = false
    private val bypass = ThreadLocal<Boolean>()

    init {
        try {
            val controller = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
            for ((name, direction) in listOf("previous" to -1, "next" to 1)) {
                val method = controller.getMethod(name)
                check(method.returnType == Void.TYPE)
                hooks += WorkshopApi.hookRegistrar.hookMethod(controller.name, method.name, emptyList(), 100) {
                    before { call ->
                        try {
                            if (bypass.get() == true || call.isOriginalSkipped || !active()) return@before
                            val mode = playbackMode()
                            if (mode != "Random" && !CueSongOrder.isOrdered(mode)) return@before
                            val item = host.current.value
                            val id = item?.let { host.id.invoke(it) as? String }
                            val audio = item?.let { LibraryProbe.localPath(host.path.invoke(it) as? String) }
                            CueSongOrder.beforeNavigation(mode, id, audio, if (direction > 0) "下一首" else "上一首", queue::snapshot)
                            if (CueSongOrder.step(mode, id, audio, direction, removed(), ::pause)) {
                                pending = null
                                call.setResult(null)
                                return@before
                            }
                            if (mode == "Random") CueSessionTrace.add("手动随机 · 转宿主候选=${pool?.candidates?.entries?.size ?: 0}")
                            if (isWholeFile(item)) return@before
                            if (mode != "Random" && !atSourceEdge(direction)) return@before
                            if (EventQueue.isDispatchThread()) {
                                if (request(direction)) call.setResult(null)
                            } else if (pool?.timelines?.isNotEmpty() == true) {
                                call.setResult(null)
                                EventQueue.invokeLater {
                                    if (!active() || host.current.value !== item ||
                                        CueSongOrder.ownsNavigation(playbackMode())) return@invokeLater
                                    try {
                                        if (!request(direction)) {
                                            bypass.set(true)
                                            try { queue.nativeStep(direction) } finally { bypass.remove() }
                                        }
                                    } catch (error: Exception) {
                                        report("随机切换失败：${error.javaClass.simpleName}")
                                    } catch (error: LinkageError) {
                                        report("随机切换签名不匹配：${error.javaClass.simpleName}")
                                    }
                                }
                            }
                        } catch (error: Exception) {
                            report("随机请求失败：${error.javaClass.simpleName}")
                        } catch (error: LinkageError) {
                            report("随机请求签名不匹配：${error.javaClass.simpleName}")
                        }
                    }
                }
            }
            try {
                hooks += HostPlaybackEnd.install(active, ::playbackMode, { mode ->
                    val handled = navigationCursor(mode, "自然结束")?.let { advanceOrdered(it, mode, 1, atFileEnd = true) } == true ||
                        CueAlbumSequence.advanceAtNativeEnd(mode) != null
                    if (!handled && mode == "Random") {
                        CueSessionTrace.add("自然结束 · 文件结束交还宿主", CueSessionTrace.Mark.DELEGATED_END)
                    }
                    handled
                }, { mode ->
                    navigationCursor(mode, "预读") != null || CueAlbumSequence.hasNativeSuccessor(mode)
                }, report)
            } catch (error: Exception) {
                report("自然跨碟入口未就绪：${error.cause?.message ?: error.message}")
            } catch (error: LinkageError) {
                report("自然跨碟入口签名不匹配：${error.javaClass.simpleName}")
            }
            scope.launch {
                combine(queue.flow, revision) { state, rev ->
                    val snapshot = try {
                        if (state != null && playbackMode() in setOf("Random", "Circle", "CircleEnd")) queue.snapshot(state, pool?.queue) else null
                    } catch (error: Exception) {
                        report("随机队列读取失败：${error.javaClass.simpleName}")
                        null
                    } catch (error: LinkageError) {
                        report("随机队列签名不匹配：${error.javaClass.simpleName}")
                        null
                    }
                    Triple(snapshot, rev, playbackMode())
                }.distinctUntilChanged().collectLatest { (snapshot, requestedRevision, requestedMode) ->
                    pool = null
                    pending = null
                    history.clear()
                    boundary.reset()
                    if (snapshot == null || !active()) return@collectLatest
                    CueSessionTrace.add("宿主模式=$requestedMode 音源=${snapshot.sources.size}")
                    try {
                        val built = runInterruptible(Dispatchers.IO) { buildPool(snapshot, requestedRevision != appliedRevision) }
                        if (active() && playbackMode() == requestedMode && queue.matches(snapshot)) {
                            pool = built
                            appliedRevision = requestedRevision
                            report(if (built.timelines.isEmpty()) "当前队列无 CUE，使用原生播放" else "当前队列 ${built.candidates.entries.size} 首 · ${if (requestedMode == "Random") "按分轨随机" else "按队列顺序衔接"}")
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        report("随机候选读取失败：${error.cause?.message ?: error.message}")
                    } catch (error: LinkageError) {
                        report("随机队列签名不匹配：${error.javaClass.simpleName}")
                    }
                }
            }
            // Observe queue acknowledgement independently of cue scanning, including
            // native source changes with no button click and no new Songs projection.
            scope.launch {
                combine(host.current, queue.flow, CueSongOrder.importChanges) { item, state, _ -> item to state }
                    .collect { (item, state) ->
                        if (!active() || item == null || state == null || !CueSongOrder.awaitingQueue() ||
                            item !== host.current.value || state !== queue.flow.value) return@collect
                        try {
                            val id = host.id.invoke(item) as? String
                            val path = LibraryProbe.localPath(host.path.invoke(item) as? String)
                            CueSongOrder.beforeNavigation(playbackMode(), id, path, "队列更新") {
                                queue.snapshot(state, pool?.queue)
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            CueSessionTrace.add("宿主队列核对失败")
                        } catch (_: LinkageError) {
                            CueSessionTrace.add("宿主队列签名不匹配")
                        }
                    }
            }
            scope.launch {
                combine(host.current, host.progress) { item, progress -> item to progress }.collect { (item, progress) ->
                    try {
                        observe(item, progress)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        boundary.reset()
                        report("随机边界检测失败：${error.javaClass.simpleName}")
                    } catch (error: LinkageError) {
                        boundary.reset()
                        report("随机边界签名不匹配：${error.javaClass.simpleName}")
                    }
                }
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun playbackMode(): String? = try {
        if (closed) null else queue.mode()
    } catch (error: Exception) {
        report("播放模式读取失败：${error.javaClass.simpleName}")
        null
    } catch (error: LinkageError) {
        report("播放模式签名不匹配：${error.javaClass.simpleName}")
        null
    }
    fun randomMode(): Boolean = playbackMode() == "Random"

    fun ownsOrderedNavigation(): Boolean = CueSongOrder.ownsNavigation(playbackMode())

    fun ownsNaturalEnd(): Boolean = when (playbackMode()) {
        "Random", "RepeatOne" -> true
        "Circle", "CircleEnd" -> ownsOrderedNavigation() || pool?.let {
            it.timelines.isNotEmpty() && it.queue.items.size > 1 && queue.matches(it.queue)
        } == true
        else -> false
    }

    private fun atSourceEdge(direction: Int): Boolean {
        val data = pool ?: return false
        val item = host.current.value ?: return false
        val progress = host.progress.value ?: return false
        val audio = LibraryProbe.localPath(host.path.invoke(item) as? String)
        val timeline = data.timelines[audio] ?: return false
        val duration = host.duration.invoke(progress) as Long
        val track = cueTrackAt(timeline.tracks, host.position.invoke(progress) as Long, duration) ?: return false
        return cueSourceEdge(timeline.tracks, track, duration, direction)
    }

    fun refresh() { scope.launch { if (active()) revision.value += 1 } }

    private fun buildPool(snapshot: HostCueQueue.Snapshot, forceRefresh: Boolean): Pool {
        check(active())
        val library = WorkshopApi.library.getAllTracks().toCompletableFuture().get(15, TimeUnit.SECONDS)
        val byId = library.associateBy { it.id }
        val byPath = library.mapNotNull { item -> LibraryProbe.pathOf(item)?.let { it to item } }.toMap()
        val paths = snapshot.sources.mapNotNull { it.audio }.distinct()
        if (forceRefresh) parsed.invalidateFolders(paths.mapNotNullTo(mutableSetOf()) { it.parent })
        val cues = CueDiscovery.findAll(paths, parsed, active = active)
        val entries = mutableListOf<CueShuffleEntry>()
        val timelines = mutableMapOf<Path, AlbumCue>()
        for (source in snapshot.sources) {
            if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val item = byId[source.id]?.takeIf { LibraryProbe.pathOf(it) == source.audio } ?: byPath[source.audio]
            val duration = item?.duration ?: 0L
            val tracks = cues[source.audio]?.sheet?.tracks.orEmpty().filter { it.audio == source.audio }
            val playable = tracks.filter { CuePlaybackWindow.from(it, duration) != null }
            if (playable.isEmpty()) entries += CueShuffleEntry(source.index, source.audio, source.id, null, duration)
            else {
                timelines[checkNotNull(source.audio)] = AlbumCue(tracks, duration)
                entries += playable.map { CueShuffleEntry(source.index, source.audio, source.id, it, duration) }
            }
            check(entries.size <= 200_000) { "随机分轨候选过多" }
        }
        return Pool(snapshot, CueShuffleCandidates(entries), timelines)
    }

    private fun observe(item: Any?, progress: Any?) {
        if (!active() || item == null || progress == null || isWholeFile(item)) {
            boundary.reset()
            orderedBoundary.reset()
            return
        }
        val audio = LibraryProbe.localPath(host.path.invoke(item) as? String)
        val position = host.position.invoke(progress) as Long
        val duration = host.duration.invoke(progress) as Long
        val mode = playbackMode()
        val ordered = orderedCursor(mode, item, audio)
        val window = ordered?.row?.cue?.let { CuePlaybackWindow.from(it, duration) }
        if (ordered != null && window != null && window.endMs < duration) {
            val ended = orderedBoundary.observe(ordered, listOf(checkNotNull(ordered.row.cue)), position, duration,
                PlaybackProbe.lastSeek?.observedAt, PlaybackProbe.playing, speed = queue.speed())
            if (ended != null) advanceOrdered(ordered, mode, 1, segmentEnded = true)
            return
        }
        orderedBoundary.reset()
        // The host end callback handles full files and final segments. Do not also advance
        // through the native shuffle pool while the Songs cursor owns this transition.
        if (ordered != null || CueSongOrder.ownsNavigation(mode)) {
            boundary.reset()
            return
        }
        val data = pool ?: return
        val timeline = data.timelines[audio]
        val actualTrack = cueTrackAt(timeline?.tracks.orEmpty(), position, duration)
        if (pending?.blocks(audio, actualTrack) == true) return
        pending = null
        if (!randomMode() || timeline == null) { boundary.reset(); return }
        val ended = boundary.observe(item, timeline.tracks, position, duration,
            PlaybackProbe.lastSeek?.observedAt, PlaybackProbe.playing, speed = queue.speed())
        if (ended != null) request(1, ended)
    }

    private fun navigationCursor(mode: String?, action: String): CueSongOrder.Cursor? {
        val item = host.current.value ?: return null
        val id = host.id.invoke(item) as? String
        val path = LibraryProbe.localPath(host.path.invoke(item) as? String)
        CueSongOrder.beforeNavigation(mode, id, path, action, queue::snapshot)
        val current = CueSongOrder.current(mode, id, path)
        if (mode == "Random") CueSessionTrace.add("$action · 歌曲页=${current?.rows?.size ?: 0}")
        return current
    }

    private fun orderedCursor(
        mode: String?, item: Any? = host.current.value,
        audio: Path? = item?.let { LibraryProbe.localPath(host.path.invoke(it) as? String) }
    ): CueSongOrder.Cursor? = item?.let { CueSongOrder.current(mode, host.id.invoke(it) as? String, audio) }

    private fun isWholeFile(item: Any?): Boolean {
        if (item == null || !CueSongOrder.isWholeFile(host.id.invoke(item) as? String)) return false
        val indexed = pool ?: return true
        val audio = LibraryProbe.localPath(host.path.invoke(item) as? String) ?: return true
        // An explicitly selected CUE image plays in full. An ordinary song can shuffle to any visible segment.
        return audio in indexed.timelines
    }

    private fun advanceOrdered(
        cursor: CueSongOrder.Cursor, mode: String?, direction: Int,
        segmentEnded: Boolean = false, atFileEnd: Boolean = false
    ): Boolean = CueSongOrder.advance(cursor, mode, direction, removed(), ::pause, segmentEnded, atFileEnd)

    private fun pause() { WorkshopApi.playback.pause() }

    private fun request(direction: Int, ended: CueTrack? = null): Boolean {
        val data = pool?.takeIf { it.timelines.isNotEmpty() } ?: return false
        val mode = playbackMode()
        if (!active() || mode !in setOf("Random", "Circle", "CircleEnd") || !queue.matches(data.queue)) return false
        val item = host.current.value ?: return false
        if (isWholeFile(item)) return false
        val audio = LibraryProbe.localPath(host.path.invoke(item) as? String)
        val progress = host.progress.value ?: return false
        val actualTrack = data.timelines[audio]?.let {
            cueTrackAt(it.tracks, host.position.invoke(progress) as Long, host.duration.invoke(progress) as Long)
        }
        if (pending?.blocks(audio, actualTrack) == true) return true
        pending = null
        val current = ended ?: actualTrack
        val entries = data.candidates.entries
        val sequential = mode != "Random"
        val currentEntry = if (sequential) null else data.candidates.current(audio, current)
        val excluded = removed()
        val sourceIndex = queue.currentSourceIndex(data.queue, item) ?: return false
        if (sequential && (current == null || !cueSourceEdge(data.timelines[audio]?.tracks.orEmpty(), current,
                host.duration.invoke(progress) as Long, direction))) return false
        // The physical queue may be unchanged when a CUE file is restored. In that
        // case the queue flow alone cannot retire history from the reduced scope.
        val version = CueSongOrder.importChanges.value
        if (historyVersion != version) {
            history.clear()
            historyVersion = version
        }
        val previous = if (!sequential && direction < 0) history.lastOrNull {
            it.key !in excluded && data.candidates.contains(it) && it.key != currentEntry?.key
        } else null
        val target = if (sequential) nextCueQueueSource(entries, sourceIndex, direction, mode, excluded)
            else previous ?: data.candidates.choose(audio, current, excluded)
        if (CueSongOrder.ownsNavigation(mode)) return true
        if (host.current.value !== item || !active() || playbackMode() != mode) return false
        if (target == null) {
            if (!sequential && excluded.isNotEmpty() && entries.any { it.key in excluded }) {
                // No alternative survived. Falling through would permit a raw image restart
                // or let the audio run into the next, removed segment.
                if (ended != null || currentEntry?.key in excluded) pause()
                return true
            }
            if (sequential && mode == "CircleEnd" && direction > 0) {
                boundary.reset()
                WorkshopApi.playback.pause()
                report("已到当前队列末尾，顺序播放停止")
                return true
            }
            return false
        }
        try {
            boundary.reset()
            pending = CuePendingTransition(target.audio, target.track, System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
            queue.play(data.queue, target.sourceIndex, target.startMs, audio != null && audio == target.audio)
            if (!sequential) {
                history.recordShuffleMove(direction, previous, currentEntry)
                val action = if (ended != null) "自然结束" else if (direction < 0) "上一首" else "下一首"
                val choice = if (previous == null) "随机抽取" else "历史回退"
                val kind = if (target.track == null) "普通" else "分轨"
                val detail = if (ended != null) " 来源=分轨边界" else ""
                CueSessionTrace.add("宿主 $action · $choice 目标=$kind 历史=${history.size}$detail",
                    if (ended != null) CueSessionTrace.Mark.SEGMENT_END else null)
                CueSongOrder.clear()
            }
            report("${if (sequential) "顺序衔接" else "随机播放"} · ${target.track?.title ?: "普通歌曲"}")
            return true
        } catch (error: Exception) {
            pending = null
            report("随机切换失败：${error.cause?.message ?: error.message}")
            return false
        }
    }

    override fun close() {
        closed = true
        scope.cancel()
        hooks.asReversed().forEach { runCatching { it.close() } }
        hooks.clear()
        pool = null
        pending = null
        boundary.reset()
        orderedBoundary.reset()
        CueSongOrder.clear()
        history.clear()
    }
}
