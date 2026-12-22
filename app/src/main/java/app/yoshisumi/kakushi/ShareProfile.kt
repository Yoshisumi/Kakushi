package app.yoshisumi.kakushi

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException

internal sealed interface ShareProfileResult {
    class Code(val modules: BitMatrix) : ShareProfileResult
    object TooLong : ShareProfileResult
    object Unavailable : ShareProfileResult
}

internal fun shareProfileCode(host: String?, source: () -> String): ShareProfileResult {
    if (host == null) return ShareProfileResult.Unavailable
    return try {
        val url = source().trim()
        // Bound work even for damaged metadata. ZXing decides the actual UTF-8 capacity.
        if (url.length > 2953) return ShareProfileResult.TooLong
        if (subscriptionHost(url) != host) return ShareProfileResult.Unavailable
        val modules = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        ShareProfileResult.Code(modules)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: WriterException) {
        ShareProfileResult.TooLong
    } catch (_: Exception) {
        // Store and parser exceptions may contain the subscription.
        ShareProfileResult.Unavailable
    }
}
