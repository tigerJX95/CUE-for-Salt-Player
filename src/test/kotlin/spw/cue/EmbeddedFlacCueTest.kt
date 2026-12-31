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
import org.junit.Assert.assertTrue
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

    @Test fun ordinaryFlacReuseIsQueueOnlyAndExpiresEvenWithFrequentHits() {
        val audio = Files.write(folder.root.toPath().resolve("album.flac"), flac(4 to comments("TITLE=Ordinary")))
        var now = 0L
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true) { now }
        val songs = CueDiscovery.ParsedCueCache()
        fun scan(c: CueDiscovery.ParsedCueCache = cache): Int {
            assertEquals(emptyMap<Any, Any>(), CueDiscovery.findAll(listOf(audio), c) { true })
            return c.plainFlacHits
        }
        assertEquals(0, scan())
        assertEquals(0, scan(songs))
        assertEquals(0, scan(songs))
        now = 29_999_999_999L
        assertEquals(1, scan())
        now++
        assertEquals(0, scan())
        assertEquals(1, scan())
        CueDiscovery.findAll(emptyList(), cache) { true }
        assertEquals(0, scan())
    }

    @Test fun queueAlwaysDiscoversNewSidecarsAndSharedDiscSheetsBeforePlainFlacReuse() {
        val root = folder.root.toPath()
        val audio = Files.write(folder.newFolder("CD1").toPath().resolve("album.flac"), flac(4 to comments("TITLE=A")))
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]?.path
        assertNull(scan())
        assertNull(scan())
        assertEquals(1, cache.plainFlacHits)
        val shared = Files.writeString(root.resolve("disc.cue"), textCue("CD1/album.flac"))
        assertEquals(shared, scan())
        val local = Files.writeString(audio.resolveSibling("album.cue"), textCue())
        assertEquals(local, scan())
        Files.delete(local)
        assertEquals(shared, scan())
        Files.delete(shared)
        assertNull(scan())
        assertEquals(0, cache.plainFlacHits)
    }

    @Test fun queueChecksChangedFlacStampsAndDropsMissingFilesBeforeReimport() {
        val audio = folder.root.toPath().resolve("album.flac")
        val ordinary = flac(4 to comments("TITLE=Plain"))
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]?.sheet?.tracks?.size
        Files.write(audio, ordinary)
        assertNull(scan())
        Files.setLastModifiedTime(audio, FileTime.fromMillis(1_700_000_000_000))
        assertNull(scan())
        assertEquals(0, cache.plainFlacHits)
        Files.write(audio, flac(5 to binaryCue()))
        assertEquals(2, scan())
        Files.write(audio, ordinary)
        assertNull(scan())
        Files.delete(audio)
        assertNull(scan())
        assertEquals(false, cache.hasPlainFlac(audio))
        Files.write(audio, flac(4 to comments("CUESHEET=" + textCue())))
        assertEquals(2, scan())
    }

    @Test fun sameStampEditsAreVisibleOnRefreshOrDiagnosticScan() {
        val audio = folder.root.toPath().resolve("album.flac")
        val tagged = flac(4 to comments("CUESHEET=" + textCue()))
        val ordinary = flac(4 to comments("OTHERKEY=" + textCue()))
        assertEquals(ordinary.size, tagged.size)
        for (manual in listOf(true, false)) {
            val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
            Files.write(audio, ordinary)
            val time = Files.getLastModifiedTime(audio)
            assertNull(CueDiscovery.findAll(listOf(audio), cache) { true }[audio])
            Files.write(audio, tagged)
            Files.setLastModifiedTime(audio, time)
            if (manual) cache.invalidateFolders(setOf(audio.parent))
            val result = CueDiscovery.findAll(listOf(audio), cache, issues = if (manual) null else mutableMapOf()) { true }
            assertEquals(2, result.getValue(audio).sheet.tracks.size)
            assertEquals(0, cache.plainFlacHits)
        }
    }

    @Test fun truncatedBrokenAndBudgetLimitedMetadataAreRetriedWithIdenticalStamps() {
        val audio = folder.root.toPath().resolve("album.flac")
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val valid = flac(4 to comments("CUESHEET=" + textCue()))
        val badLength = valid.copyOf().also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(54, valid.size) }
        val invalid = listOf(
            byteArrayOf(), valid.copyOf(41), valid.copyOf(valid.size - 1), badLength,
            flac(4 to comments("CUESHEET=")), flac(4 to comments("cuesheet=bad")), flac(5 to ByteArray(8)),
            flac(4 to comments("CUESHEET=" + "x".repeat(1_048_577))),
            flac(*Array(4096) { 1 to byteArrayOf() }, 4 to comments("CUESHEET=" + textCue())),
            flac(4 to comments(*Array(65_536) { "K=V" }), 4 to comments("CUESHEET=" + textCue()))
        )
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]
        for (data in invalid) {
            Files.write(audio, data)
            assertNull(scan())
            assertNull(scan())
            assertEquals(0, cache.plainFlacHits)
            assertEquals(false, cache.hasPlainFlac(audio))
        }
        Files.write(audio, badLength)
        val originalTime = Files.getLastModifiedTime(audio)
        assertNull(scan())
        Files.write(audio, valid)
        Files.setLastModifiedTime(audio, originalTime)
        assertEquals(2, scan()!!.sheet.tracks.size)
    }

    @Test fun plainResultsDoNotLeakAcrossFilesOrConcealBrokenCueDiagnostics() {
        val dir = folder.root.toPath()
        val first = Files.write(dir.resolve("first.flac"), flac(4 to comments("TITLE=Example")))
        val broken = Files.write(dir.resolve("broken.flac"), flac(4 to comments("CUESHEET=bad")))
        val last = Files.write(dir.resolve("last.flac"), flac(5 to binaryCue()))
        val files = listOf(first, broken, last)
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        for (order in listOf(files, files.reversed())) {
            assertEquals(setOf(last), CueDiscovery.findAll(order, cache) { true }.keys)
        }
        assertEquals(1, cache.plainFlacHits)
        val issues = mutableMapOf<java.nio.file.Path, CueDiscoveryIssue>()
        CueDiscovery.findAll(files, cache, issues) { true }
        assertEquals(mapOf(broken to CueDiscoveryIssue.UnreadableEmbeddedCue), issues)
        assertEquals(0, cache.plainFlacHits)
    }

    @Test fun identicalSizeAndMtimeCannotHideAnEmbeddedSheetPastTheOriginalDeadline() {
        val audio = folder.root.toPath().resolve("album.flac")
        val ordinary = flac(4 to comments("OTHERKEY=" + textCue()))
        val tagged = flac(4 to comments("CUESHEET=" + textCue()))
        assertEquals(ordinary.size, tagged.size)
        var now = 1L
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true) { now }
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]
        Files.write(audio, ordinary)
        val original = Files.getLastModifiedTime(audio)
        assertNull(scan())
        now += 29_999_999_999L
        assertNull(scan())
        assertEquals(1, cache.plainFlacHits)
        Files.write(audio, tagged)
        Files.setLastModifiedTime(audio, original)
        now++
        assertEquals(2, scan()!!.sheet.tracks.size)
        assertEquals(0, cache.plainFlacHits)
    }

    @Test fun aFullPreviousQueueDoesNotBlockNewFilesOnTheFirstScan() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true) { 0L }
        val bytes = flac(4 to comments("TITLE=Example"))
        val root = folder.root.toPath()
        val dirs = List(9) { Files.createDirectory(root.resolve("batch-$it")) }
        val all = List(8_448) { i -> Files.write(dirs[i / 1_024].resolve("$i.flac"), bytes) }
        val old = all.take(8_192)
        val next = all.drop(8_192)
        fun scan(paths: List<java.nio.file.Path>): Int {
            assertEquals(0, CueDiscovery.findAll(paths, cache) { true }.size)
            return cache.plainFlacHits
        }
        assertEquals(0, scan(old))
        assertEquals(8_192, scan(old.asReversed()))
        assertEquals(0, cache.plainFlacOverflow)
        assertEquals(0, scan(next))
        assertEquals(256, scan(next.asReversed()))
        assertEquals(256, scan(all))
        assertEquals(256, cache.plainFlacOverflow)
        assertEquals(8_192, scan(all.asReversed()))
        assertEquals(256, cache.plainFlacOverflow)
        assertEquals(256, scan(next))
        assertEquals(0, cache.plainFlacOverflow)
        assertEquals(0, scan(old))
        // A repeated out-of-budget path counts once and is still checked for new tracks.
        val extra = next.first()
        val repeated = old + listOf(extra, extra)
        assertEquals(8_192, scan(repeated))
        assertEquals(1, cache.plainFlacOverflow)
        assertEquals(false, cache.hasPlainFlac(extra))
        Files.write(extra, flac(4 to comments("CUESHEET=bad")))
        assertEquals(8_192, scan(repeated))
        assertEquals(0, cache.plainFlacOverflow)
        Files.write(extra, flac(5 to binaryCue()))
        val found = CueDiscovery.findAll(repeated, cache) { true }
        assertEquals(2, found.getValue(extra).sheet.tracks.size)
        assertEquals(8_192, cache.plainFlacHits)
        assertEquals(0, cache.plainFlacOverflow)
        Files.write(extra, bytes)
        assertEquals(128, scan(old.take(128) + next))
        assertEquals(384, scan(next + old.take(128)))
    }

    @Test fun repeatingAnImageInTheQueueDoesNotMultiplyMetadataChecksOrReuseCounts() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val dir = folder.newFolder("CD1").toPath()
        val plain = Files.write(dir.resolve("plain.FLAC"), flac(4 to comments("TITLE=Example")))
        val image = Files.write(dir.resolve("album.flac"), flac(5 to binaryCue()))
        val repeated = List(2_000) { if (it % 2 == 0) plain else image }
        val first = CueDiscovery.findAll(repeated, cache) { true }
        assertEquals(0, cache.plainFlacHits)
        assertEquals(2, first.getValue(image).sheet.tracks.size)
        assertSame(first.getValue(image), CueDiscovery.findAll(repeated.asReversed(), cache) { true }.getValue(image))
        assertEquals(1, cache.plainFlacHits)
        val shared = Files.writeString(dir.parent.resolve("disc.cue"), textCue("CD1/plain.FLAC"))
        val updated = CueDiscovery.findAll(repeated, cache) { true }
        assertEquals(shared, updated.getValue(plain).path)
        assertEquals(image, updated.getValue(image).path)
        assertEquals(0, cache.plainFlacHits)
        assertEquals(false, cache.hasPlainFlac(plain))
        Files.delete(shared)
        assertEquals(first, CueDiscovery.findAll(repeated, cache) { true })
        assertEquals(0, cache.plainFlacHits)
    }

    @Test fun sidecarConflictEvictsPlainHintsAndDoesNotFallBackToEmbeddedTracks() {
        val dir = folder.newFolder("Disc 1").toPath()
        val audio = Files.write(dir.resolve("album.flac"), flac(4 to comments("TITLE=Ordinary")))
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(listOf(audio), cache) { true }[audio]
        assertNull(scan())
        assertEquals(true, cache.hasPlainFlac(audio))
        Files.writeString(dir.resolve("one.cue"), textCue())
        val other = Files.writeString(dir.resolve("two.cue"), textCue())
        Files.writeString(dir.parent.resolve("parent.cue"), textCue("Disc 1/album.flac"))
        Files.write(audio, flac(5 to binaryCue()))
        assertNull(scan())
        assertEquals(false, cache.hasPlainFlac(audio))
        Files.delete(other)
        assertEquals(dir.resolve("one.cue"), scan()!!.path)
        Files.delete(dir.resolve("one.cue"))
        assertEquals(dir.parent.resolve("parent.cue"), scan()!!.path)
        Files.delete(dir.parent.resolve("parent.cue"))
        assertEquals(audio, scan()!!.path)
    }

    @Test fun unchangedPlaybackPathsStillDetectMetadataReplacementAndReadDiagnostics() {
        val dir = folder.newFolder("混合曲库").toPath()
        val audio = Files.write(dir.resolve("album.FLAC"), flac(4 to comments("TITLE=Ordinary")))
        val inputs = MutableList(128) { if (it % 2 == 0) audio else dir.resolve("track$it.wav") }
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(inputs, cache) { true }
        assertTrue(scan().isEmpty())
        assertTrue(scan().isEmpty())
        assertEquals(1, cache.plainFlacHits)
        Files.write(audio, flac(5 to binaryCue()))
        assertEquals(2, scan().getValue(audio).sheet.tracks.size)
        val sidecar = Files.writeString(dir.resolve("album.cue"), textCue("album.FLAC"))
        assertEquals(sidecar, scan().getValue(audio).path)
        Files.delete(sidecar)
        assertEquals(audio, scan().getValue(audio).path)
        Files.write(audio, flac(4 to comments("CUESHEET=bad")))
        val issues = mutableMapOf<java.nio.file.Path, CueDiscoveryIssue>()
        assertTrue(CueDiscovery.findAll(inputs, cache, issues) { true }.isEmpty())
        assertEquals(CueDiscoveryIssue.UnreadableEmbeddedCue, issues[audio])
        assertTrue(scan().isEmpty())
    }

    @Test fun reusedWindowKeepsTagAndBinaryReadsCorrectAcrossEveryHeaderSplit() {
        val path = folder.root.toPath().resolve("album.flac")
        val scanner = EmbeddedFlacCue.Scanner()
        val cue = comments("CuEsHeEt=" + textCue())
        val binary = binaryCue()
        // Padding follows the 42-byte FLAC header. Move each length,
        // tag prefix and first text byte through the end of the read window.
        for (padding in 947..981) {
            Files.write(path, flac(1 to ByteArray(padding), 4 to cue))
            assertEquals("text padding=$padding", "序曲", scanner.find(path)!!.sheet.tracks.first().title)
            Files.write(path, flac(1 to ByteArray(padding), 4 to comments("CUESHEET=bad"), 5 to binary))
            assertEquals("binary padding=$padding", 2, scanner.find(path)!!.sheet.tracks.size)
            Files.write(path, flac(4 to comments("ARTIST=Example")))
            assertNull(scanner.find(path))
            assertTrue(scanner.confirmedPlain)
        }
    }

    @Test fun shortReadsNeverBorrowTrailingBytesFromAPrecedingScan() {
        val path = folder.root.toPath().resolve("album.flac")
        val scanner = EmbeddedFlacCue.Scanner()
        val valid = flac(4 to comments("CUESHEET=" + textCue()))
        for (size in listOf(1, 3, 6, 8, 26, 41, 42, 45, 50, 55, 61, valid.size - 1)) {
            Files.write(path, valid)
            assertEquals(2, scanner.find(path)!!.sheet.tracks.size)
            Files.write(path, valid.copyOf(size))
            assertNull(scanner.find(path))
            assertEquals(false, scanner.confirmedPlain)
        }
    }

    @Test fun crossLimitFlacFolderLosesNoTracksWhenOnlyTheTailChanges() {
        val dir = folder.root.toPath()
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val a = Files.write(dir.resolve("a.FLAC"), flac(4 to comments("TITLE=Plain")))
        val b = Files.write(dir.resolve("b.FLAC"), flac(5 to binaryCue()))
        val c = Files.write(dir.resolve("c.FLAC"), flac(5 to binaryCue()))
        val head = List(8192) { a }
        fun scan(vararg tail: java.nio.file.Path) = CueDiscovery.findAll(head + tail, cache) { true }
        assertTrue(scan().isEmpty())
        assertEquals(setOf(b), scan(b, b).keys)
        assertEquals(setOf(c), scan(c).keys)
        assertEquals(1, cache.plainFlacHits)
        val local = Files.writeString(dir.resolve("a.cue"), textCue("a.FLAC"))
        val changed = scan(c)
        assertEquals(setOf(a, c), changed.keys)
        assertEquals(local, changed.getValue(a).path)
        assertEquals(0, cache.plainFlacHits)
        Files.delete(local)
        assertTrue(scan().isEmpty())
        assertEquals(0, cache.plainFlacHits)
    }

    @Test fun unfinishedBatchNeverHidesDuplicatesOrEvictsThePreviousQueue() {
        val dir = folder.root.toPath()
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val a = Files.write(dir.resolve("a.flac"), flac(4 to comments("TITLE=One")))
        val b = Files.write(dir.resolve("b.flac"), flac(4 to comments("TITLE=Two")))
        val c = Files.write(dir.resolve("c.flac"), flac(5 to binaryCue()))
        val d = Files.write(dir.resolve("d.flac"), flac(5 to binaryCue()))
        assertTrue(CueDiscovery.findAll(listOf(a, b), cache) { true }.isEmpty())
        val interrupted = CueDiscovery.ParsedCueCache.EmbeddedBatch(cache, 2)
        interrupted.add(a)
        interrupted.add(c)
        // Simulate cancellation before the sidecar pass completes.
        assertTrue(cache.hasPlainFlac(a) && cache.hasPlainFlac(b))
        val next = CueDiscovery.ParsedCueCache.EmbeddedBatch(cache, 6)
        listOf(c, a, c, a, d, d).forEach(next::add)
        assertEquals(listOf(c, a, d), next.finish(false).toList())
        assertTrue(cache.hasPlainFlac(a))
        assertEquals(false, cache.hasPlainFlac(b))
        val result = CueDiscovery.findAll(listOf(d, a, b, c, a, d), cache) { true }
        assertEquals(listOf(d, c), result.keys.toList())
        assertEquals(1, cache.plainFlacHits)
        assertEquals(0, cache.plainFlacOverflow)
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
