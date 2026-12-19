package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.BiFunction
import javax.swing.UIManager
import org.junit.Assert.*
import org.junit.Test

class CueBookletTest {
    private fun media(id: String, number: Int) = MediaItem(id, "Artist", "Album", "Artist", "/music/$id.wav",
        id, 2000, "", number, 120_000, false, true)

    @Test fun queuedBookletCallbackIsRejectedAfterClose() {
        val disc = media("disc1", 1001)
        val result = CompletableFuture<Boolean>()
        val link = CueBookletLink(
            { true }, { null }, { null }, { null },
            { _, _, _, _, _ -> fail("A stopped link must not start playback") },
            { throw AssertionError("A stopped link must not read playback") },
            { _, _ -> emptyList() }
        )
        link.install()
        try {
            @Suppress("UNCHECKED_CAST")
            val port = UIManager.get(CueBookletLink.KEY) as BiFunction<String, Any, Any?>
            val plan = port.apply("album", listOf(listOf(disc, 1, 1))) as Map<*, *>
            @Suppress("UNCHECKED_CAST")
            val control = plan["control"] as BiFunction<String, Any, Boolean>
            synchronized(link) {
                val waiting = Thread.ofPlatform().daemon().start {
                    runCatching { control.apply("enter", mapOf("owner" to "case", "id" to disc.id, "frame" to -1L)) }
                        .fold(result::complete, result::completeExceptionally)
                }
                val threads = ManagementFactory.getThreadMXBean()
                val ownerId = Thread.currentThread().threadId()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (threads.getThreadInfo(waiting.threadId())?.lockOwnerId != ownerId) {
                    assertTrue("The callback did not wait for the booklet lock", System.nanoTime() < deadline)
                    Thread.sleep(5)
                }
                link.close()
            }
            assertFalse(result.get(5, TimeUnit.SECONDS))
        } finally {
            link.close()
        }
    }

    @Test fun twoDiscsMixedRowsAndSilentScopeChanges() {
        val disc = media("disc1", 1001)
        val single = media("song4", 1004)
        val other = media("disc2", 2001)
        val audio = Path.of(disc.path)
        val first = CueTrack(1, "Opening", null, audio, 0, 4500, null, null)
        val sixth = CueTrack(6, "Finale", null, audio, 4500, null, null, null)
        val otherFirst = first.copy(audio = Path.of(other.path), title = "Disc two", nextStartFrame = null)
        var current = disc
        var position = 72_000L
        val calls = mutableListOf<Triple<String,Long,Boolean>>()
        val link = CueBookletLink({ true }, { null }, { null }, { if (it == current.id) position else null },
            { item, ms, change, _, queue ->
                assertEquals(listOf(disc.id, single.id, other.id), queue.map { it.id })
                calls += Triple(item.id, ms, change); current = item; position = ms
            }, { current }, { _, _ -> listOf(AlbumCueSource(disc.id, audio, AlbumCue(listOf(first, sixth), disc.duration)),
                AlbumCueSource(other.id, otherFirst.audio, AlbumCue(listOf(otherFirst), other.duration))) })
        link.install()
        try {
            @Suppress("UNCHECKED_CAST")
            val port = UIManager.get(CueBookletLink.KEY) as BiFunction<String, Any, Any?>
            val plan = port.apply("album", listOf(listOf(disc,1,1),listOf(single,1,4),listOf(other,2,1))) as Map<*,*>
            val labels = plan["tracks"] as Map<*,*>
            assertEquals(listOf(listOf(0L,1,"Opening",60_000L), listOf(4500L,6,"Finale",60_000L)), labels[disc.id])
            assertFalse(labels.containsKey(single.id))
            @Suppress("UNCHECKED_CAST")
            val control = plan["control"] as BiFunction<String,Any,Boolean>
            fun action(name:String, id:String, frame:Long, owner:String="case") =
                control.apply(name, mapOf("owner" to owner,"id" to id,"frame" to frame))
            assertTrue(action("enter",disc.id,-1))
            assertEquals(6,CueSongOrder.current("Circle",disc.id,audio)?.row?.cue?.number)
            assertTrue(calls.isEmpty())
            assertTrue(action("play",disc.id,4500))
            assertEquals(Triple(disc.id,60_000L,false), calls.single())
            assertTrue(CueSongOrder.step("CircleEnd",disc.id,audio,1,emptySet()) { fail() })
            assertEquals(Triple(other.id,0L,true), calls.last())
            assertFalse(action("leave",other.id,0,"stale"))
            assertNotNull(CueSongOrder.current("Circle",other.id,otherFirst.audio))
            assertTrue(action("leave",other.id,0))
            assertNull(CueSongOrder.current("Circle",other.id,otherFirst.audio))
            assertEquals(2,calls.size)
            assertFalse(action("play",other.id,0))

            assertTrue(action("enter",other.id,0))
            val songs = CueSongOrder.Songs(listOf(OrderedSong(AlbumHookTarget.Track(other.id, other), otherFirst),
                OrderedSong(AlbumHookTarget.Track(single.id, single), null)))
            CueSongOrder.startSongs(songs, 0, { true }) { _, _, _ -> }
            assertFalse(action("sync",other.id,0))
            assertFalse(action("play",other.id,0))
            assertFalse(action("leave",other.id,0))
            assertTrue(CueSongOrder.step("Circle",other.id,otherFirst.audio,1,emptySet()) { fail() })
            assertEquals(single.id, CueSongOrder.current("Random",single.id,null)?.row?.source?.id)
        } finally { link.close(); CueSongOrder.clear() }
        assertNull(UIManager.get(CueBookletLink.KEY))
    }
}
