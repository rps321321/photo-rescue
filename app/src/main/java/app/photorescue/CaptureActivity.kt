package app.photorescue

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import app.photorescue.core.Album
import app.photorescue.core.Frame
import app.photorescue.core.ImageCheck
import app.photorescue.core.Item
import app.photorescue.core.Library
import app.photorescue.core.Role
import app.photorescue.core.Shot
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val PREF_BURST = "burst"
const val DEFAULT_BURST = 5
const val MIN_FREE = 300_000_000L
private val SHUTTER_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)

@OptIn(ExperimentalCamera2Interop::class)
class CaptureActivity : AppCompatActivity(), SensorEventListener {
    private lateinit var album: Album
    private var item: Item? = null // null = the next shot starts a new photo
    private var role = Role.FRONT
    private var page = 1
    private var nextNumber = 1
    private var fixedItem = false
    private var lastShot: Shot? = null

    private var camera: Camera? = null
    private lateinit var capture: ImageCapture
    private var focusPoint: Pair<Float, Float>? = null
    private var busy = false
    private var motion = 0f
    private val gravity = FloatArray(3)

    private val preview by lazy { findViewById<PreviewView>(R.id.preview) }
    private val message by lazy { findViewById<TextView>(R.id.message) }
    private val review by lazy { findViewById<View>(R.id.review) }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else MaterialAlertDialogBuilder(this).setMessage("Photo Rescue needs the camera to scan photos.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                finish()
            }.setNegativeButton("Close") { _, _ -> finish() }.setCancelable(false).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        album = library.album(intent.getStringExtra(EXTRA_ALBUM).orEmpty()) ?: return finish()
        setContentView(R.layout.activity_capture)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Resume at the page most recently worked on.
        page = library.lastPage(album)
        intent.getStringExtra(EXTRA_ITEM)?.let { name ->
            item = library.loadItem(File(album.dir, name)) ?: return finish()
            fixedItem = true
            page = item!!.page
        }
        renumber()
        wireButtons()
        if (fixedItem) chooseRole()
        onBackPressedDispatcher.addCallback(this) {
            when {
                busy -> Unit
                review.visibility == View.VISIBLE -> keep()
                else -> finish()
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireButtons() {
        button(R.id.shutter).setOnClickListener { shoot(overview = false) }
        button(R.id.overview).setOnClickListener { shoot(overview = true) }
        button(R.id.page).setOnClickListener { if (!busy) { page++; renumber() } }
        findViewById<View>(R.id.title).setOnClickListener {
            if (!busy && item == null) askText("Go to page", "$page", number = true) { t ->
                t.toIntOrNull()?.takeIf { it in 1..999 }?.let { page = it; renumber() }
            }
        }
        button(R.id.burst).setOnClickListener {
            val next = when (burst()) { 3 -> 5; 5 -> 8; else -> 3 }
            prefs().edit().putInt(PREF_BURST, next).apply()
            updateTitle()
        }
        button(R.id.exposure).setOnClickListener { stepExposure() }
        button(R.id.keep).setOnClickListener { keep() }
        button(R.id.retake).setOnClickListener { retake() }
        button(R.id.addBack).setOnClickListener { addTo(Role.BACK) }
        button(R.id.addAngle).setOnClickListener { addTo(Role.ANGLE) }
        button(R.id.addPart).setOnClickListener { addTo(Role.PART) }
        preview.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP && !busy) {
                focusPoint = e.x to e.y
                lifecycleScope.launch { focus(); flash("Will focus where you tapped") }
            }
            true
        }
    }

    private fun button(id: Int) = findViewById<Button>(id)
    private fun burst() = prefs().getInt(PREF_BURST, DEFAULT_BURST)

    private fun renumber() {
        nextNumber = library.newItem(album, page, false).number
        updateTitle()
    }

    private fun updateTitle() {
        val current = item
        findViewById<TextView>(R.id.title).text =
            if (current == null) "Page $page · photo $nextNumber" else "${current.label} · ${Role.label(role).lowercase()}"
        button(R.id.burst).text = "${burst()} frames"
        button(R.id.overview).isEnabled = current == null
        button(R.id.page).isEnabled = current == null
        val state = camera?.cameraInfo?.exposureState
        val ev = state?.let { it.exposureCompensationIndex * it.exposureCompensationStep.toFloat() } ?: 0f
        button(R.id.exposure).text = when { ev > 0.1f -> "Brighter"; ev < -0.1f -> "Darker"; else -> "Normal light" }
    }

    private fun chooseRole() {
        val roles = listOf(Role.FRONT, Role.BACK, Role.ANGLE, Role.PART)
        MaterialAlertDialogBuilder(this).setTitle("What are you adding?")
            .setItems(roles.map { Role.label(it) }.toTypedArray()) { _, i -> role = roles[i]; updateTitle() }
            .setOnCancelListener { finish() }.show()
    }

    private fun startCamera() = lifecycleScope.launch {
        try {
            val provider = ProcessCameraProvider.getInstance(this@CaptureActivity).await()
            val fourByThree = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            capture = ImageCapture.Builder()
                // Not MAXIMIZE_QUALITY: that mode refocuses before every frame and would break our focus lock.
                // Quality comes from the full resolution and JPEG 100 set below.
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setJpegQuality(100)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .setTargetRotation(Surface.ROTATION_0)
                .setResolutionSelector(
                    ResolutionSelector.Builder().setAspectRatioStrategy(fourByThree)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE).build(),
                ).build()
            val view = Preview.Builder().setTargetRotation(Surface.ROTATION_0)
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(fourByThree).build()).build()
            preview.scaleType = PreviewView.ScaleType.FIT_CENTER // show exactly what will be saved
            view.surfaceProvider = preview.surfaceProvider
            provider.unbindAll()
            camera = provider.bindToLifecycle(this@CaptureActivity, CameraSelector.DEFAULT_BACK_CAMERA, view, capture)
            updateTitle()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) }
    }

    private fun stepExposure() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (busy || !state.isExposureCompensationSupported) return
        val step = (0.7f / state.exposureCompensationStep.toFloat()).roundToInt().coerceAtLeast(1)
        val next = when { state.exposureCompensationIndex == 0 -> -step; state.exposureCompensationIndex < 0 -> step; else -> 0 }
        lifecycleScope.launch {
            runCatching { cam.cameraControl.setExposureCompensationIndex(next.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)).await() }
            updateTitle()
        }
    }

    /** Focuses once and holds it, so every frame in the burst matches. */
    private suspend fun focus(): Boolean {
        val cam = camera ?: return false
        val (x, y) = focusPoint ?: (preview.width / 2f to preview.height / 2f)
        val action = FocusMeteringAction.Builder(preview.meteringPointFactory.createPoint(x, y)).disableAutoCancel().build()
        return withTimeoutOrNull(6000) { runCatching { cam.cameraControl.startFocusAndMetering(action).await().isFocusSuccessful }.getOrDefault(false) } ?: false
    }

    private suspend fun lockExposure(locked: Boolean) {
        val cam = camera ?: return
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val options = CaptureRequestOptions.Builder()
        if (locked && info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (locked && info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        withTimeoutOrNull(2000) { runCatching { Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build()).await() } }
    }

    private suspend fun takeFrame(): ByteArray = suspendCancellableCoroutine { waiting ->
        capture.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bytes = image.use { val b = it.planes[0].buffer; b.rewind(); ByteArray(b.remaining()).also(b::get) }
                    if (waiting.isActive) waiting.resume(bytes)
                }
                override fun onError(e: ImageCaptureException) { if (waiting.isActive) waiting.resumeWithException(e) }
            },
        )
    }

    private fun shoot(overview: Boolean) {
        if (busy || camera == null) return
        if (freeBytes() < MIN_FREE) return showError(IOException("The phone is almost full. Copy your photos to an SD card or PC and free some space first."))
        setBusy(true)
        lifecycleScope.launch {
            var target = item
            val stamp = Library.stamp()
            val frames = mutableListOf<Frame>()
            var failure: Exception? = null
            var focused = false
            try {
                flash("Hands off the phone…", keep = true)
                delay(2000)
                focused = focus()
                delay(400) // let exposure and white balance settle on the metered area
                lockExposure(true)
                withTimeoutOrNull(3000) { while (motion > 0.12f) delay(50) }
                target = target ?: withContext(Dispatchers.IO) { library.newItem(album, page, overview) }
                val total = if (overview) 2 else burst()
                for (n in 1..total) {
                    flash("Hold still  $n / $total", keep = true)
                    val bytes = withTimeoutOrNull(15_000) { takeFrame() } ?: throw IOException("The camera did not respond.")
                    val into = target
                    frames += withContext(NonCancellable + Dispatchers.IO) {
                        library.saveFrame(into, "${role}_${stamp}_$n.jpg", bytes).copy(sharpness = sharpness(bytes))
                    }
                }
            } catch (e: Exception) { failure = e }
            // Whatever was captured is recorded, even if the burst was interrupted.
            withContext(NonCancellable) {
                try {
                    if (frames.isNotEmpty()) {
                        val into = target!!
                        val shot = withContext(Dispatchers.IO) { describe(into, stamp, frames, focused) }
                        val updated = into.copy(shots = into.shots + shot)
                        withContext(Dispatchers.IO) { library.saveItem(updated) }
                        item = updated
                        lastShot = shot
                    }
                } catch (e: Exception) { failure = failure ?: e }
                lockExposure(false)
                runCatching { camera?.cameraControl?.cancelFocusAndMetering() }
            }
            message.visibility = View.GONE
            setBusy(false)
            failure?.let { if (it is CancellationException) throw it else showError(it) }
            if (frames.isNotEmpty() && lastShot?.id == stamp) showReview(lastShot!!)
        }
    }

    private fun describe(item: Item, id: String, frames: List<Frame>, focused: Boolean): Shot {
        val best = frames.indices.maxBy { frames[it].sharpness }
        val file = item.file(frames[best])
        val exif = ExifInterface(file)
        val small = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })
        val pixels = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        val info = buildMap {
            put("size", "${size.outWidth}x${size.outHeight}")
            put("focused", "$focused")
            put("burntOut", "%.4f".format(java.util.Locale.ROOT, ImageCheck.burntOut(pixels)))
            put("tilt", "%.1f".format(java.util.Locale.ROOT, tilt()))
            exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { put("iso", it) }
            exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.let { put("exposure", it) }
        }
        return Shot(id, role, frames, best, info = info)
    }

    /** Best detail found in a grid of full-resolution patches, so a plain sky in the middle does not mislead it. */
    private fun sharpness(jpeg: ByteArray): Double {
        val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size) ?: return 0.0
        try {
            val side = 256
            var best = 0.0
            for (gy in 1..3) for (gx in 1..3) {
                val left = decoder.width * gx / 4 - side / 2
                val top = decoder.height * gy / 4 - side / 2
                val patch = decoder.decodeRegion(Rect(left, top, left + side, top + side), null)
                val px = IntArray(patch.width * patch.height).also { patch.getPixels(it, 0, patch.width, 0, 0, patch.width, patch.height) }
                best = maxOf(best, ImageCheck.sharpness(px, patch.width, patch.height))
                patch.recycle()
            }
            return best
        } finally { decoder.recycle() }
    }

    private fun showReview(shot: Shot) {
        val current = item ?: return
        review.visibility = View.VISIBLE
        val warnings = buildList {
            if (shot.info["focused"] != "true") add("Focus was not confirmed. Zoom in and check it.")
            if (shot.frames.maxOf { it.sharpness } > 2 * shot.frames.minOf { it.sharpness }) add("The phone moved during the burst.")
            if ((shot.info["iso"]?.toIntOrNull() ?: 0) > 400) add("Too dark: move closer to the window.")
            if ((shot.info["burntOut"]?.toDoubleOrNull() ?: 0.0) > 0.02) add("Some areas are pure white: check for glare.")
            if ((shot.info["tilt"]?.toDoubleOrNull() ?: 0.0) > 4) add("The phone was tilted.")
        }
        val header = "Saved ${shot.frames.size} frames · ${shot.info["size"]} · ISO ${shot.info["iso"] ?: "?"}"
        findViewById<TextView>(R.id.verdict).text =
            header + "\n" + if (warnings.isEmpty()) "Double-tap a face to check it is sharp." else warnings.joinToString("\n") { "⚠ $it" }
        listOf(R.id.addBack, R.id.addAngle, R.id.addPart).forEach { button(it).isEnabled = !current.isOverview }
        val view = findViewById<ZoomImageView>(R.id.reviewImage)
        view.setImageBitmap(null)
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { Images.decode(current.file(shot.bestFrame), 1) }
            if (lastShot === shot && review.visibility == View.VISIBLE) view.setImageBitmap(bitmap)
        }
    }

    private fun closeReview() {
        review.visibility = View.GONE
        findViewById<ZoomImageView>(R.id.reviewImage).setImageBitmap(null)
        lastShot = null
    }

    private fun keep() {
        closeReview()
        focusPoint = null
        if (fixedItem) return finish()
        item = null
        role = Role.FRONT
        renumber()
    }

    private fun addTo(next: String) { closeReview(); focusPoint = null; role = next; updateTitle() }

    /** The unwanted shot is only marked as rejected; nothing is deleted here. */
    private fun retake() {
        val current = item ?: return
        val shot = lastShot ?: return
        val updated = current.copy(shots = current.shots.map { if (it.id == shot.id) it.copy(rejected = true) else it })
        try { library.saveItem(updated) } catch (e: Exception) { return showError(e) }
        item = updated
        closeReview()
        updateTitle()
        if (updated.isOverview) flash("Tap Take photo to retake the page")
    }

    /** Volume keys, including those on wired earphones, work as a shutter so the phone need not be touched. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode !in SHUTTER_KEYS) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0 && review.visibility != View.VISIBLE) shoot(overview = false)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent) = keyCode in SHUTTER_KEYS || super.onKeyUp(keyCode, event)

    private fun setBusy(value: Boolean) {
        busy = value
        listOf(R.id.shutter, R.id.burst, R.id.exposure).forEach { button(it).isEnabled = !value }
        listOf(R.id.overview, R.id.page).forEach { button(it).isEnabled = !value && item == null }
    }

    private fun flash(text: String, keep: Boolean = false) {
        message.text = text
        message.visibility = View.VISIBLE
        if (!keep) message.postDelayed({ if (!busy && message.text == text) message.visibility = View.GONE }, 1500)
    }

    override fun onResume() {
        super.onResume()
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onPause() { super.onPause(); sensors.unregisterListener(this) }

    override fun onSensorChanged(event: SensorEvent) {
        var change = 0f
        for (i in 0..2) {
            change = maxOf(change, abs(event.values[i] - gravity[i]))
            gravity[i] += 0.2f * (event.values[i] - gravity[i])
        }
        motion += 0.3f * (change - motion)
        val tilt = tilt()
        findViewById<TextView>(R.id.level).apply {
            text = if (tilt < 2) "✓ Level" else "Tilted %.0f°".format(tilt)
            setTextColor(if (tilt < 2) 0xFF9BE59B.toInt() else 0xFFFFFFFF.toInt())
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun tilt(): Double {
        val length = sqrt(gravity.sumOf { (it * it).toDouble() })
        return if (length < 1) 0.0 else Math.toDegrees(acos((abs(gravity[2]) / length).coerceIn(0.0, 1.0)))
    }
}
