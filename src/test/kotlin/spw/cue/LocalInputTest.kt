package spw.cue

import com.xuncorp.spw.workshop.api.Channel
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalInputTest {
    @get:Rule val temp = TemporaryFolder()
    private val hidden get() = temp.root.toPath().resolve("hidden.txt")
    private val channel get() = hidden.resolveSibling("removed-cue-tracks-steam.txt")
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)

    @Test fun taggedSnapshotHandlesMixedNewlinesAndExplicitRemovalAfterReopen() {
        Files.writeString(channel, "#cue-scope-v1\r\n#inherited $a\r$a\n$b")
        val store = SongVisibility(hidden, Channel.Steam)
        assertTrue(store.canRecoverLegacy(setOf(a)))
        assertFalse(store.canRecoverLegacy(setOf(b)))
        store.remove(a)
        val reopened = SongVisibility(hidden, Channel.Steam)
        assertEquals(setOf(a, b), reopened.playbackExclusions())
        assertFalse(reopened.canRecoverLegacy(setOf(a)))
    }

    @Test fun invalidOrFutureRecordsPreserveMemoryAndDisk() {
        val store = SongVisibility(hidden, Channel.Steam)
        store.remove(a)
        for (text in listOf("bad", "a".repeat(257), "#cue-scope-v2\n$a",
                "#cue-scope-v1\n#inherited $b\n$a", "#inherited $a\n$a")) {
            Files.writeString(channel, text)
            assertThrows(IOException::class.java) { store.refresh() }
            assertThrows(IOException::class.java) { store.remove(b) }
            assertEquals(text, Files.readString(channel))
            assertEquals(setOf(a), store.playbackExclusions())
        }
    }

    @Test fun oversizedStoreDoesNotReplaceThePreviousSnapshotOrWriteAnotherFile() {
        val store = SongVisibility(hidden, Channel.Steam)
        store.remove(a)
        val length = 32L * 1024 * 1024 + 1
        RandomAccessFile(channel.toFile(), "rw").use { it.setLength(length) }
        assertThrows(IOException::class.java) { store.hide(b) }
        assertFalse(Files.exists(hidden))
        assertEquals(length, Files.size(channel))
        assertEquals(setOf(a), store.playbackExclusions())
    }

    @Test fun damagedHiddenFileDoesNotDisableValidRemovalsOnColdStart() {
        Files.writeString(hidden, "bad")
        Files.writeString(channel, b)
        val store = SongVisibility(hidden, Channel.Steam)
        assertTrue(store.storageWarning().contains("隐藏记录读取失败"))
        assertEquals(setOf(b), store.playbackExclusions())
        assertThrows(IOException::class.java) { store.remove(a) }
        assertEquals(b, Files.readString(channel))
        Files.writeString(hidden, a)
        store.refresh()
        assertEquals("", store.storageWarning())
        assertEquals(setOf(a), store.recovery.value.hiddenInSongs)
    }

    @Test fun damagedChannelDoesNotFallBackToUnscopedRemovals() {
        Files.writeString(hidden, a)
        Files.writeString(hidden.resolveSibling("removed-cue-tracks.txt"), b)
        Files.writeString(channel, "bad")
        val store = SongVisibility(hidden, Channel.Steam)
        assertTrue(store.storageWarning().contains("移除记录读取失败"))
        assertEquals(setOf(a), store.recovery.value.hiddenInSongs)
        assertTrue(store.playbackExclusions().isEmpty())
        assertThrows(IOException::class.java) { store.remove(a) }
        assertEquals("bad", Files.readString(channel))
    }

    @Test fun sortedWriterPreservesTheLegacyChannelFormatAfterRepeatedUpdates() {
        val legacy = SongVisibility(hidden)
        legacy.remove(setOf(b, a))
        val store = SongVisibility(hidden, Channel.Steam)
        val c = "c".repeat(64)
        store.remove(c)
        assertEquals(listOf("#cue-scope-v1", "#inherited $a", "#inherited $b", a, b, c),
            Files.readAllLines(channel))
        store.remove(b)
        assertEquals(listOf("#cue-scope-v1", "#inherited $a", a, b, c), Files.readAllLines(channel))
        store.restoreRemoved(setOf(a, b, c))
        assertEquals(listOf("#cue-scope-v1"), Files.readAllLines(channel))
        assertTrue(SongVisibility(hidden, Channel.Steam).playbackExclusions().isEmpty())
    }

    @Test fun malformedNewKeysNeverReachDisk() {
        val store = SongVisibility(hidden, Channel.Steam)
        assertThrows(IOException::class.java) { store.remove("invalid") }
        assertFalse(Files.exists(channel))
        assertTrue(store.playbackExclusions().isEmpty())
    }

    @Test fun oneHundredThousandEntriesRoundTripWithoutLegacyFallback() {
        val ids = (1..100_000).mapTo(hashSetOf()) { it.toString(16).padStart(64, '0') }
        Files.write(channel, ids)
        val store = SongVisibility(hidden, Channel.Steam)
        store.remove(b)
        assertEquals(ids + b, SongVisibility(hidden, Channel.Steam).playbackExclusions())
    }

    @Test fun externalCueAndRecordsRefuseFinalLinksWhenSupported() {
        val target = Files.writeString(hidden.resolveSibling("sample.cue"), "FILE album.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        val link = target.resolveSibling("linked.cue")
        try {
            Files.createSymbolicLink(link, target)
        } catch (_: UnsupportedOperationException) { return }
          catch (_: IOException) { return } // Windows may require Developer Mode.
        assertThrows(IllegalArgumentException::class.java) { CueParser.read(link) }
        Files.createSymbolicLink(channel, Files.writeString(hidden, a))
        val store = SongVisibility(hidden, Channel.Steam)
        assertThrows(IOException::class.java) { store.remove(b) }
        assertTrue(Files.isSymbolicLink(channel))
        assertEquals(a, Files.readString(hidden))
    }

    @Test fun fileNamesWithSpacesAndTabsAndLongRemarksRemainValid() {
        val cue = hidden.resolveSibling("album.cue")
        for (name in listOf("disc 1.wav","\"disc 1.wav\"")) {
            val text = "REM " + "x".repeat(9000) + "\nFILE $name\t WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00"
            assertEquals("disc 1.wav", CueParser.read(Files.writeString(cue, text)).tracks.single().audio.fileName.toString())
        }
    }

    @Test fun longMetadataIsCheckedAtTheBoundary() {
        fun read(n: Int) = CueParser.readEmbedded(hidden, ("TRACK 01 AUDIO\nTITLE " +
            "x".repeat(n) + "\nINDEX 01 00:00:00").toByteArray())
        assertEquals(4096, read(4096).tracks.single().title.length)
        assertThrows(IllegalArgumentException::class.java) { read(4097) }
    }

    @Test fun playbackSummaryOmitsFolderAndRemoteLocation() {
        assertEquals("曲目.wav", diagnosticFileName("C:\\Music\\曲目.wav"))
        assertEquals("disc.wav", diagnosticFileName("file:///Music/disc.wav?query"))
        assertEquals("disc.wav", diagnosticFileName("/Music/di\u202Esc.wav"))
        assertEquals("非本地媒体", diagnosticFileName("https://example.invalid/live?id=1"))
        assertEquals("#1.wav", diagnosticFileName("/Music/abc#x/#1.wav"))
        assertEquals("无", diagnosticFileName(null))
    }
}
