package spw.cue

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.awt.EventQueue
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableSpwWorkshopApi::class)
class PlaybackCoverLayerTest {
    @org.junit.Before fun registerDesktopGraphics() {
        // Headless tests do not start a ComposeWindow. Use the desktop runtime bootstrap.
        Class.forName("androidx.compose.ui.platform.ComposeUiSkikoRuntime_nonAndroidKt")
            .getMethod("registerSkikoComposeImplementation").invoke(null)
    }

    @Test fun direct3DAndUnknownBackendsNeverRegister() {
        for (api in listOf(null, "UNKNOWN", "DIRECT3D", "ANGLE", "VULKAN", "SOFTWARE_FAST")) {
            var count = 0
            PlaybackCoverLayer({ true }, { api }) { count++; AutoCloseable {} }.use {
                it.update()
                assertFalse(it.enabled())
                assertEquals(0, count)
                assertTrue(it.diagnostics().contains("沿用原生绘制"))
            }
        }
    }

    @Test fun rendererCanBecomeAvailableAndOnlyCurrentFallbackIsEligible() {
        var api: String? = null
        var fallback = false
        var registered = 0
        var released = 0
        val binding = PlaybackCoverLayer({ fallback }, { api }) { registered++; AutoCloseable { released++ } }
        binding.update()
        assertFalse(binding.enabled())
        api = "OPENGL"
        repeat(4) { binding.update() }
        assertEquals(1, registered)
        assertFalse(binding.enabled())
        fallback = true
        assertTrue(binding.enabled())
        fallback = false
        assertFalse(binding.enabled())
        api = "DIRECT3D"
        binding.update()
        fallback = true
        assertFalse(binding.enabled())
        binding.close()
        binding.close()
        api = "OPENGL"
        binding.update()
        assertFalse(binding.enabled())
        assertEquals(1, registered)
        assertEquals(1, released)
    }

    @Test fun unavailableHookDoesNotBreakCoverLoadingOrRetryEveryEvent() {
        var calls = 0
        PlaybackCoverLayer({ true }, { "OPENGL" }) { calls++; error("unsupported") }.use {
            repeat(5) { _ -> it.update() }
            assertFalse(it.enabled())
            assertTrue(it.diagnostics().contains("不可用"))
            assertEquals(1, calls)
        }
    }

    @Test fun layerRejectsInvalidAndOversizedBoundsAndRestoresAfterFailure() {
        val layer = CoverDrawLayer()
        val image = ImageBitmap(16, 16)
        val canvas = Canvas(image)
        try {
            for (size in listOf(Float.NaN, -1f, 0f, 4097f, Float.POSITIVE_INFINITY)) {
                assertFalse(layer.draw(canvas, size, 10f) { fail() })
                assertFalse(layer.draw(canvas, 10f, size) { fail() })
            }
            assertThrows(IllegalStateException::class.java) {
                layer.draw(canvas, 8f, 8f) {
                    assertFalse(layer.draw(canvas, 4f, 4f) { fail() })
                    canvas.translate(9f, 9f)
                    error("failed host draw")
                }
            }
            assertTrue(layer.draw(canvas, 16f, 16f) {
                canvas.drawRect(0f, 0f, 4f, 4f, androidx.compose.ui.graphics.Paint().apply { color = Color.Red })
            })
            assertEquals(0xffff0000.toInt(), image.asSkiaBitmap().getColor(1, 1))
        } finally { image.asSkiaBitmap().close() }
    }

    @Test fun wrapsExactlyOneDrawPreservingPriorHooksAndHostErrors() {
        lateinit var before: (MethodHookParam) -> Unit
        val binding = PlaybackCoverLayer({ true }, { "OPENGL" }) { before = it; AutoCloseable {} }
        binding.update()
        val image = ImageBitmap(24, 24)
        try {
            EventQueue.invokeAndWait {
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(24f, 24f)) {
                    val skipped = DrawCall(this, true) { fail() }
                    before(skipped)
                    assertEquals(0, skipped.calls)
                    val frame = DrawCall(this, false) { drawRect(Color.Blue) }
                    before(frame)
                    assertTrue(frame.isOriginalSkipped)
                    assertEquals(1, frame.calls)
                    assertNull(frame.throwable)
                    val error = IllegalArgumentException("host draw")
                    val failing = DrawCall(this, false) { throw error }
                    before(failing)
                    assertEquals(1, failing.calls)
                    assertSame(error, failing.throwable)
                    assertTrue(failing.isOriginalSkipped)
                }
            }
            assertEquals(0xff0000ff.toInt(), image.asSkiaBitmap().getColor(5, 6))
            assertTrue(binding.diagnostics().contains("隔离绘制=2"))
        } finally {
            binding.close()
            image.asSkiaBitmap().close()
        }
    }

    private class DrawCall(scope: DrawScope, skipped: Boolean, val paint: () -> Unit) : MethodHookParam() {
        override val method = Any::class.java.getMethod("toString")
        override val thisObject = Any()
        override val args = arrayOf<Any?>(scope)
        override val result: Any? = null
        private var failure: Throwable? = null
        override val throwable get() = failure
        private var skip = skipped
        override val isOriginalSkipped get() = skip
        var calls = 0
        override fun setResult(result: Any?) { skip = true }
        override fun setThrowable(throwable: Throwable) { failure = throwable; skip = true }
        override fun invokeOriginal(): Any? { calls++; paint(); return null }
    }
}
