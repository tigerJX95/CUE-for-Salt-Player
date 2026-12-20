package spw.cue

/** Session only. Callers pass counts, enums and fixed labels, never file or song identities. */
internal object CueSessionTrace {
    private const val LIMIT = 60
    // Keep one event per category even if many later key presses roll the detail buffer.
    enum class Mark { SELECTION_DROP, RECONCILE, REMOVE, IMPORT, RESTORE, FILE_END, SEGMENT_END, DELEGATED_END }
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
