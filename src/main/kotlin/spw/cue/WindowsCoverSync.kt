package spw.cue

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.File

/** Per plugin session. Never run JMTC inside the decoder/owner lock or send cached pixels. */
internal class WindowsCoverSync {
    private class Ready(val item: Any, val stillOwned: () -> Boolean)
    private val ready = MutableSharedFlow<Ready>(
        replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    fun published(item: Any, stillOwned: () -> Boolean) {
        ready.tryEmit(Ready(item, stillOwned))
    }

    // Called on the player's main dispatcher. If discovery has not found a segment yet,
    // the normal display change will submit the already installed cover.
    suspend fun observe(currentSegmentItem: () -> Any?, refresh: suspend (Any) -> Unit) {
        ready.collect { event ->
            if (currentSegmentItem() === event.item && event.stillOwned()) refresh(event.item)
        }
    }
}

// JMTC prepares a file before the Windows adapter runs. This is not a receipt from Windows.
internal fun windowsCoverStatus(file: File?): String = when {
    file == null -> "无文件"
    file.name.equals("ic_track_cover_default.png", ignoreCase = true) -> "默认图"
    !file.isFile || file.length() == 0L -> "文件不可用"
    else -> "文件就绪"
}
