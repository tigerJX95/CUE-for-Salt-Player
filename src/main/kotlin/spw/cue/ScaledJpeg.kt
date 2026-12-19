package spw.cue

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Data
import org.jetbrains.skia.ImageInfo
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import javax.imageio.stream.ImageInputStream

internal object ScaledJpeg {
    // Skia holds its own copy of the compressed input. Bound temporary allocations across albums.
    private val permits = Semaphore(2)

    fun read(input: ImageInputStream, width: Int, height: Int, sample: Int, embedded: ByteArray? = null): BufferedImage? {
        val length = input.length()
        if (length !in 1L..(16L * 1024 * 1024)) return null
        if (embedded == null && input.flushedPosition != 0L) return null
        // JPEG supports native reductions in eighths. Round up, then fit the ImageIO target.
        val eighths = (8 + sample - 1) / sample
        val w = (width * eighths + 7) / 8
        val h = (height * eighths + 7) / 8
        if (maxOf(w, h) > 1024) return null
        permits.acquire()
        try {
            val raw = embedded ?: ByteArray(length.toInt()).also { bytes ->
                input.mark()
                try {
                    input.seek(0)
                    input.readFully(bytes)
                } finally {
                    input.reset()
                }
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val info = ImageInfo.makeS32(w, h, ColorAlphaType.UNPREMUL)
            val bytes = Data.makeFromBytes(raw, 0, raw.size).use { data ->
                Codec.makeFromData(data).use { codec ->
                    if (codec.width != width || codec.height != height) return null
                    Bitmap().use { bitmap ->
                        if (!bitmap.allocPixels(info)) return null
                        codec.readPixels(bitmap)
                        bitmap.readPixels(info, w * 4, 0, 0) ?: return null
                    }
                }
            }
            val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                .get((image.raster.dataBuffer as DataBufferInt).data)
            return image.resizeCover((width + sample - 1) / sample, (height + sample - 1) / sample)
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            return null // Unsupported codec or scale. The caller can still use the ImageIO reader.
        } catch (_: LinkageError) {
            return null
        } finally {
            permits.release()
        }
    }
}

internal fun BufferedImage.resizeCover(w: Int, h: Int): BufferedImage {
    if (w == width && h == height) return this
    val output = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val graphics = output.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        graphics.drawImage(this, 0, 0, w, h, null)
    } finally {
        graphics.dispose()
    }
    return output
}
