package spw.cue

/** Session only. Callers pass counts, enums and fixed labels, never file or song identities. */
internal object CueSessionTrace {
    private const val LIMIT = 60
    // Keep one event per category even if many later key presses roll the detail buffer.
    enum class Mark { SELECTION_DROP, RECONCILE, REMOVE, IMPORT, RESTORE, FILE_END, SEGMENT_END, DELEGATED_END, QUEUE_BUILD }
    private class Event(val line: String)
    private val events = ArrayDeque<Event>()
    private val latest = linkedMapOf<Mark, Event>()
    private var start = System.nanoTime()

    @Synchronized fun clear() {
        events.clear()
        latest.clear()
        start = System.nanoTime()
    }

    @Synchronized fun add(event: String, mark: Mark? = null) {
        val entry = Event("+${(System.nanoTime() - start) / 1_000_000}ms $event")
        if (events.size >= LIMIT) events.removeFirst()
        events.addLast(entry)
        if (mark != null) {
            latest.remove(mark)
            latest[mark] = entry
        }
    }

    private fun ms(ns: Long): String = "${ns / 1_000_000}.${ns / 100_000 % 10}ms"

    private fun flacSummary(hits: Int, overflow: Int) =
        "普通FLAC复用=$hits" + if (overflow > 0) " · 普通FLAC因容量未缓存=$overflow" else ""

    fun queueDelegated(sources: Int, discoveryNs: Long, plainFlacHits: Int = 0, plainFlacOverflow: Int = 0) {
        add("队列准备 · 音源=$sources CUE音源=0 · 识别=${ms(discoveryNs)} " +
            "读取曲库=跳过 时长匹配=跳过 候选=跳过 · 原生播放 · " +
            flacSummary(plainFlacHits, plainFlacOverflow), Mark.QUEUE_BUILD)
    }

    fun queueBuilt(sources: Int, cueFiles: Int, discoveryNs: Long, libraryNs: Long?,
                   matchingNs: Long, candidatesNs: Long, plainFlacHits: Int = 0, plainFlacOverflow: Int = 0) {
        add("队列准备 · 音源=$sources CUE音源=$cueFiles · 识别=${ms(discoveryNs)} " +
            "读取曲库=${libraryNs?.let(::ms) ?: "跳过"} 时长匹配=${ms(matchingNs)} 候选=${ms(candidatesNs)} " +
            "· ${flacSummary(plainFlacHits, plainFlacOverflow)}",
            Mark.QUEUE_BUILD)
    }

    @Synchronized fun report(): String = buildString {
        append("多选与随机播放 · 本次会话")
        // Identity matters when multiple callbacks share the same millisecond.
        val earlier = latest.values.filterNot { it in events }
        if (earlier.isNotEmpty()) {
            append("\n较早的关键事件（每类最近一次）")
            for (entry in earlier) append('\n').append(entry.line)
            append("\n最近 $LIMIT 条事件")
        }
        for (entry in events) append('\n').append(entry.line)
    }
}
