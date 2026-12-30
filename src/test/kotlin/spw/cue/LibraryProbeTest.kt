package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.hook.HookRegistrar
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryProbeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun wholeFileArtistReadsTheMatchingLibraryEntryBeforeTheReleaseFilename() {
        val audio = temp.root.toPath().resolve("文件名艺术家.-.[测试专辑].wav")
        val sheet = CueSheet("test", null, listOf(CueTrack(1, "First", "客席", audio, 0, null, null, null)))
        val matching = item(audio, "matching").copy(albumArtist = "曲库专辑艺术家")
        val other = item(audio.resolveSibling("other.wav"), "other").copy(artist = "其他艺术家")
        val host = Host(null, listOf(matching, other))
        WorkshopApi.instance = host

        assertNull(LibraryProbe.wholeFileArtistFallback(sheet, audio, "matching", null, "已有艺术家", null))
        assertEquals("播放专辑艺术家", LibraryProbe.wholeFileArtistFallback(sheet, audio, "matching", null, "", "播放专辑艺术家"))
        assertEquals(emptyList<String>(), host.queriedIds)
        assertEquals("曲库专辑艺术家", LibraryProbe.wholeFileArtistFallback(sheet, audio, "matching", null, "", null))
        assertEquals("文件名艺术家", LibraryProbe.wholeFileArtistFallback(sheet, audio, "other", null, "", null))
        assertEquals(listOf("matching", "other"), host.queriedIds)
    }

    @Test fun wholeFileArtistRecognizesTheReleaseNameWithoutTakingAGuestOrGuessingAnOrdinaryTitle() {
        val folder = temp.root.toPath()
        val audio = folder.resolve("成龙&辛晓琪.-.[醉拳Ⅱ 电影原声带](1994)[WAV].wav")
        val cue = Files.writeString(folder.resolve("soundtrack.cue"), """
            FILE "${audio.fileName}" WAVE
            TRACK 01 AUDIO
              PERFORMER "客席"
              INDEX 01 00:00:00
        """.trimIndent())
        val sheet = CueParser.read(cue)
        val plain = folder.resolve("Track - Remix.wav")
        val untagged = sheet.copy(tracks = sheet.tracks.map { it.copy(audio = plain) })

        assertEquals("成龙&辛晓琪", LibraryProbe.wholeFileArtistFallback(sheet, audio, null, null, null, null))
        assertEquals("客席", sheet.tracks.single().performer)
        assertNull(LibraryProbe.wholeFileArtistFallback(sheet, plain, null, null, null, null))
        assertNull(LibraryProbe.wholeFileArtistFallback(untagged, plain, null, "Track - Remix", null, null))
        assertEquals("专辑署名", LibraryProbe.wholeFileArtistFallback(untagged, plain, null, "专辑署名.-.【某某专辑】", null, null))
    }

    @Test fun previewsManualCueWithoutRequestingLibraryAccess() {
        val file = temp.newFile("preview.cue").apply {
            writeText("FILE preview.wav WAVE\nTRACK 01 AUDIO\nTITLE First\nINDEX 01 00:00:00")
        }.toPath()
        val host = Host(null).apply { afterRead = { error("Unexpected playback access") } }
        WorkshopApi.instance = host

        val preview = LibraryProbe.inspect(file, readLibrary = false)
        assertEquals("First", preview.sheet.tracks.single().title)
        assertEquals(emptyMap<Path, MediaItem>(), preview.matches)
        assertEquals(null, preview.current)
    }

    @Test fun keepsManualPreviewWhenLibraryPermissionIsRevokedDuringLookup() {
        val file = temp.newFile("preview.cue").apply {
            writeText("FILE preview.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        }.toPath()
        val failure = PluginPermissionDeniedException("spw.cue.support", PluginPermission.LIBRARY_READ)
        WorkshopApi.instance = Host(null).apply { afterRead = { throw CompletionException(failure) } }

        val preview = LibraryProbe.inspect(file)
        assertEquals(1, preview.sheet.tracks.size)
        assertEquals(emptyMap<Path, MediaItem>(), preview.matches)
    }

    @Test fun matchesByPathAcrossPagesWithoutRequiringTheAudioFile() {
        val fixture = temp.newFile("set.cue").apply {
            writeText("""
                FILE "audio.flac" WAVE
                TRACK 01 AUDIO
                INDEX 01 00:08:00
                FILE "disc 2/audio.flac" WAVE
                TRACK 02 AUDIO
                INDEX 01 00:00:00
            """.trimIndent())
        }
        val folder = fixture.toPath().parent
        val first = folder.resolve("audio.flac")
        val second = folder.resolve("disc 2/audio.flac")
        val media = item(first, "001")
        val fake = Host(media, (2..256).map { item(folder.resolve("unrelated/audio.flac"), "%03d".format(it)) } +
            item(second, "257") + media)
        WorkshopApi.instance = fake

        val result = LibraryProbe.inspect(fixture.toPath())
        assertEquals(listOf(null, "256"), fake.cursors)
        assertEquals(setOf(first, second), result.matches.keys)
        assertEquals("001", result.matches.getValue(first).id)
        assertEquals("257", result.matches.getValue(second).id)
    }

    @Test fun seeksToMillisecondsAndRejectsChangesOrOutOfRangeStarts() {
        val file = temp.root.toPath().resolve("audio.flac")
        val track = CueTrack(2, "Test", null, file, 601, null, null, null)
        val fake = Host(item(file, "original"))
        WorkshopApi.instance = fake

        LibraryProbe.seek(track, "original") { true }
        assertEquals(listOf(8_013L), fake.seeks)

        fake.current = item(file.resolveSibling("other.flac"), "other")
        assertThrows(IllegalStateException::class.java) { LibraryProbe.seek(track, "original") { true } }
        fake.current = item(file, "different-id")
        assertThrows(IllegalStateException::class.java) { LibraryProbe.seek(track, "original") { true } }
        fake.current = item(file, "original").copy(duration = 8_013)
        assertThrows(IllegalStateException::class.java) { LibraryProbe.seek(track, "original") { true } }
        fake.current = item(file, "original")
        assertThrows(IllegalStateException::class.java) { LibraryProbe.seek(track, "original") { false } }
        assertEquals(listOf(8_013L), fake.seeks)
    }

    @Test fun playsAnAlbumCueAgainstTheCurrentFileEvenWhenItsQueueIdDiffers() {
        val file = temp.root.toPath().resolve("醉拳 [整轨].wav")
        val track = CueTrack(2, "Test", null, file, 601, null, null, null)
        val fake = Host(item(file, "dragged-id").copy(path = file.toUri().toASCIIString()))
        WorkshopApi.instance = fake
        val requests = mutableListOf<Pair<Long, Boolean>>()
        val playAt = { start: Long, switch: Boolean -> requests.add(start to switch); Unit }

        LibraryProbe.playAlbumTrack(track, 24_000, { true }, playAt)
        fake.current = item(file.resolveSibling("other").resolve(file.fileName), "another-album")
        LibraryProbe.playAlbumTrack(track, 24_000, { true }, playAt)
        fake.current = null
        LibraryProbe.playAlbumTrack(track, 24_000, { true }, playAt)
        assertEquals(listOf(8_013L to false, 8_013L to true, 8_013L to true), requests)
        assertEquals(emptyList<Long>(), fake.seeks)
    }

    @Test fun rejectsUnsafeAlbumSeeksAndUsesPublicSeekWhenNativePlaybackIsUnavailable() {
        val file = temp.root.toPath().resolve("album.wav")
        val track = CueTrack(2, "Test", null, file, 601, null, null, null)
        val fake = Host(item(file.resolveSibling("other.wav"), "other"))
        WorkshopApi.instance = fake
        val unexpectedPlayback = { _: Long, _: Boolean -> error("Unexpected native playback") }
        assertThrows(IllegalStateException::class.java) {
            LibraryProbe.playAlbumTrack(track, 8_013, { true }, unexpectedPlayback)
        }
        assertThrows(IllegalStateException::class.java) {
            LibraryProbe.playAlbumTrack(track, 24_000, { false }, unexpectedPlayback)
        }
        assertThrows(IllegalStateException::class.java) {
            LibraryProbe.playAlbumTrack(track, 24_000, { true }, null)
        }
        fake.current = item(file, "dragged").copy(duration = 0)
        LibraryProbe.playAlbumTrack(track, 24_000, { true }, null)
        assertEquals(listOf(8_013L), fake.seeks)
    }

    @Test fun followsTheCurrentMediaAndClearsTheListWhenItHasNoCue() {
        val first = temp.newFile("album.cue").apply {
            writeText("FILE album.flac WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        }
        val folder = first.toPath().parent
        val fake = Host(item(folder.resolve("album.flac"), "album"))
        WorkshopApi.instance = fake
        val updates = LinkedBlockingQueue<Optional<FollowedCue>>()
        val follow = CueFollow { updates.add(Optional.ofNullable(it)) }
        try {
            follow.signal()
            val album = requireNotNull(updates.poll(4, TimeUnit.SECONDS)).orElseThrow()
            assertEquals(first.toPath(), album.file)
            assertEquals("album", album.result.matches.values.single().id)
            assertEquals(emptyList<String?>(), fake.cursors)

            fake.current = item(folder.resolve("single.flac"), "single")
            follow.signal()
            assertEquals(Optional.empty<FollowedCue>(), updates.poll(4, TimeUnit.SECONDS))
        } finally {
            SwingUtilities.invokeAndWait { follow.close() }
        }
    }

    @Test fun neverPublishesAResultAfterThePlayerHasAlreadySwitchedMedia() {
        val folder = temp.root.toPath()
        for (name in listOf("first", "second")) {
            temp.newFile("$name.cue").writeText("FILE $name.flac WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        }
        val first = item(folder.resolve("first.flac"), "first")
        val second = item(folder.resolve("second.flac"), "second")
        val fake = Host(first)
        fake.afterRead = { fake.current = second }
        WorkshopApi.instance = fake
        val updates = LinkedBlockingQueue<FollowedCue>()
        val follow = CueFollow { if (it != null) updates.add(it) }
        try {
            follow.signal()
            val album = requireNotNull(updates.poll(4, TimeUnit.SECONDS))
            assertEquals("second", album.result.current?.id)
        } finally {
            SwingUtilities.invokeAndWait { follow.close() }
        }
    }

    @Test fun resolvesAnAlbumCueByIdWhileAnotherTrackIsPlaying() {
        val cue = temp.newFile("专辑.cue").apply {
            writeText("""
                FILE "专辑.wav" WAVE
                TRACK 01 AUDIO
                INDEX 01 00:00:00
                TRACK 02 AUDIO
                INDEX 01 00:08:00
            """.trimIndent())
        }
        val folder = cue.toPath().parent
        val audio = folder.resolve("专辑.wav")
        val fake = Host(item(folder.resolve("other.wav"), "other"), listOf(item(audio, "album-id")))
        WorkshopApi.instance = fake

        val tracks = LibraryProbe.findAlbumCue("album-id").tracks
        assertEquals(listOf("album-id"), fake.queriedIds)
        assertEquals(listOf(0L, 8_000L), tracks.map { it.startMs })
        assertEquals(listOf(audio, audio), tracks.map { it.audio })
        assertEquals(emptyList<Long>(), fake.seeks)
    }

    @Test fun reportsMissingOrNonLocalAlbumItems() {
        val item = item(temp.root.toPath().resolve("irrelevant.wav"), "remote")
            .copy(path = "https://example.invalid/album.wav")
        WorkshopApi.instance = Host(null, listOf(item))
        val missing = assertThrows(IllegalStateException::class.java) { LibraryProbe.findAlbumCue("absent") }
        val remote = assertThrows(IllegalStateException::class.java) { LibraryProbe.findAlbumCue("remote") }
        assertEquals("公开曲库未找到对应整轨", missing.message)
        assertEquals("公开曲库未返回可用的本地文件路径", remote.message)
    }

    @Test fun resolvesSeparateDiscFoldersInHostOrderAndSkipsUnmatchedSources() {
        val root = temp.root.toPath()
        val disc1 = temp.newFolder("CD1").toPath()
        val disc2 = temp.newFolder("CD2").toPath()
        for (disc in listOf(disc1, disc2)) {
            disc.resolve("image.cue").toFile().writeText(
                "FILE image.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00"
            )
        }
        val first = item(disc1.resolve("image.wav"), "1").copy(duration = 31_000)
        val second = item(disc2.resolve("image.wav"), "2").copy(duration = 44_000)
        val bonus = item(root.resolve("bonus.wav"), "bonus")
        val fake = Host(first, listOf(first, second, bonus))
        WorkshopApi.instance = fake

        val cues = LibraryProbe.findAlbumCueSources(listOf("2", "absent", "1", "bonus")) { true }

        assertEquals(listOf("2", "1"), cues.map { it.trackId })
        assertEquals(listOf(disc2.resolve("image.wav"), disc1.resolve("image.wav")), cues.map { it.audio })
        assertEquals(listOf("00:44", "00:31"), cues.map { it.cue.trackDurationLabels.single() })
        assertEquals(listOf("2", "absent", "1", "bonus"), fake.queriedIds)
    }

    @Test fun albumRecognitionExplainsSharedCueAndRecoversOnlyItsHiddenOrRemovedTracks() {
        val root = temp.root.toPath()
        val first = Files.createFile(temp.newFolder("CD1").toPath().resolve("image.wav"))
        val second = Files.createFile(temp.newFolder("CD2").toPath().resolve("image.wav"))
        val bonus = Files.createFile(root.resolve("bonus.wav"))
        val cue = Files.writeString(root.resolve("set.cue"), """
            FILE "CD1/image.wav" WAVE
            TRACK 01 AUDIO
            INDEX 01 00:00:00
            TRACK 02 AUDIO
            INDEX 01 00:08:00
            FILE "CD2/image.wav" WAVE
            TRACK 03 AUDIO
            INDEX 01 00:00:00
            TRACK 04 AUDIO
            INDEX 01 00:08:00
        """.trimIndent())
        val media = listOf(item(first, "first"), item(second, "second").copy(duration = 8_000), item(bonus, "bonus"))
        WorkshopApi.instance = Host(media.first(), media)

        val inspected = LibraryProbe.inspectAlbum(media.map { it.id }) { true }
        val sources = checkNotNull(inspected.albumRecognition)
        val keys = inspected.sheet.tracks.map(SongVisibility::key)
        val store = SongVisibility(root.resolve("hidden.txt"))
        store.hide(setOf(keys[0], keys[2]))
        store.remove(setOf(keys[0], keys[1]))
        val unrelated = SongVisibility.key(inspected.sheet.tracks.first().copy(audio = root.resolve("elsewhere.wav")))
        store.remove(unrelated)

        val report = describeAlbumCueRecognition(sources, store.recovery.value, showCueSongs = true)
        assertEquals(listOf(cue, cue, null), sources.map { it.cue })
        assertTrue("CD1/image.wav" in report.text && "CD2/image.wav" in report.text)
        assertTrue("解析 2 轨 · 专辑页 0 轨 · 歌曲页可显示 0 轨" in report.text)
        assertTrue("仅从歌曲页隐藏 0 轨 · 已移除 2 轨" in report.text)
        assertTrue("仅从歌曲页隐藏 1 轨 · 已移除 0 轨" in report.text)
        assertTrue("1 轨起点超出整轨时长" in report.text)
        assertTrue("请检查 FILE 行" in report.text)
        assertTrue(root.toString() !in report.text)
        assertEquals(setOf(keys[2]), report.recoveryKeys)
        assertTrue("重新将对应的整轨音频导入曲库" in report.text)

        store.restoreHidden(report.recoveryKeys)
        assertEquals(setOf(keys[0], keys[1], unrelated), store.recovery.value.removedFromLibrary)
        store.restoreRemoved(setOf(keys[0], keys[1]))
        assertEquals(setOf(unrelated), store.recovery.value.removedFromLibrary)
        val restored = describeAlbumCueRecognition(sources, store.recovery.value, showCueSongs = true)
        assertEquals(2, Regex("解析 2 轨 · 专辑页 2 轨 · 歌曲页可显示 1 轨").findAll(restored.text).count())
        assertTrue("解析 2 轨 · 专辑页 2 轨 · 歌曲页可显示 1 轨" in restored.text)
        assertEquals(setOf(keys[0]), restored.recoveryKeys)
        val disabled = describeAlbumCueRecognition(sources, store.recovery.value, showCueSongs = false)
        assertTrue("设置中的「在歌曲页显示 CUE 分轨」已关闭" in disabled.text)
        assertTrue("解析 2 轨 · 专辑页 2 轨 · 歌曲页可显示 0 轨" in disabled.text)
    }

    @Test fun albumRecognitionKeepsTheReasonWhenNoCueWasMatched() {
        val audio = temp.newFile("single.wav").toPath()
        val media = item(audio, "single")
        WorkshopApi.instance = Host(media, listOf(media))

        val inspected = LibraryProbe.inspectAlbum(listOf(media.id)) { true }
        val sources = checkNotNull(inspected.albumRecognition)
        assertTrue(inspected.sheet.tracks.isEmpty())
        assertEquals(audio, sources.single().audio)
        assertTrue("没有找到外置或可用的内嵌 CUE" in
            describeAlbumCueRecognition(sources, SongVisibilityRecords(), showCueSongs = true).text)
    }

    @Test fun currentAlbumRecoveryIncludesBothDiscsAndKeepsManualOpenLocalToItsCue() {
        fun disc(folder: String, title: String, id: String): MediaItem {
            val root = temp.newFolder(folder).toPath()
            root.resolve("image.cue").toFile().writeText("""
                FILE image.wav WAVE
                TRACK 01 AUDIO
                TITLE "$title First"
                INDEX 01 00:00:00
                TRACK 02 AUDIO
                TITLE "$title Second"
                INDEX 01 00:10:00
            """.trimIndent())
            return item(root.resolve("image.wav"), id).copy(album = "Collection", albumArtist = "The Band")
        }

        val first = disc("CD1", "CD1", "001").copy(artist = "Guest 1")
        val second = disc("CD2", "CD2", "257").copy(artist = "Guest 2")
        val unrelated = disc("Different", "Unrelated", "258").copy(albumArtist = "Another Band")
        val filler = (2..256).map { item(temp.root.toPath().resolve("other.wav"), "%03d".format(it)) }
        val fake = Host(first, filler + listOf(first, second, unrelated))
        WorkshopApi.instance = fake
        val audio = Path.of(first.path)
        val found = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })

        assertEquals(null, found.file)
        assertEquals(listOf(null, "256"), fake.cursors)
        val (sheet, matches, current) = found.result
        assertEquals(listOf("CD1 First", "CD1 Second", "CD2 First", "CD2 Second"), sheet.tracks.map { it.title })
        assertEquals(setOf(first, second), matches.values.toSet())
        assertEquals(first, current)
        assertEquals(listOf(true, true, false, false), sheet.tracks.map { LibraryProbe.canSeek(it, current) })

        val keys = sheet.tracks.map(SongVisibility::key)
        val store = SongVisibility(temp.root.toPath().resolve("visibility.txt"))
        store.hide(setOf(keys[0], keys[2]))
        store.remove(setOf(keys[1], keys[3]))
        val hidden = filterManagedCueTracks(sheet.tracks, keys, "", CueTrackStatusFilter.Hidden, store.recovery.value)
        val managed = filterManagedCueTracks(sheet.tracks, keys, "", CueTrackStatusFilter.All, store.recovery.value)
        assertEquals(listOf(0, 2), hidden.map { it.index })
        assertEquals(listOf(0, 2), managed.map { it.index })
        store.restoreHidden(setOf(keys[2], keys[3]))
        assertEquals(SongVisibilityRecords(setOf(keys[0]), setOf(keys[1], keys[3])), store.recovery.value)
        store.restoreRemoved(setOf(keys[3]))
        assertEquals(SongVisibilityRecords(setOf(keys[0]), setOf(keys[1])), store.recovery.value)

        val manuallyOpened = LibraryProbe.inspect(audio.resolveSibling("image.cue"))
        assertEquals(listOf("CD1 First", "CD1 Second"), manuallyOpened.sheet.tracks.map { it.title })
    }

    @Test fun mapsMultiFileCueTracksToTheirOwnSourceAndPlaybackOffset() {
        val cue = temp.newFile("set.cue")
        cue.writeText("""
            FILE disc1.wav WAVE
            TRACK 01 AUDIO
            INDEX 01 00:00:00
            FILE disc2.wav WAVE
            TRACK 02 AUDIO
            INDEX 01 00:03:00
        """.trimIndent())
        val root = cue.toPath().parent
        val first = item(root.resolve("disc1.wav"), "1")
        val second = item(root.resolve("disc2.wav"), "2")
        WorkshopApi.instance = Host(first, listOf(first, second))

        val cues = LibraryProbe.findAlbumCueSources(listOf("1", "2")) { true }

        assertEquals(listOf(1, 2), cues.map { it.cue.tracks.single().number })
        assertEquals(listOf(0L, 3_000L), cues.map { it.cue.tracks.single().startMs })
        val (_, _, album) = cues.last()
        val requests = mutableListOf<Pair<Long, Boolean>>()
        LibraryProbe.playAlbumTrack(album.tracks.single(), album.durationMs, { true }) { position, switch ->
            requests.add(position to switch)
        }
        assertEquals(listOf(3_000L to true), requests)
    }

    @Test fun currentAlbumRecoveryUsesEachDiscsPreferredCueAndSkipsConflicts() {
        val root = temp.newFolder("Album").toPath()
        val cd1 = Files.createDirectory(root.resolve("CD1"))
        val cd2 = Files.createDirectory(root.resolve("CD2"))
        val shared = root.resolve("shared.cue")
        shared.toFile().writeText("""
            FILE "CD1/first.wav" WAVE
            TRACK 01 AUDIO
              TITLE Shared first
              INDEX 01 00:00:00
            FILE "CD2/second.wav" WAVE
            TRACK 02 AUDIO
              TITLE Shared second
              INDEX 01 00:00:00
        """.trimIndent())
        val first = item(cd1.resolve("first.wav"), "1").copy(album = "Album", albumArtist = "Album Artist")
        val second = item(cd2.resolve("second.wav"), "2").copy(album = "Album", albumArtist = "Album Artist")
        WorkshopApi.instance = Host(first, listOf(first, second))
        val audio = Path.of(first.path)

        val allShared = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })
        assertEquals(shared, allShared.file)
        assertEquals(listOf("Shared first", "Shared second"), allShared.result.sheet.tracks.map { it.title })

        val local = cd2.resolve("local.cue").toFile()
        local.writeText("""
            FILE "second.wav" WAVE
            TRACK 01 AUDIO
              TITLE Local second
              INDEX 01 00:00:00
        """.trimIndent())
        val mixed = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })
        assertEquals(null, mixed.file)
        assertEquals(listOf("Shared first", "Local second"), mixed.result.sheet.tracks.map { it.title })
        assertEquals(setOf(first, second), mixed.result.matches.values.toSet())

        local.copyTo(cd2.resolve("alternate.cue").toFile())
        val conflict = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })
        assertEquals(listOf("Shared first"), conflict.result.sheet.tracks.map { it.title })
        assertEquals(listOf(first), conflict.result.matches.values.toList())
    }

    @Test fun currentCueWithoutAlbumTagsUsesTheMatchingLocalCueForReferencedDiscs() {
        val root = temp.newFolder("Album").toPath()
        val cd1 = Files.createDirectory(root.resolve("CD1"))
        val cd2 = Files.createDirectory(root.resolve("CD2"))
        val shared = Files.writeString(root.resolve("shared.cue"), """
            TITLE Collection
            FILE "CD1/first.wav" WAVE
            TRACK 01 AUDIO
              TITLE Shared first
              INDEX 01 00:00:00
            FILE "CD2/second.wav" WAVE
            TRACK 02 AUDIO
              TITLE Shared second
              INDEX 01 00:00:00
        """.trimIndent())
        val local = Files.writeString(cd2.resolve("local.cue"), """
            FILE "second.wav" WAVE
            TRACK 01 AUDIO
              TITLE Local second
              INDEX 01 00:00:00
        """.trimIndent())
        val first = item(cd1.resolve("first.wav"), "1")
        val second = item(cd2.resolve("second.wav"), "2")
        val audio = Path.of(first.path)
        WorkshopApi.instance = Host(first, listOf(first, second))

        val found = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })
        assertNull(found.file)
        assertEquals("Collection", found.result.sheet.title)
        assertEquals(listOf("Shared first", "Local second"), found.result.sheet.tracks.map { it.title })
        assertEquals(setOf(first, second), found.result.matches.values.toSet())
        assertEquals(listOf("Shared first", "Shared second"), LibraryProbe.inspect(shared).sheet.tracks.map { it.title })

        Files.copy(local, cd2.resolve("alternate.cue"))
        val conflict = requireNotNull(LibraryProbe.inspectPlayingAlbum(first, audio) { true })
        assertEquals(listOf("Shared first"), conflict.result.sheet.tracks.map { it.title })
        assertEquals(listOf(first), conflict.result.matches.values.toList())
    }

    private fun recoveryFixture(): ProbeResult {
        val discs = (1..2).map { disc ->
            val root = temp.newFolder("CD$disc").toPath()
            val audio = Files.createFile(root.resolve("image.wav"))
            Files.writeString(root.resolve("image.cue"), buildString {
                appendLine("FILE image.wav WAVE")
                for (i in 1..13) {
                    appendLine("  TRACK ${i.toString().padStart(2, '0')} AUDIO")
                    appendLine("    INDEX 01 00:${(i - 1).toString().padStart(2, '0')}:00")
                }
            })
            item(audio, "cd$disc")
        }
        WorkshopApi.instance = Host(null, discs)
        return LibraryProbe.inspectAlbum(discs.map { it.id }) { true }
    }

    @Test fun legacyZeroAlbumRestoresBothDiscsWithoutReimportAndKeepsChannelIsolation() {
        val inspection = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val groups = ids.map { listOf(it) }
        val sources = checkNotNull(inspection.albumRecognition)
        val cues = sources.associate {
            inspection.matches.getValue(it.audio).id to AlbumCue(it.tracks, it.durationMs)
        }
        fun count() = albumHeaderCount(groups, cues.mapValues { CueRemoval.visibleAlbum(it.value).tracks.size })
        val keys = inspection.sheet.tracks.mapTo(linkedSetOf(), SongVisibility::key)
        assertEquals(26, keys.size)
        val unrelated = (1..113).mapTo(hashSetOf()) { it.toString().padStart(64, '0') }
        val file = temp.root.toPath().resolve("hidden.txt")
        val legacy = SongVisibility(file)
        legacy.remove(unrelated + keys)
        legacy.hide(keys.first())
        val steam = SongVisibility(file, Channel.Steam)
        val ms = SongVisibility(file, Channel.MS)
        CueRemoval.bind(steam)
        try {
            SwingUtilities.invokeAndWait {}
            assertEquals(139, steam.playbackExclusions().size)
            assertEquals(AlbumHeaderCount(2, 0), count())
            val plan = checkNotNull(inspection.albumRecovery(ids, steam.playbackExclusions()))
            assertEquals(keys, plan.keys)
            assertEquals(26, plan.rows.values.toSet().size)
            assertEquals(plan, LibraryProbe.inspectAlbum(ids) { true }.albumRecovery(ids, steam.playbackExclusions()))
            steam.recoverAlbum(plan)
            SwingUtilities.invokeAndWait {}
            assertEquals(AlbumHeaderCount(2, 26), count())
            assertEquals(unrelated, steam.playbackExclusions())
            assertEquals(setOf(keys.first()), steam.recovery.value.hiddenInSongs)
            assertEquals(25, keys.count { it !in steam.hidden.value })
            assertEquals(139, ms.playbackExclusions().size)
            assertEquals(unrelated, SongVisibility(file, Channel.Steam).playbackExclusions())
            assertNull(inspection.albumRecovery(ids, steam.playbackExclusions()))
            ms.recoverAlbum(plan)
            ms.remove(keys.last())
            assertEquals(unrelated, steam.playbackExclusions())
            assertEquals(unrelated + keys.last(), SongVisibility(file, Channel.MS).playbackExclusions())
            assertEquals(139, SongVisibility(file).playbackExclusions().size)
        } finally {
            CueRemoval.bind(null)
            SwingUtilities.invokeAndWait {}
        }
    }

    @Test fun recoveryRejectsChangedRecordsAndSkipsUnreadablePartialOrUnrelatedSources() {
        val inspection = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val tracks = inspection.sheet.tracks
        val keys = tracks.mapTo(linkedSetOf(), SongVisibility::key)
        val file = temp.root.toPath().resolve("hidden.txt")
        val store = SongVisibility(file, Channel.Steam)
        store.remove(keys)
        val plan = checkNotNull(inspection.albumRecovery(ids, keys))
        val first = checkNotNull(inspection.albumRecovery(ids.take(1), keys))
        assertEquals(13, first.keys.size)
        assertNull(inspection.copy(albumRecognition = null).albumRecovery(ids, keys))
        assertNull(inspection.albumRecovery(listOf("unrelated"), keys))
        assertNull(inspection.albumRecovery(ids, emptySet()))
        store.restoreRemoved(setOf(keys.last()))
        assertThrows(IllegalStateException::class.java) { store.recoverAlbum(plan) }
        assertEquals(keys - keys.last(), store.playbackExclusions())
        assertEquals(first.keys, inspection.albumRecovery(ids, store.playbackExclusions())?.keys)
        Files.delete(tracks.last().audio)
        val changed = LibraryProbe.inspectAlbum(ids) { true }
        assertEquals(first.keys, changed.albumRecovery(ids, keys)?.keys)
        assertTrue(changed.albumRecovery(ids, keys) != plan)
        store.recoverAlbum(first)
        assertEquals(keys - keys.last() - first.keys, store.playbackExclusions())
    }

    @Test fun emptyChannelFileDoesNotResurrectLegacyRecordsAfterRestart() {
        val inspection = recoveryFixture()
        val file = temp.root.toPath().resolve("hidden.txt")
        val keys = inspection.sheet.tracks.mapTo(hashSetOf(), SongVisibility::key)
        SongVisibility(file).remove(keys)
        val ms = SongVisibility(file, Channel.MS)
        ms.recoverAlbum(checkNotNull(inspection.albumRecovery(listOf("cd1", "cd2"), keys)))
        assertTrue(SongVisibility(file, Channel.MS).playbackExclusions().isEmpty())
        assertEquals(keys, SongVisibility(file, Channel.Steam).playbackExclusions())
    }

    @Test fun openingLegacyEmptyAlbumRepairsBothDiscsWithoutManagerAndOnlyOnce() {
        val result = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val sources = LibraryProbe.findAlbumCueSources(ids) { true }
        val keys = result.sheet.tracks.mapTo(hashSetOf(), SongVisibility::key)
        val file = temp.root.toPath().resolve("hidden.txt")
        val unrelated = "f".repeat(64)
        val legacy = SongVisibility(file)
        legacy.remove(keys + unrelated)
        legacy.hide(keys.first())
        val store = SongVisibility(file, Channel.Steam)
        fun count() = albumHeaderCount(ids.map { listOf(it) },
            sources.associate { it.trackId to CueRemoval.visibleAlbum(it.cue).tracks.size })
        CueRemoval.bind(store)
        try {
            assertEquals(AlbumHeaderCount(2, 0), count())
            val plan = checkNotNull(store.legacyAlbumRecovery(ids, sources) { true })
            store.recoverAlbum(plan, automatic = true)
            SwingUtilities.invokeAndWait {}
            assertEquals(AlbumHeaderCount(2, 26), count())
            assertEquals(setOf(unrelated), store.playbackExclusions())
            assertEquals(1, store.recovery.value.hiddenInSongs.size)
            val reopened = SongVisibility(file, Channel.Steam)
            assertNull(reopened.legacyAlbumRecovery(ids, sources) { true })
            assertEquals(setOf(unrelated), reopened.playbackExclusions())
            assertEquals(keys + unrelated, SongVisibility(file, Channel.MS).playbackExclusions())
            assertEquals(keys + unrelated, SongVisibility(file).playbackExclusions())
            reopened.remove(keys)
            val next = SongVisibility(file, Channel.Steam)
            assertNull(next.legacyAlbumRecovery(ids, sources) { true })
            assertEquals(keys + unrelated, next.playbackExclusions())
            assertThrows(IllegalStateException::class.java) { next.recoverAlbum(plan, automatic = true) }
        } finally {
            CueRemoval.bind(null)
            SwingUtilities.invokeAndWait {}
        }
    }

    @Test fun priorManualRecoveryDoesNotStrandUnchangedLegacyAlbumsInChannelCopy() {
        val result = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val sources = LibraryProbe.findAlbumCueSources(ids) { true }
        val file = temp.root.toPath().resolve("hidden.txt")
        val keys = result.sheet.tracks.mapTo(hashSetOf(), SongVisibility::key)
        val old = "a".repeat(64)
        val local = "b".repeat(64)
        SongVisibility(file).remove(keys + old)
        Files.write(file.resolveSibling("removed-cue-tracks-ms.txt"), keys + local)
        val store = SongVisibility(file, Channel.MS)
        assertTrue(!store.canRecoverLegacy(setOf(local)))
        store.remove("c".repeat(64))
        val copy = SongVisibility(file, Channel.MS)
        val plan = checkNotNull(copy.legacyAlbumRecovery(ids, sources) { true })
        copy.recoverAlbum(plan, automatic = true)
        assertEquals(setOf(local, "c".repeat(64)), copy.playbackExclusions())
        assertEquals(keys + old, SongVisibility(file).playbackExclusions())
    }

    @Test fun incompleteOrChangedAlbumNeverClearsRecordsOnOpen() {
        val result = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val sources = LibraryProbe.findAlbumCueSources(ids) { true }
        val file = temp.root.toPath().resolve("hidden.txt")
        val keys = result.sheet.tracks.mapTo(hashSetOf(), SongVisibility::key)
        val old = SongVisibility(file)
        old.remove(keys - keys.first())
        val store = SongVisibility(file, Channel.MS)
        assertNull(store.legacyAlbumRecovery(ids, sources) { true })
        old.remove(keys)
        store.refresh()
        assertNull(store.legacyAlbumRecovery(ids, sources) { false })
        assertNull(store.legacyAlbumRecovery(ids + "ordinary", sources) { true })
        assertNull(store.legacyAlbumRecovery(ids, sources.take(1)) { true })
        assertNull(store.legacyAlbumRecovery(ids, sources.map { it.copy(cue = it.cue.copy(durationMs = 0)) }) { true })
        val plan = checkNotNull(store.legacyAlbumRecovery(ids, sources) { true })
        store.reserveRemoval(keys).use {
            assertNull(store.legacyAlbumRecovery(ids, sources) { true })
            assertThrows(IllegalStateException::class.java) { store.recoverAlbum(plan, automatic = true) }
        }
        val sheet = checkNotNull(result.albumRecognition?.first()?.cue)
        Files.writeString(sheet, Files.readString(sheet).replace("00:12:00", "00:13:00"))
        assertNull(store.legacyAlbumRecovery(ids, sources) { true })
        Files.delete(sources.first().audio)
        assertNull(store.legacyAlbumRecovery(ids, sources) { true })
        assertEquals(keys, store.playbackExclusions())
    }

    @Test fun freshRemovalOrConcurrentReconfirmationBlocksAutomaticRecovery() {
        val result = recoveryFixture()
        val ids = listOf("cd1", "cd2")
        val sources = LibraryProbe.findAlbumCueSources(ids) { true }
        val file = temp.root.toPath().resolve("hidden.txt")
        val keys = result.sheet.tracks.mapTo(hashSetOf(), SongVisibility::key)
        val ms = SongVisibility(file, Channel.MS)
        ms.remove(keys)
        assertNull(ms.legacyAlbumRecovery(ids, sources) { true })
        SongVisibility(file).remove(keys)
        val steam = SongVisibility(file, Channel.Steam)
        val plan = checkNotNull(steam.legacyAlbumRecovery(ids, sources) { true })
        SongVisibility(file, Channel.Steam).remove(keys.first())
        assertThrows(IllegalStateException::class.java) { steam.recoverAlbum(plan, automatic = true) }
        assertNull(steam.legacyAlbumRecovery(ids, sources) { true })
        assertEquals(keys, steam.playbackExclusions())
        assertNull(SongVisibility(file, Channel.MS).legacyAlbumRecovery(ids, sources) { true })
        steam.recoverAlbum(plan)
        assertTrue(steam.playbackExclusions().isEmpty())
    }

    @Test fun ordinaryAlbumHidesBothActionsForOneOrSeveralSongs() {
        val files = (1..3).map { item(temp.newFile("song$it.flac").toPath(), "id$it") }
        val host = Host(null, files)
        WorkshopApi.instance = host
        val ids = files.map { it.id }
        for (list in listOf(ids, ids.take(1))) {
            val result = LibraryProbe.findAlbumPage(list) { true }
            assertTrue(!result.showActions && !result.recoverable && result.matches.isEmpty())
        }
        assertEquals(ids + ids.take(1), host.queriedIds)
    }

    @Test fun mixedAlbumShowsActionsWithoutAffectingNeighbouringSongs() {
        val audio = temp.newFile("disc.wav").toPath()
        val single = temp.newFile("song.wav").toPath()
        Files.writeString(audio.resolveSibling("disc.cue"), "FILE disc.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        WorkshopApi.instance = Host(null, listOf(item(audio, "disc"), item(single, "song")))
        val mixed = LibraryProbe.findAlbumPage(listOf("song", "disc")) { true }
        assertTrue(mixed.showActions)
        assertEquals(setOf("disc"), mixed.matches.keys)
        assertTrue(!LibraryProbe.findAlbumPage(listOf("song")) { true }.showActions)
        assertTrue(LibraryProbe.findAlbumPage(listOf("disc")) { true }.showActions)
    }

    @Test fun invalidCueKeepsDiagnosisAndChangesAreObservedOnRefresh() {
        val audio = temp.newFile("disc.wav").toPath()
        val cue = audio.resolveSibling("disc.cue")
        WorkshopApi.instance = Host(null, listOf(item(audio, "disc")))
        fun read() = LibraryProbe.findAlbumPage(listOf("disc")) { true }
        Files.writeString(cue, "invalid sheet")
        assertTrue(read().let { it.showActions && it.needsDiagnosis && !it.recoverable })
        Files.writeString(cue, "FILE other.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertTrue(read().needsDiagnosis)
        Files.writeString(cue, "FILE disc.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        assertTrue(read().let { it.showActions && !it.needsDiagnosis && it.matches.size == 1 })
        Files.delete(cue)
        assertTrue(!read().showActions)
    }

    @Test fun conflictingSidecarsShowDiagnosisButDoNotCreateTracks() {
        val audio = temp.newFile("disc.wav").toPath()
        for (name in listOf("a.cue","b.cue")) {
            Files.writeString(audio.resolveSibling(name), "FILE disc.wav WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        }
        WorkshopApi.instance = Host(null, listOf(item(audio, "disc")))
        val page = LibraryProbe.findAlbumPage(listOf("disc")) { true }
        assertTrue(page.showActions && page.needsDiagnosis && page.matches.isEmpty())
    }

    @Test fun parentSheetWorksWithNumberedDiscsAndOrdinaryBonus() {
        val root = temp.root.toPath()
        val cd = Files.createFile(temp.newFolder("CD1").toPath().resolve("image.wav"))
        val bonus = temp.newFile("song.wav").toPath()
        Files.writeString(root.resolve("set.cue"), "FILE \"CD1/image.wav\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:00:00")
        WorkshopApi.instance = Host(null, listOf(item(cd, "disc"), item(bonus, "bonus")))
        val page = LibraryProbe.findAlbumPage(listOf("disc", "bonus")) { true }
        assertTrue(page.showActions)
        assertEquals(listOf("disc"), page.sources.map { it.trackId })
        assertTrue(!LibraryProbe.findAlbumPage(listOf("bonus")) { true }.showActions)
    }

    @Test fun missingOrNonLocalAudioIsNotEvidenceOfACue() {
        val file = temp.root.toPath().resolve("absent/song.wav")
        val remote = item(file, "remote").copy(path = "https://example.invalid/song.wav")
        WorkshopApi.instance = Host(null, listOf(remote, item(file, "gone")))
        assertTrue(!LibraryProbe.findAlbumPage(listOf("remote", "gone", "absent")) { true }.showActions)
        assertThrows(InterruptedException::class.java) { LibraryProbe.findAlbumPage(listOf("gone")) { false } }
    }

    private fun item(path: Path, id: String) =
        MediaItem("Test", "", "", "", path.toString(), id = id, duration = 24_000)

    private class Host(@Volatile var current: MediaItem?, private val songs: List<MediaItem> = emptyList()) : WorkshopApi {
        var afterRead: (() -> Unit)? = null
        val seeks = mutableListOf<Long>()
        val cursors = mutableListOf<String?>()
        val queriedIds = mutableListOf<String>()
        override val ui: WorkshopApi.Ui get() = error("Unexpected UI access")
        override val manager: WorkshopApi.Manager get() = error("Unexpected manager access")
        @OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
        override val hookRegistrar: HookRegistrar get() = error("Unexpected hook access")

        override val playback = object : WorkshopApi.Playback {
            override fun isPlaying() = current != null
            override fun getCurrentMediaItem() = current.also { afterRead?.invoke() }
            override fun seekTo(position: Long) { seeks.add(position) }
            override fun changeExclusive(exclusive: Boolean) = error("Unexpected audio change")
            override fun pause() = error("Unexpected pause")
            override fun play() = error("Unexpected play")
            override fun previous() = error("Unexpected previous")
            override fun next() = error("Unexpected next")
        }

        override val library = object : WorkshopApi.Library {
            override fun getTracks(afterId: String?, limit: Int): CompletableFuture<List<MediaItem>> {
                cursors.add(afterId)
                return CompletableFuture.completedFuture(songs.filter { afterId == null || it.id > afterId }.sortedBy { it.id }.take(limit))
            }

            override fun getAllTracks() = error("Unexpected full library query")
            override fun getCoverById(id: String) = error("Unexpected artwork query")
            override fun getTrackById(id: String): CompletableFuture<MediaItem?> {
                queriedIds.add(id)
                return CompletableFuture.completedFuture(songs.singleOrNull { it.id == id })
            }
        }
    }
}
