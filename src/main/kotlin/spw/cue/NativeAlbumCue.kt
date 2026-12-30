package spw.cue

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ButtonDefaults
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltTheme
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.awt.EventQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal fun hideAlbumSource(cue: AlbumCue?, hideWhole: Boolean): Boolean =
    cue != null && cue.tracks.isNotEmpty() && (hideWhole || CueRemoval.fullyRemoved(cue))

internal fun albumPlaybackSources(
    tracks: List<AlbumHookTarget.Track>, matches: Map<String, AlbumCue>
): List<AlbumHookTarget.Track> {
    if (matches.isEmpty()) return tracks
    val removed = matches.filterValues(CueRemoval::fullyRemoved).keys
    return if (removed.isEmpty()) tracks else tracks.filterNot { it.id in removed }
}

private val albumCueRowStyle = TextStyle(
    fontSize = 16.sp,
    fontWeight = FontWeight.Normal,
    fontFeatureSettings = "tnum"
)

@OptIn(UnstableSpwWorkshopApi::class)
internal class NativeAlbumCue(
    private val target: AlbumHookTarget,
    private val active: () -> Boolean,
    private val hideWholeTrack: () -> Boolean,
    private val lookupScope: CoroutineScope,
    private val refresh: AlbumCueRefresh,
    private val refreshAlbum: (List<String>) -> Unit,
    private val openAlbum: (List<String>) -> Unit,
    private val currentTrack: @Composable () -> CueTrack?,
    private val report: (String) -> Unit
) {
    private data class MatchedAlbum(val page: Any, val trackId: String, val revision: Long)
    private class DiscRequest(val ids: List<String>, val revision: Long)
    private var discRequest: DiscRequest? = null
    private var discLookup: Job? = null
    private var discMatches by mutableStateOf<Pair<DiscRequest, AlbumPageCues>?>(null)
    private val multiDiscSeeking = mutableStateOf(false)
    private var matchedAlbum by mutableStateOf<Pair<MatchedAlbum, AlbumPageCues>?>(null)
    data class Artwork(val trackId: String, val revision: Long, val image: ImageBitmap)
    var artwork by mutableStateOf<Artwork?>(null)
        private set

    fun beforeList(call: MethodHookParam) {
        if (!active()) return
        try {
            val args = call.args
            val tracks = target.albumTracks(args)
            if (tracks.isEmpty()) return
            val page = target.page(args) ?: return
            val scope = args.lastOrNull() ?: return
            report("已收到专辑页回调，等待插入分轨区")
            val (proxy, list) = target.recordList(scope)
            args[args.lastIndex] = proxy
            val result = try {
                // This host passes the modified arguments only through invokeOriginal.
                call.invokeOriginal()
            } finally {
                args[args.lastIndex] = scope
            }
            if (!list.hasFooter || !active()) return
            call.setResult(result)
            val ids = tracks.map { it.id }
            val revision = refresh.revision(ids)
            val track = tracks.singleOrNull()
            val match = track?.let { MatchedAlbum(page, it.id, revision) }
            val resultForPage = pageCues(ids, revision, match)
            if (resultForPage?.showActions == true) {
                list.placeAlbumActions(target::isVisibleDiscHeading, { heading ->
                    if (active()) AlbumCueActions({ refreshAlbum(ids) }, { openAlbum(ids) }, resultForPage.recoverable, heading)
                    else heading()
                }, { appendAlbumActions(scope, ids, resultForPage) })
            }
            if (track == null) {
                val byId = tracks.associateBy { it.id }
                val matches = resultForPage?.matches.orEmpty()
                val hideWhole = hideWholeTrack()
                val hiddenIds = matches.filterValues { hideAlbumSource(it, hideWhole) }.keys
                val context = albumPlaybackSources(tracks, matches)
                val knownSequence = albumSequence(context, matches)
                list.applyByTrack(ids, hiddenIds, append = { id, hidden ->
                    // Reuse the album scan. Never add empty per-song CUE rows to a normal album.
                    matches[id]?.let { appendDisc(scope, byId.getValue(id), hidden, it, revision, knownSequence, context) }
                }, appendFallback = {
                    resultForPage?.let { appendMultiDisc(scope, tracks, revision, it) }
                }, cues = matches)
                return
            }

            val album = resultForPage?.matches?.get(track.id)
            val hide = hideAlbumSource(album, hideWholeTrack())
            val cues = if (album == null) emptyMap() else mapOf(track.id to album)
            list.apply(hide, cues) { hidden ->
                append(scope, checkNotNull(match), track, hidden, compact = true) || CueRemoval.fullyRemoved(album)
            }
        } catch (error: Exception) {
            report("构建专辑分轨区失败：${error.javaClass.simpleName}")
        }
    }

    fun afterList(call: MethodHookParam) {
        if (!active() || call.isOriginalSkipped || call.throwable != null) return
        try {
            val tracks = target.albumTracks(call.args)
            if (tracks.isEmpty()) return
            val page = target.page(call.args) ?: return
            val scope = call.args.lastOrNull() ?: return
            val ids = tracks.map { it.id }
            val revision = refresh.revision(ids)
            val track = tracks.singleOrNull()
            val match = track?.let { MatchedAlbum(page, it.id, revision) }
            val resultForPage = pageCues(ids, revision, match)
            if (track == null) {
                resultForPage?.let { appendMultiDisc(scope, tracks, revision, it) }
            } else {
                append(scope, checkNotNull(match), track, hidden = false, compact = false)
            }
            if (resultForPage?.showActions == true) appendAlbumActions(scope, ids, resultForPage)
        } catch (error: Exception) {
            report("读取专辑页失败：${error.javaClass.simpleName}")
        }
    }

    private fun loadDiscMatches(ids: List<String>, revision: Long): DiscRequest {
        discRequest?.takeIf { it.ids == ids && it.revision == revision }?.let { return it }
        discLookup?.cancel()
        val request = DiscRequest(ids, revision)
        discRequest = request
        discLookup = lookupScope.launch {
            try {
                val context = currentCoroutineContext()
                val albums = runInterruptible(Dispatchers.IO) {
                    LibraryProbe.findAlbumPage(request.ids) { active() && context.isActive }
                }
                EventQueue.invokeLater {
                    // A toggle or album change may have superseded this request while the lookup ran.
                    if (active() && discRequest === request) {
                        discMatches = request to albums
                        if (albums.sources.isEmpty()) {
                            report(if (albums.needsDiagnosis) "CUE 识别异常，可在管理分轨中查看诊断" else "普通专辑，沿用原生列表")
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (active()) report("查找多碟 CUE 失败：${error.javaClass.simpleName}")
            }
        }
        return request
    }

    private fun cancelDiscLookup() {
        discRequest = null
        discLookup?.cancel()
        discLookup = null
    }

    // Read observable results before changing the host list. Pending or stale
    // results must leave the original heading and unnumbered layout untouched.
    private fun pageCues(ids: List<String>, revision: Long, single: MatchedAlbum?): AlbumPageCues? {
        if (single != null) {
            cancelDiscLookup()
            return matchedAlbum?.takeIf { it.first == single }?.second
        }
        val request = loadDiscMatches(ids, revision)
        return discMatches?.takeIf { it.first === request }?.second
    }

    private fun appendAlbumActions(scope: Any, ids: List<String>, result: AlbumPageCues) {
        try {
            target.appendCue(scope, "album-actions:${ids.first()}") {
                if (active()) AlbumCueActions({ refreshAlbum(ids) }, { openAlbum(ids) }, result.recoverable)
            }
        } catch (error: Exception) {
            report("追加 CUE 管理操作失败：${error.javaClass.simpleName}")
        }
    }

    private fun appendDisc(
        scope: Any, track: AlbumHookTarget.Track, hidden: Boolean, resolvedCue: AlbumCue,
        revision: Long, sequence: CueAlbumSequence?, context: List<AlbumHookTarget.Track>
    ) {
        try {
            target.appendCue(scope, track.id) {
                if (active()) {
                    AlbumCueRows(track.id, hidden, active, report, currentTrack, revision, multiDiscSeeking, resolvedCue,
                        playForAlbum = { cue ->
                            playbackFor(track, sequence?.takeIf { it.hasDisc(track.id) }
                                ?: albumSequence(context, mapOf(track.id to cue)), context)
                        })
                }
            }
        } catch (error: Exception) {
            report("追加分轨区失败：${error.javaClass.simpleName}")
        }
    }

    private fun appendMultiDisc(
        scope: Any, tracks: List<AlbumHookTarget.Track>, revision: Long, page: AlbumPageCues
    ) {
        if (!active() || page.sources.isEmpty()) return
        val ids = tracks.map { it.id }
        val byId = tracks.associateBy { it.id }
        target.appendCue(scope, ids.joinToString(prefix = "multi-disc:", separator = ",") { "${it.length}:$it" }) {
            if (active()) {
                MultiDiscCueRows(ids, revision, page, active, report, currentTrack) { id, matches ->
                    val context = albumPlaybackSources(tracks, matches)
                    byId[id]?.let { playbackFor(it, albumSequence(context, matches), context) }
                }
            }
        }
    }

    private fun albumSequence(tracks: List<AlbumHookTarget.Track>, matches: Map<String, AlbumCue>): CueAlbumSequence? {
        val playback = target.playback ?: return null
        val discs = tracks.map { track ->
            val cue = matches[track.id] ?: return@map null
            val audio = cue.tracks.firstOrNull()?.audio ?: return@map null
            if (cue.durationMs <= 0 || cue.tracks.any { it.audio != audio }) return@map null
            CueAlbumSequence.Disc(track.id, audio, cue) { position, switchSource ->
                val queue = albumPlaybackSources(tracks, matches)
                if (track in queue) playback.playAt(track, position, switchSource, queue, replaceQueue = true)
            }
        }
        return if (discs.any { it != null }) CueAlbumSequence(discs, active = active) else null
    }

    private fun playbackFor(
        track: AlbumHookTarget.Track, sequence: CueAlbumSequence? = null,
        context: List<AlbumHookTarget.Track> = listOf(track)
    ): ((Long, Boolean) -> Unit)? = target.playback?.let { playback ->
        { position, switchSource ->
            CueSongOrder.clear()
            if (sequence != null && sequence.hasDisc(track.id)) {
                sequence.select(track.id, position, switchSource)
            } else {
                CueAlbumSequence.clear()
                playback.playAt(track, position, switchSource, context, replaceQueue = true)
            }
        }
    }

    private fun append(
        scope: Any, match: MatchedAlbum, track: AlbumHookTarget.Track, hidden: Boolean, compact: Boolean
    ): Boolean {
        if (!active()) return false
        return try {
            target.appendCue(scope, match.trackId) {
                if (active()) {
                    AlbumCueRows(match.trackId, hidden, active, report, currentTrack, match.revision,
                        playForAlbum = { cue -> playbackFor(track, albumSequence(listOf(track), mapOf(track.id to cue))) }
                    ) { result, cover ->
                        if (refresh.revision(listOf(match.trackId)) != match.revision) return@AlbumCueRows
                        if (result?.showActions == true) {
                            matchedAlbum = match to result
                            artwork = cover?.let { Artwork(match.trackId, match.revision, it) }
                        } else if (matchedAlbum?.first == match) {
                            matchedAlbum = null
                            artwork = null
                        }
                    }
                }
            }
            report(if (compact) "已在整轨区下方插入分轨区" else "已通过后备路径追加分轨区")
            true
        } catch (error: Exception) {
            report("追加分轨区失败：${error.javaClass.simpleName}")
            false
        }
    }
}

@Composable
private fun AlbumCueActions(
    refresh: () -> Unit, open: () -> Unit, removed: Boolean, heading: (@Composable () -> Unit)? = null
) {
    val refreshInteraction = remember { MutableInteractionSource() }
    val openInteraction = remember { MutableInteractionSource() }
    val refreshHovered by refreshInteraction.collectIsHoveredAsState()
    val openHovered by openInteraction.collectIsHoveredAsState()
    val theme = nativeSongRowTheme()
    val refreshHint = "重新识别本专辑的 CUE"
    val openHint = if (removed) "已识别到整碟移除记录，点击核对并恢复" else "管理本专辑的分轨"
    Row(
        Modifier.fillMaxWidth().padding(end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BoxWithConstraints(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            heading?.invoke()
            val hint = when {
                refreshHovered -> refreshHint
                openHovered -> openHint
                else -> null
            }
            // Keep the hint in this header so switching pages cannot leave a popup scene behind.
            if (hint != null && (heading == null || maxWidth >= 300.dp)) {
                NativeAlbumText(hint, Modifier.align(Alignment.CenterEnd), singleLine = true,
                    style = theme.detailStyle, color = theme.detailColor)
            }
        }
        AlbumCueAction("重新识别 CUE", refreshHint, refreshInteraction, refresh)
        AlbumCueAction(if (removed) "管理分轨 · 可恢复" else "管理分轨", openHint, openInteraction, open)
    }
}

@Composable
private fun AlbumCueAction(
    label: String, hint: String, interaction: MutableInteractionSource, onClick: () -> Unit
) {
    BasicButton(
        onClick = onClick,
        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand).semantics { contentDescription = hint },
        size = ControlSize.Small,
        colors = ButtonDefaults.colors(ButtonAppearance.Plain).copy(contentColor = SaltTheme.colors.text),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
        interactionSource = interaction
    ) {
        NativeAlbumText(label, singleLine = true)
    }
}

@Composable
private fun AlbumCueRows(
    trackId: String, wholeTrackHidden: Boolean, active: () -> Boolean,
    report: (String) -> Unit, currentTrack: @Composable () -> CueTrack?, revision: Long, sharedSeeking: MutableState<Boolean>? = null,
    resolvedCue: AlbumCue? = null, playForAlbum: (AlbumCue) -> ((Long, Boolean) -> Unit)?,
    onMatch: ((AlbumPageCues?, ImageBitmap?) -> Unit)? = null
) {
    var cue by remember(trackId, revision, resolvedCue) { mutableStateOf(resolvedCue) }
    LaunchedEffect(trackId, revision, resolvedCue) {
        if (resolvedCue != null) return@LaunchedEffect
        report("正在通过公开曲库查找整轨及对应的 CUE")
        try {
            val (result, image) = runInterruptible(Dispatchers.IO) {
                val page = LibraryProbe.findAlbumPage(listOf(trackId), active)
                val image = page.sources.firstOrNull()?.audio?.takeIf { onMatch != null }?.let { audio ->
                    runCatching { FolderCover.loadAlbum(listOf(audio))?.toComposeImageBitmap() }.getOrNull()
                }
                page to image
            }
            if (!active()) return@LaunchedEffect
            val loaded = result.matches[trackId]
            cue = loaded
            val tracks = loaded?.tracks.orEmpty()
            onMatch?.invoke(result, image)
            report(when {
                result.needsDiagnosis -> "CUE 识别异常，可在管理分轨中查看诊断"
                tracks.isEmpty() -> "普通专辑，沿用原生列表"
                else -> "已识别 ${tracks.size} 轨，等待界面应用"
            })
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onMatch?.invoke(null, null)
            report("查找 CUE 失败：${if (error is IllegalStateException) error.message else error.javaClass.simpleName}")
        }
    }
    val loaded = cue ?: return
    val album = CueRemoval.visibleAlbum(loaded)
    if (album.tracks.isEmpty()) return
    SideEffect { report("已提交至原生布局 · ${album.tracks.size} 轨") }
    val seeking = sharedSeeking ?: remember(trackId) { mutableStateOf(false) }
    AlbumCueSection(album, null, wholeTrackHidden, playForAlbum(loaded), active, seeking, currentTrack())
}

@Composable
private fun MultiDiscCueRows(
    ids: List<String>, revision: Long, page: AlbumPageCues, active: () -> Boolean, report: (String) -> Unit,
    currentTrack: @Composable () -> CueTrack?,
    playAt: (String, Map<String, AlbumCue>) -> ((Long, Boolean) -> Unit)?
) {
    val seeking = remember(ids, revision) { mutableStateOf(false) }
    val sources = page.sources
    val matches = page.matches
    val visible = sources.map { it to CueRemoval.visibleAlbum(it.cue) }.filter { it.second.tracks.isNotEmpty() }
    if (visible.isEmpty()) return
    SideEffect { report("已提交至原生布局 · ${visible.size} 碟 · ${visible.sumOf { it.second.tracks.size }} 轨") }
    val playing = currentTrack()
    Column {
        for ((source, album) in visible) {
            key(source.trackId) {
                val filename = source.audio.fileName.toString()
                val duplicateName = sources.count { it.audio.fileName == source.audio.fileName } > 1
                val label = if (duplicateName) "${source.audio.parent.fileName}/$filename" else filename
                AlbumCueSection(album, label, false, playAt(source.trackId, matches), active, seeking, playing)
            }
        }
    }
}

@Composable
private fun AlbumCueSection(
    album: AlbumCue, label: String?, wholeTrackHidden: Boolean, playAt: ((Long, Boolean) -> Unit)?,
    active: () -> Boolean, seekingState: MutableState<Boolean>, playing: CueTrack?
) {
    var seeking by seekingState
    val scope = rememberCoroutineScope()
    val tracks = album.tracks
    if (tracks.isEmpty()) return
    val theme = nativeSongRowTheme()
    val playingIndex = album.indexOfPlayingTrack(playing)
    val accent = theme.accentColor
    val gap = theme.gap.dp
    val durationWidth = with(LocalDensity.current) { (48.dp.roundToPx() + 2 * gap.roundToPx()).toDp() }
    val durationStyle = theme.detailStyle.copy(fontFeatureSettings = "tnum")
    Column(Modifier.fillMaxWidth().padding(start = 12.dp)) {
        val heading = if (label == null) "分轨 ${tracks.size}" else "$label · 分轨 ${tracks.size}"
        NativeAlbumText(heading, Modifier.padding(horizontal = 4.dp, vertical = 12.dp), singleLine = true)
        if (wholeTrackHidden && playAt == null) {
            NativeAlbumText("使用专辑播放按钮开始播放后，点选分轨即可跳转。", Modifier.padding(horizontal = 12.dp))
        }
        for ((index, track) in tracks.withIndex()) {
            val playingColor = accent.takeIf { index == playingIndex }
            Row(
                modifier = Modifier.fillMaxWidth().clickable(enabled = !seeking) {
                    if (active() && !seeking) {
                        seeking = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val context = currentCoroutineContext()
                                    LibraryProbe.playAlbumTrack(track, album.durationMs, { active() && context.isActive }, playAt)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                if (active()) WorkshopApi.ui.toast(
                                    error.message ?: "分轨定位失败", WorkshopApi.Ui.ToastType.Warning
                                )
                            } finally {
                                seeking = false
                            }
                        }
                    }
                }.heightIn(min = 40.dp).padding(start = 24.dp, end = gap, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                NativeAlbumText(
                    track.number.toString().padStart(2, '0'),
                    Modifier.width(32.dp),
                    singleLine = true,
                    style = albumCueRowStyle,
                    color = playingColor
                )
                NativeAlbumText(
                    track.title,
                    Modifier.weight(1f).padding(end = 12.dp),
                    singleLine = true,
                    style = albumCueRowStyle,
                    color = playingColor
                )
                NativeAlbumText(
                    album.trackDurationLabels[index],
                    Modifier.width(durationWidth),
                    singleLine = true,
                    style = durationStyle,
                    color = playingColor ?: theme.detailColor
                )
            }
        }
    }
}
