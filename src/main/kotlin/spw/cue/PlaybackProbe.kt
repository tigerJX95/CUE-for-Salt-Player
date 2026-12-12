package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.WorkshopApi
import org.pf4j.Extension
import java.util.concurrent.atomic.AtomicReference

@Extension
class PlaybackProbe : PlaybackExtensionPoint {
    override fun onBeforeLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? {
        mediaChanged?.invoke()
        return cueLyrics?.invoke(mediaItem, true)
    }

    override fun onAfterLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? =
        cueLyrics?.invoke(mediaItem, false)

    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        if (state == PlaybackExtensionPoint.State.Ended && !runCatching { queuePlaybackOwnsEnd?.invoke() == true }.getOrDefault(false)) {
            runCatching { CueAlbumSequence.ended(lastPosition) }
        }
        if (state == PlaybackExtensionPoint.State.Ready || state == PlaybackExtensionPoint.State.Idle) {
            mediaChanged?.invoke()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        playingState.set(if (isPlaying) PlayingState.Playing else PlayingState.NotPlaying)
        if (isPlaying) mediaChanged?.invoke()
    }

    override fun onSeekTo(position: Long) {
        lastSeek = Sample(position, System.nanoTime())
    }

    override fun onPositionUpdated(position: Long) {
        lastPosition = Sample(position, System.nanoTime())
    }

    companion object {
        @Volatile internal var queuePlaybackOwnsEnd: (() -> Boolean)? = null
        private enum class PlayingState(val playing: Boolean) { Playing(true), NotPlaying(false) }
        private val playingState = AtomicReference<PlayingState>()
        internal val playing: Boolean? get() = playingState.get()?.playing

        internal fun readInitialPlaying() {
            if (playingState.get() != null) return
            val observed = runCatching { WorkshopApi.playback.isPlaying() }.getOrNull() ?: return
            playingState.compareAndSet(null, if (observed) PlayingState.Playing else PlayingState.NotPlaying)
        }

        internal fun clearPlaying() {
            playingState.set(null)
        }
        @Volatile internal var mediaChanged: (() -> Unit)? = null
        @Volatile internal var cueLyrics: ((PlaybackExtensionPoint.MediaItem, Boolean) -> String?)? = null
        @Volatile internal var lastSeek: Sample? = null
            private set
        @Volatile internal var lastPosition: Sample? = null
            private set
    }

    internal data class Sample(val position: Long, val observedAt: Long)
}
