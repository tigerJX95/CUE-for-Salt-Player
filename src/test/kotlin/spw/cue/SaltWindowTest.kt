@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package spw.cue

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.ScrollState
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.LazyListState
import com.moriafly.salt.ui.lazy.rememberLazyListState
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SaltWindowTest {
    @Test fun textStaysReadableOnSelectedAndHoveredRowsWithoutReplacingTheHostAccent() {
        fun checkPair(fg: Color, bg: Color) {
            val a = fg.luminance()
            val b = bg.luminance()
            assertTrue((maxOf(a, b) + .05f) / (minOf(a, b) + .05f) >= 4.5f)
        }
        for (dark in listOf(true, false)) {
            val foreground = if (dark) Color.White else Color.Black
            val accent = if (dark) Color(0xFF082455) else Color(0xFF36FB85)
            val theme = SongRowTheme(
                8f, dark, accent.value.toLong(), foreground.value.toLong(), Color.Gray.value.toLong(),
                (if (dark) Color.Black else Color.White).value.toLong(),
                foreground.copy(alpha = .05f).value.toLong(), TextStyle.Default
            )
            val hostColors = probeColors(!dark, theme)
            assertEquals(accent, hostColors.accent)
            for (colors in listOf(hostColors, probeColors(dark, null))) {
                checkPair(colors.onAccent, colors.accent)
                for (surface in listOf(colors.background, colors.panel, colors.hover, colors.selected)) {
                    checkPair(colors.secondary, surface)
                    checkPair(colors.accentText, surface)
                }
            }
        }
    }

    @Test fun emptyScrollbarIgnoresInvalidOrPrematureDrags() = runBlocking {
        val scroll = ScrollState(0)
        val adapter = CueScrollbarAdapter(scroll)
        for (offset in listOf(Double.NaN, Double.POSITIVE_INFINITY, 80.0)) {
            adapter.scrollTo(offset)
            assertEquals(0, scroll.value)
        }
    }

    @Test(timeout = 15000) fun draggingScrollbarReachesBothEndsWithVariableRowHeights() {
        lateinit var list: LazyListState
        val scene = ImageComposeScene(320, 225, Density(1f), LayoutDirection.Ltr) {
            list = rememberLazyListState()
            LazyColumn(state = list) {
                items(count = 160) { index ->
                    Box(Modifier.height(if (index % 20 == 0) 32.dp else 52.dp))
                }
            }
        }
        try {
            scene.render(0).close()
            val bar = CueScrollbarAdapter(list)
            assertTrue(bar.contentSize > bar.viewportSize)
            runBlocking { bar.scrollTo(600.0) }
            scene.render(32_000_000L).close()
            assertTrue(list.firstVisibleItemIndex > 0 && list.canScrollForward)
            runBlocking { bar.scrollTo(bar.contentSize - bar.viewportSize) }
            scene.render(64_000_000L).close()
            assertEquals(159, list.layoutInfo.visibleItemsInfo.last().index)
            assertFalse(list.canScrollForward)
            assertEquals(bar.contentSize - bar.viewportSize, bar.scrollOffset, 0.0)
            runBlocking { bar.scrollTo(-1.0) }
            scene.render(96_000_000L).close()
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals(0.0, bar.scrollOffset, 0.0)
        } finally {
            scene.close()
        }
    }

    // Keep desktop snapshot notifications, semantic actions and rendering on the same UI thread.
    @Test fun trackWindowUsesSeparateCheckAndPlaybackActionsAndLocatesAcrossDiscs() = java.awt.EventQueue.invokeAndWait {
        val tracks = List(160) { index ->
            val number = index % 80 + 1
            CueTrack(number, "Example ${index + 1}", "Artist", Path.of("CD${index / 80 + 1}.wav"),
                number * 600L, (number + 1) * 600L, null, null)
        }
        val result = ProbeResult(CueSheet("UTF-8", "Example", tracks), emptyMap(), null)
        val records = SongVisibilityRecords(setOf(SongVisibility.key(tracks.first())), setOf("legacy"))
        val current = mutableStateOf(result)
        val visibility = mutableStateOf(records)
        var recovered: AlbumRecovery? = null
        var cleanupCalls = 0
        val legacy = CueCleanup(mapOf(Path.of("legacy.wav") to
            CueRemovalSource(AlbumHookTarget.Track("legacy", Any()), listOf("legacy"))))
        var selected = -1
        var played = -1
        val diagnostics = mutableStateOf(false)
        val api = mutableStateOf(false)
        var copied = ""
        val scene = ImageComposeScene(650, 560, Density(1f), LayoutDirection.Ltr) {
            ProbeWindowTheme { colors ->
                ProbeWindowContent(
                    colors, tracks.last(), "test", null, current.value, 0, "Ready", false, "Play",
                    diagnostics.value, "Report\n".repeat(100), api.value, listOf("a", "b"), true,
                    onDiscover = {}, onOpen = {}, onSelect = { selected = it }, onPlay = { played = it },
                    onToggleDiagnostics = { diagnostics.value = !diagnostics.value },
                    onShowApi = { api.value = !api.value }, onRetry = {}, onRefreshReport = {}, onDiagnoseSongs = {}, onMountSongs = {},
                    onCopyRecognition = { copied = it; true }, visibility = visibility.value, onRestoreHiddenSongs = {}, onSeek = {},
                    onRecoverAlbum = {
                        recovered = it
                        visibility.value = records
                    },
                    onCleanup = { preview ->
                        if (preview != null) {
                            assertSame(legacy, preview)
                            cleanupCalls++
                        }
                        legacy
                    }
                )
            }
        }
        var time = 0L
        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                time += 32_000_000L
                scene.render(time).close()
            }
        }
        fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        fun all() = nodes(scene.semanticsOwners.single().unmergedRootSemanticsNode)
        fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        fun has(text: String) = all().any { it.text()?.contains(text) == true }
        fun click(label: String) {
            val node = all().first { it.text() == label ||
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            val action = generateSequence(node) { it.parent }
                .firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
            assertTrue(action())
            draw()
        }
        try {
            draw()
            assertTrue(has("Example 1"))
            click("勾选 Example 1")
            assertTrue(has("已勾选 1 轨"))
            assertEquals(-1, selected)
            click("已隐藏")
            assertTrue(has("1 / 160 轨"))
            assertTrue(has("已勾选 0 轨"))
            click("全部")
            val setText = all().firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
            assertTrue(setText(AnnotatedString("Example 80")))
            draw()
            assertTrue(has("1 / 160 轨"))
            click("清除搜索")
            assertTrue(has("160 / 160 轨"))
            click("已隐藏")
            click("定位播放")
            assertEquals(159, selected)
            assertTrue(has("Example 160"))
            assertEquals(-1, played)
            click("识别诊断")
            assertTrue(has("Report"))
            click("复制多选与随机记录")
            assertTrue(copied.contains("多选与随机播放"))
            click("原生接口报告")
            click("复制原生接口报告")
            assertEquals("Report\n".repeat(100), copied)
            assertTrue(has("已复制"))
            click("CUE 诊断")
            click("检查残留整轨")
            assertTrue(has("legacy.wav"))
            click("取消")
            assertEquals(0, cleanupCalls)
            click("检查残留整轨")
            click("确认移除 1 个整轨")
            assertEquals(1, cleanupCalls)
            assertTrue(has("已提交椒盐处理"))
            click("返回分轨")
            assertTrue(has("Example 160"))
            val discs = tracks.groupBy { it.audio }.entries.toList()
            current.value = result.copy(
                matches = discs.mapIndexed { i, (file, _) -> file to
                    com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem("Demo", "", "", "",
                        file.toString(), id = listOf("a", "b")[i], duration = 800000)
                }.toMap(),
                albumRecognition = discs.map { (file, group) ->
                    AlbumCueRecognitionSource(file, file.resolveSibling("test.cue"), group, 800000, true, CueDiscoveryIssue.NoCue)
                })
            visibility.value = records.copy(removedFromLibrary = tracks.mapTo(hashSetOf(), SongVisibility::key))
            draw()
            assertTrue(has("160 条分轨"))
            assertFalse(has("暂无分轨"))
            click("恢复本专辑分轨")
            click("取消")
            assertNull(recovered)
            click("恢复本专辑分轨")
            click("确认恢复")
            assertEquals(160, recovered?.keys?.size)
            assertFalse(has("恢复本专辑分轨"))
            assertTrue(has("160 / 160 轨"))
        } finally {
            scene.close()
        }
    }
}
