package spw.cue

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import spw.cue.HostMiniPlayerText.Role
import com.moriafly.salt.ui.SaltTheme
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JvmModifier
import java.lang.reflect.ParameterizedType
import java.awt.EventQueue

@OptIn(UnstableSpwWorkshopApi::class)
internal class NativeMiniPlayerCue(
    private val lookup: PlaybackCueLookup,
    private val active: () -> Boolean,
    private val lyrics: CurrentCueLyrics,
    private val windowsCoverSync: WindowsCoverSync,
    private val removed: () -> Set<String> = { emptySet() },
    private val report: (String) -> Unit
) : AutoCloseable {
    private val host = HostCurrentPlayback()
    private var shuffle: NativeCueShuffle? = null
    private var shuffleStatus = "等待注册"
    private val queueEndProbe = { shuffle?.ownsNaturalEnd() == true }
    private val display = MutableStateFlow<Display?>(null)
    private val cueFileArtist = MutableStateFlow<ShownArtist?>(null)
    private val discLink = CueDiscLink()
    private val cueRevision = MutableStateFlow(0L)
    val taskbarTracks: Flow<Pair<Any, CueTrack>?> =
        display.map { match -> match?.let { it.item to it.track } }
    fun isCurrentItem(item: Any): Boolean = host.current.value === item
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val hooks = mutableListOf<AutoCloseable>()
    private val stack = StackWalker.getInstance()
    private var textBinding: HostMiniPlayerText? = null
    private val boundLabels = mutableSetOf<Role>()
    @Volatile private var navigationStatus = "等待注册"
    @Volatile private var titleStatus = "等待注册"
    @Volatile private var timeStatus = "等待注册"
    @Volatile private var progressStatus = "等待注册"
    @Volatile private var taskbarProgressStatus = ""
    @Volatile private var mediaStatus = ""
    @Volatile private var coverResubmits = 0
    private var windowsMedia: WindowsCueMedia? = null
    @Volatile private var rowStatus = "等待注册"
    @Volatile private var albumAccentStatus = "等待绑定"
    @Volatile private var playbackStatus = "跟踪当前分轨"

    init {
        PlaybackProbe.readInitialPlaying()
        try {
            shuffle = NativeCueShuffle(host, active, removed) { message -> shuffleStatus = message; publishStatus() }
            shuffleStatus = "已连接宿主播放模式"
        } catch (error: Exception) {
            shuffleStatus = "随机接入未就绪：${error.cause?.message ?: error.message}"
        } catch (error: LinkageError) {
            shuffleStatus = "随机接入签名不匹配：${error.javaClass.simpleName}"
        }
        PlaybackProbe.queuePlaybackOwnsEnd = queueEndProbe
        navigationStatus = installPresentation {
            val caller = HostCatalog.owner("MiniPlayerControl (MiniPlayerControl.kt:")
            val controller = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
            val previous = controller.getMethod("previous")
            val next = controller.getMethod("next")
            for (method in listOf(previous, next)) {
                check(method.returnType == Void.TYPE && !JvmModifier.isStatic(method.modifiers))
                HostCatalog.requireSingleCall(caller, method)
            }
            val previousHook = installNavigationHook(previous, caller, -1)
            val nextHook = try {
                installNavigationHook(next, caller, 1)
            } catch (error: Throwable) {
                runCatching { previousHook.close() }
                throw error
            }
            AutoCloseable {
                try { nextHook.close() } finally { previousHook.close() }
            }
        }
        titleStatus = installPresentation {
            val text = HostMiniPlayerText()
            timeStatus = if (text.hasTimeLabels) "已定位，等待展开" else "未定位到展开时间行"
            WorkshopApi.hookRegistrar.afterComposable(
                text.render.declaringClass.name, text.render.name, text.caller.name,
                text.render.parameterTypes.takeWhile { it != Composer::class.java }.map { it.name }, 50
            ) { call -> renderText(call, text) }.also { textBinding = text }
        }
        progressStatus = installPresentation {
            val seekbar = HostMiniSeekbar()
            WorkshopApi.hookRegistrar.replaceComposable(
                seekbar.render.declaringClass.name, seekbar.render.name, seekbar.caller.name,
                listOf(Modifier::class.java.name), 50
            ) { call -> renderProgress(call, seekbar) }
        }
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            taskbarProgressStatus = " · 任务栏进度 " + installPresentation(::installTaskbarProgress)
            mediaStatus = " · Windows 锁屏 " + installPresentation(::installWindowsMedia)
        }
        rowStatus = installPresentation {
            val row = HostAlbumRow()
            HostCatalog.requireSingleCall(row.caller, row.render)
            WorkshopApi.hookRegistrar.replaceComposable(
                row.render.declaringClass.name, row.render.name, row.caller.name,
                row.render.parameterTypes.takeWhile { it != Composer::class.java }.map { it.name }, 50
            ) { call -> renderAlbumRow(call, row) }
        }
        albumAccentStatus = "使用宿主 SaltUI 配色"
        status("跟踪当前分轨")
        runCatching { HostLyricsReload() }.getOrNull()?.let { lyrics.bind(it::request) }
        scope.launch {
            var observedItem: Any? = null
            combine(host.current, cueRevision, CueSongOrder.wholeSourceId) { item, _, _ -> item }.collectLatest { item ->
                if (item !== observedItem && host.current.value === item) {
                    observedItem = item
                    CueAlbumSequence.sourceChanged(item?.let(::audioPath))
                }
                if (item == null || display.value?.item !== item || !followsCue(item)) clearDisplay()
                if (item != null && active()) {
                    val id = host.id.invoke(item) as? String
                    if (host.current.value === item) CueSongOrder.sourceChanged(id, audioPath(item))
                    if (CueSongOrder.isWholeFile(id)) {
                        status("当前播放整轨")
                        if (host.trackArtist(item) == null) {
                            val ready = readyWholeFileArtist(item)
                            if (ready != null) {
                                cueFileArtist.value = ShownArtist(item, ready, wholeFile = true)
                                updateVisibleArtist(item, ready)
                            }
                            follow(item, wholeFile = true)
                        }
                    } else {
                        status("正在查找当前音频的 CUE")
                        follow(item)
                    }
                } else if (active()) {
                    status("没有播放项")
                }
            }
        }
    }

    // Restart discovery even when the host keeps the same playback item and position.
    fun refreshCue() {
        scope.launch {
            if (active()) { cueRevision.value += 1; shuffle?.refresh() }
        }
    }

    private fun installPresentation(install: () -> AutoCloseable): String = try {
        hooks += install()
        "已注册，等待绘制"
    } catch (error: Exception) {
        "注册失败（${error.message ?: error.javaClass.simpleName}）"
    } catch (error: LinkageError) {
        "宿主签名不匹配（${error.javaClass.simpleName}）"
    }

    private fun status(message: String) {
        playbackStatus = message
        publishStatus()
    }

    private fun publishStatus() =
        report("$playbackStatus · 切换 $navigationStatus · 标题 $titleStatus · 时间行 $timeStatus · 进度 $progressStatus · 整轨行 $rowStatus · 强调色 $albumAccentStatus · 队列 $shuffleStatus$taskbarProgressStatus$mediaStatus")

    private fun installWindowsMedia(): AutoCloseable {
        val media = WindowsCueMedia()
        val hook = media.install({
            val match = display.value?.takeIf { followsCue(it.item) }
            match?.let { host.title(it.item).orEmpty() to it.track }
        }, ::reportMedia)
        windowsMedia = media
        scope.launch {
            windowsCoverSync.observe({
                display.value?.item?.takeIf { followsCue(it) }
            }) { item ->
                coverResubmits++
                refreshWindowsMedia(media, item)
            }
        }
        scope.launch {
            var lastItem: Any? = null
            display.collectLatest { match ->
                // Restore the host title if the user picks the whole file in the same queue.
                val item = match?.item ?: lastItem
                lastItem = match?.item
                if (item == null || !active() || host.current.value !== item) return@collectLatest
                refreshWindowsMedia(media, item)
            }
        }
        return hook
    }

    private suspend fun refreshWindowsMedia(media: WindowsCueMedia, item: Any) {
        try {
            media.refresh(item)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            reportMedia("刷新失败（${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}）")
        } catch (error: LinkageError) {
            reportMedia("宿主签名不匹配（${error.javaClass.simpleName}）")
        }
    }

    private fun reportMedia(message: String) {
        mediaStatus = " · Windows 锁屏 $message · 补图刷新请求=$coverResubmits"
        publishStatus()
    }

    private fun installTaskbarProgress(): AutoCloseable {
        val method = HostTaskbarProgress.resolve()
        return WorkshopApi.hookRegistrar.hookMethod(
            method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, 50
        ) {
            before { call ->
                if (!active() || call.isOriginalSkipped) return@before
                val match = display.value?.takeIf { followsCue(it.item) } ?: return@before
                if (HostTaskbarProgress.update(call, match.tracks) &&
                    taskbarProgressStatus != " · 任务栏进度 已按分轨显示"
                ) {
                    taskbarProgressStatus = " · 任务栏进度 已按分轨显示"
                    publishStatus()
                }
            }
        }
    }

    private fun installNavigationHook(method: Method, caller: Class<*>, step: Int): AutoCloseable =
        WorkshopApi.hookRegistrar.hookMethod(method.declaringClass.name, method.name, emptyList(), 50) {
            before { call ->
                if (!active() || call.isOriginalSkipped || shuffle?.randomMode() == true ||
                    shuffle?.ownsOrderedNavigation() == true) return@before
                val match = display.value?.takeIf { followsCue(it.item) } ?: return@before
                val manual = stack.walk { frames ->
                    frames.limit(48).anyMatch { isCueNavigationCaller(it.className, caller.name) }
                }
                if (!manual) return@before
                val progress = host.progress.value ?: return@before
                val position = host.position.invoke(progress) as Long
                val duration = host.duration.invoke(progress) as Long
                val current = cueTrackAt(match.tracks, position, duration) ?: return@before
                val target = adjacentCueTrack(match.tracks, current, duration, step, removed())
                if (host.current.value !== match.item) return@before
                try {
                    if (target != null) {
                        WorkshopApi.playback.seekTo(target.startMs)
                        call.setResult(null)
                        navigationStatus = "已跳转第 ${target.number} 轨"
                    } else {
                        val crossed = CueAlbumSequence.step(current, step) ?: return@before
                        call.setResult(null)
                        navigationStatus = "已跨碟跳转至第 ${crossed.number} 轨"
                    }
                    publishStatus()
                } catch (error: Exception) {
                    status("分轨切换失败：${error.javaClass.simpleName}")
                }
            }
        }

    private fun audioPath(item: Any) = host.audioPath(item)

    private fun followsCue(item: Any): Boolean =
        active() && host.current.value === item && !CueSongOrder.isWholeFile(host.id.invoke(item) as? String)

    private fun readyWholeFileArtist(item: Any): String? {
        if (!active() || host.current.value !== item || host.trackArtist(item) != null) return null
        val artist = CueSongOrder.wholeFileArtist(host.id.invoke(item) as? String) ?: return null
        return host.albumArtist(item) ?: artist
    }

    private fun clearDisplay() {
        lyrics.clear(host.current.value?.let { host.id.invoke(it) as? String })
        textBinding?.restoreVisibleLabels()
        display.value = null
        cueFileArtist.value = null
        discLink.publish(null, null)
    }

    private suspend fun follow(item: Any, wholeFile: Boolean = false) {
        val audio = audioPath(item)
        if (audio == null) {
            status("当前播放路径不可用")
            return
        }
        val sheet = try {
            lookup.find(item, audio)?.sheet
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (followsCue(item)) clearDisplay()
            if (!wholeFile) status("读取播放分轨失败：${error.javaClass.simpleName}")
            return
        }
        val id = host.id.invoke(item) as? String
        val playingWholeFile = CueSongOrder.isWholeFile(id)
        if (!active() || host.current.value !== item || playingWholeFile != wholeFile) return
        val cueTracks = sheet?.tracks?.filter { it.audio == audio }.orEmpty()
        if (cueTracks.isEmpty()) {
            if (followsCue(item)) clearDisplay()
            if (!wholeFile) status("当前音频无匹配 CUE")
            return
        }
        val artist = host.trackArtist(item)
        val albumArtist = host.albumArtist(item)
        val fileArtist = if (artist == null && sheet != null) {
            val title = host.title(item)
            runInterruptible(Dispatchers.IO) {
                LibraryProbe.wholeFileArtistFallback(sheet, audio, id, title, artist, albumArtist)
            }
        } else null
        if (!active() || host.current.value !== item || CueSongOrder.isWholeFile(id) != wholeFile) return
        val resolvedFileArtist = fileArtist ?: if (wholeFile) readyWholeFileArtist(item) else null
        cueFileArtist.value = resolvedFileArtist?.let { ShownArtist(item, it, wholeFile) }
        if (wholeFile) {
            updateVisibleArtist(item, resolvedFileArtist)
            return
        }
        val fallback = artist ?: albumArtist
        val tracks = if (fallback == null) cueTracks else cueTracks.map { track ->
            if (track.performer == null) track.copy(performer = fallback) else track
        }

        var linkedStart: Long? = null
        host.progress.map { progress ->
            if (progress == null) null else {
                val position = host.position.invoke(progress) as Long
                val duration = host.duration.invoke(progress) as Long
                cueTrackAt(tracks, position, duration)
            }
        }.onEach { track ->
            if (!followsCue(item)) return@onEach
            if (track == null) {
                if (linkedStart != null || display.value != null) discLink.publish(null, null)
                linkedStart = null
            } else if (linkedStart != track.startFrame) {
                // Use the same path as the disc plugin. Retry on the next
                // progress event if the Workshop item is still transitioning.
                val playbackItem = runCatching { LibraryProbe.current() }.getOrNull()
                val path = playbackItem?.takeIf { LibraryProbe.pathOf(it) == audio }?.path
                if (path != null) {
                    discLink.publish(path, track.startFrame, track.declaredPerformer, sheet?.albumPerformer)
                    linkedStart = track.startFrame
                }
            }
        }.distinctUntilChanged().collect { track ->
            if (followsCue(item)) {
                if (track != null && id != null) {
                    lyrics.select(scope, id, track) { followsCue(item) }
                } else {
                    lyrics.clear(id)
                }
                display.value = track?.let { Display(item, tracks, it) }
                if (track == null) {
                    textBinding?.restoreVisibleLabel(Role.TITLE)
                    updateVisibleArtist(item, fileArtist)
                } else {
                    updateVisibleMetadata(item, track)
                }
                status(if (track == null) "已找到 CUE，等待进入分轨区间" else "播放位置匹配第 ${track.number} 轨")
            }
        }
    }

    private fun updateVisibleMetadata(item: Any, track: CueTrack) {
        val text = textBinding ?: return
        if (Role.TITLE !in boundLabels) {
            if (runCatching { text.updateVisibleLabel(item, Role.TITLE, track.title) }.getOrDefault(false)) {
                titleStatus = "已更新当前页面第 ${track.number} 轨"
            }
        }
        updateVisibleArtist(item, track.performer)
    }

    private fun updateVisibleArtist(item: Any, artist: String?) {
        val text = textBinding ?: return
        if (artist == null) {
            text.restoreVisibleLabel(Role.ARTIST)
        } else if (Role.ARTIST !in boundLabels) {
            runCatching { text.updateVisibleLabel(item, Role.ARTIST, artist) }
        }
    }

    fun bookletPosition(id: String): Long? {
        val item = host.current.value ?: return null
        if (host.id.invoke(item) != id) return null
        return host.progress.value?.let { host.position.invoke(it) as Long }
    }

    fun bookletTrack(): CueTrack? = display.value?.takeIf { followsCue(it.item) }?.track

    @Composable
    fun currentTrack(): CueTrack? = currentDisplay()?.track

    @Composable
    private fun currentDisplay(): Display? =
        display.collectAsState().value?.takeIf { followsCue(it.item) }

    @Composable
    private fun currentCueProgress(match: Display?): TrackProgress? {
        if (match == null) return null
        val snapshot = host.progress.collectAsState().value ?: return null
        return cueProgress(match, snapshot)
    }

    private fun cueProgress(match: Display, snapshot: Any): TrackProgress? {
        val position = host.position.invoke(snapshot) as Long
        val duration = host.duration.invoke(snapshot) as Long
        val track = cueTrackAt(match.tracks, position, duration) ?: return null
        val window = CuePlaybackWindow.from(track, duration) ?: return null
        return TrackProgress(track, window, position)
    }

    @Composable
    private fun renderProgress(call: UiHookCall, seekbar: HostMiniSeekbar) {
        val modifier = call.arguments.firstOrNull() as? Modifier ?: Modifier
        val match = currentDisplay()
        val progress = currentCueProgress(match)
        if (match == null || progress == null) {
            invoke(seekbar.render, modifier, currentComposer, 0, 0)
            SideEffect { reportProgress("使用原生进度") }
            return
        }

        val (track, window, position) = progress
        val radius = (seekbar.cornerRadius.invoke(seekbar.geometry.current) as Float).coerceAtLeast(0f)
        val color = SaltTheme.colors.text
        key(match.item, track) {
            CueMiniSeekbar(modifier, window, position, color, radius, seekbar.padding) { fraction ->
                seekWithinCue(match, track, window, fraction)
            }
        }
        SideEffect { reportProgress("已显示第 ${track.number} 轨（${formatCueTime(window.durationMs)}）") }
    }

    private fun reportProgress(next: String) {
        if (progressStatus != next) {
            progressStatus = next
            publishStatus()
        }
    }

    private fun seekWithinCue(
        match: Display, track: CueTrack, window: CuePlaybackWindow, fraction: Float
    ): Boolean {
        if (!followsCue(match.item)) return false
        val progress = host.progress.value?.let { cueProgress(match, it) } ?: return false
        if (progress.track != track || progress.window != window) return false
        val target = window.seekPosition(fraction) ?: return false
        return try {
            WorkshopApi.playback.seekTo(target)
            true
        } catch (error: Exception) {
            status("分轨定位失败：${error.javaClass.simpleName}")
            false
        }
    }

    @Composable
    private fun renderText(call: UiHookCall, text: HostMiniPlayerText) {
        val role = remember(text) { text.origin() } ?: return
        val original = call.arguments.firstOrNull() as? String ?: return
        val anchor = remember { MiniPlayerLabelAnchor() }
        val composition = currentComposer.compositionData
        val match = currentDisplay()
        val label = when (role) {
            Role.TITLE -> match?.track?.title
            Role.ARTIST -> if (match != null) match.track.performer else {
                // The selected song carries its known credit before a playback item is published.
                cueFileArtist.collectAsState().value?.takeIf {
                    active() && host.current.value === it.item &&
                        it.wholeFile == CueSongOrder.isWholeFile(host.id.invoke(it.item) as? String)
                }?.name
                    ?: host.current.value?.let(::readyWholeFileArtist)
            }
            Role.ELAPSED -> currentCueProgress(match)?.let {
                formatCueTime(it.window.elapsedMs(it.position))
            }
            Role.DURATION -> currentCueProgress(match)?.let { formatCueTime(it.window.durationMs) }
        }
        DisposableEffect(anchor) {
            onDispose {
                anchor.restore()
                boundLabels -= role
            }
        }
        SideEffect {
            if (role == Role.TITLE || role == Role.ARTIST) text.restoreVisibleLabel(role)
            val updated = if (label == null) {
                anchor.restore(original)
                false
            } else anchor.update(composition, original, label)
            if (role == Role.TITLE || role == Role.ARTIST) {
                if (label == null || updated) boundLabels += role else boundLabels -= role
            }
            if (role == Role.TITLE) {
                val next = when {
                    match == null -> "已进入原生标题，等待匹配分轨"
                    updated -> "已绘制第 ${match.track.number} 轨"
                    else -> "已进入原生标题，等待文本节点"
                }
                if (titleStatus != next) {
                    titleStatus = next
                    publishStatus()
                }
            }
            if (role == Role.DURATION) {
                val next = when {
                    label == null -> "使用原生时长"
                    updated -> "当前分轨 $label"
                    else -> "等待文本节点"
                }
                if (timeStatus != next) {
                    timeStatus = next
                    publishStatus()
                }
            }
        }
    }

    @Composable
    private fun renderAlbumRow(call: UiHookCall, row: HostAlbumRow) {
        val args = call.arguments
        val item = args[0]
        val rowScope = LocalCueAlbumRow.current
        val playing = if (rowScope != null && item != null) currentTrack() else null
        val visibleCue = if (playing != null && item != null && rowScope != null) {
            rowScope.cues[row.id(item)]?.let(CueRemoval::visibleAlbum)
        } else null
        val hasPlayingCueRow = visibleCue?.indexOfPlayingTrack(playing)?.let { it >= 0 } == true
        val audio = if (playing == null || item == null || rowScope?.useTitleFallback != true || hasPlayingCueRow) {
            null
        } else remember(item) {
            LibraryProbe.localPath(host.path.invoke(row.converter.invoke(null, item)) as? String)
        }
        val title = playing?.takeIf { it.audio == audio }?.title
        val rendered = remember(item, title) {
            if (title == null) item else row.withTitle(checkNotNull(item), title)
        }
        val defaults = (if (args[1] == null) 2 else 0) or (if (args[2] == null) 4 else 0)
        NeutralNativeRowAccent(hasPlayingCueRow) {
            invoke(row.render, rendered, args[1], args[2], currentComposer, 0, defaults)
        }
        if (title != null) SideEffect {
            if (rowStatus != "已绘制分轨曲名") {
                rowStatus = "已绘制分轨曲名"
                publishStatus()
            }
        }
    }

    private fun invoke(method: Method, vararg arguments: Any?) {
        try {
            method.invoke(null, *arguments)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    override fun close() {
        lyrics.clear()
        discLink.close()
        CueAlbumSequence.clear()
        if (PlaybackProbe.queuePlaybackOwnsEnd === queueEndProbe) PlaybackProbe.queuePlaybackOwnsEnd = null
        shuffle?.close()
        shuffle = null
        scope.cancel()
        EventQueue.invokeLater { textBinding?.restoreVisibleLabels() }
        for (hook in hooks.asReversed()) runCatching { hook.close() }
        hooks.clear()
        if (display.value?.item?.let { host.current.value === it } == true) {
            runCatching { windowsMedia?.restore() }
        }
        windowsMedia = null
    }

    private data class TrackProgress(val track: CueTrack, val window: CuePlaybackWindow, val position: Long)

    private data class Display(val item: Any, val tracks: List<CueTrack>, val track: CueTrack)
    private data class ShownArtist(val item: Any, val name: String, val wholeFile: Boolean)

    private class HostAlbumRow {
        private val track = HostCatalog.track
        val caller = HostCatalog.owner("TrackLazyColumn (TrackLazyColumn.kt:")
        val render = HostCatalog.owner("TrackItemContent (TrackItem.kt:").declaredMethods.single {
            val types = it.parameterTypes
            JvmModifier.isStatic(it.modifiers) && JvmModifier.isPublic(it.modifiers) &&
                it.returnType == Void.TYPE && types.size == 6 &&
                types[0] == track && types[1] == Modifier::class.java &&
                types[3] == Composer::class.java && types.drop(4).all { it == Int::class.javaPrimitiveType }
        }
        val converter = HostCatalog.mediaConverter
        private val id = track.getMethod("getId")
        private val copy = track.declaredMethods.single { it.name == "copy\$default" && it.parameterCount == 26 }

        fun id(item: Any): String? = id.invoke(item) as? String

        fun withTitle(item: Any, title: String): Any {
            val args = copy.parameterTypes.map<Class<*>, Any?> {
                when (it) {
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            }.toTypedArray()
            args[0] = item
            args[2] = title
            args[args.lastIndex - 1] = -3 // Retain every field except title.
            return copy.invoke(null, *args)
        }
    }
}

internal class HostCurrentPlayback {
    private val media = HostCatalog.media
    private val monitor = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackMonitor")
    private val monitorInstance = monitor.getField("INSTANCE").get(null)
    private val mediaGetter = monitor.getMethod("getMediaItem")
    private val progressGetter = monitor.getMethod("getProgress")
    private val progressType = checkNotNull(progressGetter.flowType()) { "未找到宿主播放进度" }
    private val mediaFields = HostCatalog.accessors(media.getConstructor(*Array(6) { String::class.java }))
    val path = mediaFields.last()
    private val currentPath = PlaybackPath()
    fun audioPath(item: Any) = currentPath.resolve(path.invoke(item) as? String)
    val id = mediaFields.first()
    private val progressFields = HostCatalog.accessors(
        progressType.getConstructor(Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
    )
    val position = progressFields[0]
    val duration = progressFields[1]
    val current = mediaGetter.invoke(monitorInstance) as StateFlow<*>
    val progress = progressGetter.invoke(monitorInstance) as StateFlow<*>

    init {
        check(mediaGetter.flowType() == media) { "宿主播放项类型不匹配" }
    }

    fun title(item: Any): String? = mediaFields[1].invoke(item) as? String
    fun albumTitle(item: Any): String? = (mediaFields[3].invoke(item) as? String)?.takeIf { it.isNotBlank() }

    fun trackArtist(item: Any): String? = (mediaFields[2].invoke(item) as? String).artistName()

    fun albumArtist(item: Any): String? = (mediaFields[4].invoke(item) as? String).artistName()


    private fun Method.flowType(): Class<*>? {
        val signature = genericReturnType as? ParameterizedType ?: return null
        if (parameterCount != 0 || signature.rawType != StateFlow::class.java) return null
        return signature.actualTypeArguments.singleOrNull() as? Class<*>
    }
}
