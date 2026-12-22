package app.yoshisumi.kakushi

import androidx.compose.ui.geometry.Rect
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.ResultPoint
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.DetectorResult
import com.google.zxing.qrcode.QRCodeWriter
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class QrFramesTest {
    private fun checkBounds(expected: Rect, actual: Rect?, tolerance: Float = .01f) {
        requireNotNull(actual)
        assertEquals(expected.left, actual.left, tolerance)
        assertEquals(expected.top, actual.top, tolerance)
        assertEquals(expected.right, actual.right, tolerance)
        assertEquals(expected.bottom, actual.bottom, tolerance)
    }

    @Test fun generatedSymbolsDecodeFromCroppedPaddedPlanesAndMapToPreview() {
        val view = QrViewport(640, 480, 480, 480, 90, 0, false)
        val crop = view.crop
        assertEquals(QrCrop(80, 0, 560, 480), crop)
        for (version in listOf(1, 4)) {
            val bits = QRCodeWriter().encode("KAKUSHI", BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.QR_VERSION to version))
            val side = bits.width * 6
            repeat(4) { turn ->
                val step = if (turn % 2 == 0) 1 else 2
                val row = step * 640 + 11
                val offset = 7
                val plane = ByteBuffer.allocateDirect(offset + 479 * row + 639 * step + 1)
                val reverse = turn >= 2
                for (y in 0 until 480) for (x in 0 until 640) {
                    val dx = x - 160
                    val dy = y - 80
                    val dark = dx in 0 until side && dy in 0 until side && bits[dx / 6, dy / 6]
                    plane.put(offset + y * row + x * step, (if (dark xor reverse) 0 else 255).toByte())
                }
                plane.position(offset)
                val packed = ByteArray(crop.width * crop.height)
                assertTrue(crop.copyY(plane.asReadOnlyBuffer(), row, step, packed))
                val code = requireNotNull(decodeQrFrame(packed, crop))
                assertEquals("KAKUSHI", code.text)
                // The writer includes four quiet modules. The box includes
                // half a module beyond the outer ink, so 3.5 * 6 remain.
                checkBounds(Rect(181f, 101f, 139f + side, 59f + side), code.bounds, 1f)
                checkBounds(Rect(421f - side, 101f, 379f, 59f + side), view.map(code.bounds), 1f)
                bits.rotate90()
            }
        }
    }

    @Test fun copyRespectsOffsetAndFinalPixelWithoutLastRowPadding() {
        val plane = ByteBuffer.wrap(ByteArray(23) { it.toByte() })
        plane.position(2)
        val crop = QrCrop(1, 1, 3, 3)
        val pixels = ByteArray(4)
        assertTrue(crop.copyY(plane, 8, 2, pixels))
        assertArrayEquals(byteArrayOf(12, 14, 20, 22), pixels)
        assertEquals(2, plane.position())
        plane.limit(22)
        assertFalse(crop.copyY(plane, 8, 2, pixels))
        assertFalse(crop.copyY(plane, 4, 2, pixels))
        assertFalse(crop.copyY(plane, 8, 0, pixels))
        assertFalse(crop.copyY(plane, 8, 1, ByteArray(3)))
        assertFalse(QrCrop(-1, 0, 1, 1).copyY(plane, 8, 1, pixels))
    }

    @Test fun rotationAndFrontMirrorUseLocalViewPixels() {
        val raw = Rect(40f, 60f, 140f, 180f)
        fun rear(display: Int, w: Int, h: Int) = QrViewport(640, 480, w, h, 90, display, false)
        checkBounds(Rect(300f, 40f, 420f, 140f), rear(0, 480, 640).map(raw))
        val landscape = rear(90, 1280, 960)
        checkBounds(Rect(80f, 120f, 280f, 360f), landscape.map(raw))
        assertEquals(.75f, landscape.textureScaleX, .001f)
        assertEquals(4f / 3f, landscape.textureScaleY, .001f)
        checkBounds(Rect(60f, 500f, 180f, 600f), rear(180, 480, 640).map(raw))
        checkBounds(Rect(500f, 300f, 600f, 420f), rear(270, 640, 480).map(raw))
        checkBounds(Rect(1000f, 120f, 1200f, 360f), QrViewport(640, 480, 1280, 960, 270, 90, true).map(raw))
        checkBounds(Rect(300f, 500f, 420f, 600f), QrViewport(640, 480, 480, 640, 270, 0, true).map(raw))
    }

    @Test fun fillCenterClipsAtViewEdgesAndRejectsHiddenCodes() {
        val view = QrViewport(1280, 720, 360, 800, 90, 0, false)
        assertEquals(QrCrop(0, 72, 1280, 648), view.crop)
        checkBounds(Rect(0f, 0f, 360f, 800f), view.map(Rect(0f, 0f, 1280f, 720f)))
        assertNull(view.map(Rect(10f, 0f, 60f, 60f)))
        checkBounds(Rect(300f, 50f, 360f, 150f), view.map(Rect(80f, 40f, 240f, 168f)))
    }

    @Test fun alignmentPointAccountsForPerspectiveAtFarCorner() {
        fun project(x: Float, y: Float): ResultPoint {
            val scale = 5f / (1f + .01f * x)
            return ResultPoint(20f + x * scale, 40f + y * scale)
        }
        val points = arrayOf(project(3.5f, 21.5f), project(3.5f, 3.5f),
            project(21.5f, 3.5f), project(18.5f, 18.5f))
        val tl = project(-.5f, -.5f)
        val tr = project(25.5f, -.5f)
        val bl = project(-.5f, 25.5f)
        checkBounds(Rect(tl.x, tl.y, tr.x, bl.y),
            qrSymbolBounds(DetectorResult(BitMatrix(25), points), QrCrop(0, 0, 200, 200)))
    }

    @Test fun emptyAndIncompleteFramesProduceNoResult() {
        val crop = QrCrop(0, 0, 160, 120)
        assertNull(decodeQrFrame(ByteArray(160 * 120), crop))
        assertNull(decodeQrFrame(ByteArray(160 * 120 - 1), crop))
        assertNull(decodeQrFrame(ByteArray(0), QrCrop(0, 0, 0, 0)))
    }
}
