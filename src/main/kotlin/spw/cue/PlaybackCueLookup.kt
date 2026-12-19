package spw.cue

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path

// Both collectors observe the same host media item. Share only this playback's discovery,
// including a negative result. Never retain a path-based miss across track changes.
internal class PlaybackCueLookup(private val discover: (Path) -> LocatedCue? = CueDiscovery::find) {
    private class Match(val item: Any, val audio: Path, val generation: Any, val cue: LocatedCue?)
    private val mutex = Mutex()
    @Volatile private var generation = Any()
    @Volatile private var last: Match? = null

    fun invalidate() {
        generation = Any()
    }

    fun ordinary(item: Any, audio: Path): Boolean {
        val match = last ?: return false
        return match.item === item && match.audio == audio && match.generation === generation && match.cue == null
    }

    suspend fun find(item: Any, audio: Path): LocatedCue? = mutex.withLock {
        val revision = generation
        val match = last
        if (match != null && match.item === item && match.audio == audio && match.generation === revision) {
            return@withLock match.cue
        }
        val cue = runInterruptible(Dispatchers.IO) { discover(audio) }
        last = Match(item, audio, revision, cue)
        cue
    }
}
