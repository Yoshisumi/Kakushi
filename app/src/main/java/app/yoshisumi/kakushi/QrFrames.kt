package app.yoshisumi.kakushi

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.DetectorResult
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.common.PerspectiveTransform
import com.google.zxing.qrcode.decoder.Decoder
import com.google.zxing.qrcode.detector.Detector
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal data class QrCrop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    // The last row of an Image plane need not include its trailing padding.
    fun copyY(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, out: ByteArray): Boolean {
        if (left < 0 || top < 0 || width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0 ||
            width.toLong() * height > out.size) return false
        val rowBytes = (right - 1L) * pixelStride + 1
        if (rowBytes > rowStride || (bottom - 1L) * rowStride + rowBytes > buffer.remaining()) return false
        val input = buffer.duplicate()
        val start = input.position() + top * rowStride + left * pixelStride
        for (y in 0 until height) {
            val row = start + y * rowStride
            if (pixelStride == 1) {
                input.position(row)
                input.get(out, y * width, width)
            } else {
                for (x in 0 until width) out[y * width + x] = input.get(row + x * pixelStride)
            }
        }
        return true
    }
}

// Camera2 produces equal-sized preview and YUV streams. TextureView already
// applies the sensor orientation and front mirror. YUV has neither transform.
internal class QrViewport(
    private val frameWidth: Int, private val frameHeight: Int,
    val width: Int, val height: Int, sensor: Int, val displayDegrees: Int, private val front: Boolean,
) {
    init {
        require(frameWidth > 0 && frameHeight > 0 && width > 0 && height > 0)
        require(sensor % 90 == 0 && displayDegrees % 90 == 0)
    }

    private val rotation = (sensor + (if (front) displayDegrees else -displayDegrees) + 360) % 360
    private val swap = rotation % 180 != 0
    private val rawWidth = if (swap) height else width
    private val rawHeight = if (swap) width else height
    private val scale = maxOf(rawWidth.toFloat() / frameWidth, rawHeight.toFloat() / frameHeight)
    val textureScaleX = scale * (if (sensor % 180 == 0) frameWidth else frameHeight) / width
    val textureScaleY = scale * (if (sensor % 180 == 0) frameHeight else frameWidth) / height

    // Do not let a code outside the visible preview win over the one in view.
    val crop: QrCrop
        get() {
            val x = ((frameWidth - rawWidth / scale) / 2f).roundToInt().coerceAtLeast(0)
            val y = ((frameHeight - rawHeight / scale) / 2f).roundToInt().coerceAtLeast(0)
            return QrCrop(x, y, frameWidth - x, frameHeight - y)
        }

    private fun map(px: Float, py: Float): Offset {
        val x = (px - frameWidth / 2f) * scale
        val y = (py - frameHeight / 2f) * scale
        val rotated = when (rotation) {
            90 -> Offset(-y, x)
            180 -> Offset(-x, -y)
            270 -> Offset(y, -x)
            else -> Offset(x, y)
        }
        return Offset(width / 2f + (if (front) -rotated.x else rotated.x), height / 2f + rotated.y)
    }

    fun map(bounds: Rect): Rect? {
        val a = map(bounds.left, bounds.top)
        val b = map(bounds.right, bounds.bottom)
        val left = maxOf(0f, minOf(a.x, b.x))
        val top = maxOf(0f, minOf(a.y, b.y))
        val right = minOf(width.toFloat(), maxOf(a.x, b.x))
        val bottom = minOf(height.toFloat(), maxOf(a.y, b.y))
        return if (right > left && bottom > top) Rect(left, top, right, bottom) else null
    }
}

internal class QrDetection(val text: String, val bounds: Rect)

// Finder centres are 3.5 modules inside the symbol. The optional alignment
// centre is 6.5 modules in. Project the full square through the same geometry
// as ZXing's sampler, with half a module of clearance around the outer ink.
internal fun qrSymbolBounds(found: DetectorResult, crop: QrCrop): Rect? {
    val points = found.points
    if (points.size < 3) return null
    val (bl, tl, tr) = points
    val alignment = points.getOrNull(3)
    val size = found.bits.width.toFloat()
    val far = size - 3.5f
    val fourth = if (alignment == null) far else far - 3f
    val projection = PerspectiveTransform.quadrilateralToQuadrilateral(
        3.5f, 3.5f, far, 3.5f, fourth, fourth, 3.5f, far,
        tl.x, tl.y, tr.x, tr.y,
        alignment?.x ?: (tr.x + bl.x - tl.x), alignment?.y ?: (tr.y + bl.y - tl.y), bl.x, bl.y,
    )
    val end = size + .5f
    val x = floatArrayOf(-.5f, end, end, -.5f)
    val y = floatArrayOf(-.5f, -.5f, end, end)
    projection.transformPoints(x, y)
    if (x.any { !it.isFinite() } || y.any { !it.isFinite() }) return null
    val bounds = Rect(crop.left + x.min(), crop.top + y.min(), crop.left + x.max(), crop.top + y.max())
    return bounds.takeIf { it.width > 0 && it.height > 0 }
}

private val qrHints = mapOf(DecodeHintType.TRY_HARDER to true)

internal fun decodeQrFrame(y: ByteArray, crop: QrCrop): QrDetection? {
    val w = crop.width
    val h = crop.height
    if (w < 21 || h < 21 || w.toLong() * h > y.size) return null
    val source = PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)
    val matrix = try {
        HybridBinarizer(source).blackMatrix
    } catch (_: ReaderException) { return null }
    repeat(2) { pass ->
        if (pass == 1) matrix.flip()
        try {
            val found = Detector(matrix).detect(qrHints)
            val text = Decoder().decode(found.bits, qrHints).text
            if (!text.isNullOrBlank()) {
                val bounds = qrSymbolBounds(found, crop) ?: return null
                return QrDetection(text, bounds)
            }
        } catch (_: ReaderException) {
            // A finder pattern alone is not a result.
        } catch (_: RuntimeException) {
            // Malformed symbols should not stop the preview.
        }
    }
    return null
}
