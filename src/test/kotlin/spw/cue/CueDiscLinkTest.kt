package spw.cue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

class CueDiscLinkTest {
    @Test
    fun confirmedSegmentsPublishStableFramesAndReplacementOwnsCleanup() {
        val audio = Path.of("专辑", "第1碟.wav")
        val rawPath = audio.toString()
        val tracks = listOf(
            CueTrack(1, "First", "孙燕姿", audio, 0, 750, null, null),
            CueTrack(2, "Second", "梁靜茹", audio, 750, 1500, null, null),
            CueTrack(3, "Third", null, audio, 1500, null, null, null)
        )
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawPath.toByteArray()))
        fun value() = System.getProperty(CueDiscLink.KEY)
        fun artists() = System.getProperty(CueDiscLink.ARTISTS)
        fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        CueDiscLink().use { first ->
            fun at(position: Long) {
                val track = cueTrackAt(tracks, position, 30000)
                first.publish(rawPath, track?.startFrame, track?.declaredPerformer, "音乐人")
            }
            at(0)
            val initial = value()
            assertEquals("$digest:0", initial.substringBeforeLast(':'))
            assertEquals("$initial:${encode("孙燕姿")}:${encode("音乐人")}", artists())
            assertFalse(initial.contains(rawPath))
            at(3000)
            assertEquals(initial, value()) // Seek inside the same track.
            at(10000)
            assertEquals("$digest:750", value().substringBeforeLast(':')) // Natural boundary.
            assertEquals("${value()}:${encode("梁靜茹")}:${encode("音乐人")}", artists())
            at(20000)
            assertEquals("$digest:1500", value().substringBeforeLast(':')) // Direct selection.
            at(10000)
            assertEquals("$digest:750", value().substringBeforeLast(':')) // Previous.
            at(20000)
            val third = value()
            assertEquals("$digest:1500", third.substringBeforeLast(':')) // Next.
            assertEquals("$third::${encode("音乐人")}", artists())
            CueDiscLink().use { replacement ->
                replacement.publish(Path.of("专辑", "第2碟.wav").toString(), 0)
                val nextDisc = value()
                assertNotEquals(third, nextDisc)
                first.close()
                assertEquals(nextDisc, value()) // Old plugin instance cannot clear the new one.
                assertEquals("$nextDisc::", artists())
            }
            assertNull(value())
            assertNull(artists())
            first.publish(rawPath, 0)
            assertNull(value())
        }
    }
}
