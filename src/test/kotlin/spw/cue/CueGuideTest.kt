package spw.cue

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CueGuideTest {
    @get:Rule val folder = TemporaryFolder()

    private fun lyrics(audio: Path) = CueLyrics.load(MediaItem("", "", "", "", audio.toString()))

    private fun block(text: String, type: String) =
        Regex("(?ms)^```$type\\n(.*?)\\n```$").findAll(text).map { it.groupValues[1] }.toList()

    @Test fun chineseExamples() = checkExamples("README.md", "示例专辑", "示例双碟")
    @Test fun englishExamples() = checkExamples("README_EN.md", "Sample Album", "Sample Double Album")

    private fun checkExamples(readme: String, single: String, shared: String) {
        val doc = Files.readString(Path.of("docs", readme)).replace("\r\n", "\n")
        val sheets = block(doc, "cue")
        val lines = block(doc, "lrc").single()
        val dir = folder.newFolder(single).toPath()
        val audio = Files.createFile(dir.resolve("$single.wav"))
        Files.writeString(dir.resolve("$single.cue"), sheets[0])
        val expected = lines.replace("[00:01.00]", "[00:09.000]").replace("[00:05.00]", "[00:13.000]")
        val track = requireNotNull(CueDiscovery.find(audio)).sheet.tracks[1]
        for (file in listOf("$single.02.lrc", "02. ${track.title}.lrc", "${track.performer} - 02. ${track.title}.lrc")) {
            assertTrue(file, doc.contains("`$file`"))
            val path = Files.writeString(dir.resolve(file), lines)
            assertEquals(file, expected, lyrics(audio))
            Files.delete(path)
            assertNull(lyrics(audio))
        }

        val album = folder.newFolder(shared).toPath()
        Files.writeString(album.resolve("$shared.cue"), sheets[1])
        for (disc in 1..2) {
            val cd = Files.createDirectory(album.resolve("CD$disc"))
            val wav = Files.createFile(cd.resolve("Disc$disc.wav"))
            val first = disc * 2 - 1
            for (n in first..first + 1) {
                val file = "Disc$disc.0$n.lrc"
                assertTrue(doc.contains("`CD$disc/$file`"))
                Files.writeString(cd.resolve(file), "[00:01]Track $n")
            }
            assertEquals("[00:01.000]Track $first\n[00:08.000]\n[00:09.000]Track ${first + 1}", lyrics(wav))
        }
    }

    @Test fun sharedCueUsesOnlyLocalLyricsAndSeesEditsOnNextLoad() {
        val disc = folder.newFolder("CD2").toPath()
        val audio = Files.createFile(disc.resolve("Disc2.wav"))
        Files.writeString(disc.parent.resolve("Shared.cue"), """
            FILE "CD2/Disc2.wav" WAVE
              TRACK 03 AUDIO
                INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(disc.parent.resolve("Disc2.03.lrc"), "[00:01]Wrong folder")
        assertNull(lyrics(audio))
        val local = Files.writeString(disc.resolve("Disc2.03.LRC"), "[00:01]First")
        assertEquals("[00:01.000]First", lyrics(audio))
        Files.writeString(local, "[00:02]New")
        assertEquals("[00:02.000]New", lyrics(audio))
        Files.writeString(disc.resolve("Disc2.cue"), """
            FILE "Disc2.wav" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
        """.trimIndent())
        assertNull(lyrics(audio))
    }
}
