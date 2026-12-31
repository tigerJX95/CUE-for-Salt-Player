package spw.cue

import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CueDiscoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun prefersTheMatchingSameStemAndDecodesGbk() {
        val audio = folder().resolve("整轨.WAV")
        cue("other.cue", "整轨.WAV")
        val preferred = cue("整轨.CUE", "整轨.WAV", Charset.forName("GBK"))
        val result = CueDiscovery.find(audio)
        assertEquals(preferred, result?.path)
        assertEquals("GBK", result?.sheet?.encoding)
    }

    @Test fun usesFileReferenceWhenTheCueNameDiffers() {
        val audio = folder().resolve("整轨.WAV")
        cue("整轨.cue", "另一张.WAV")
        val indexed = cue("唱片目录.cue", "整轨.WAV")
        assertEquals(indexed, CueDiscovery.find(audio)?.path)
    }

    @Test fun asksForManualSelectionWhenTwoDifferentNamesMatch() {
        cue("A.cue", "整轨.WAV")
        cue("B.cue", "整轨.WAV")
        val error = assertThrows(IllegalStateException::class.java) {
            CueDiscovery.find(folder().resolve("整轨.WAV"))
        }
        assertTrue(error.message.orEmpty().contains("多个 CUE"))
    }

    @Test fun ignoresMalformedAndUnrelatedFilesAndDoesNotSearchSubdirectories() {
        Files.writeString(folder().resolve("整轨.cue"), "invalid cue")
        cue("unrelated.cue", "其他.wav")
        val nested = Files.createDirectory(folder().resolve("nested"))
        Files.writeString(nested.resolve("album.cue"), "FILE \"../整轨.WAV\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertNull(CueDiscovery.find(folder().resolve("整轨.WAV")))
    }

    @Test fun limitsTheNumberOfCandidateFiles() {
        repeat(17) { cue("alt-$it.cue", "整轨.WAV") }
        val error = assertThrows(IllegalStateException::class.java) {
            CueDiscovery.find(folder().resolve("整轨.WAV"))
        }
        assertTrue(error.message.orEmpty().contains("16"))
    }

    @Test fun diagnosticScanExplainsUnmatchedFilesWithoutChangingTheWinningCue() {
        val root = folder()
        val malformed = Files.createDirectory(root.resolve("malformed")).resolve("image.wav")
        Files.writeString(malformed.resolveSibling("image.cue"), "invalid cue")
        val wrongFile = Files.createDirectory(root.resolve("wrong-file")).resolve("image.wav")
        Files.writeString(wrongFile.resolveSibling("image.cue"), "FILE other.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        val ambiguous = Files.createDirectory(root.resolve("ambiguous")).resolve("image.wav")
        for (name in listOf("a.cue", "b.cue")) {
            Files.writeString(ambiguous.resolveSibling(name), "FILE image.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        }
        val missing = root.resolve("missing-directory/image.wav")
        val shared = Files.createDirectory(root.resolve("CD2")).resolve("image.wav")
        Files.writeString(shared.resolveSibling("image.cue"), "invalid local cue")
        val parentCue = cue("set.cue", "CD2/image.wav")
        val sources = listOf(malformed, wrongFile, ambiguous, missing, shared)
        val issues = mutableMapOf<Path, CueDiscoveryIssue>()

        val matches = CueDiscovery.findAll(sources, issues = issues) { true }

        assertEquals(CueDiscovery.findAll(sources) { true }, matches)
        assertEquals(parentCue, matches[shared]?.path)
        assertEquals(mapOf(
            malformed to CueDiscoveryIssue.UnreadableCue,
            wrongFile to CueDiscoveryIssue.NoMatchingTracks,
            ambiguous to CueDiscoveryIssue.AmbiguousCue,
            missing to CueDiscoveryIssue.UnavailableDirectory
        ), issues)
    }

    @Test fun reusesUnchangedExternalCueAcrossLibrarySnapshots() {
        val audio = folder().resolve("album.wav")
        cue("album.cue", "album.wav")
        val cache = CueDiscovery.ParsedCueCache()

        val first = CueDiscovery.findAll(listOf(audio), cache) { true }.getValue(audio)
        val second = CueDiscovery.findAll(listOf(folder().resolve("other.wav"), audio), cache) { true }.getValue(audio)

        assertSame(first, second)
    }

    @Test fun nextSnapshotReadsChangedCuesAndDropsDeletedOnes() {
        val audio = folder().resolve("album.wav")
        val path = cue("album.cue", "album.wav")
        val cache = CueDiscovery.ParsedCueCache()
        CueDiscovery.findAll(listOf(audio), cache) { true }

        Files.writeString(path, Files.readString(path) + "\nTITLE Changed")
        val updated = CueDiscovery.findAll(listOf(audio), cache) { true }
        assertEquals("Changed", updated.getValue(audio).sheet.tracks.single().title)

        Files.delete(path)
        assertTrue(CueDiscovery.findAll(listOf(audio), cache) { true }.isEmpty())
    }

    @Test fun manualInvalidationRereadsSameSizeCuesWithPreservedTimestamps() {
        val audio = folder().resolve("album.wav")
        val path = cue("album.cue", "album.wav")
        Files.writeString(path, Files.readString(path) + "\nTITLE First")
        Files.setLastModifiedTime(path, FileTime.fromMillis(1_700_000_000_000L))
        val stamp = Files.getLastModifiedTime(path)
        val cache = CueDiscovery.ParsedCueCache()
        CueDiscovery.findAll(listOf(audio), cache) { true }

        Files.writeString(path, Files.readString(path).replace("First", "Other"))
        Files.setLastModifiedTime(path, stamp)
        cache.invalidateFolders(setOf(folder()))
        val updated = CueDiscovery.findAll(listOf(audio), cache) { true }

        assertEquals("Other", updated.getValue(audio).sheet.tracks.single().title)
    }

    @Test fun aSharedAlbumCueMatchesBothDiscFolders() {
        val first = Files.createDirectory(folder().resolve("CD1")).resolve("first.wav")
        val second = Files.createDirectory(folder().resolve("Disc 2")).resolve("second.wav")
        val shared = Files.writeString(folder().resolve("album.cue"), """
            FILE "CD1/first.wav" WAVE
            TRACK 01 AUDIO
              TITLE First
              INDEX 01 00:00:00
            FILE "Disc 2\second.wav" WAVE
            TRACK 02 AUDIO
              TITLE Second
              INDEX 01 00:00:00
        """.trimIndent())

        assertEquals(shared, CueDiscovery.find(first)?.path)
        assertEquals(shared, CueDiscovery.find(second)?.path)
        val matches = CueDiscovery.findAll(listOf(first, second)) { true }
        assertSame(matches.getValue(first), matches.getValue(second))
        assertEquals(listOf(first, second), matches.getValue(first).sheet.tracks.map { it.audio })
    }

    @Test fun aLocalMatchOrConflictTakesPrecedenceOverTheSharedSheet() {
        val disc = Files.createDirectory(folder().resolve("CD1"))
        val audio = disc.resolve("album.wav")
        val shared = cue("shared.cue", "CD1/album.wav")
        val local = Files.copy(shared, disc.resolve("A.cue"))
        Files.writeString(local, Files.readString(local).replace("CD1/album.wav", "album.wav"))

        assertEquals(local, CueDiscovery.find(audio)?.path)
        assertEquals(local, CueDiscovery.findAll(listOf(audio)) { true }.getValue(audio).path)

        Files.copy(local, disc.resolve("B.cue"))
        assertThrows(IllegalStateException::class.java) { CueDiscovery.find(audio) }
        assertTrue(CueDiscovery.findAll(listOf(audio)) { true }.isEmpty())
    }

    @Test fun sharedMatchingIgnoresOtherAncestorsAndRequiresAnExplicitDiscFolder() {
        val album = Files.createDirectory(folder().resolve("Album"))
        val disc = Files.createDirectory(album.resolve("CD1")).resolve("album.wav")
        val other = Files.createDirectory(album.resolve("Other")).resolve("album.wav")
        cue("grandparent.cue", "Album/CD1/album.wav")
        Files.writeString(album.resolve("unrelated.cue"), """
            FILE "Other/album.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
        """.trimIndent())

        assertNull(CueDiscovery.find(disc))
        assertNull(CueDiscovery.find(other))
        assertTrue(CueDiscovery.findAll(listOf(disc, other)) { true }.isEmpty())
    }

    @Test fun invalidatingADiscRereadsTheSharedCueWithPreservedTimestamps() {
        val disc = Files.createDirectory(folder().resolve("CD1"))
        val audio = disc.resolve("album.wav")
        val shared = cue("album.cue", "CD1/album.wav")
        Files.writeString(shared, Files.readString(shared) + "\nTITLE First")
        Files.setLastModifiedTime(shared, FileTime.fromMillis(1_700_000_000_000L))
        val stamp = Files.getLastModifiedTime(shared)
        val cache = CueDiscovery.ParsedCueCache()
        val initial = CueDiscovery.findAll(listOf(audio), cache) { true }

        Files.writeString(shared, Files.readString(shared).replace("First", "Other"))
        Files.setLastModifiedTime(shared, stamp)
        cache.invalidateFolders(setOf(disc))
        val updated = CueDiscovery.findAll(listOf(audio), cache) { true }
        assertEquals("Other", updated.getValue(audio).sheet.tracks.single().title)
        assertEquals("Other", CueDiscovery.refreshMatches(initial, setOf(audio)) { true }
            .getValue(audio).sheet.tracks.single().title)

        Files.delete(shared)
        assertTrue(CueDiscovery.refreshMatches(updated, setOf(audio)) { true }.isEmpty())
    }

    @Test fun oneSheetCanServeAlbumRootAndDiscWithoutBeingParsedTwice() {
        val root = folder()
        val bonus = root.resolve("bonus.wav")
        val disc = Files.createDirectory(root.resolve("CD1")).resolve("disc.wav")
        val shared = Files.writeString(root.resolve("album.cue"), """
            FILE "bonus.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
            FILE "CD1/disc.wav" WAVE
            TRACK 02 AUDIO
              INDEX 01 00:00:00
        """.trimIndent())
        val sources = listOf(disc, bonus)
        val matches = CueDiscovery.findAll(sources) { true }
        assertSame(matches.getValue(bonus), matches.getValue(disc))
        val local = cue("CD1/disc.cue", "disc.wav")
        val refreshed = CueDiscovery.findAll(sources.reversed()) { true }
        assertEquals(shared, refreshed.getValue(bonus).path)
        assertEquals(local, refreshed.getValue(disc).path)
    }

    @Test fun reusedRootScanKeepsSeparateDiagnosticsForEachUnmatchedSource() {
        val root = folder()
        val local = root.resolve("bonus.wav")
        val nested = Files.createDirectory(root.resolve("CD2")).resolve("disc.wav")
        Files.writeString(root.resolve("album.cue"), "bad cue")
        val issues = mutableMapOf<Path, CueDiscoveryIssue>()
        fun scan() = CueDiscovery.findAll(listOf(local, nested), issues = issues) { true }
        assertTrue(scan().isEmpty())
        assertEquals(mapOf(local to CueDiscoveryIssue.UnreadableCue, nested to CueDiscoveryIssue.UnreadableCue), issues)
        val shared = cue("album.cue", "CD2/disc.wav")
        assertEquals(shared, scan().getValue(nested).path)
        assertEquals(mapOf(local to CueDiscoveryIssue.NoMatchingTracks), issues)
    }

    @Test fun obsoleteLargeInputsStopWhileGroupingAndDoNotDiscardThePreviousScan() {
        val audio = folder().resolve("album.wav")
        cue("album.cue", "album.wav")
        val cache = CueDiscovery.ParsedCueCache()
        fun current() = CueDiscovery.findAll(listOf(audio), cache) { true }.getValue(audio)
        val before = current()
        var reads = 0
        val obsolete = object : AbstractList<Path>() {
            override val size = 100_000
            override fun get(index: Int): Path {
                reads++
                return audio
            }
        }
        assertThrows(InterruptedException::class.java) {
            CueDiscovery.findAll(obsolete, cache) { reads < 10 }
        }
        assertTrue("obsolete queue consumed $reads paths", reads in 10..266)
        assertSame(before, current())
    }

    @Test fun ordinaryWavStillChecksTheDiscParentButNeverAnUnrelatedDirectory() {
        val dir = Files.createDirectory(folder().resolve("CD1"))
        val audio = dir.resolve("track.wav")
        val ordinary = Files.createDirectory(folder().resolve("bonus")).resolve("track.wav")
        val parent = cue("album.cue", "CD1/track.wav")
        val inputs = listOf(ordinary, audio, audio, ordinary, Path.of("relative.wav"))
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(inputs, cache) { true }
        assertEquals(setOf(audio), scan().keys)
        assertEquals(parent, scan().getValue(audio).path)
        Files.delete(parent)
        assertTrue(scan().isEmpty())
        val sidecar = Files.writeString(ordinary.resolveSibling("track.cue"),
            "FILE track.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertEquals(setOf(ordinary), scan().keys)
        assertEquals(sidecar, scan().getValue(ordinary).path)
    }

    @Test fun playbackLayoutRequiresTheExactDistinctPathSetAndHasBounds() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val a = folder().resolve("a.wav")
        val b = folder().resolve("b.wav")
        val paths = MutableList(64) { if (it % 2 == 0) a else b }
        val initial = cache.layout(paths) { true }
        assertSame(initial, cache.layout(paths.map { Path.of(it.toString()) }) { true })
        paths.reverse()
        val reversed = cache.layout(paths) { true }
        assertSame(initial, reversed)
        assertEquals(listOf(a, b), initial.folders.getValue(folder()).files)
        paths[63] = b
        assertSame(reversed, cache.layout(paths) { true })
        paths.fill(b)
        val onlyB = cache.layout(paths) { true }
        assertTrue(reversed !== onlyB)
        assertEquals(listOf(b), onlyB.folders.getValue(folder()).files)
        paths[0] = a
        assertTrue(onlyB !== cache.layout(paths) { true })
        assertTrue(!cache.layout(paths.take(63)) { true }.reusable)
        assertTrue(cache.layout(List(8192) { a }) { true }.reusable)
        assertTrue(!cache.layout(List(8193) { a }) { true }.reusable)
        assertTrue(!CueDiscovery.ParsedCueCache().layout(paths) { true }.reusable)
    }

    @Test fun playbackLayoutSeesLocalSharedAndConflictingSidecarsWithoutChangingTheQueue() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val disc = Files.createDirectory(folder().resolve("CD1"))
        val track = disc.resolve("image.wav")
        val bonus = folder().resolve("bonus.wav")
        val paths = List(80) { if (it == 1) track else bonus }
        fun scan() = CueDiscovery.findAll(paths, cache) { true }
        assertTrue(scan().isEmpty())
        val shared = cue("disc.cue", "CD1/image.wav")
        val extra = cue("bonus.CUE", "bonus.wav")
        assertEquals(mapOf(track to shared, bonus to extra), scan().mapValues { it.value.path })
        val local = Files.writeString(disc.resolve("local.cue"), "FILE image.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertEquals(local, scan().getValue(track).path)
        val conflict = Files.copy(local, disc.resolve("other.cue"))
        assertEquals(setOf(bonus), scan().keys)
        Files.delete(conflict)
        Files.delete(local)
        Files.delete(extra)
        assertEquals(shared, scan().getValue(track).path)
        Files.delete(shared)
        assertTrue(scan().isEmpty())
    }

    @Test fun cancelledComparisonLeavesTheLastCompleteLayoutIntact() {
        val paths = List(1024) { folder().resolve("$it.wav") }
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val layout = cache.layout(paths) { true }
        var checks = 0
        assertThrows(InterruptedException::class.java) {
            cache.layout(paths) { ++checks < 2 }
        }
        assertEquals(2, checks)
        assertSame(layout, cache.layout(paths) { true })
    }

    @Test fun reorderedAndRepeatedPathsUseCurrentSlotsAndNeverPublishARemovedPath() {
        val a = folder().resolve("a.wav")
        val b = folder().resolve("b.wav")
        val c = folder().resolve("c.wav")
        cue("a.cue", "a.wav")
        cue("b.cue", "b.wav")
        cue("c.cue", "c.wav")
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val audio = MutableList(80) { if (it == 0) a else b }
        fun checkQueue() {
            val found = CueDiscovery.findAll(audio, cache) { true }
            assertEquals(audio.toSet(), found.keys)
            val sources = audio.mapIndexed { i, path -> HostCueQueue.Source(i, Any(), "id$i", path) }
            val snapshot = HostCueQueue.Snapshot(sources.map { it.media }, sources)
            val pool = prepareNativeQueue(snapshot, found, System.nanoTime(), { true }) {
                sources.map { s ->
                    com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem(
                        "Song", "", "", "", s.audio.toString(), id = s.id, duration = 10_000)
                }
            }
            // Physical queue positions are preserved. Shuffle deliberately uses
            // only the first live occurrence of each distinct CUE segment.
            assertEquals(audio, pool.queue.sources.map { it.audio })
            val unique = audio.distinct()
            assertEquals(unique.map { audio.indexOf(it) }, pool.candidates.entries.map { it.sourceIndex })
            assertEquals(unique, pool.candidates.entries.map { it.track?.audio })
        }
        checkQueue()
        audio.reverse()
        checkQueue()
        audio[8] = a
        checkQueue()
        audio[8] = c
        audio[79] = b
        checkQueue()
        audio.fill(b)
        checkQueue()
    }

    @Test fun oversizedQueueKeepsABoundedIndexAndNeverRetainsTheRemainder() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val root = folder()
        val audio = List(8_192) { root.resolve("dir${it / 10}/$it.flac") }
        val stable = audio.first().parent
        val last = audio.last().parent
        val extra = last.resolve("extra.wav")
        val tail = root.resolve("extra/bonus.flac")
        val before = cache.layout(audio) { true }
        val first = cache.layout(audio + listOf(extra, tail)) { true }
        assertTrue(!first.reusable)
        assertSame(before.folders[stable], first.folders[stable])
        assertEquals(listOf(audio[8190], audio[8191], extra), first.folders.getValue(last).files)
        val reversed = cache.layout(listOf(tail) + audio.asReversed()) { true }
        assertSame(before.folders[last], reversed.folders[last])
        assertEquals(listOf(audio[8190], audio[8191]), reversed.folders.getValue(last).files)
        assertSame(before, cache.layout(audio) { true })
        assertTrue(tail.parent !in before.folders)
        // Equal total length, but one indexed file was replaced by a duplicate.
        val replacement = audio.drop(1) + listOf(audio.last(), tail)
        val after = cache.layout(replacement) { true }
        assertEquals(replacement.toSet(), after.folders.values.flatMap { it.files }.toSet())
        assertTrue(audio.first() !in after.folders.getValue(stable).files)
    }

    @Test fun combinedFoldersRefreshSidecarsAndDiscParentsOnBothSidesOfTheLimit() {
        val root = folder()
        val disc = Files.createDirectory(root.resolve("CD1"))
        val extraDisc = Files.createDirectory(root.resolve("CD2"))
        val audio = root.resolve("a.wav")
        val bonus = root.resolve("b.wav")
        val image = disc.resolve("image.wav")
        val second = extraDisc.resolve("other.wav")
        val paths = MutableList(8_192) { if (it == 1) image else audio }
        paths.addAll(listOf(bonus, second))
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        fun scan() = CueDiscovery.findAll(paths, cache) { true }.mapValues { it.value.path }
        assertTrue(scan().isEmpty())
        val a = cue("a.cue", "a.wav")
        val b = cue("b.cue", "b.wav")
        val parent1 = cue("one.cue", "CD1/image.wav")
        val parent2 = cue("two.cue", "CD2/other.wav")
        assertEquals(mapOf(audio to a, bonus to b, image to parent1, second to parent2), scan())
        paths.reverse()
        val local = Files.writeString(extraDisc.resolve("local.cue"),
            "FILE other.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertEquals(local, scan()[second])
        paths.remove(bonus)
        Files.delete(local)
        assertEquals(mapOf(audio to a, image to parent1, second to parent2), scan())
        paths.remove(image)
        assertEquals(mapOf(audio to a, second to parent2), scan())
    }

    @Test fun cancelledLargeLayoutCannotPublishItsPartialGrouping() {
        val cache = CueDiscovery.ParsedCueCache(reusePlainFlac = true)
        val paths = List(8_192) { folder().resolve("$it.wav") }
        val previous = cache.layout(paths) { true }
        val expanded = paths + List(650) { folder().resolve("other/$it.wav") }
        var calls = 0
        assertThrows(InterruptedException::class.java) {
            cache.layout(expanded) { ++calls < 34 }
        }
        assertSame(previous, cache.layout(paths) { true })
        assertEquals(2, cache.layout(expanded) { true }.folders.size)
    }

    private fun folder(): Path = temp.root.toPath()

    private fun cue(name: String, audioName: String, charset: Charset = Charsets.UTF_8): Path =
        Files.writeString(folder().resolve(name), """
            FILE "$audioName" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
        """.trimIndent(), charset)
}
