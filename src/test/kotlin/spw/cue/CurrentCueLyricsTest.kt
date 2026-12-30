package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CurrentCueLyricsTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var audio: Path
    private lateinit var tracks: List<CueTrack>
    private val lyrics = CurrentCueLyrics()
    private fun media(id: String = "disc", file: Path = audio) =
        MediaItem("", "", "", "", file.toString(), id)
    private fun file(name: String) = audio.resolveSibling("$name.lrc")
    private val second get() = file("邓紫棋 - 02. Someday I'll Fly")
    private val third get() = file("邓紫棋 - 03. All About U")

    @Before fun prepare() {
        audio = folder.newFile("Album.wav").toPath()
        Files.writeString(audio.resolveSibling("Album.cue"), """
            PERFORMER "邓紫棋"
            FILE "Album.wav" WAVE
              TRACK 01 AUDIO
                TITLE "A.I.N.Y."
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Someday I’ll Fly"
                INDEX 01 00:10:00
              TRACK 03 AUDIO
                TITLE "All About U"
                INDEX 01 00:20:00
              TRACK 04 AUDIO
                TITLE "泡沫"
                INDEX 01 00:30:00
        """.trimIndent())
        tracks = checkNotNull(CueDiscovery.find(audio)).sheet.tracks
        Files.writeString(file("邓紫棋 - 01. A.I.N.Y."), "[00:09]first")
        Files.writeString(file("邓紫棋 - 04. 泡沫"), "[00:02]fourth")
    }

    @Test fun gapsNeverExposeThePreviousLineOrTheNextPreview() {
        assertNull(CueLyrics.load(media(), tracks[1]))
        assertNull(CueLyrics.load(media(), tracks[2]))
        assertEquals("[00:32.000]fourth", CueLyrics.load(media(), tracks[3]))
        assertEquals("[00:09.000]first\n[00:10.000]", CueLyrics.load(media(), tracks[0]))
    }

    @Test fun laterFilesUseOnlyTheirOwnWindowAndOriginalClock() {
        Files.writeString(second, "[00:01]second\n[00:01]translation\n[00:10]outside")
        Files.writeString(third, "[00:02]third")
        assertEquals("[00:11.000]second\n[00:11.000]translation\n[00:20.000]", CueLyrics.load(media(), tracks[1]))
        assertEquals("[00:22.000]third\n[00:30.000]", CueLyrics.load(media(), tracks[2]))
        Files.delete(second)
        assertNull(CueLyrics.load(media(), tracks[1]))
        Files.writeString(third, "no timestamps")
        assertNull(CueLyrics.load(media(), tracks[2]))
    }

    @Test fun selectionIsBoundToTheItemPathAndCueStart() = runBlocking {
        val requests = mutableListOf<String>()
        lyrics.bind { requests.add(it) }
        try {
            assertNull(lyrics.load(media()))
            lyrics.select(this, "disc", tracks[3]) { true }
            assertNull(lyrics.load(media("other")))
            assertNull(lyrics.load(media(file = folder.newFile("Other.wav").toPath())))
            assertEquals("[00:32.000]fourth", lyrics.load(media()))
            lyrics.select(this, "disc", tracks[1]) { true }
            assertNull(lyrics.load(media()))
            lyrics.select(this, "disc", tracks[3]) { false }
            assertNull(lyrics.load(media()))
            lyrics.select(this, "disc", tracks[3].copy(startFrame = 2000L)) { true }
            assertNull(lyrics.load(media()))
            lyrics.clear("disc")
            assertEquals(List(4) { "disc" }, requests)
        } finally { lyrics.clear() }
    }

    @Test fun unsupportedReloadKeepsWholeFileCompatibility() = runBlocking {
        val full = CueLyrics.load(media())
        assertTrue(full!!.contains("first") && full.contains("fourth"))
        assertEquals(full, lyrics.load(media()))
        lyrics.bind { error("no loader") }
        lyrics.select(this, "disc", tracks[1]) { true }
        assertEquals(full, lyrics.load(media()))
    }

    @Test fun watchFilterRejectsUnrelatedFilesAndDirectories() {
        val track = tracks[1]
        assertTrue(CueLyrics.affects(track, second))
        assertTrue(CueLyrics.affects(track, audio.resolveSibling("Album.02.LRC")))
        assertFalse(CueLyrics.affects(track, third))
        assertFalse(CueLyrics.affects(track, file("02. unrelated")))
        assertFalse(CueLyrics.affects(track, audio.parent.resolve("CD2").resolve(second.fileName)))
        assertFalse(CueLyrics.affects(track, audio.resolveSibling("Album.02.tmp")))
    }

    @Test fun liveAddEditAndDeleteNotifyWithoutASeek() = runBlocking {
        val events = Channel<String?>(Channel.UNLIMITED)
        val ready = CompletableDeferred<Unit>()
        val observer = launch(Dispatchers.IO) {
            watchLyrics(tracks[1], { ready.complete(Unit) }) {
                events.send(CueLyrics.load(media(), tracks[1]))
            }
        }
        try {
            withTimeout(10000) {
                ready.await()
                Files.writeString(second, "[00:01]added")
                assertEquals("[00:11.000]added\n[00:20.000]", events.receive())
                Files.writeString(second, "[00:02]edited")
                assertEquals("[00:12.000]edited\n[00:20.000]", events.receive())
                Files.delete(second)
                assertNull(events.receive())
            }
        } finally { observer.cancelAndJoin() }
    }
}
