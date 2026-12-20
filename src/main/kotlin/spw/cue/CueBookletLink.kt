package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.util.function.BiFunction
import javax.swing.UIManager

/** JDK values can cross PF4J class loaders without making either plugin a dependency. */
internal class CueBookletLink(
    private val active: () -> Boolean,
    private val current: () -> CueTrack?,
    private val library: () -> NativeSongCue?,
    private val position: (String) -> Long?,
    private val start: (MediaItem, Long, Boolean, Boolean, List<MediaItem>) -> Unit,
    private val playingItem: () -> MediaItem? = { WorkshopApi.playback.getCurrentMediaItem() },
    private val resolve: (List<String>, () -> Boolean) -> List<AlbumCueSource> = LibraryProbe::findAlbumCueSources
) : AutoCloseable {
    @Volatile private var owner: String? = null
    @Volatile private var closed = false
    private val service = BiFunction<String, Any, Any?> { verb, payload ->
        if (!available()) null else when (verb) {
            "album" -> (payload as? List<*>)?.map { entry ->
                val parts = entry as? List<*> ?: return@BiFunction null
                Source(parts.getOrNull(0) as? MediaItem ?: return@BiFunction null,
                    parts.getOrNull(1) as? Int ?: return@BiFunction null,
                    parts.getOrNull(2) as? Int ?: return@BiFunction null)
            }?.let(::album)
            "library" -> library()?.bookletLibraryIds()
            else -> null
        }
    }
    fun install() { UIManager.getDefaults()[KEY] = service }
    private fun available() = !closed && active()

    internal data class Source(val item: MediaItem, val disc: Int, val number: Int)
    internal data class Projection(val ordered: List<OrderedSong>, val labels: Map<String, List<List<Any>>>)

    private fun album(sources: List<Source>): Map<String, Any>? {
        if (sources.isEmpty()) return null
        val cues = resolve(sources.map { it.item.id }, ::available).associateBy { it.trackId }
        val (ordered, labels) = project(sources, cues)
        val items = ordered.map { it.source.entity as MediaItem }.distinctBy { it.id }
        // A booklet may remain open across removals. Keep its labels stable but validate
        // every action against current playback exclusions, including pending writes.
        val omitted = items.size < sources.distinctBy { it.item.id }.size
        fun queue(excluded: Set<String>): List<MediaItem> {
            if (excluded.isEmpty() || ordered.none { it.removed(excluded) }) return items
            val ids = ordered.asSequence().filterNot { it.removed(excluded) }.map { it.source.id }.toSet()
            return items.filter { it.id in ids }
        }
        val play: (OrderedSong, Boolean, Boolean) -> Unit = { row, change, replace ->
            val excluded = CueRemoval.playbackExclusions()
            if (!row.removed(excluded)) {
                val kept = queue(excluded)
                start(row.source.entity as MediaItem, row.cue?.startMs ?: 0L, change,
                    replace || omitted || kept.size != items.size, kept)
            }
        }
        if (!available()) return null
        val control = BiFunction<String, Any, Boolean> { verb, value ->
            val args = value as? Map<*, *>
            val token = args?.get("owner") as? String
            if (token == null) false
            else synchronized(this) {
                if (!available()) return@synchronized false
                // A later Songs click supersedes this booklet, even for the same physical file.
                if (verb != "enter" && CueSongOrder.inSongs()) {
                    if (owner == token) owner = null
                    return@synchronized false
                }
                val now = playingItem()
                val id = args["id"] as? String
                val frame = (args["frame"] as? Number)?.toLong()
                val excluded = CueRemoval.playbackExclusions()
                when (verb) {
                    "enter", "sync" -> {
                        if (now == null || now.id != id || verb == "sync" && owner != token) false else {
                            owner = token
                            CueAlbumSequence.clear()
                            CueSongOrder.clear()
                            val observed = locateFrame(ordered, now.id, frame?.takeIf { it >= 0 }
                                ?: current()?.takeIf { it.audio == LibraryProbe.pathOf(now) }?.startFrame, position(now.id))
                            val index = indexOf(ordered, id, observed)
                            if (index >= 0 && !ordered[index].removed(excluded)) CueSongOrder.remember(ordered, index, { available() && owner == token }, play)
                            true
                        }
                    }
                    "play" -> {
                        val index = indexOf(ordered, id, frame)
                        if (owner != token || index < 0 || ordered[index].removed(excluded)) false else {
                            CueAlbumSequence.clear()
                            CueSongOrder.start(ordered, index, { available() && owner == token }, replaceQueue = false,
                                switchSource = now?.id != id, play = play)
                            true
                        }
                    }
                    "leave" -> {
                        if (owner != token) false else {
                            owner = null
                            CueAlbumSequence.clear()
                            CueSongOrder.clear()
                            if (now != null) {
                                val mark = locateFrame(ordered, now.id, current()?.takeIf { it.audio == LibraryProbe.pathOf(now) }?.startFrame
                                    ?: frame?.takeIf { it >= 0 && id == now.id }, position(now.id))
                                library()?.resumeBookletLibrary(now.id, mark)
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }
        return mapOf("tracks" to labels, "control" to control)
    }

    override fun close() = synchronized(this) {
        closed = true
        UIManager.getDefaults().remove(KEY, service)
        if (owner != null && !CueSongOrder.inSongs()) { CueSongOrder.clear(); CueAlbumSequence.clear() }
        owner = null
    }

    companion object {
        const val KEY = "spw.cue.support.booklet.v1"
        fun project(sources: List<Source>, cues: Map<String, AlbumCueSource>): Projection {
            val rows = ArrayList<Triple<Int, Int, OrderedSong>>()
            val labels = LinkedHashMap<String, List<List<Any>>>()
            for ((item, disc, number) in sources) {
                val found = cues[item.id]
                val source = AlbumHookTarget.Track(item.id, item)
                if (found == null || found.cue.tracks.none { it.audio == found.audio }) {
                    rows.add(Triple(disc, number, OrderedSong(source, null)))
                    continue
                }
                val split = CueRemoval.visibleAlbum(found.cue).tracks.filter { it.audio == found.audio }.distinctBy { it.startFrame }
                labels[item.id] = split.map { cue ->
                    rows.add(Triple(disc, cue.number, OrderedSong(source, cue)))
                    val end = item.duration.takeIf { it > 0 } ?: cue.endMs ?: 0L
                    listOf(cue.startFrame, cue.number, cue.title, CuePlaybackWindow.from(cue, end)?.durationMs ?: 0L)
                }
            }
            return Projection(rows.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }, labels)
        }

        fun locateFrame(rows: List<OrderedSong>, id: String, mark: Long?, position: Long?): Long? {
            if (mark != null && indexOf(rows, id, mark) >= 0) return mark
            if (position == null) return null
            return rows.asSequence().filter { it.source.id == id }.mapNotNull { it.cue }
                .filter { it.startMs <= position && (it.endMs?.let { end -> position < end } ?: true) }
                .maxByOrNull { it.startMs }?.startFrame
        }

        fun indexOf(rows: List<OrderedSong>, id: String?, frame: Long?): Int =
            rows.indexOfFirst { it.source.id == id && (it.cue?.startFrame ?: -1L) == (frame ?: -1L) }
    }
}
