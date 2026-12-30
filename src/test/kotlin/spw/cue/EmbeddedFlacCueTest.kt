package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmbeddedFlacCueTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun readsUtf8TextFromTheContainingFileAndPrefersItToBinary() {
        val audio = folder.root.toPath().resolve("重命名.FLAC")
        Files.write(audio, flac(5 to binaryCue(), 4 to comments(
            "cuesheet=\uFEFFPERFORMER \"合唱团\"\r\n" + textCue("旧文件.flac")
        )))
        val sheet = CueDiscovery.find(audio)!!.sheet
        assertEquals(listOf("序曲", "第二轨"), sheet.tracks.map { it.title })
        assertEquals(listOf("合唱团", "独奏者"), sheet.tracks.map { it.performer })
        assertEquals(listOf(0L, 1000L), sheet.tracks.map { it.startMs })
        assertEquals(listOf(audio, audio), sheet.tracks.map { it.audio })
        assertEquals(sheet, CueDiscovery.findAll(listOf(audio)) { true }.getValue(audio).sheet)
    }

    @Test fun invalidMultifileTextFallsBackToBinaryWithSampleTiming() {
        val audio = folder.root.toPath().resolve("album.flac")
        Files.write(audio, flac(
            4 to comments("CUESHEET=${textCue("first.flac")}\nFILE \"second.flac\" WAVE"),
            5 to binaryCue()
        ))
        val tracks = CueDiscovery.find(audio)!!.sheet.tracks
        assertEquals(listOf("TRACK 01", "TRACK 02"), tracks.map { it.title })
        assertEquals(listOf(123L, 1123L), tracks.map { it.startMs })
        assertEquals(listOf(1123L, 3000L), tracks.map { it.endMs })
        assertEquals(0L, tracks.first().index00Frame)
    }

    @Test fun externalCueWinsAndMetadataOnlyTextCanOmitFile() {
        val audio = folder.root.toPath().resolve("album.flac")
        Files.write(audio, flac(4 to comments("CUESHEET=${textCue().substringAfter('\n')}")))
        assertEquals("序曲", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
        val external = folder.root.toPath().resolve("album.cue")
        Files.writeString(external, textCue().replace("序曲", "外置标题"))
        assertEquals(external, CueDiscovery.find(audio)!!.path)
        assertEquals("外置标题", CueDiscovery.findAll(listOf(audio)) { true }.getValue(audio).sheet.tracks.first().title)
    }

    @Test fun truncatedBlocksAreIgnoredAndMalformedBinaryDoesNotHideText() {
        val audio = folder.root.toPath().resolve("album.flac")
        val data = flac(4 to comments("CUESHEET=${textCue()}"))
        Files.write(audio, data.copyOf(data.size - 1))
        assertNull(CueDiscovery.find(audio))
        Files.write(audio, flac(5 to binaryCue().copyOf(410), 4 to comments("CUESHEET=${textCue()}")))
        assertEquals("序曲", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun timedSidecarsAlsoWorkWithBothEmbeddedRepresentations() {
        val audio = folder.root.toPath().resolve("album.flac")
        Files.writeString(audio.resolveSibling("album.02.lrc"), "[00:00.100]第二轨")
        val media = MediaItem("", "", "", "", audio.toString())

        Files.write(audio, flac(4 to comments("CUESHEET=" + textCue())))
        assertEquals("[00:01.100]第二轨", CueLyrics.load(media))

        Files.write(audio, flac(5 to binaryCue()))
        assertEquals("[00:01.223]第二轨\n[00:03.000]", CueLyrics.load(media))
    }

    @Test fun snapshotsReuseTextAndBinaryButDropFilesLeavingTheLibrary() {
        val dir = folder.root.toPath()
        val text = Files.write(dir.resolve("album.FLAC"), flac(4 to comments("CUESHEET=" + textCue())))
        val binary = Files.write(dir.resolve("disc.flac"), flac(5 to binaryCue()))
        val cache = CueDiscovery.ParsedCueCache()
        val sources = listOf(text, binary)
        val initial = CueDiscovery.findAll(sources, cache) { true }
        val next = CueDiscovery.findAll(sources.reversed(), cache) { true }
        for (audio in sources) assertSame(initial.getValue(audio), next.getValue(audio))

        CueDiscovery.findAll(listOf(text), cache) { true }
        val restored = CueDiscovery.findAll(sources, cache) { true }
        assertSame(initial.getValue(text), restored.getValue(text))
        assertNotSame(initial.getValue(binary), restored.getValue(binary))
    }

    @Test fun staleEmbeddedResultsDoNotMaskUpdatesOrMissingFiles() {
        val audio = folder.root.toPath().resolve("album.flac")
        val cache = CueDiscovery.ParsedCueCache()
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]?.sheet?.tracks?.first()?.title
        Files.write(audio, flac(4 to comments("CUESHEET=" + textCue())))
        assertEquals("序曲", scan())
        Files.write(audio, flac(5 to binaryCue()))
        assertEquals("TRACK 01", scan())
        Files.write(audio, flac(4 to comments("TITLE=Example")))
        assertNull(scan())
        Files.write(audio, flac(4 to comments("CUESHEET=" + textCue())))
        assertEquals("序曲", scan())
        Files.delete(audio)
        assertNull(scan())
    }

    @Test fun manualRefreshBypassesPreservedFlacSizeAndTime() {
        val audio = folder.root.toPath().resolve("album.flac")
        val cache = CueDiscovery.ParsedCueCache()
        fun write(title: String, time: Long) {
            Files.write(audio, flac(4 to comments("CUESHEET=" + textCue().replace("序曲", title))))
            Files.setLastModifiedTime(audio, FileTime.fromMillis(time))
        }
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }.getValue(audio).sheet.tracks.first().title
        write("First", 1700000000000)
        assertEquals("First", scan())
        write("Other", 1700000010000)
        assertEquals("Other", scan())
        write("Final", 1700000010000)
        cache.invalidateFolders(setOf(audio.parent))
        assertEquals("Final", scan())
    }

    @Test fun sharedSidecarTakesPriorityAndEvictsPreviouslyMatchedEmbeddedSheet() {
        val root = folder.root.toPath()
        val audio = Files.write(folder.newFolder("CD1").toPath().resolve("album.flac"), flac(5 to binaryCue()))
        val cache = CueDiscovery.ParsedCueCache()
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }.getValue(audio)
        val original = scan()
        val shared = Files.writeString(root.resolve("shared.cue"), textCue("CD1/album.flac"))
        assertEquals(shared, scan().path)
        Files.delete(shared)
        val next = scan()
        assertEquals(original, next)
        assertNotSame(original, next)
    }

    @Test fun skipsLargeUnrelatedTagsAndPicturesBeforeTextAndBinary() {
        val audio = folder.root.toPath().resolve("album.flac")
        val other = "LYRICS=" + "a".repeat(256 * 1024)
        val text = "cUeShEeT=" + "REM " + "b".repeat(1400) + "\n" + textCue()
        Files.write(audio, flac(6 to ByteArray(70_000), 5 to binaryCue(), 4 to comments(other, text)))
        assertEquals("序曲", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
        Files.write(audio, flac(4 to comments(other), 6 to ByteArray(70_000), 5 to binaryCue()))
        assertEquals("TRACK 01", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun splitTagHeadersAndLongVendorStayWithinTheirBlock() {
        val audio = folder.root.toPath().resolve("album.flac")
        for (length in listOf(959, 965, 2000)) {
            val value = "CUESHEET=".plus(textCue()).toByteArray()
            val comment = bytes {
                writeInt(Integer.reverseBytes(length))
                write(ByteArray(length))
                writeInt(Integer.reverseBytes(1))
                writeInt(Integer.reverseBytes(value.size))
                write(value)
            }
            Files.write(audio, flac(4 to comment))
            assertEquals("序曲", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
        }
    }

    @Test fun corruptLengthsDoNotReadAcrossBlocksAndCanBeRetried() {
        val audio = folder.root.toPath().resolve("album.flac")
        val cache = CueDiscovery.ParsedCueCache()
        fun title() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]?.sheet?.tracks?.first()?.title
        val valid = comments("CUESHEET=" + textCue())
        val broken = valid.copyOf().also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(8, valid.size + 4) }
        Files.write(audio, flac(4 to broken, 5 to binaryCue()))
        assertEquals("TRACK 01", title())
        Files.write(audio, flac(4 to broken))
        val stamp = Files.getLastModifiedTime(audio)
        assertNull(title())
        Files.write(audio, flac(4 to valid))
        Files.setLastModifiedTime(audio, stamp)
        assertEquals("序曲", title())
    }

    @Test fun oversizedBinaryCannotMaskALaterValidBlock() {
        val audio = folder.root.toPath().resolve("album.flac")
        Files.write(audio, flac(5 to ByteArray(800_000), 5 to binaryCue()))
        assertEquals("TRACK 01", CueDiscovery.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun oneScanNeverCarriesWindowBytesAcrossFilesOrScanOrders() {
        val dir = folder.root.toPath()
        val first = Files.write(dir.resolve("first.flac"), flac(4 to comments("CUESHEET=" + textCue())))
        val plain = Files.write(dir.resolve("plain.flac"), flac(4 to comments("TITLE=Plain")))
        val short = Files.write(dir.resolve("short.flac"), byteArrayOf(1, 2, 3))
        val last = Files.write(dir.resolve("last.flac"), flac(5 to binaryCue()))
        val files = listOf(first, plain, short, last)
        for (order in listOf(files, files.reversed())) {
            for (cache in listOf(null, CueDiscovery.ParsedCueCache())) {
                val results = CueDiscovery.findAll(order, cache) { true }
                assertEquals(setOf(first, last), results.keys)
                assertEquals("序曲", results.getValue(first).sheet.tracks.first().title)
                assertEquals("TRACK 01", results.getValue(last).sheet.tracks.first().title)
            }
        }
    }

    @Test fun scanLimitRetainsBinaryAndResetsOnNextFile() {
        val scanner = EmbeddedFlacCue.Scanner()
        val audio = folder.root.toPath().resolve("album.flac")
        val text = 4 to comments("CUESHEET=" + textCue())
        val padding = 1 to byteArrayOf()
        Files.write(audio, flac(5 to binaryCue(), *Array(4095) { padding }, text))
        assertEquals("TRACK 01", scanner.find(audio)!!.sheet.tracks.first().title)
        Files.write(audio, flac(*Array(4095) { padding }, text))
        assertEquals("序曲", scanner.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun commentCountIsSharedAcrossBlocksButDoesNotBlockBinary() {
        val audio = folder.root.toPath().resolve("album.flac")
        val group = 4 to comments(*Array(32768) { "A=B" })
        Files.write(audio, flac(group, group, 4 to comments("CUESHEET=" + textCue()), 5 to binaryCue()))
        assertEquals("TRACK 01", EmbeddedFlacCue.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun cueByteBudgetIsPerFileAndUnrelatedPicturesAreSkipped() {
        val audio = folder.root.toPath().resolve("album.flac")
        val scanner = EmbeddedFlacCue.Scanner()
        val remark = 4 to comments("CUESHEET=REM " + "x".repeat(1024 * 1024 - 4))
        val text = 4 to comments("CUESHEET=" + textCue())
        Files.write(audio, flac(remark, remark, remark, remark, text))
        assertNull(scanner.find(audio))
        Files.write(audio, flac(6 to ByteArray(5 * 1024 * 1024), text))
        assertEquals("序曲", scanner.find(audio)!!.sheet.tracks.first().title)
    }

    @Test fun albumDetectionSeesBrokenEmbeddedCueButNotArtworkOrOrdinaryTags() {
        val audio = folder.root.toPath().resolve("album.flac")
        fun scan(vararg blocks: Pair<Int,ByteArray>): Pair<Boolean, Boolean> {
            Files.write(audio, flac(*blocks))
            var problem = false
            val issues = mutableMapOf<java.nio.file.Path, CueDiscoveryIssue>()
            val result = CueDiscovery.findAll(listOf(audio), issues = issues, onCueProblem = { problem = true }) { true }
            if (problem && result.isEmpty()) assertEquals(CueDiscoveryIssue.UnreadableEmbeddedCue, issues[audio])
            return (audio in result) to (result.isEmpty() && problem)
        }
        assertEquals(false to false, scan(4 to comments("ARTIST=artist"), 6 to ByteArray(32)))
        assertEquals(false to true, scan(4 to comments("cuesheet=broken")))
        assertEquals(false to true, scan(5 to ByteArray(20)))
        assertEquals(true to false, scan(4 to comments("CUESHEET=broken"), 5 to binaryCue()))
        assertEquals(true to false, scan(4 to comments("CUESHEET=" + textCue())))
    }

    private fun textCue(file: String = "album.flac") = """
        FILE "$file" WAVE
          TRACK 01 AUDIO
            TITLE "序曲"
            INDEX 01 00:00:00
          TRACK 02 AUDIO
            TITLE "第二轨"
            PERFORMER "独奏者"
            INDEX 01 00:01:00
    """.trimIndent()

    private fun flac(vararg metadata: Pair<Int, ByteArray>): ByteArray = bytes {
        writeBytes("fLaC")
        writeInt(34)
        write(ByteBuffer.allocate(34).putLong(10, (48_000L shl 44) or 144_000L).array())
        metadata.forEachIndexed { index, (type, data) ->
            val flag = if (index == metadata.lastIndex) Int.MIN_VALUE else 0
            writeInt(flag or (type shl 24) or data.size)
            write(data)
        }
    }

    private fun comments(vararg entries: String): ByteArray = bytes {
        writeInt(0)
        writeInt(Integer.reverseBytes(entries.size))
        for (entry in entries) {
            val data = entry.toByteArray(Charsets.UTF_8)
            write(ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(data.size).array())
            write(data)
        }
    }

    private fun binaryCue(): ByteArray = bytes {
        write(ByteArray(395))
        writeByte(3)
        track(1, 0, 0, 5904)
        track(2, 53904, 0)
        track(255, 144000)
    }

    private fun DataOutputStream.track(number: Int, offset: Long, vararg indexes: Long) {
        writeLong(offset)
        writeByte(number)
        write(ByteArray(26))
        writeByte(indexes.size)
        for ((index, relative) in indexes.withIndex()) {
            writeLong(relative)
            writeByte(index + if (indexes.size == 1) 1 else 0)
            write(ByteArray(3))
        }
    }

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { output -> DataOutputStream(output).use(write) }.toByteArray()
}
