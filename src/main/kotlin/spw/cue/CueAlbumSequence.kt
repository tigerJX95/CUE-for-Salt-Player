package spw.cue

import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

internal class CueAlbumSequence(
    private val discs: List<Disc?>,
    private val active: () -> Boolean
) {
    data class Disc(
        val id: String,
        val audio: Path,
        val cue: AlbumCue,
        val play: (Long, Boolean) -> Unit
    )

    private class Position(
        val sequence: CueAlbumSequence, val index: Int, observedSource: Path?, previous: Position?
    ) {
        val disc = checkNotNull(sequence.discs[index])
        val startedAt = System.nanoTime()
        val needsQueue = previous?.disc?.id != disc.id
        @Volatile private var supersededSources = pendingSources(observedSource, previous)

        private fun pendingSources(observedSource: Path?, previous: Position?): Set<Path>? {
            val priorPending = previous?.supersededSources
            if (matches(observedSource) && priorPending == null) return null
            return buildSet {
                observedSource?.let(::add)
                if (previous != null && priorPending != null) {
                    addAll(priorPending)
                    add(previous.disc.audio)
                }
                remove(disc.audio)
            }
        }

        fun matches(audio: Path?) = disc.audio == audio

        fun acceptsSource(audio: Path): Boolean {
            if (matches(audio)) {
                supersededSources = null
                return true
            }
            return supersededSources?.contains(audio) == true
        }
    }

    fun hasDisc(id: String): Boolean = discs.any { it?.id == id }

    fun select(id: String, position: Long, switchSource: Boolean) {
        val index = discs.indexOfFirst { it?.id == id }
        val observedSource = LibraryProbe.pathOf(LibraryProbe.current())
        val selected = checkNotNull(current.updateAndGet { Position(this, index, observedSource, it) })
        try {
            selected.disc.play(position, switchSource || selected.needsQueue)
        } catch (error: Exception) {
            current.compareAndSet(selected, null)
            throw error
        }
    }

    companion object {
        private val current = AtomicReference<Position?>(null)

        fun hasSelection(): Boolean = current.get()?.sequence?.active() == true

        fun clear() {
            current.set(null)
        }

        fun sourceChanged(audio: Path?) {
            if (audio == null) return
            val selected = current.get() ?: return
            // A queue reload can report the old source until the new disc is ready.
            if (!selected.acceptsSource(audio)) current.compareAndSet(selected, null)
        }

        fun step(from: CueTrack, step: Int): CueTrack? {
            if (step != 1 && step != -1) return null
            val selected = current.get() ?: return null
            if (selected.disc.audio != from.audio || !isCurrent(selected)) return null
            val cue = selected.disc.cue
            if (cue.tracks.none { it.matchesPlaybackTrack(from) && it.startMs == from.startMs }) return null
            val hasPlayableNeighbor = CueRemoval.visibleAlbum(cue).tracks.any { track ->
                (if (step > 0) track.startMs > from.startMs else track.startMs < from.startMs) &&
                    CuePlaybackWindow.from(track, cue.durationMs) != null
            }
            if (hasPlayableNeighbor) return null
            return move(selected, step)
        }

        fun hasNativeSuccessor(mode: String?): Boolean =
            nativeEndPosition(mode)?.let { destination(it, 1, loop = mode == "Circle") != null } == true

        fun advanceAtNativeEnd(mode: String?): CueTrack? =
            nativeEndPosition(mode)?.let { move(it, 1, loop = mode == "Circle") }

        private fun nativeEndPosition(mode: String?): Position? {
            if (mode != "Circle" && mode != "CircleEnd") return null
            val selected = current.get() ?: return null
            return selected.takeIf(::isCurrent)
        }

        fun ended(sample: PlaybackProbe.Sample?) {
            val selected = current.get() ?: return
            if (sample == null || sample.observedAt < selected.startedAt || !selected.sequence.active()) return
            // Ignore end notifications if progress has not reached this disc's final seconds.
            if (sample.position <= 0L || sample.position < selected.disc.cue.durationMs - 2_000L) return
            EventQueue.invokeLater {
                if (current.get() !== selected) return@invokeLater
                runCatching { if (isCurrent(selected)) move(selected, 1) }
            }
        }

        private fun isCurrent(selected: Position): Boolean {
            if (!selected.sequence.active()) return false
            val item = LibraryProbe.current() ?: return false
            return selected.matches(LibraryProbe.pathOf(item))
        }

        private data class Destination(val index: Int, val track: CueTrack)

        private fun destination(from: Position, step: Int, loop: Boolean = false): Destination? {
            val discs = from.sequence.discs
            // A retained album can outlive a removal. Skip only confirmed removed
            // images. A regular song remains a boundary owned by the native player.
            var index = from.index
            repeat(discs.size) {
                index += step
                if (loop && index == discs.size) index = 0
                val disc = discs.getOrNull(index) ?: return null
                val visible = CueRemoval.visibleAlbum(disc.cue).tracks
                if (visible.isEmpty() && disc.cue.tracks.isNotEmpty()) return@repeat
                val ordered = if (step > 0) visible else visible.asReversed()
                val track = ordered.firstOrNull { CuePlaybackWindow.from(it, disc.cue.durationMs) != null } ?: return null
                return Destination(index, track)
            }
            return null
        }

        private fun move(from: Position, step: Int, loop: Boolean = false): CueTrack? {
            val (index, track) = destination(from, step, loop) ?: return null
            val target = Position(from.sequence, index, from.disc.audio, from)
            if (!current.compareAndSet(from, target)) return null
            try {
                target.disc.play(track.startMs, true)
            } catch (error: Exception) {
                current.compareAndSet(target, null)
                throw error
            }
            return track
        }
    }
}
