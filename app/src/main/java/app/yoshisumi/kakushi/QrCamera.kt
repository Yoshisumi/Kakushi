package app.yoshisumi.kakushi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun QrCamera(
    modifier: Modifier, torch: Boolean, stopped: Boolean,
    onTorchAvailable: (Boolean) -> Unit, onResult: (String, Rect) -> Unit, onFailure: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    AndroidView(
        factory = { QrPreview(it, lifecycle) },
        modifier = modifier,
        onRelease = { it.release() },
        update = { it.update(torch, stopped, onTorchAvailable, onResult, onFailure) },
    )
}

private class QrLens(
    val id: String, val size: Size, val sensor: Int, val front: Boolean,
    val flash: Boolean, val focus: Int?, val disableAutoRotation: Boolean,
)

private fun CameraManager.qrLens(): QrLens {
    var fallback: QrLens? = null
    for (id in cameraIdList) {
        val info = try { getCameraCharacteristics(id) } catch (_: Exception) { continue }
        val map = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
        val preview = map.getOutputSizes(SurfaceTexture::class.java)?.toSet() ?: continue
        // Matching aspect ratios avoid differing sensor crops on the two outputs.
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter {
            it in preview && maxOf(it.width, it.height) <= 1920 && minOf(it.width, it.height) <= 1080
        } ?: continue
        val size = sizes.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: sizes.filter { maxOf(it.width, it.height) <= 1280 }.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height } ?: continue
        val sensor = info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
        if (sensor !in 0..270 || sensor % 90 != 0) continue
        val facing = info[CameraCharacteristics.LENS_FACING]
        val modes = info[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
        val focus = listOf(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO).firstOrNull { it in modes }
        val disableRotation = Build.VERSION.SDK_INT >= 31 &&
            info[CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES]
                ?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) == true
        val lens = QrLens(id, size, sensor, facing == CameraCharacteristics.LENS_FACING_FRONT,
            info[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true, focus, disableRotation)
        if (facing == CameraCharacteristics.LENS_FACING_BACK) return lens
        if (fallback == null) fallback = lens
    }
    return checkNotNull(fallback)
}

// All view state and callbacks belong to the main thread. Each surface /
// resume gets a new stream identity, even when the same View is retained.
@SuppressLint("ViewConstructor") // Only constructed by AndroidView with its LifecycleOwner.
private class QrPreview(context: Context, private val lifecycle: Lifecycle) : TextureView(context),
    TextureView.SurfaceTextureListener, DisplayManager.DisplayListener, LifecycleEventObserver {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private var stream: QrStream? = null
    private var lens: QrLens? = null
    private var viewport: QrViewport? = null
    private var torch = false
    private var stopped = true
    private var terminal = false
    private var released = false
    private var available: (Boolean) -> Unit = {}
    private var result: (String, Rect) -> Unit = { _, _ -> }
    private var failure: () -> Unit = {}

    init {
        isSaveEnabled = false
        surfaceTextureListener = this
    }

    fun update(
        torch: Boolean, stopped: Boolean, available: (Boolean) -> Unit,
        result: (String, Rect) -> Unit, failure: () -> Unit,
    ) {
        this.available = available
        this.result = result
        this.failure = failure
        if (this.stopped && !stopped) terminal = false
        this.stopped = stopped
        this.torch = torch
        if (stopped) disconnect() else {
            connect()
            stream?.torch(torch)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (released) return
        displays?.registerDisplayListener(this, null)
        lifecycle.addObserver(this)
        connect()
    }

    override fun onDetachedFromWindow() {
        detach()
        super.onDetachedFromWindow()
    }

    private fun detach() {
        lifecycle.removeObserver(this)
        displays?.unregisterDisplayListener(this)
        disconnect()
    }

    fun release() {
        released = true
        detach()
        surfaceTextureListener = null
        available = {}
        result = { _, _ -> }
        failure = {}
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_RESUME) connect()
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) disconnect()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = connect()

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        transform()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        disconnect()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // Never report a match before a preview frame has actually arrived.
        stream?.viewport = viewport
    }

    override fun onDisplayAdded(displayId: Int) {}
    override fun onDisplayRemoved(displayId: Int) {}
    override fun onDisplayChanged(displayId: Int) {
        if (display?.displayId == displayId && viewport?.displayDegrees != displayDegrees()) transform()
    }

    private fun displayDegrees() = when (display?.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun active() = !stopped && !terminal && !released && isAttachedToWindow &&
        lifecycle.currentState == Lifecycle.State.RESUMED

    private fun connect() {
        val texture = surfaceTexture ?: return
        if (stream != null || !active()) return
        val next = QrStream(context.applicationContext, this, texture, torch)
        stream = next
        next.start()
    }

    private fun disconnect() {
        val old = stream
        stream = null
        viewport = null
        lens = null
        // Stop the producer only. TextureView owns its SurfaceTexture and
        // keeps the last frame and transform throughout the closing animation.
        old?.stop()
    }

    fun ready(source: QrStream, camera: QrLens) {
        if (source !== stream || !active()) return
        lens = camera
        transform()
        available(camera.flash)
    }

    private fun transform() {
        val camera = lens ?: return
        stream?.viewport = null
        viewport = null
        if (width <= 0 || height <= 0) return
        val size = camera.size
        val view = QrViewport(size.width, size.height, width, height, camera.sensor, displayDegrees(), camera.front)
        val cx = width / 2f
        val cy = height / 2f
        setTransform(Matrix().apply {
            setScale(view.textureScaleX, view.textureScaleY, cx, cy)
            postRotate(-view.displayDegrees.toFloat(), cx, cy)
        })
        viewport = view
    }

    fun detected(source: QrStream, view: QrViewport, code: QrDetection) {
        if (source !== stream || view !== viewport || !active()) return
        if (width != view.width || height != view.height || displayDegrees() != view.displayDegrees) {
            transform()
            return
        }
        val box = view.map(code.bounds) ?: return
        terminal = true
        disconnect()
        result(code.text, box)
    }

    fun failed(source: QrStream) {
        if (source !== stream || !active()) return
        terminal = true
        disconnect()
        available(false)
        failure()
    }
}

// A rotation or a quick background/foreground cycle can create the new
// surface before Camera2 has even answered the previous openCamera call.
private val qrCameraLease = Mutex()

// Camera2 can deliver onOpened long after a timed-out scan has been disposed.
// Register this bridge on the process main looper, not the retiring worker.
// Detaching drops the entire view/stream reference, even if no callback arrives.
private class QrDeviceEvents {
    @Volatile var target: Pair<Handler, CameraDevice.StateCallback>? = null

    val callback = object : CameraDevice.StateCallback() {
        private fun deliver(camera: CameraDevice, event: (CameraDevice.StateCallback) -> Unit) {
            val destination = target
            if (destination != null && destination.first.post { event(destination.second) }) return
            CoroutineScope(Dispatchers.IO).launch { runCatching { camera.close() } }
        }

        override fun onOpened(camera: CameraDevice) = deliver(camera) { it.onOpened(camera) }
        override fun onDisconnected(camera: CameraDevice) = deliver(camera) { it.onDisconnected(camera) }
        override fun onError(camera: CameraDevice, error: Int) = deliver(camera) { it.onError(camera, error) }
        override fun onClosed(camera: CameraDevice) {
            val destination = target ?: return
            // Finish releasing reader and surface before handing off the lease.
            destination.first.post { destination.second.onClosed(camera) }
        }
    }
}

private class QrStream(
    private val app: Context, private val preview: QrPreview,
    private val texture: SurfaceTexture, torch: Boolean,
) : CameraDevice.StateCallback(), ImageReader.OnImageAvailableListener {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val done = CompletableDeferred<Unit>()
    private val events = QrDeviceEvents()
    private val awaitingDevice = AtomicBoolean(true)
    private val abandonOpen = Runnable {
        if (awaitingDevice.compareAndSet(true, false)) done.complete(Unit)
    }
    @Volatile private var handler: Handler? = null
    @Volatile private var stopped = false
    @Volatile private var light = torch
    @Volatile var viewport: QrViewport? = null

    // Camera resources, including the reader and all acquired images, are
    // accessed solely on this stream's handler. ZXing only sees copied luma.
    private lateinit var lens: QrLens
    private var closing = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var reader: ImageReader? = null
    private var lastAnalysis = 0L
    @Volatile private var receivedFrame = false
    private val decoding = AtomicBoolean(false)
    private var buffer = ByteArray(0)
    private val startupTimeout = Runnable {
        if (!stopped && !receivedFrame) {
            preview.failed(this)
            if (!stopped) stop()
            abandonOpen.run()
        }
    }

    fun start() {
        scope.launch {
            qrCameraLease.withLock {
                if (stopped) return@withLock
                val thread = HandlerThread("Kakushi-QR").apply { start() }
                try {
                    val worker = Handler(thread.looper)
                    handler = worker
                    events.target = worker to this@QrStream
                    main.postDelayed(startupTimeout, 10_000L)
                    worker.post { open() }
                    // Keep the lease during normal device shutdown, even if
                    // the view has already cancelled its analysis scope.
                    withContext(NonCancellable) { done.await() }
                } finally {
                    events.target = null
                    main.removeCallbacks(startupTimeout)
                    main.removeCallbacks(abandonOpen)
                    handler = null
                    thread.quitSafely()
                }
            }
            scope.cancel()
        }
    }

    fun torch(enabled: Boolean) {
        if (enabled == light || stopped) return
        light = enabled
        handler?.post { if (!stopped && session != null && lens.flash) repeatPreview() }
    }

    fun stop() {
        stopped = true
        // Give a normal open/close handoff a short head start on rotation.
        // A missing callback must not retain the worker or the camera lease.
        if (awaitingDevice.get()) main.postDelayed(abandonOpen, 500L)
        handler?.post { closeCamera() }
        scope.cancel()
    }

    private fun open() {
        if (stopped) return abandonOpen.run()
        try {
            val manager = checkNotNull(app.getSystemService(CameraManager::class.java))
            lens = manager.qrLens()
            if (stopped) return abandonOpen.run()
            if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                awaitingDevice.set(false)
                return fail()
            }
            manager.openCamera(lens.id, events.callback, main)
        } catch (_: Exception) {
            awaitingDevice.set(false)
            fail()
        }
    }

    @Suppress("DEPRECATION")
    override fun onOpened(camera: CameraDevice) {
        if (!awaitingDevice.compareAndSet(true, false) || closing) {
            runCatching { camera.close() }
            return
        }
        device = camera
        if (stopped) return closeCamera()
        try {
            val size = lens.size
            texture.setDefaultBufferSize(size.width, size.height)
            val output = Surface(texture)
            surface = output
            val images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader = images
            images.setOnImageAvailableListener(this, handler)
            camera.createCaptureSession(listOf(output, images.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (stopped) {
                        runCatching { configured.close() }
                        return
                    }
                    session = configured
                    main.post { preview.ready(this@QrStream, lens) }
                    repeatPreview()
                }

                override fun onConfigureFailed(configured: CameraCaptureSession) = fail()
            }, handler)
        } catch (_: Exception) { fail() }
    }

    private fun repeatPreview() {
        try {
            val request = checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(checkNotNull(surface))
                addTarget(checkNotNull(reader).surface)
                lens.focus?.let { set(CaptureRequest.CONTROL_AF_MODE, it) }
                if (lens.flash) {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.FLASH_MODE, if (light) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                }
                if (Build.VERSION.SDK_INT >= 31 && lens.disableAutoRotation) {
                    set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                }
            }.build()
            checkNotNull(session).setRepeatingRequest(request, null, handler)
        } catch (_: Exception) { fail() }
    }

    override fun onImageAvailable(images: ImageReader) {
        if (stopped) return
        try {
            images.acquireLatestImage()?.use { frame ->
                val view = viewport ?: return
                val now = SystemClock.elapsedRealtime()
                if (decoding.get() || now - lastAnalysis < 90L) return
                val visible = view.crop
                val valid = frame.cropRect
                val crop = QrCrop(maxOf(visible.left, valid.left), maxOf(visible.top, valid.top),
                    minOf(visible.right, valid.right), minOf(visible.bottom, valid.bottom))
                if (crop.width < 21 || crop.height < 21) return
                val y = frame.planes[0]
                val count = crop.width * crop.height
                if (buffer.size < count) buffer = ByteArray(count)
                val pixels = buffer
                if (!crop.copyY(y.buffer, y.rowStride, y.pixelStride, pixels)) return
                receivedFrame = true
                lastAnalysis = now
                decoding.set(true)
                scope.launch {
                    try {
                        if (stopped || viewport !== view) return@launch
                        val code = decodeQrFrame(pixels, crop) ?: return@launch
                        if (!stopped && viewport === view) main.post { preview.detected(this@QrStream, view, code) }
                    } finally { decoding.set(false) }
                }
            }
        } catch (_: Exception) { fail() }
    }

    override fun onDisconnected(camera: CameraDevice) {
        // Some open failures both throw synchronously and enqueue onError.
        if (closing || device == null && !awaitingDevice.compareAndSet(true, false)) {
            runCatching { camera.close() }
            return
        }
        device = camera
        fail()
    }

    override fun onError(camera: CameraDevice, error: Int) = onDisconnected(camera)

    override fun onClosed(camera: CameraDevice) {
        done.complete(Unit)
    }

    private fun fail() {
        if (!stopped) main.post { preview.failed(this) }
        stopped = true
        closeCamera()
    }

    private fun closeCamera() {
        if (awaitingDevice.get() || closing) return
        closing = true
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        val camera = device
        // Prefer onClosed, but do not strand the next scan if a driver omits it.
        if (camera == null || runCatching { camera.close() }.isFailure) done.complete(Unit)
        else handler?.postDelayed({ done.complete(Unit) }, 1_500L)
        runCatching { reader?.close() }
        runCatching { surface?.release() }
    }
}
