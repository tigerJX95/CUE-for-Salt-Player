package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CueLyricsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun wavAndExternalCueUseOneTimelineWithTrackOffsetsAndEndMarkers() {
        val audio = folder.newFile("Live.wav").toPath()
        Files.writeString(audio.resolveSibling("Live.cue"), """
            FILE "Live.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
            TRACK 02 AUDIO
              INDEX 01 00:10:00
            TRACK 03 AUDIO
              INDEX 01 00:20:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Live.01.lrc"), """
            [offset:+100]
            [00:00.600][00:01.100]First
            [00:00.600]Translation
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Live.02.lrc"), """
            [00:03.2]Second<00:03.600> line[00:04]
            [00:10]Outside this segment
        """.trimIndent())

        assertEquals("""
            [00:00.500]First
            [00:00.500]Translation
            [00:01.000]First
            [00:10.000]
            [00:13.200]Second<00:13.600> line[00:14.000]
            [00:20.000]
        """.trimIndent(), CueLyrics.load(media(audio)))
    }

    @Test fun flacWithSharedExternalCueKeepsTheTwoDiscsSeparate() {
        val cd1 = folder.newFolder("CD1").toPath()
        val cd2 = folder.newFolder("CD2").toPath()
        val first = Files.createFile(cd1.resolve("Album.flac"))
        val second = Files.createFile(cd2.resolve("Album.flac"))
        Files.writeString(folder.root.toPath().resolve("Album.cue"), """
            FILE "CD1/Album.flac" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
            FILE "CD2/Album.flac" WAVE
            TRACK 02 AUDIO
              INDEX 01 00:02:00
        """.trimIndent())
        Files.write(first.resolveSibling("Album.01.lrc"), "[00:00.2]首碟".toByteArray(charset("GBK")))
        Files.writeString(second.resolveSibling("Album.01.lrc"), "[00:00.2]Other disc's track number")
        Files.writeString(second.resolveSibling("Album.02.LRC"), "[00:00.5]Second disc")
        assertEquals("[00:00.200]首碟", CueLyrics.load(media(first)))
        assertEquals("[00:02.500]Second disc", CueLyrics.load(media(second)))
    }

    @Test fun wavMatchesArtistTrackNumberAndTitleFromExistingLyricNames() {
        val audio = folder.newFile("许茹芸 - 如果云知道.wav").toPath()
        Files.writeString(audio.resolveSibling("许茹芸 - 如果云知道.cue"), """
            PERFORMER "许茹芸"
            FILE "许茹芸 - 如果云知道.wav" WAVE
            TRACK 01 AUDIO
              TITLE "突然想爱你"
              INDEX 01 00:00:00
            TRACK 02 AUDIO
              TITLE "如果云知道"
              INDEX 01 04:38:00
            TRACK 03 AUDIO
              TITLE "执着"
              INDEX 01 10:10:00
            TRACK 04 AUDIO
              TITLE "Always"
              INDEX 01 13:33:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("许茹芸 - 01. 突然想爱你.lrc"), "[00:01]First")
        Files.writeString(audio.resolveSibling("许茹芸 - 02. 如果云知道.lrc"), "[00:03]Second")
        Files.writeString(audio.resolveSibling("许茹芸 - 03. 如果云知道.lrc"), "[00:02]Wrong title")
        Files.writeString(audio.resolveSibling("许茹芸 - 04. 执着.lrc"), "[00:02]Wrong number")
        Files.writeString(audio.resolveSibling("04． ALWAYS.LRC"), "[00:02]Fourth")

        assertEquals("""
            [00:01.000]First
            [04:38.000]
            [04:41.000]Second
            [10:10.000]
            [13:35.000]Fourth
        """.trimIndent(), CueLyrics.load(media(audio)))
    }

    @Test fun exactAudioFileNameTakesPriorityAndArtistResolvesNamedDuplicates() {
        val audio = folder.newFile("Album.wav").toPath()
        Files.writeString(audio.resolveSibling("Album.cue"), """
            FILE "Album.wav" WAVE
            TRACK 01 AUDIO
              TITLE "Song"
              PERFORMER "Singer"
              INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Other - 01. Song.lrc"), "[00:01]Other singer")
        Files.writeString(audio.resolveSibling("Another - 01. Song.lrc"), "[00:01]Another singer")
        assertNull(CueLyrics.load(media(audio)))
        Files.writeString(audio.resolveSibling("Singer - 01. Song.lrc"), "[00:01]Matching singer")
        assertEquals("[00:01.000]Matching singer", CueLyrics.load(media(audio)))
        Files.writeString(audio.resolveSibling("Album.01.lrc"), "[00:01]Exact audio")
        assertEquals("[00:01.000]Exact audio", CueLyrics.load(media(audio)))
    }

    @Test fun wholeFileLyricsAndUntimedTrackFilesLeaveTheHostInControl() {
        val audio = folder.newFile("01.wav").toPath()
        Files.writeString(audio.resolveSibling("01.cue"), """
            FILE "01.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("01.lrc"), "[00:00]Whole audio")
        assertNull(CueLyrics.load(media(audio)))
        Files.writeString(audio.resolveSibling("01.01.lrc"), "No timestamps")
        assertNull(CueLyrics.load(media(audio)))
    }

    @Test fun longTimelineKeepsThreeDigitMinutesMultipleTagsAndTranslationOrder() {
        val audio = folder.newFile("Example.wav").toPath()
        Files.writeString(audio.resolveSibling("Example.cue"), """
            FILE "Example.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Example.01.lrc"), """
            [100:03.010][100:01.001]Example
            [100:01.001]Translation
            [100:02.100]Word<100:02.120> [100:02.234]text
            [00:00.000]Start
            [OfFsEt:-1]
        """.trimIndent())
        assertEquals("""
            [00:00.001]Start
            [100:01.002]Example
            [100:01.002]Translation
            [100:02.101]Word<100:02.121> [100:02.235]text
            [100:03.011]Example
        """.trimIndent(), CueLyrics.load(media(audio)))
    }

    @Test fun plainLinesPreserveLiteralBracketsAndDoNotReusePreviousTimestamps() {
        val audio = folder.newFile("Example.wav").toPath()
        Files.writeString(audio.resolveSibling("Example.cue"), """
            FILE "Example.wav" WAVE
            TRACK 01 AUDIO
              INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Example.01.lrc"), """
            [00:01][00:02]One
            [00:60]Invalid
            [00:03]Two [chorus] <text>
            [00:04]Three
        """.trimIndent())
        assertEquals("""
            [00:01.000]One
            [00:02.000]One
            [00:03.000]Two [chorus] <text>
            [00:04.000]Three
        """.trimIndent(), CueLyrics.load(media(audio)))
    }

    private fun media(audio: Path) = MediaItem("", "", "", "", audio.toString())
}
