package app.yoshisumi.kakushi

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.InputStream
import java.net.URI

internal fun subscriptionHost(input: String): String? = runCatching {
    val uri = URI(input.trim())
    uri.host?.takeIf { uri.scheme.equals("https", true) && uri.rawUserInfo == null &&
        it.isNotEmpty() && (uri.port == -1 || uri.port in 1..65535) }
}.getOrNull()

internal fun decodeQr(width: Int, height: Int, pixels: IntArray): String? {
    val source = RGBLuminanceSource(width, height, pixels)
    fun decode(image: LuminanceSource): String? {
        val bitmap = BinaryBitmap(HybridBinarizer(image))
        // Some module patterns confuse the finder even on a perfect export.
        // Try the photo detector first, then reuse its binary image for an
        // isolated, axis-aligned QR like the one rendered on the TV.
        for (hint in listOf(DecodeHintType.TRY_HARDER, DecodeHintType.PURE_BARCODE)) {
            try {
                return QRCodeReader().decode(bitmap, mapOf(hint to true)).text
            } catch (_: ReaderException) {
                continue
            }
        }
        return null
    }
    return decode(source) ?: decode(source.invert())
}

// A photo picker may return a pipe. The bounds pass consumes bytes on a
// non-seekable descriptor, so start the decode on a fresh stream.
internal fun <T> sampledPhoto(
    open: () -> InputStream?, bounds: (InputStream) -> Int, decode: (InputStream, Int) -> T?,
): T? {
    val side = open()?.use(bounds) ?: return null
    if (side !in 1..32768) return null
    var sample = 1
    while (side > 1536 * sample) sample *= 2
    return open()?.use { decode(it, sample) }
}

internal fun readPhoto(resolver: ContentResolver, uri: Uri): String? {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
    return try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val bitmap = sampledPhoto({ resolver.openInputStream(uri) }, {
            BitmapFactory.decodeStream(it, null, options)
            maxOf(options.outWidth, options.outHeight)
        }) { source, sample ->
            options.inJustDecodeBounds = false
            options.inSampleSize = sample
            BitmapFactory.decodeStream(source, null, options)
        } ?: return null
        val w = bitmap.width
        val h = bitmap.height
        val pixels = try {
            if (w !in 1..1536 || h !in 1..1536) return null
            IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        } finally {
            bitmap.recycle()
        }
        decodeQr(w, h, pixels)
    } catch (_: Exception) {
        null
    }
}

internal enum class QrTarget { Single, Subscriptions, Nodes }

// The draft checks the request identity, and the request checks the attempt
// identity: a late camera result cannot win after a switch to the picker.
internal class QrRequest(val photo: Boolean, val target: QrTarget) {
    var step by mutableStateOf<QrStep?>(if (photo) QrImage() else QrLive())
        private set

    fun move(expected: QrStep, next: QrStep?): Boolean {
        if (step !== expected) return false
        step = next
        expected.close()
        return true
    }

    fun launchOnce() = (step as? QrImage)?.launchOnce() == true
    fun claimPhoto() = (step as? QrImage)?.claim() == true
    fun close() { step?.let { move(it, null) } }
}

@Composable
internal fun QrImport(context: Context, draft: BatchImportDraft, enabled: Boolean, preview: BatchLinks?, raw: String) {
    val haptics = LocalHapticFeedback.current
    draft.qr?.let { request ->
        QrScannerHost(context, request, decode = { draft.decodePhoto(request, it) }) { text ->
            if (text == null) draft.finishQr(request) else draft.receiveQr(request, text)
        }
    }
    QrChoices(enabled) { photo ->
        if (preview == null || raw != draft.raw) return@QrChoices
        draft.beginQr(photo, preview) ?: return@QrChoices
        haptics.step()
    }
    AnimatedContent(draft.inputIssue, label = "Import input feedback") { message ->
        if (message != null) Text(stringResource(message),
            color = if (message == R.string.batch_tip) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun QrChoices(enabled: Boolean, choose: (Boolean) -> Unit) {
    val scan = stringResource(R.string.scan)
    val photoLabel = stringResource(R.string.photo)
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val widest = maxOf(measurer.measure(scan, style).size.width, measurer.measure(photoLabel, style).size.width)
    val choiceWidth = with(LocalDensity.current) { widest.toDp() + 42.dp } // padding, icon and gap
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < choiceWidth * 2 + CardGap
        @Composable fun Choice(label: String, icon: Int, photo: Boolean, modifier: Modifier) {
            OutlinedButton(onClick = { choose(photo) }, enabled = enabled, modifier = modifier,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)) {
                Icon(painterResource(icon), null, Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(label)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(CardGap),
            verticalArrangement = Arrangement.spacedBy(CardGap), maxItemsInEachRow = if (stacked) 1 else 2) {
            Choice(scan, R.drawable.scan, false, Modifier.weight(1f))
            Choice(photoLabel, R.drawable.photo, true, Modifier.weight(1f))
        }
    }
}
