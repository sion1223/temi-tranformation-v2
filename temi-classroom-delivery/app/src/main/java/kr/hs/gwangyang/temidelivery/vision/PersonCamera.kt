package kr.hs.gwangyang.temidelivery.vision

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.abs

data class PersonFrame(
    val bitmap: Bitmap,
    val people: List<TrackedPerson>,
    val capturedAtMillis: Long,
    val inferenceMillis: Long,
    val processingMillis: Long = inferenceMillis,
    val fov: CameraFov? = null,
)

/** Camera and inference stay on one worker; frames never leave this device or get saved. */
class PersonCamera(
    private val context: Context,
    private val tracker: PersonTracker,
    private val onFrame: (PersonFrame) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("person-camera").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var detector: ObjectDetector? = null
    private var lastFrameAt = -1_000L
    private var rotationDegrees = 0
    private var fov: CameraFov? = null

    @SuppressLint("MissingPermission")
    fun start() = worker.post {
        if (closed) return@post
        runCatching {
            detector = ObjectDetector.createFromOptions(context, ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                .setScoreThreshold(PersonTracker.MIN_SCORE)
                .setCategoryAllowlist(listOf("person"))
                .setMaxResults(10)
                .build())
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
            } ?: manager.cameraIdList.firstOrNull() ?: error("사용 가능한 카메라가 없습니다.")
            val characteristics = manager.getCameraCharacteristics(cameraId)
            rotationDegrees = characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
            val sizes = characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                ?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val size = sizes.minByOrNull { abs(it.width - 640) + abs(it.height - 480) }
                ?: error("카메라에서 영상 분석 형식을 제공하지 않습니다.")
            fov = cameraFov(characteristics, size.width, size.height, rotationDegrees)
            Log.i(TAG, "Opening camera=$cameraId ${size.width}x${size.height} rotation=$rotationDegrees " +
                "fov=${fov?.let { "%.1f°x%.1f°".format(Math.toDegrees(it.horizontalRadians), Math.toDegrees(it.verticalRadians)) }} " +
                "model=EfficientDet-Lite0 int8")
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener(::processImage, worker)
            }
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (closed) { device.close(); return }
                    camera = device
                    configure(device)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    fail("카메라 연결이 끊겼습니다. 사람 찾기를 다시 켜 주세요.")
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    fail("카메라를 열지 못했습니다(코드 $error). 다른 카메라 사용 기능을 확인해 주세요.")
                }
            }, worker)
        }.onFailure { fail(it.message ?: "사람 탐지 준비에 실패했습니다.") }
    }

    @Suppress("DEPRECATION")
    private fun configure(device: CameraDevice) {
        runCatching {
            val surface = checkNotNull(reader).surface
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closed) { configured.close(); return }
                    session = configured
                    runCatching {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }.build()
                        configured.setRepeatingRequest(request, null, worker)
                    }.onFailure { fail(it.message ?: "카메라 영상을 시작하지 못했습니다.") }
                }
                override fun onConfigureFailed(configured: CameraCaptureSession) {
                    configured.close()
                    fail("카메라 영상 구성을 지원하지 않습니다.")
                }
            }, worker)
        }.onFailure { fail(it.message ?: "카메라 구성에 실패했습니다.") }
    }

    private fun processImage(source: ImageReader) {
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (closed || now - lastFrameAt < 200L) return
            lastFrameAt = now
            val raw = image.toBitmap()
            val bitmap = if (rotationDegrees == 0) raw else Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true,
            ).also { if (it !== raw) raw.recycle() }
            val mpImage = BitmapImageBuilder(bitmap).build()
            val inferenceStarted = SystemClock.elapsedRealtime()
            // MPImage owns and recycles its bitmap on close. Preview needs its own copy.
            val preview: Bitmap
            val result = try {
                val detected = checkNotNull(detector).detect(mpImage)
                preview = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                detected
            } finally { mpImage.close() }
            val inferenceMillis = SystemClock.elapsedRealtime() - inferenceStarted
            val boxes = result.detections().mapNotNull { detection ->
                val category = detection.categories().firstOrNull { it.categoryName() == "person" } ?: return@mapNotNull null
                val b = detection.boundingBox()
                PersonBox(
                    (b.left / preview.width).coerceIn(0f, 1f), (b.top / preview.height).coerceIn(0f, 1f),
                    (b.right / preview.width).coerceIn(0f, 1f), (b.bottom / preview.height).coerceIn(0f, 1f), category.score(),
                )
            }
            val people = tracker.update(boxes.map { it.copy(appearance = appearance(preview, it)) }, now)
            val frame = PersonFrame(preview, people, now, inferenceMillis, SystemClock.elapsedRealtime() - now, fov)
            main.post { if (!closed) onFrame(frame) }
        } catch (error: Exception) {
            fail(error.message ?: "사람 탐지 중 오류가 발생했습니다.")
        } finally { image.close() }
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        main.post { if (!closed) onError(message) }
    }

    override fun close() {
        if (closed) return
        closed = true
        worker.post {
            runCatching { session?.stopRepeating() }
            runCatching { session?.close() }
            runCatching { camera?.close() }
            runCatching { reader?.close() }
            runCatching { detector?.close() }
            thread.quitSafely()
        }
    }

    private fun Image.toBitmap(): Bitmap {
        val imageWidth = width
        val imageHeight = height
        val colors = IntArray(imageWidth * imageHeight)
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        // Copy each direct camera buffer once. Per-pixel ByteBuffer.get() crosses
        // the native boundary almost a million times per frame on this robot.
        val yBytes = ByteArray(yPlane.buffer.remaining()).also { yPlane.buffer.duplicate().get(it) }
        val uBytes = ByteArray(uPlane.buffer.remaining()).also { uPlane.buffer.duplicate().get(it) }
        val vBytes = ByteArray(vPlane.buffer.remaining()).also { vPlane.buffer.duplicate().get(it) }
        val yRow = yPlane.rowStride
        val uRow = uPlane.rowStride
        val vRow = vPlane.rowStride
        val yPixel = yPlane.pixelStride
        val uPixel = uPlane.pixelStride
        val vPixel = vPlane.pixelStride
        for (row in 0 until imageHeight) for (col in 0 until imageWidth) {
            val y = (yBytes[row * yRow + col * yPixel].toInt() and 255) - 16
            val u = (uBytes[(row / 2) * uRow + (col / 2) * uPixel].toInt() and 255) - 128
            val v = (vBytes[(row / 2) * vRow + (col / 2) * vPixel].toInt() and 255) - 128
            val luminance = 1192 * y.coerceAtLeast(0)
            val r = ((luminance + 1634 * v) shr 10).coerceIn(0, 255)
            val g = ((luminance - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
            val b = ((luminance + 2066 * u) shr 10).coerceIn(0, 255)
            colors[row * imageWidth + col] = (255 shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(colors, imageWidth, imageHeight, Bitmap.Config.ARGB_8888)
    }

    private fun appearance(bitmap: Bitmap, box: PersonBox): List<Float> {
        val bins = FloatArray(12)
        var samples = 0
        val left = ((box.left + (box.right - box.left) * .25f) * bitmap.width).toInt()
        val right = ((box.right - (box.right - box.left) * .25f) * bitmap.width).toInt()
        val top = ((box.top + (box.bottom - box.top) * .25f) * bitmap.height).toInt()
        val bottom = ((box.top + (box.bottom - box.top) * .7f) * bitmap.height).toInt()
        for (y in top until bottom step 8) for (x in left until right step 8) {
            val pixel = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
            bins[((pixel shr 16) and 255) / 64]++
            bins[4 + ((pixel shr 8) and 255) / 64]++
            bins[8 + (pixel and 255) / 64]++
            samples++
        }
        return if (samples == 0) emptyList() else bins.map { it / (samples * 3f) }
    }

    /**
     * Pinhole FOV of the analysed stream from the sensor size and focal length, accounting for
     * the stream's aspect crop and the upright rotation. Null when the values are implausible.
     */
    private fun cameraFov(characteristics: CameraCharacteristics, width: Int, height: Int, rotation: Int): CameraFov? {
        val sensor = characteristics[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE] ?: return null
        val focal = characteristics[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return null
        if (focal <= 0f || sensor.width <= 0f || sensor.height <= 0f || width <= 0 || height <= 0) return null
        val streamAspect = width.toDouble() / height
        val sensorAspect = sensor.width.toDouble() / sensor.height
        val (usedWidth, usedHeight) = if (streamAspect < sensorAspect) {
            sensor.height * streamAspect to sensor.height.toDouble()
        } else {
            sensor.width.toDouble() to sensor.width / streamAspect
        }
        val across = 2 * kotlin.math.atan(usedWidth / (2 * focal))
        val down = 2 * kotlin.math.atan(usedHeight / (2 * focal))
        val upright = if (rotation % 180 == 0) CameraFov(across, down) else CameraFov(down, across)
        return upright.takeIf { it.valid }
    }

    companion object {
        const val TAG = "PersonDetection"
        const val MODEL_ASSET = "vision/efficientdet_lite0_int8.tflite"
    }
}
