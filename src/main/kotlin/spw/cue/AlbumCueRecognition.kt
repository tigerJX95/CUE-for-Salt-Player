package spw.cue

import java.nio.file.Path

internal data class AlbumCueRecognitionSource(
    val audio: Path,
    val cue: Path?,
    val tracks: List<CueTrack>,
    val durationMs: Long,
    val readable: Boolean,
    val issue: CueDiscoveryIssue
)

internal data class AlbumCueRecognition(val text: String, val recoveryKeys: Set<String>)

internal fun describeAlbumCueRecognition(
    sources: List<AlbumCueRecognitionSource>, records: SongVisibilityRecords, showCueSongs: Boolean
): AlbumCueRecognition {
    val recoveryKeys = linkedSetOf<String>()
    var hasRemoved = false
    val text = buildString {
        appendLine("专辑 CUE 识别")
        if (sources.isEmpty()) {
            append("曲库没有返回此专辑可识别的本地音频路径。")
        } else {
            appendLine("${sources.size} 个本地音频 · ${sources.count { it.cue != null }} 个匹配 CUE")
            appendLine("歌曲页计数未计入搜索或宿主筛选条件。")
            if (!showCueSongs) appendLine("设置中的「在歌曲页显示 CUE 分轨」已关闭。")
            for (source in sources) {
                appendLine()
                val folder = source.audio.parent
                if (folder != null && discAlbumDirectory(folder) != null) {
                    append(folder.diagnosticName()).append('/')
                }
                appendLine(source.audio.diagnosticName())
                val cue = source.cue
                if (cue == null) {
                    appendLine("未识别分轨 · ${source.issue.label}")
                    if (!source.readable) appendLine("音频不存在或不可读取。")
                    continue
                }
                val origin = when {
                    cue == source.audio -> "FLAC 内嵌 CUE"
                    cue.parent == source.audio.parent -> "同目录外置 CUE · ${cue.diagnosticName()}"
                    else -> "专辑父目录外置 CUE · ${cue.diagnosticName()}"
                }
                appendLine(origin)
                var hidden = 0
                var removed = 0
                var invalidTime = 0
                var availableInSongs = 0
                for (track in source.tracks) {
                    val key = SongVisibility.key(track)
                    val isHidden = key in records.hiddenInSongs
                    val isRemoved = key in records.removedFromLibrary
                    val validTime = CuePlaybackWindow.from(track, source.durationMs) != null
                    if (isHidden && !isRemoved) hidden++
                    if (isRemoved) removed++
                    if (isHidden && !isRemoved) recoveryKeys.add(key)
                    if (!validTime) invalidTime++
                    if (validTime && !isHidden && !isRemoved) availableInSongs++
                }
                val inSongs = if (showCueSongs && source.readable) availableInSongs else 0
                appendLine("解析 ${source.tracks.size} 轨 · 专辑页 ${source.tracks.size - removed} 轨 · 歌曲页可显示 $inSongs 轨")
                if (hidden > 0 || removed > 0) appendLine("仅从歌曲页隐藏 $hidden 轨 · 已移除 $removed 轨")
                hasRemoved = hasRemoved || removed > 0
                if (invalidTime > 0) appendLine("$invalidTime 轨起点超出整轨时长，或曲库缺少有效时长。")
                if (!source.readable) appendLine("音频不存在或不可读取，歌曲页无法展开这些分轨。")
            }
            if (recoveryKeys.isNotEmpty()) {
                appendLine()
                appendLine("可用「恢复本专辑」解除 ${recoveryKeys.size} 轨的隐藏。")
            }
            if (hasRemoved) {
                appendLine("整碟分轨均已移除且音频仍在库时，可返回分轨列表选择「恢复本专辑分轨」。")
                appendLine("重新将对应的整轨音频导入曲库，即可重新显示已移除的分轨。")
            }
        }
    }.trimEnd()
    return AlbumCueRecognition(text, recoveryKeys)
}

private fun Path.diagnosticName(): String = this.fileName.toString().map {
    if (it.isISOControl()) ' ' else it
}.joinToString("").take(200)
