package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableSpwWorkshopApi::class)
class PlaybackCoverHandoffTest {
    private class Owner : AutoCloseable {
        var closes = 0
        fun acquire() = closes == 0
        override fun close() { closes++ }
    }
    private class Frame(val emit: (Array<Any?>) -> Unit) : MethodHookParam() {
        override val method = Any::class.java.getMethod("toString")
        override val thisObject = Any()
        override val args = arrayOf<Any?>(Any(), null, "CD2", false)
        override val result: Any? = null
        override val throwable: Throwable? = null
        override var isOriginalSkipped = false
        override fun setResult(result: Any?) { isOriginalSkipped = true }
        override fun setThrowable(throwable: Throwable) { throw throwable }
        override fun invokeOriginal(): Any? { emit(args); return null }
    }

    @Test fun decoderClosesImmediatelyAndNewReadersAlwaysAcquire() {
        var visible = Owner()
        repeat(100) {
            val old = visible
            var installed: AutoCloseable? = null
            val frame = Frame {
                assertSame(installed, it[1])
                assertTrue(old.acquire())
                assertEquals("CD1", it[2])
                assertEquals(true, it[3])
                visible = it[1] as Owner
            }
            val copy = frame.args.clone()
            val fresh = PlaybackCoverHandoff.replace(frame, "CD1", ::Owner, { true }) { installed = it }
            old.close()
            assertSame(fresh, visible)
            assertTrue(visible.acquire())
            assertFalse(old.acquire())
            assertArrayEquals(copy, frame.args)
        }
        visible.close()
    }

    @Test fun cancellationAfterAllocationDisposesOnlyTheNewOwner() {
        val frame = Frame { fail() }
        val owner = Owner()
        var checks = 0
        assertNull(PlaybackCoverHandoff.replace(frame, "CD1", { owner }, { ++checks == 1 }) { fail() })
        assertEquals(1, owner.closes)
    }

    @Test fun failedEmissionRollsBackTheOwnerAndRestoresTheDecoderFrame() {
        val frame = Frame { error("decoder rejected handoff") }
        val before = frame.args.clone()
        val owner = Owner()
        val changes = mutableListOf<AutoCloseable?>()
        assertThrows(IllegalStateException::class.java) {
            PlaybackCoverHandoff.replace(frame, "CD1", { owner }, { true }) { changes.add(it) }
        }
        assertEquals(listOf(owner, null), changes)
        assertEquals(1, owner.closes)
        assertArrayEquals(before, frame.args)
    }

    @Test fun neverOverridesNativeImagesOrOtherHooks() {
        val frame = Frame { fail() }
        fun attempt(source: String?) = PlaybackCoverHandoff.replace(frame, source, { error("unexpected") }, { true }) { fail() }
        assertNull(attempt(null))
        frame.args[1] = Owner()
        assertNull(attempt("CD1"))
        frame.args[1] = null
        frame.isOriginalSkipped = true
        assertNull(attempt("CD1"))
    }
}
