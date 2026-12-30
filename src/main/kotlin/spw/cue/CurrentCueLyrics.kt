package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

// The host keeps one media item across seeks into the same disc image.
// Selection and refresh run on Main. Workshop can read the selection from IO.
internal class CurrentCueLyrics {
    private class Selection(val id: String, val track: CueTrack) {
        @Volatile var result = "等待分轨歌词回调"
        @Volatile var watching = false
        var requests = 0
    }

    @Volatile private var selected: Selection? = null
    @Volatile private var refresh: ((String) -> Unit)? = null
    private var watch: Job? = null

    fun bind(reload: (String) -> Unit) { refresh = reload }

    fun load(media: MediaItem): String? {
        val snapshot = selected
        if (snapshot == null) {
            // Keep the original disc timeline for explicit whole-file playback
            // and hosts without a compatible reload API. Never preload the next
            // segment while the monitor is still resolving a new CUE source.
            if (refresh != null && !CueSongOrder.isWholeFile(media.id)) return null
            return CueLyrics.load(media).takeIf { selected == null }
        }
        if (media.id != snapshot.id || LibraryProbe.pathOf(media) != snapshot.track.audio) return null
        val text = CueLyrics.load(media, snapshot.track)
        if (selected !== snapshot) return null
        snapshot.result = if (text == null) "未匹配有效 LRC" else "已提交当前轨 LRC"
        return text
    }

    fun select(scope: CoroutineScope, id: String, track: CueTrack, current: () -> Boolean) {
        if (refresh == null || id.isBlank() || !current()) return
        val target = Selection(id, track)
        selected = target
        watch?.cancel()
        watch = scope.launch(Dispatchers.IO) {
            try {
                watchLyrics(track, { target.watching = true }) {
                    withContext(Dispatchers.Main) {
                        if (selected === target && current()) request(target)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Some volumes cannot report changes. Track transitions and
                // manual CUE refresh still read the directory from scratch.
            } finally {
                target.watching = false
            }
        }
        request(target)
    }

    private fun request(target: Selection) {
        val reload = refresh ?: return
        target.requests++
        runCatching { reload(target.id) }.onFailure {
            refresh = null
            clear()
        }
    }

    fun clear(currentId: String? = null) {
        val previous = selected ?: return
        selected = null
        watch?.cancel()
        watch = null
        if (previous.id == currentId) request(previous)
    }

    fun diagnostics(): String {
        val target = selected ?: return if (refresh == null) "整轨兼容模式" else "等待当前分轨"
        val watchState = if (target.watching) "监听中" else "切轨时重读"
        return "第 ${target.track.number} 轨 · ${target.result} · 刷新请求=${target.requests} · $watchState"
    }
}

// Register a single, non-recursive watch. Coalesce save/rename bursts without
// polling for files on the playback clock. Cancelling the job interrupts take().
internal suspend fun watchLyrics(track: CueTrack, ready: () -> Unit, changed: suspend () -> Unit) {
    val directory = track.audio.parent ?: return
    directory.fileSystem.newWatchService().use { watcher ->
        directory.register(watcher, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)
        ready()
        while (currentCoroutineContext().isActive) {
            val key = runInterruptible { watcher.take() }
            delay(300)
            val relevant = key.pollEvents().any { event ->
                event.kind() == OVERFLOW || (event.context() as? Path)?.let {
                    CueLyrics.affects(track, directory.resolve(it))
                } == true
            }
            if (relevant) changed()
            if (!key.reset()) return
        }
    }
}

// Optional SPW 1.20 binding. The host loader validates the item ID and cancels
// older requests before publishing a new document, including an empty one.
internal class HostLyricsReload {
    private val controller = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
    private val service = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackService")
    private val loader = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackLyricsLoader")
    private val instance = controller.getField("INSTANCE")
    private val getService = controller.methods.single { it.parameterCount == 0 && it.returnType == service }
    private val getLoader = service.getMethod("access\$getLyricsLoader\$p", service).also {
        check(it.returnType == loader && java.lang.reflect.Modifier.isStatic(it.modifiers))
    }
    private val reload = loader.getMethod("reload", String::class.java).also { check(it.returnType == Void.TYPE) }

    fun request(id: String) {
        val playback = getService.invoke(instance.get(null))
        reload.invoke(getLoader.invoke(null, playback), id)
    }
}
