package spw.cue

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ButtonDefaults
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.Icon
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltConfigs
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.Close
import com.moriafly.salt.ui.icons.SaltIcons
import com.moriafly.salt.ui.icons.Uncheck
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.layout.LazyLayoutCacheWindow
import com.moriafly.salt.ui.lazy.rememberLazyListState
import com.moriafly.salt.ui.rememberScrollState
import com.moriafly.salt.ui.verticalScroll

@Composable
internal fun ProbeWindowTheme(content: @Composable (ProbeColors) -> Unit) {
    val host = probeHostTheme()
    val dark = host?.isDark ?: isSystemInDarkTheme()
    val colors = remember(dark, host) { probeColors(dark, host) }
    val configs = remember(dark) { SaltConfigs.default(isDarkTheme = dark) }
    val palette = remember(colors, dark) {
        val defaults = if (dark) SaltColors.defaultDark() else SaltColors.defaultLight()
        defaults.copy(
            highlight = colors.accent,
            onHighlight = colors.onAccent,
            text = colors.text,
            subText = colors.secondary,
            background = colors.background,
            subBackground = colors.panel,
            popup = colors.header,
            stroke = colors.border
        )
    }
    val hostFont = host?.detailStyle?.fontFamily
    val textStyles = SaltTheme.textStyles
    SaltTheme(
        configs = configs,
        dynamicColors = SaltDynamicColors(light = palette, dark = palette),
        textStyles = if (hostFont == null) textStyles else textStyles.copy(
            main = textStyles.main.copy(fontFamily = hostFont),
            sub = textStyles.sub.copy(fontFamily = hostFont)
        )
    ) {
        content(colors)
    }
}

@Composable
internal fun ProbeWindowContent(
    colors: ProbeColors,
    playingTrack: CueTrack?,
    version: String,
    source: String?,
    result: ProbeResult?,
    selectedRow: Int,
    status: String,
    busy: Boolean,
    playLabel: String?,
    diagnostics: Boolean,
    report: String,
    showingApi: Boolean,
    managedAlbumIds: List<String>?,
    showCueSongs: Boolean,
    onDiscover: () -> Unit,
    onOpen: () -> Unit,
    onSelect: (Int) -> Unit,
    onPlay: (Int) -> Unit,
    onToggleDiagnostics: () -> Unit,
    onShowApi: () -> Unit,
    onRetry: () -> Unit,
    onRefreshReport: () -> Unit,
    onDiagnoseSongs: () -> Unit,
    onMountSongs: () -> Unit,
    onCopyRecognition: (String) -> Boolean,
    visibility: SongVisibilityRecords,
    onRestoreHiddenSongs: (Set<String>?) -> Unit,
    onSeek: () -> Unit,
    onCleanup: (suspend (CueCleanup?) -> CueCleanup)? = null,
    onRecoverAlbum: ((AlbumRecovery) -> Unit)? = null
) {
    val panelShape = SaltTheme.shapes.medium
    val tracks = result?.sheet?.tracks.orEmpty()
    val managingAlbum = managedAlbumIds != null
    val recognition = if (diagnostics && !showingApi) remember(result?.albumRecognition, visibility, showCueSongs) {
        result?.albumRecognition?.let { describeAlbumCueRecognition(it, visibility, showCueSongs) }
    } else null
    var copyStatus by remember(recognition?.text, showingApi, diagnostics) { mutableStateOf("") }
    val viewKey = managedAlbumIds ?: result
    val search = remember(viewKey) { TextFieldState() }
    val query = search.text.toString()
    var filter by remember(viewKey) { mutableStateOf(CueTrackStatusFilter.All) }
    val trackKeys = remember(tracks) { tracks.map(SongVisibility::key) }
    val managedKeys = remember(trackKeys, visibility.removedFromLibrary) {
        trackKeys.filterTo(hashSetOf()) { it !in visibility.removedFromLibrary }
    }
    val recoveryPlan = remember(managedAlbumIds, result, visibility.removedFromLibrary) {
        managedAlbumIds?.let { result?.albumRecovery(it, visibility.removedFromLibrary) }
    }
    val filteredTracks = remember(tracks, trackKeys, query, filter, visibility) {
        filterManagedCueTracks(tracks, trackKeys, query, filter, visibility)
    }
    var checkedKeys by remember(viewKey, query, filter) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(viewKey, managedKeys) {
        checkedKeys = checkedKeys.intersect(managedKeys)
    }
    val rows = remember(tracks, trackKeys, filteredTracks, visibility.removedFromLibrary) {
        cueWindowRows(tracks, trackKeys, filteredTracks, visibility.removedFromLibrary)
    }
    val playingIndex = cueWindowPlayingIndex(tracks, playingTrack).takeIf { trackKeys.getOrNull(it) in managedKeys } ?: -1
    var locateRevision by remember(viewKey) { mutableStateOf(0L) }
    var locateTarget by remember(viewKey) { mutableStateOf(-1) }
    var handledLocate by remember(viewKey) { mutableStateOf(0L) }
    val listState = key(viewKey) { rememberLazyListState() }
    LaunchedEffect(viewKey, query, filter, locateRevision) {
        val target = if (handledLocate != locateRevision) {
            handledLocate = locateRevision
            rows.indexOfFirst { it is CueWindowRow.Track && it.index == locateTarget }.coerceAtLeast(0)
        } else 0
        listState.scrollToItem(target)
    }
    val selectedVisible = filteredTracks.any { it.index == selectedRow }
    Column(
        Modifier.fillMaxSize().background(colors.background).padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ProbeText(if (diagnostics && managingAlbum && !showingApi) "识别诊断"
                    else if (diagnostics) "诊断" else "CUE 分轨", colors.text, 24, weight = FontWeight.SemiBold)
                ProbeText(
                    if (diagnostics) "CUE for Salt Player · v$version"
                    else result?.sheet?.title ?: source ?: "CUE for Salt Player · v$version",
                    colors.secondary, 13, lines = 1
                )
            }
            ProbeAction(if (diagnostics) "返回分轨" else if (managingAlbum) "识别诊断" else "诊断",
                onClick = onToggleDiagnostics)
        }

        if (diagnostics) {
            val scope = rememberCoroutineScope()
            var reviewing by remember { mutableStateOf(false) }
            var plan by remember { mutableStateOf<CueCleanup?>(null) }
            var message by remember { mutableStateOf<String?>(null) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ProbeAction(
                    if (showingApi) "CUE 诊断" else "原生接口报告",
                    onClick = onShowApi
                )
                ProbeAction("复制多选与随机记录") {
                    copyStatus = if (onCopyRecognition(CueSessionTrace.report())) "已复制" else "复制失败"
                }
                if (message != null && !reviewing) ProbeAction(if (plan != null) "取消" else "关闭结果") {
                    plan = null
                    message = null
                }
                if (onCleanup != null && (visibility.removedFromLibrary.isNotEmpty() || plan != null)) {
                    val previous = plan
                    if (previous != null) ProbeText("核对下方文件后再确认", colors.secondary, 12)
                    ProbeAction(if (previous == null) "检查残留整轨" else "确认移除 ${previous.sources.size} 个整轨",
                        enabled = !busy && !reviewing) {
                        reviewing = true
                        plan = null
                        message = "正在核对整轨与分轨记录…"
                        scope.launch {
                            try {
                                val review = onCleanup(previous)
                                if (previous == null) {
                                    plan = review.takeIf { it.sources.isNotEmpty() }
                                    message = review.preview
                                } else message = "已提交椒盐处理，受歌单保护的整轨可能保留。"
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                message = error.message ?: "无法处理整轨，请重新检查"
                            } finally {
                                reviewing = false
                            }
                        }
                    }
                }
                if (showingApi) ProbeAction("重新注册专辑页", onClick = onRetry)
                if (recognition != null) {
                    ProbeAction("重新识别 CUE", enabled = !busy, onClick = onDiscover)
                    ProbeAction("复制诊断摘要", enabled = !busy) {
                        copyStatus = if (onCopyRecognition(recognition.text)) "已复制" else "复制失败"
                    }
                }
                if (copyStatus.isNotEmpty()) ProbeText(copyStatus, colors.secondary, 12)
            }
            if (recognition != null && recognition.recoveryKeys.isNotEmpty()) {
                ProbeAction("恢复本专辑（${recognition.recoveryKeys.size}）", enabled = !busy) {
                    onRestoreHiddenSongs(recognition.recoveryKeys)
                }
            }
            if (showingApi) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ProbeAction("开始歌曲页诊断", onClick = onDiagnoseSongs)
                    ProbeAction("本次试挂载分轨", onClick = onMountSongs)
                    ProbeAction("刷新报告", onClick = onRefreshReport)
                    ProbeAction("复制原生接口报告", enabled = report.isNotBlank()) {
                        copyStatus = if (onCopyRecognition(report)) "已复制" else "复制失败"
                    }
                }
            }
            key(showingApi, message) {
                val scroll = rememberScrollState()
                Box(Modifier.weight(1f).fillMaxWidth().clip(panelShape).background(colors.panel).border(1.dp, colors.border, panelShape)) {
                    SelectionContainer(
                        Modifier.fillMaxSize().verticalScroll(scroll).padding(start = 16.dp, top = 12.dp, end = 20.dp, bottom = 12.dp)
                    ) {
                        val content = message ?: when {
                            recognition == null -> report.ifBlank { status }
                            busy -> "$status\n\n${recognition.text}"
                            else -> recognition.text
                        }
                        ProbeText(content, colors.text, 13, lines = Int.MAX_VALUE)
                    }
                    CueScrollbar(
                        scroll,
                        Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 6.dp)
                    )
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ProbeAction(if (managingAlbum) "重新识别 CUE" else "查找当前 CUE",
                    enabled = !busy, onClick = onDiscover)
                ProbeAction("打开 CUE 文件…", enabled = !busy, onClick = onOpen)
                ProbeText(
                    if (result?.sheet?.title != null) source.orEmpty() else "",
                    colors.secondary, 12, Modifier.weight(1f).padding(start = 4.dp),
                    lines = 1, alignment = TextAlign.End
                )
            }

            if (recoveryPlan != null && onRecoverAlbum != null && !busy) {
                var confirm by remember(recoveryPlan) { mutableStateOf(false) }
                val n = recoveryPlan.keys.size
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ProbeText(if (confirm) "仅恢复本专辑这 $n 轨，保留歌曲页隐藏设置。"
                        else "已识别 ${recoveryPlan.files.size} 个音频的 $n 条分轨，均命中移除记录。",
                        colors.text, 13, Modifier.weight(1f), lines = 2)
                    if (confirm) {
                        ProbeAction("取消") { confirm = false }
                        ProbeAction("确认恢复", primary = true) {
                            confirm = false
                            search.clearText()
                            filter = CueTrackStatusFilter.All
                            onRecoverAlbum(recoveryPlan)
                        }
                    } else ProbeAction("恢复本专辑分轨", primary = true) { confirm = true }
                }
            }
            if (managedKeys.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    var focused by remember { mutableStateOf(false) }
                    BasicTextField(
                        state = search, enabled = !busy, lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = SaltTheme.textStyles.main.copy(color = colors.text, fontSize = 14.sp),
                        cursorBrush = SolidColor(colors.accentText),
                        modifier = Modifier.weight(1f).onFocusChanged { focused = it.isFocused }
                            .clip(panelShape).background(colors.panel)
                            .border(if (focused) 2.dp else 1.dp, if (focused) colors.accentText else colors.border, panelShape)
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                            .semantics { contentDescription = "搜索曲名或艺术家" },
                        decorator = { field ->
                            Box {
                                if (query.isEmpty()) ProbeText("搜索曲名或艺术家", colors.secondary, 14)
                                field()
                            }
                        }
                    )
                    if (query.isNotEmpty()) {
                        BasicButton(
                            onClick = { search.clearText() }, enabled = !busy,
                            modifier = Modifier.size(30.dp),
                            size = ControlSize.Small, contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.colors(ButtonAppearance.Subtle)
                        ) { Icon(SaltIcons.Close, "清除搜索", Modifier.size(16.dp)) }
                    }
                    ProbeText("${filteredTracks.size} / ${managedKeys.size} 轨", colors.secondary, 12)
                }
            }
            if (managedKeys.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    CueTrackStatusFilter.entries.forEach { option ->
                        ProbeAction(option.label, enabled = !busy, primary = filter == option) { filter = option }
                    }
                    Box(Modifier.weight(1f))
                    ProbeAction("定位播放", enabled = !busy && playingIndex >= 0) {
                        search.clearText()
                        filter = CueTrackStatusFilter.All
                        locateTarget = playingIndex
                        locateRevision += 1
                        onSelect(playingIndex)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ProbeAction("全选结果", enabled = !busy && filteredTracks.isNotEmpty()) {
                        checkedKeys = filteredTracks.mapTo(linkedSetOf()) { trackKeys[it.index] }
                    }
                    ProbeAction("清除勾选", enabled = !busy && checkedKeys.isNotEmpty()) { checkedKeys = emptySet() }
                    ProbeText("已勾选 ${checkedKeys.size} 轨 · 点击左侧圆圈可多选", colors.secondary, 13)
                }
            }
            if (visibility.hiddenInSongs.any { it !in visibility.removedFromLibrary }) {
                val albumKeys = managedKeys.intersect(visibility.hiddenInSongs)
                val recovery = cueRecoveryPlan(checkedKeys, filteredTracks, trackKeys, visibility)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ProbeAction("恢复勾选分轨（${recovery.checked.size}）", enabled = !busy && recovery.checked.isNotEmpty()) {
                        onRestoreHiddenSongs(recovery.checked)
                        checkedKeys = emptySet()
                    }
                    ProbeAction("恢复当前结果（${recovery.visible.size}）", enabled = !busy && recovery.visible.isNotEmpty()) {
                        onRestoreHiddenSongs(recovery.visible)
                        checkedKeys = emptySet()
                    }
                    if (managingAlbum) {
                        ProbeAction("恢复本专辑", enabled = !busy && albumKeys.isNotEmpty()) {
                            onRestoreHiddenSongs(albumKeys)
                        }
                    }
                    ProbeAction("全部恢复", enabled = !busy) { onRestoreHiddenSongs(null) }
                }
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().clip(panelShape)
                    .background(colors.panel).border(1.dp, colors.border, panelShape)
            ) {
                if (filteredTracks.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        ProbeText(
                            when {
                                busy -> "正在读取 CUE…"
                                managedKeys.isNotEmpty() -> "没有匹配的分轨"
                                recoveryPlan != null -> "分轨已从曲库移除。可在上方恢复，无需重新导入音频。"
                                tracks.isNotEmpty() -> "分轨已从曲库移除，请在专辑详情中管理或重新导入整轨。"
                                else -> "暂无分轨"
                            },
                            colors.secondary, 15, alignment = TextAlign.Center
                        )
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().background(colors.header)
                            .padding(start = 16.dp, end = 24.dp).height(38.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ProbeText("选择", colors.secondary, 12, Modifier.width(34.dp))
                        ProbeText("轨号", colors.secondary, 12, Modifier.width(46.dp))
                        ProbeText("曲名 / 艺术家", colors.secondary, 12, Modifier.weight(1f))
                        TrackDurationCell("时长", colors.secondary)
                    }
                    key(viewKey) {
                        Box(Modifier.weight(1f)) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize().padding(start = 6.dp, end = 14.dp),
                                state = listState,
                                cacheWindow = remember {
                                    LazyLayoutCacheWindow(
                                        aheadFraction = .5f, behindFraction = .25f, isNonScrollCachingEnabled = false
                                    )
                                }
                            ) {
                                // The public count overload avoids inlining SaltUI desktop JVM 25
                                // bytecode into the plugin's JVM 21 classes.
                                items(
                                    count = rows.size,
                                    contentType = { rows[it] is CueWindowRow.Disc },
                                    key = { index ->
                                        when (val row = rows[index]) {
                                            is CueWindowRow.Disc -> "disc:${row.audio}"
                                            is CueWindowRow.Track -> row.key
                                        }
                                    }
                                ) { index ->
                                    when (val row = rows[index]) {
                                        is CueWindowRow.Disc -> Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            ProbeText("光盘 ${row.number} · ${row.audio.fileName}", colors.secondary, 13,
                                                Modifier.weight(1f).padding(end = 8.dp), lines = 1)
                                            ProbeText("${row.matchedCount} / ${row.totalCount} 轨", colors.secondary, 12)
                                        }
                                        is CueWindowRow.Track -> {
                                            val sourceDuration = result?.matches?.get(row.track.audio)?.duration
                                                ?.takeIf { it > 0 } ?: row.track.endMs ?: 0L
                                            ProbeTrackRow(
                                                row.track, sourceDuration, row.index == selectedRow, !busy, colors,
                                                visibilityLabel = visibility.label(row.key),
                                                playing = row.track.matchesPlaybackTrack(playingTrack),
                                                checked = row.key in checkedKeys,
                                                onToggle = {
                                                    checkedKeys = if (row.key in checkedKeys) checkedKeys - row.key else checkedKeys + row.key
                                                },
                                                onSelect = { onSelect(row.index) }, onPlay = { onPlay(row.index) }
                                            )
                                        }
                                    }
                                }
                            }
                            CueScrollbar(
                                listState,
                                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val message = if (!diagnostics && !busy && tracks.isNotEmpty() && managedKeys.isEmpty()) "" else status
            ProbeText(message, colors.secondary, 13, Modifier.weight(1f).padding(end = 12.dp), lines = 2)
            if (!diagnostics) {
                ProbeAction(playLabel ?: "播放分轨", enabled = playLabel != null && selectedVisible, primary = true, onClick = onSeek)
            }
        }
    }
}

@Composable
private fun ProbeTrackRow(
    track: CueTrack,
    sourceDuration: Long,
    selected: Boolean,
    enabled: Boolean,
    colors: ProbeColors,
    visibilityLabel: String?,
    playing: Boolean,
    checked: Boolean,
    onToggle: () -> Unit,
    onSelect: () -> Unit,
    onPlay: () -> Unit
) {
    val shape = SaltTheme.shapes.small
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = when {
        selected -> colors.selected
        hovered && enabled -> colors.hover
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 2.dp).clip(shape)
            .background(background)
            .hoverable(interaction, enabled = enabled)
            .combinedClickable(enabled = enabled, role = Role.Button, onClick = onSelect, onDoubleClick = onPlay)
            .heightIn(min = 50.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(34.dp), contentAlignment = Alignment.CenterStart) {
            Icon(
                imageVector = if (checked) SaltIcons.Check else SaltIcons.Uncheck,
                contentDescription = "勾选 ${track.title}",
                tint = if (checked) colors.accentText else colors.secondary,
                modifier = Modifier.size(30.dp).clip(CircleShape)
                    .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
                    .toggleable(value = checked, enabled = enabled, role = Role.Checkbox) { onToggle() }
                    .padding(2.dp)
            )
        }
        ProbeText(
            track.number.toString().padStart(2, '0'),
            if (selected || playing) colors.accentText else colors.secondary, 14, Modifier.width(46.dp),
            weight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ProbeText(track.title, if (playing) colors.accentText else colors.text, 14, lines = 1, weight = FontWeight.Medium)
            val details = listOfNotNull(track.performer, visibilityLabel, "播放中".takeIf { playing }).joinToString(" · ")
            if (details.isNotEmpty()) ProbeText(details, colors.secondary, 12, lines = 1)
        }
        val duration = CuePlaybackWindow.from(track, sourceDuration)?.durationMs
        TrackDurationCell(duration?.let(::formatCueTime) ?: "—", if (playing) colors.accentText else colors.secondary)
    }
}

@Composable
private fun TrackDurationCell(text: String, color: Color) {
    ProbeText(text, color, 13, Modifier.width(88.dp), lines = 1, alignment = TextAlign.Center)
}

@Composable
private fun ProbeAction(
    title: String,
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        text = title,
        enabled = enabled,
        appearance = if (primary) ButtonAppearance.Filled else ButtonAppearance.Subtle,
        size = ControlSize.Small
    )
}

@Composable
private fun ProbeText(
    text: String,
    color: Color,
    size: Int,
    modifier: Modifier = Modifier,
    lines: Int = 2,
    weight: FontWeight = FontWeight.Normal,
    alignment: TextAlign = TextAlign.Start
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = size.sp,
        lineHeight = (size + 5).sp,
        fontWeight = weight,
        textAlign = alignment,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis
    )
}

@Immutable
internal data class ProbeColors(
    val background: Color,
    val panel: Color,
    val header: Color,
    val border: Color,
    val hover: Color,
    val selected: Color,
    val accent: Color,
    val onAccent: Color,
    val accentText: Color,
    val text: Color,
    val secondary: Color
)

internal fun probeColors(systemDark: Boolean, host: SongRowTheme?): ProbeColors {
    val dark = host?.isDark ?: systemDark
    val defaults = if (dark) SaltColors.defaultDark() else SaltColors.defaultLight()
    val background = displayColor(host?.background)?.compositeOver(defaults.background) ?: defaults.background
    // SaltUI card surfaces can be translucent. Flatten them against the window only once.
    val panel = (host?.panel?.let { Color(it.toULong()) }?.takeIf { it != Color.Unspecified }
        ?: defaults.subBackground).compositeOver(background)
    val text = displayColor(host?.titleColor) ?: defaults.text
    val accent = displayColor(host?.accentColor) ?: defaults.highlight
    val selected = accent.copy(alpha = if (dark) .21f else .14f).compositeOver(panel)
    val hover = text.copy(alpha = .085f).compositeOver(panel)
    // Compute these once per palette, never per row. Keep the original accent for filled buttons.
    val surfaces = listOf(background, panel, selected, hover)
    fun readable(color: Color): Color {
        val base = color.compositeOver(panel)
        for (step in 0..10) {
            val candidate = text.copy(alpha = step / 10f).compositeOver(base)
            if (surfaces.all { contrast(candidate, it) >= 4.5f }) return candidate
        }
        return text
    }
    return ProbeColors(
        background = background,
        panel = panel,
        header = text.copy(alpha = if (dark) .047f else .043f).compositeOver(panel),
        border = text.copy(alpha = if (dark) .15f else .12f).compositeOver(panel),
        hover = hover,
        selected = selected,
        accent = accent,
        onAccent = if (contrast(Color.Black, accent) > contrast(Color.White, accent)) Color.Black else Color.White,
        accentText = readable(accent),
        text = text,
        secondary = readable(displayColor(host?.detailColor) ?: defaults.subText)
    )
}

private fun contrast(first: Color, second: Color): Float {
    val a = first.luminance()
    val b = second.luminance()
    return (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
}

private fun displayColor(value: Long?): Color? = value?.let { Color(it.toULong()) }?.takeIf {
    it != Color.Unspecified && it.alpha >= .65f
}
