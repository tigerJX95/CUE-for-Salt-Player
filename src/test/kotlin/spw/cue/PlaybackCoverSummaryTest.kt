package spw.cue

import org.junit.Assert.*
import org.junit.Test

class PlaybackCoverSummaryTest {
    private val image = Any()
    private val id = "private-audio-path"

    @Test fun matchingFallbackIsReportedWithoutIdentifiers() {
        val text = playbackCoverSummary(id, true, id, image, image, image, false, false)
        assertEquals("音源=匹配 · 宿主持有=CUE 补图（未请求关闭） · 封面通知=与持有图一致", text)
        assertFalse(text.contains(id))
    }

    @Test fun pendingReleaseIsDistinctFromOpenAndFullyClosed() {
        fun state(closed: Boolean?, requested: Boolean?) =
            playbackCoverSummary(id, true, id, image, image, image, closed, requested)
        assertTrue(state(false, true).contains("已请求关闭"))
        assertTrue(state(true, true).contains("已关闭"))
        assertTrue(state(false, null).contains("关闭请求未知"))
        assertTrue(state(false, false).contains("未请求关闭"))
    }

    @Test fun staleEventAndClosedOwnerAreVisible() {
        val text = playbackCoverSummary(id, true, "earlier", image, image, null, true)
        assertTrue(text.contains("音源=不匹配"))
        assertTrue(text.contains("其他来源（已关闭）"))
        assertFalse(text.contains("earlier"))
    }

    @Test fun missingReplayIsDifferentFromBlankNotification() {
        assertEquals("音源=未知 · 宿主持有=空 · 封面通知=无记录",
            playbackCoverSummary(null, false, null, null, null, null, null))
    }

    @Test fun matchingClearWithNoOwner() {
        assertEquals("音源=匹配 · 宿主持有=空 · 封面通知=空图",
            playbackCoverSummary(id, true, id, null, null, image, null))
    }

    @Test fun identityMattersEvenForEqualObjects() {
        val a = listOf(1)
        val b = listOf(1)
        val text = playbackCoverSummary(id, true, id, a, b, a, null)
        assertTrue(text.contains("其他来源（关闭状态未知）"))
        assertTrue(text.contains("与持有图不同"))
    }

    @Test fun eventCanOutliveOwner() {
        assertEquals("音源=未知 · 宿主持有=空 · 封面通知=有图",
            playbackCoverSummary("", true, "", image, null, image, null))
    }

    @Test fun clearCanCoexistWithOwner() {
        val text = playbackCoverSummary(id, true, null, null, image, image, false, false)
        assertEquals("音源=未知 · 宿主持有=CUE 补图（未请求关闭） · 封面通知=空图", text)
    }
}
