package spw.cue

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

internal class CueCleanup(val sources: Map<Path, CueRemovalSource>) {
    private val submitted = AtomicBoolean()
    val preview = if (sources.isEmpty()) "未找到分轨已全部移除的整轨。" else
        "以下 ${sources.size} 个整轨的全部分轨都已移除。确认后将从椒盐音乐库移除这些整轨，保留磁盘文件。" +
            "重新拖入整轨音频可恢复分轨。\n\n" + sources.keys.joinToString("\n")

    fun submit(current: CueCleanup, remove: (Set<Any>) -> Unit) {
        check(sources.isNotEmpty() && sources == current.sources && submitted.compareAndSet(false, true)) {
            "曲库或分轨状态已变化，请重新检查"
        }
        remove(current.sources.values.mapTo(linkedSetOf()) { it.track.entity })
    }
}
