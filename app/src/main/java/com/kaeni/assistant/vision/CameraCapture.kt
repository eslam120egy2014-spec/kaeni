package com.kaeni.assistant.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * One-shot, headless still capture with Camera2: no preview UI, no file.
 * The JPEG lives only in memory and is handed back to the caller
 * (typically to [com.kaeni.assistant.ai.GeminiVision.describe]).
 *
 * Hard Android limit — read before wiring this into KaeniService:
 * camera access is a while-in-use permission. An app in the background
 * cannot open the camera: on Android 9+ the open fails / the feed is
 * cut, and a foreground service only keeps camera access if it runs
 * with `foregroundServiceType="camera"` (Android 14+ also requires the
 * CAMERA permission to be granted and the service to have been started
 * while the app was visible). KaeniService today is a *microphone*
 * foreground service, which does NOT grant camera access. So the
 * caller must invoke [captureJpeg] while the face (MainActivity) is in
 * the foreground — e.g. bring the face forward, then capture — with
 * the CAMERA runtime permission already granted.
 * Called from the background it simply returns null; it never throws
 * and never shows UI or a permission dialog.
 */
object CameraCapture {

    /** Whole open → warm-up → still → close budget. */
    private const val CAPTURE_TIMEOUT_MS = 8_000L

    /** Bounded wait for pending Camera2 callbacks after timeout/cancel. */
    private const val SETTLE_GRACE_MS = 3_000L

    /** Long edge we aim for: enough to read a paper, cheap to upload. */
    private const val TARGET_LONG_EDGE = 1280

    /** Never pick a still larger than this long edge if a smaller one fits. */
    private const val MAX_LONG_EDGE = 1920

    private const val JPEG_QUALITY = 80

    /** Let AE/AF settle at least this long, even if they report converged. */
    private const val MIN_WARMUP_MS = 350L

    /** Fire the still after this long even if AE/AF never report converged. */
    private const val MAX_WARMUP_MS = 1_500L

    // One capture at a time: a second concurrent call gets null instead
    // of fighting over the same camera device.
    private val captureMutex = Mutex()

    private data class RawCapture(val jpeg: ByteArray, val orientationDegrees: Int)

    private data class CameraChoice(
        val cameraId: String,
        val jpegSize: Size,
        val previewSize: Size?,
        val sensorOrientation: Int,
        val isBackFacing: Boolean
    )

    /**
     * Captures one rear-camera JPEG (~1280px long edge, physically
     * rotated upright for the current display rotation).
     *
     * @return JPEG bytes in memory, or null on missing permission,
     * background restriction, busy/absent camera, timeout, or any
     * Camera2 failure. All camera resources are closed before return.
     */
    /**
     * Tracks whether every pending Camera2 callback has resolved.
     * The capture mutex must not be released while an openCamera /
     * createCaptureSession callback is still outstanding: after a
     * timeout the device can still arrive via onOpened, and a second
     * capture starting then would fight over the same camera.
     */
    private class ResourceState {
        val settled = CompletableDeferred<Unit>()
        @Volatile var pendingOpen = false
        @Volatile var pendingConfigure = false
        @Volatile var deviceObtained = false
        @Volatile var deviceClosed = false
        @Volatile var finished = false

        @Synchronized
        fun maybeSettle() {
            if (finished && !pendingOpen && !pendingConfigure &&
                (!deviceObtained || deviceClosed)
            ) {
                settled.complete(Unit)
            }
        }
    }

    suspend fun captureJpeg(context: Context): ByteArray? {
        val appContext = context.applicationContext
        if (appContext.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        if (!captureMutex.tryLock()) return null
        val state = ResourceState()
        var raw: RawCapture? = null
        try {
            raw = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                captureRaw(appContext, state)
            }
        } catch (e: CancellationException) {
            // Wait (bounded) for the camera to actually close before
            // releasing the mutex, even when the caller cancelled.
            withContext(NonCancellable) {
                withTimeoutOrNull(SETTLE_GRACE_MS) { state.settled.await() }
            }
            captureMutex.unlock()
            throw e
        } catch (_: Exception) {
            raw = null
        }
        // Timeout or failure may leave an open/configure callback
        // outstanding; hold the mutex until it settles (bounded, so a
        // wedged HAL cannot lock captures forever).
        withTimeoutOrNull(SETTLE_GRACE_MS) { state.settled.await() }
        captureMutex.unlock()

        val captured = raw ?: return null
        // Decode/rotate/re-encode off the camera thread so the
        // vision model sees upright pixels (EXIF orientation alone
        // is not honoured by every pipeline). Outside the mutex:
        // the camera is already closed by now.
        return try {
            withContext(Dispatchers.Default) {
                rotateUpright(captured.jpeg, captured.orientationDegrees)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // MissingPermission: checked in captureJpeg. DEPRECATION: the list
    // overload of createCaptureSession, needed for minSdk 26.
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun captureRaw(context: Context, state: ResourceState): RawCapture? =
        suspendCancellableCoroutine { cont ->
            val thread = HandlerThread("kaeni-camera").apply { start() }
            val handler = Handler(thread.looper)

            val finished = AtomicBoolean(false)
            val stillRequested = AtomicBoolean(false)

            var reader: ImageReader? = null
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var previewTexture: SurfaceTexture? = null
            var previewSurface: Surface? = null
            var jpegOrientation = 0
            var warmupStartedAtMs = 0L
            var warmupFallback: Runnable? = null

            fun cleanup() {
                // Only our own fallback timer: removing every message
                // could drop a queued onOpened/onConfigured and leak
                // the camera device it was about to hand us.
                warmupFallback?.let { handler.removeCallbacks(it) }
                runCatching { session?.close() }
                runCatching { device?.close() }
                runCatching { reader?.close() }
                runCatching { previewSurface?.release() }
                runCatching { previewTexture?.release() }
                // Grace period: if timeout/cancellation hit while the
                // camera was still opening, onOpened/onConfigured can
                // still arrive on this thread and close what they got
                // (they check `finished`) instead of leaking the device.
                handler.postDelayed({ runCatching { thread.quitSafely() } }, 2_000L)
            }

            fun finish(result: RawCapture?) {
                if (!finished.compareAndSet(false, true)) return
                state.finished = true
                cleanup()
                state.maybeSettle()
                if (cont.isActive) cont.resume(result)
            }

            cont.invokeOnCancellation {
                // Timeout or caller cancellation: close everything so
                // the camera (and its privacy indicator) is released.
                // captureJpeg keeps the mutex until `state` settles,
                // so a late onOpened cannot collide with a new capture.
                if (finished.compareAndSet(false, true)) {
                    state.finished = true
                    cleanup()
                    state.maybeSettle()
                }
            }

            try {
                val manager = context.getSystemService(CameraManager::class.java)
                    ?: return@suspendCancellableCoroutine finish(null)
                val choice = chooseCamera(manager)
                    ?: return@suspendCancellableCoroutine finish(null)

                jpegOrientation = jpegOrientationDegrees(
                    context = context,
                    sensorOrientation = choice.sensorOrientation,
                    isBackFacing = choice.isBackFacing
                )

                val imageReader = ImageReader.newInstance(
                    choice.jpegSize.width,
                    choice.jpegSize.height,
                    ImageFormat.JPEG,
                    2
                )
                reader = imageReader
                imageReader.setOnImageAvailableListener({ r ->
                    val image = runCatching { r.acquireLatestImage() }.getOrNull()
                    if (image == null) {
                        if (stillRequested.get()) finish(null)
                        return@setOnImageAvailableListener
                    }
                    try {
                        if (!stillRequested.get()) return@setOnImageAvailableListener
                        val buffer = image.planes.firstOrNull()?.buffer
                        if (buffer == null) {
                            finish(null)
                            return@setOnImageAvailableListener
                        }
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        finish(
                            if (bytes.isEmpty()) null
                            else RawCapture(bytes, jpegOrientation)
                        )
                    } catch (_: Exception) {
                        finish(null)
                    } finally {
                        runCatching { image.close() }
                    }
                }, handler)

                // Dummy preview surface (never shown): gives AE/AF frames
                // to converge on before the still, without any UI.
                val surfaces = mutableListOf(imageReader.surface)
                choice.previewSize?.let { size ->
                    val texture = SurfaceTexture(0).apply {
                        setDefaultBufferSize(size.width, size.height)
                    }
                    previewTexture = texture
                    val surface = Surface(texture)
                    previewSurface = surface
                    surfaces.add(surface)
                }

                fun fireStill() {
                    if (finished.get() || !stillRequested.compareAndSet(false, true)) return
                    val cam = device ?: return finish(null)
                    val activeSession = session ?: return finish(null)
                    try {
                        runCatching { activeSession.stopRepeating() }
                        val request = cam.createCaptureRequest(
                            CameraDevice.TEMPLATE_STILL_CAPTURE
                        ).apply {
                            addTarget(imageReader.surface)
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )
                            set(
                                CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON
                            )
                            set(
                                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
                            )
                            set(
                                CaptureRequest.FLASH_MODE,
                                CaptureRequest.FLASH_MODE_OFF
                            )
                            set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY.toByte())
                            set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        }.build()
                        activeSession.capture(
                            request,
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureFailed(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    failure: CaptureFailure
                                ) {
                                    finish(null)
                                }
                            },
                            handler
                        )
                    } catch (_: Exception) {
                        finish(null)
                    }
                }

                state.pendingOpen = true
                manager.openCamera(
                    choice.cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            state.pendingOpen = false
                            state.deviceObtained = true
                            device = camera
                            if (finished.get()) {
                                runCatching { camera.close() }
                                state.maybeSettle()
                                return
                            }
                            try {
                                state.pendingConfigure = true
                                camera.createCaptureSession(
                                    surfaces,
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(
                                            captureSession: CameraCaptureSession
                                        ) {
                                            state.pendingConfigure = false
                                            session = captureSession
                                            if (finished.get()) {
                                                runCatching { captureSession.close() }
                                                state.maybeSettle()
                                                return
                                            }
                                            val dummy = previewSurface
                                            if (dummy == null) {
                                                // No preview sizes on this
                                                // device: shoot directly.
                                                fireStill()
                                                return
                                            }
                                            warmupStartedAtMs =
                                                System.currentTimeMillis()
                                            // Fallback if AE/AF states
                                            // never report convergence.
                                            val fallback = Runnable { fireStill() }
                                            warmupFallback = fallback
                                            handler.postDelayed(
                                                fallback,
                                                MAX_WARMUP_MS
                                            )
                                            try {
                                                val preview = camera
                                                    .createCaptureRequest(
                                                        CameraDevice.TEMPLATE_PREVIEW
                                                    ).apply {
                                                        addTarget(dummy)
                                                        set(
                                                            CaptureRequest.CONTROL_AF_MODE,
                                                            CaptureRequest
                                                                .CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                                        )
                                                        set(
                                                            CaptureRequest.CONTROL_AE_MODE,
                                                            CaptureRequest.CONTROL_AE_MODE_ON
                                                        )
                                                    }.build()
                                                captureSession.setRepeatingRequest(
                                                    preview,
                                                    object :
                                                        CameraCaptureSession.CaptureCallback() {
                                                        override fun onCaptureCompleted(
                                                            session: CameraCaptureSession,
                                                            request: CaptureRequest,
                                                            result: TotalCaptureResult
                                                        ) {
                                                            val elapsed =
                                                                System.currentTimeMillis() -
                                                                    warmupStartedAtMs
                                                            if (elapsed < MIN_WARMUP_MS) return
                                                            val ae = result.get(
                                                                CaptureResult.CONTROL_AE_STATE
                                                            )
                                                            val af = result.get(
                                                                CaptureResult.CONTROL_AF_STATE
                                                            )
                                                            val aeReady = ae == null ||
                                                                ae == CaptureResult
                                                                    .CONTROL_AE_STATE_CONVERGED ||
                                                                ae == CaptureResult
                                                                    .CONTROL_AE_STATE_FLASH_REQUIRED ||
                                                                ae == CaptureResult
                                                                    .CONTROL_AE_STATE_LOCKED
                                                            val afReady = af == null ||
                                                                af == CaptureResult
                                                                    .CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                                                                af == CaptureResult
                                                                    .CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                                                af == CaptureResult
                                                                    .CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                                                            if (aeReady && afReady) fireStill()
                                                        }

                                                        override fun onCaptureFailed(
                                                            session: CameraCaptureSession,
                                                            request: CaptureRequest,
                                                            failure: CaptureFailure
                                                        ) {
                                                            // Preview hiccup:
                                                            // still try the shot.
                                                            fireStill()
                                                        }
                                                    },
                                                    handler
                                                )
                                            } catch (_: Exception) {
                                                fireStill()
                                            }
                                        }

                                        override fun onConfigureFailed(
                                            captureSession: CameraCaptureSession
                                        ) {
                                            state.pendingConfigure = false
                                            runCatching { captureSession.close() }
                                            finish(null)
                                        }
                                    },
                                    handler
                                )
                            } catch (_: Exception) {
                                state.pendingConfigure = false
                                finish(null)
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            state.deviceClosed = true
                            state.pendingOpen = false
                            state.pendingConfigure = false
                            runCatching { camera.close() }
                            finish(null)
                            state.maybeSettle()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            // Includes ERROR_CAMERA_IN_USE and the
                            // background-access refusals.
                            state.deviceClosed = true
                            state.pendingOpen = false
                            state.pendingConfigure = false
                            runCatching { camera.close() }
                            finish(null)
                            state.maybeSettle()
                        }

                        override fun onClosed(camera: CameraDevice) {
                            state.deviceClosed = true
                            state.pendingOpen = false
                            state.pendingConfigure = false
                            state.maybeSettle()
                        }
                    },
                    handler
                )
            } catch (_: SecurityException) {
                state.pendingOpen = false
                finish(null)
            } catch (_: CameraAccessException) {
                state.pendingOpen = false
                finish(null)
            } catch (_: Exception) {
                state.pendingOpen = false
                finish(null)
            }
        }

    /**
     * Best rear camera by capability, or null. There is deliberately
     * NO front-camera fallback: «إيه اللي قدامك» answered from the
     * selfie camera would describe the wrong side of the phone
     * without saying so. Among rear cameras, prefer a
     * backward-compatible logical camera with preview sizes (AE/AF
     * warm-up) and a fuller hardware level over the first id in the
     * list, which on multi-camera phones can be a depth/auxiliary
     * lens with poor stills.
     */
    private fun chooseCamera(manager: CameraManager): CameraChoice? {
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        var best: CameraChoice? = null
        var bestScore = Int.MIN_VALUE
        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }
                .getOrNull() ?: continue
            if (chars.get(CameraCharacteristics.LENS_FACING) !=
                CameraCharacteristics.LENS_FACING_BACK
            ) {
                continue
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: continue
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
                ?.filter { it.width > 0 && it.height > 0 }
                .orEmpty()
            if (jpegSizes.isEmpty()) continue
            val previewSize = pickPreviewSize(
                map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            )
            val capabilities = chars.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
            )?.toSet().orEmpty()
            var score = 0
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
                in capabilities
            ) {
                score += 4
            }
            if (previewSize != null) score += 2
            if (jpegSizes.any {
                    maxOf(it.width, it.height) in TARGET_LONG_EDGE..MAX_LONG_EDGE
                }
            ) {
                score += 2
            }
            when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> score += 1
                else -> Unit
            }
            // A depth-only auxiliary camera is a last resort.
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT
                in capabilities &&
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
                !in capabilities
            ) {
                score -= 4
            }
            if (score > bestScore) {
                bestScore = score
                best = CameraChoice(
                    cameraId = id,
                    jpegSize = pickJpegSize(jpegSizes),
                    previewSize = previewSize,
                    sensorOrientation = chars.get(
                        CameraCharacteristics.SENSOR_ORIENTATION
                    ) ?: 0,
                    isBackFacing = true
                )
            }
        }
        return best
    }

    /**
     * Smallest area whose long edge reaches [TARGET_LONG_EDGE] without
     * exceeding [MAX_LONG_EDGE]; if every size overshoots, the smallest
     * of those; if none reaches the target, the largest available.
     */
    private fun pickJpegSize(sizes: List<Size>): Size {
        fun longEdge(s: Size) = maxOf(s.width, s.height)
        fun area(s: Size) = s.width.toLong() * s.height.toLong()
        val inRange = sizes.filter { longEdge(it) in TARGET_LONG_EDGE..MAX_LONG_EDGE }
        if (inRange.isNotEmpty()) return inRange.minByOrNull { area(it) }!!
        val above = sizes.filter { longEdge(it) > MAX_LONG_EDGE }
        if (above.isNotEmpty()) return above.minByOrNull { area(it) }!!
        return sizes.maxByOrNull { area(it) }!!
    }

    /** Small preview for AE/AF only; capped so warm-up stays cheap. */
    private fun pickPreviewSize(sizes: List<Size>): Size? {
        val usable = sizes.filter { it.width > 0 && it.height > 0 }
        if (usable.isEmpty()) return null
        fun longEdge(s: Size) = maxOf(s.width, s.height)
        fun area(s: Size) = s.width.toLong() * s.height.toLong()
        val capped = usable.filter { longEdge(it) <= 1280 }
        return if (capped.isNotEmpty()) {
            capped.maxByOrNull { area(it) }
        } else {
            usable.minByOrNull { area(it) }
        }
    }

    /** Standard Camera2 JPEG orientation for the current display rotation. */
    private fun jpegOrientationDegrees(
        context: Context,
        sensorOrientation: Int,
        isBackFacing: Boolean
    ): Int {
        @Suppress("DEPRECATION") // defaultDisplay: works from a service context
        val rotation = runCatching {
            context.getSystemService(WindowManager::class.java)
                ?.defaultDisplay?.rotation
        }.getOrNull() ?: Surface.ROTATION_0
        val deviceDegrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (isBackFacing) {
            (sensorOrientation - deviceDegrees + 360) % 360
        } else {
            (sensorOrientation + deviceDegrees) % 360
        }
    }

    /**
     * Physically rotates the JPEG upright and re-encodes at
     * [JPEG_QUALITY]. On any decode/encode problem the original bytes
     * are returned unchanged (their EXIF orientation was already set).
     */
    private fun rotateUpright(jpeg: ByteArray, orientationDegrees: Int): ByteArray {
        if (orientationDegrees % 360 == 0) return jpeg
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        }.getOrNull() ?: return jpeg
        var rotated: Bitmap? = null
        return try {
            val matrix = Matrix().apply { postRotate(orientationDegrees.toFloat()) }
            val rotatedBitmap = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
            rotated = rotatedBitmap
            val out = ByteArrayOutputStream()
            if (rotatedBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                out.toByteArray().takeIf { it.isNotEmpty() } ?: jpeg
            } else {
                jpeg
            }
        } catch (_: Exception) {
            jpeg
        } catch (_: OutOfMemoryError) {
            jpeg
        } finally {
            val r = rotated
            if (r != null && r !== bitmap) r.recycle()
            bitmap.recycle()
        }
    }
}
