package spw.cue

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.system.measureNanoTime

/** Fixed workloads for comparing revisions. No host, network, audio decoding or playback. */
object LargeLibraryBench {
    @JvmStatic fun main(args: Array<String>) {
        println("BENCH rows,operation,iterations,nanos,checksum")
        for (size in listOf(2_000, 10_000, 50_000, 100_000)) {
            val root = Files.createTempDirectory("cue-bench")
            try { run(root, size) } finally { root.toFile().deleteRecursively() }
        }
    }

    private fun run(root: Path, size: Int) {
        val sample = root.resolve("image.png")
        ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", sample.toFile())
        val audio = ArrayList<Path>()
        val rows = ArrayList<OrderedSong>()
        val queue = ArrayList<CueShuffleEntry>()
        for (album in 0 until size / 20) {
            val dir = Files.createDirectory(root.resolve("album-$album"))
            if (album % 4 == 0) Files.copy(sample, dir.resolve(if (album % 8 == 0) "Cover.PNG" else "cover.png"))
            val disc = AlbumHookTarget.Track("disc-$album", Any())
            for (slot in 0..19) {
                val file = if (slot < 10) dir.resolve("song-$slot.flac") else dir.resolve("disc.wav")
                if (slot <= 10) audio.add(Files.createFile(file))
                val cue = if (slot < 10) null else CueTrack(slot - 9, "T$slot", null, file, (slot - 10) * 750L, null, null, null)
                val track = if (cue == null) AlbumHookTarget.Track("song-${rows.size}", Any()) else disc
                rows.add(OrderedSong(track, cue))
                queue.add(CueShuffleEntry(audio.lastIndex, file, track.id, cue, 100_000L))
            }
        }
        val visibility = SongVisibility(root.resolve("hidden.txt"))
        visibility.remove(rows.indices.step(100).map { rows[it + 17].visibilityKey!! }.toSet())
        val removed = visibility.recovery.value.removedFromLibrary
        lateinit var order: CueSongOrder.Songs
        lateinit var pool: CueShuffleCandidates
        repeat(6) { round ->
            fun timed(name: String, action: () -> Int) {
                val result: Int
                val elapsed = measureNanoTime { result = action() }
                if (round > 0 && size >= 10_000) println("BENCH $size,$name,1,$elapsed,$result")
            }
            timed("buildSongs") { order = CueSongOrder.Songs(rows); order.rows.size }
            timed("buildQueue") { pool = CueShuffleCandidates(queue); pool.entries.size }
            val songRandom = Random(58)
            val queueRandom = Random(58)
            timed("firstSongs") { checkNotNull(order.choose(0, removed, songRandom)) }
            timed("firstQueue") {
                checkNotNull(pool.choose(queue[0].audio, null, removed, queueRandom)).sourceIndex
            }
        }
        val targets = Random(42).let { rng -> IntArray(256) { rng.nextInt(size / 20) * 20 + rng.nextInt(10) } }
        val starts = Random(91).let { rng -> IntArray(256) { rng.nextInt(size) } }
        val slots = pool.entries.withIndex().associate { it.value.key to it.index }
        fun measure(name: String, count: Int, action: (Int, Random) -> Int) {
            repeat(4) { round ->
                val rng = Random(302)
                var sum = 0L
                val elapsed = measureNanoTime { repeat(count) { sum = sum * 31L + action(it, rng) } }
                if (round > 0 && size >= 10_000) println("BENCH $size,$name,$count,$elapsed,$sum")
            }
        }
        measure("lookup", targets.size) { i, _ ->
            val index = order.startIndex(rows[targets[i]].source.id, null, removed)
            check(index == targets[i])
            checkNotNull(index)
        }
        measure("songs", starts.size) { i, rng ->
            val j = checkNotNull(order.choose(starts[i], removed, rng))
            check(j != starts[i] && rows[j].visibilityKey?.let(removed::contains) != true)
            j
        }
        measure("queue", starts.size) { i, rng ->
            val old = queue[starts[i]]
            val next = checkNotNull(pool.choose(old.audio, old.track, removed, rng))
            check(next.key != old.key && next.key !in removed)
            slots.getValue(next.key)
        }
        measure("covers", 1) { _, _ ->
            val cache = FolderCover.DecodedCache()
            val hits = audio.count { FolderCover.loadSong(it, 192, cache) != null }
            check(hits == audio.size / 4)
            hits
        }
    }
}
