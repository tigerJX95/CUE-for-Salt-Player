package spw.cue

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.awt.EventQueue
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

// Bind the player's own mipmap painter, never Painter.draw or the global Image composable.
internal object HostPlaybackPainter {
    const val MARKER = "rememberMipmapCoverPainter (MipmapCoverPainter.kt:"

    fun resolve(): Method {
        val factory = HostCatalog.tracedMethods(MARKER).single {
            it.hostDescriptor() == "(Lorg/jetbrains/skia/Bitmap;Landroidx/compose/runtime/Composer;)Landroidx/compose/ui/graphics/painter/Painter;"
        }
        val constructor = HostCatalog.calls(factory).single {
            it.name().stringValue() == "<init>" && it.type().stringValue() == "(Lorg/jetbrains/skia/Bitmap;)V"
        }
        val painter = HostCatalog.type(constructor.owner().asInternalName())
        check(Painter::class.java.isAssignableFrom(painter) && AutoCloseable::class.java.isAssignableFrom(painter))
        return painter.getDeclaredMethod("onDraw", DrawScope::class.java).also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE)
        }
    }
}

// One save/restore around the original drawing operation. Do not hold an image,
// change the host's reference counts or replace its transition/rounding/shader.
internal class CoverDrawLayer {
    private val paint by lazy(LazyThreadSafetyMode.NONE) { Paint() }
    private var bounds = Rect.Zero
    private var drawing = false

    fun draw(canvas: Canvas, width: Float, height: Float, original: () -> Unit): Boolean {
        if (drawing || !(width > 0f && height > 0f && width <= 4096f && height <= 4096f)) return false
        if (bounds.right != width || bounds.bottom != height) bounds = Rect(0f, 0f, width, height)
        try {
            canvas.saveLayer(bounds, paint)
        } catch (_: Exception) {
            return false
        } catch (_: LinkageError) {
            return false
        }
        drawing = true
        try {
            original()
        } finally {
            drawing = false
            canvas.restore()
        }
        return true
    }
}

@OptIn(UnstableSpwWorkshopApi::class)
internal class PlaybackCoverLayer(
    private val currentFallback: () -> Boolean,
    private val renderer: () -> String? = { HostPlaybackWindow.renderer() },
    private val register: ((MethodHookParam) -> Unit) -> AutoCloseable = { draw ->
        val method = HostPlaybackPainter.resolve()
        WorkshopApi.hookRegistrar.hookMethod(
            method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, 50
        ) { before { draw(it) } }
    }
) : AutoCloseable {
    private val layer = CoverDrawLayer()
    private val draws = AtomicInteger()
    @Volatile private var backend: String? = null
    @Volatile private var failed = false
    @Volatile private var closed = false
    @Volatile private var handle: AutoCloseable? = null

    // Sample the live Compose window at startup and on cover notifications.
    // No window traversal, disk access or registration on the draw path.
    @Synchronized fun update() {
        if (closed) return
        backend = runCatching { renderer() }.getOrNull()
        if (backend != "OPENGL" || failed || handle != null) return
        handle = try {
            register(::beforeDraw)
        } catch (_: Exception) {
            failed = true
            null
        } catch (_: LinkageError) {
            failed = true
            null
        }
    }

    fun enabled() = !closed && backend == "OPENGL" && handle != null && currentFallback()

    private fun beforeDraw(call: MethodHookParam) {
        if (call.isOriginalSkipped || !EventQueue.isDispatchThread() || !enabled()) return
        val scope = call.args.singleOrNull() as? DrawScope ?: return
        val size = scope.size
        if (layer.draw(scope.drawContext.canvas, size.width, size.height) {
                // Once invoked, never ask the host to draw a second time on failure.
                try { call.setResult(call.invokeOriginal()) }
                catch (cause: Throwable) { call.setThrowable(cause) }
            }) draws.incrementAndGet()
    }

    fun diagnostics(): String {
        val api = when (val value = backend) {
            "OPENGL" -> "OpenGL"
            "DIRECT3D" -> "Direct3D"
            null, "UNKNOWN" -> "未知"
            else -> value
        }
        val mode = when {
            closed || backend != "OPENGL" -> "沿用原生绘制"
            failed -> "隔离接口不可用"
            handle == null -> "等待注册"
            else -> "已注册补图隔离"
        }
        return "后端=$api · $mode · 本次会话隔离绘制=${draws.get()}"
    }

    @Synchronized override fun close() {
        closed = true
        val previous = handle
        handle = null
        previous?.close()
    }
}
