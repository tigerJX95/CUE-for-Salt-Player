package spw.cue

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Cache unpremultiplied BGRA bytes, never a bitmap whose lifetime belongs to the player.
// Match desktop Compose's BufferedImage conversion, using a bulk read on the IO worker.
internal class PlaybackCoverPixels private constructor(
    private val info: ImageInfo, private val bytes: ByteArray
) {
    companion object {
        fun prepare(image: BufferedImage): PlaybackCoverPixels {
            val width = image.width
            val height = image.height
            // Scaled JPEGs and resized covers already use straight ARGB. The raster
            // bulk copy also handles a subimage whose parent has a wider scanline.
            val pixels = if (image.type == BufferedImage.TYPE_INT_ARGB) {
                image.raster.getDataElements(0, 0, width, height, null) as IntArray
            } else image.getRGB(0, 0, width, height, null, 0, width)
            val bytes = ByteArray(pixels.size * 4)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(pixels)
            return PlaybackCoverPixels(ImageInfo.makeS32(width, height, ColorAlphaType.UNPREMUL), bytes)
        }
    }

    // Cached folders normally share a pixel object. Separate CD folders can contain
    // identical copies. Compare the bounded decoded pixels, never a filename alone.
    fun sameArtwork(other: PlaybackCoverPixels): Boolean = this === other ||
        (info.width == other.info.width && info.height == other.info.height && bytes.contentEquals(other.bytes))

    fun newBitmap(): Bitmap {
        val bitmap = Bitmap()
        try {
            check(bitmap.installPixels(info, bytes, info.width * 4))
            return bitmap
        } catch (failure: Throwable) {
            bitmap.close()
            throw failure
        }
    }
}
