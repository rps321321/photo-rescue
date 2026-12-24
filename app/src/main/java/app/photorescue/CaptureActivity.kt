package app.photorescue

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.MediaActionSound
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
const val PREF_FRAME_BYTES = "frameBytes"
const val PREF_RAW_ON = "rawOn"
private const val PREF_RAW_WORKS = "rawWorks"
private const val PREF_RAW_BROKEN = "rawBroken"
private const val PREF_RAW_FAILURES = "rawFailures"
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
    private var chosen = false // for a fixed item: the user has said what they are adding
    private var lastShot: Shot? = null
    private var retaking: String? = null // the shot to bring back if the retake is cancelled

    private var camera: Camera? = null
    private var starting: Job? = null
    private var provider: ProcessCameraProvider? = null
    private lateinit var capture: ImageCapture
    private var useRaw = false
    private var untouched = emptyMap<String, String>()
    private var focusPoint: Pair<Float, Float>? = null
    private var busy = false
    private var interrupted = false // the screen locked or another app opened during this burst
    private var closedAt = 0L
    private var brightness = 0 // CameraX forgets this whenever the screen locks
    private val saver = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val tones = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull()
    private val sound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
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
        page = prefs().getInt(pageKey(), library.lastPage(album))
        intent.getStringExtra(EXTRA_ITEM)?.let { name ->
            item = library.loadItem(File(album.dir, name)) ?: return finish()
            fixedItem = true
            page = item!!.page
        }
        // Android may have closed the app in the background. Carry on exactly where the user was.
        savedInstanceState?.run {
            page = getInt("page", page)
            brightness = getInt("brightness")
            retaking = getString("retaking")
            getString("item")?.let { name -> library.loadItem(File(album.dir, name)) }?.let { item = it; role = getString("role") ?: Role.FRONT }
        }
        renumber()
        wireButtons()
        if (fixedItem) { if (savedInstanceState?.getBoolean("chosen") != true) chooseRole() }
        else if (!prefs().getBoolean("helped", false)) { prefs().edit().putBoolean("helped", true).apply(); showHelp() }
        onBackPressedDispatcher.addCallback(this) {
            when {
                busy || !undoRetake() -> Unit
                review.visibility == View.VISIBLE -> keep()
                item != null && !fixedItem -> keep() // changed their mind about adding or retaking a shot
                else -> finish()
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A shot under review is already saved, so leaving it there means the same as Keep.
        val continuing = item?.takeIf { fixedItem || review.visibility != View.VISIBLE }
        outState.putInt("page", page)
        outState.putInt("brightness", brightness)
        outState.putString("retaking", retaking)
        outState.putString("item", continuing?.dir?.name)
        outState.putString("role", role)
        outState.putBoolean("chosen", chosen)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireButtons() {
        button(R.id.shutter).setOnClickListener { shoot(overview = false) }
        button(R.id.overview).setOnClickListener { shoot(overview = true) }
        button(R.id.done).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        button(R.id.help).setOnClickListener { if (!busy) showHelp() }
        button(R.id.page).setOnClickListener { turnPage(1) }
        button(R.id.previous).setOnClickListener { turnPage(-1) }
        findViewById<View>(R.id.title).setOnClickListener {
            if (!busy && item == null) askText("Go to page", "$page", number = true) { t ->
                t.toIntOrNull()?.takeIf { it in 1..999 }?.let { page = it; rememberPage(); renumber() }
            }
        }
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

    private fun turnPage(step: Int) {
        if (busy || item != null || page + step !in 1..999) return
        page += step
        rememberPage()
        renumber()
        Motion.enter(findViewById(R.id.title), dx = 40f * step)
        flash("Page $page")
    }

    private fun pageKey() = "page:${album.dir.name}"

    /** A page is turned before anything on it is saved, so the saved photos alone cannot tell where the user is. */
    private fun rememberPage() = prefs().edit().putInt(pageKey(), page).apply()

    private fun renumber() {
        nextNumber = library.newItem(album, page, false).number
        updateTitle()
    }

    private fun updateTitle() {
        val current = item
        findViewById<TextView>(R.id.title).text =
            if (current == null) "Page $page · photo $nextNumber ▾" else "${current.label} · ${Role.label(role).lowercase()}"
        button(R.id.done).text = if (current == null || fixedItem) "Done" else "Cancel"
        enableShooting()
    }

    private fun enableShooting() {
        val current = item
        button(R.id.shutter).isEnabled = !busy
        button(R.id.overview).isEnabled = !busy && (current == null || current.isOverview)
        button(R.id.page).isEnabled = !busy && current == null
        button(R.id.previous).isEnabled = !busy && current == null && page > 1
    }

    /** Kept away from the scan buttons, where a stray tap would change every photo that follows. */
    private fun showSettings() {
        val light = when { brightness > 0 -> "higher"; brightness < 0 -> "lower"; else -> "normal" }
        MaterialAlertDialogBuilder(this).setTitle("Tap to change")
            .setItems(arrayOf("Frames per photo: ${burst()}", "Brightness: $light")) { _, i ->
                if (i == 0) prefs().edit().putInt(PREF_BURST, when (burst()) { 3 -> 5; 5 -> 8; else -> 3 }).apply() else stepExposure()
                showSettings()
            }.setPositiveButton("Done", null).show()
    }

    private fun showHelp() = MaterialAlertDialogBuilder(this).setTitle("For the best scans")
        .setMessage(
            "• Wipe the camera lens with a soft cloth.\n\n" +
                "• Day: work beside a window, room lights off. Evening: use a lamp on the side, not above.\n\n" +
                "• Each page: lift the phone until you see all of it and tap Whole page. Then take each photo on it. Then tap Next page.\n\n" +
                "• For single photos, rest the phone on books about 14 cm high, camera over the edge. Closer than 12 cm gets blurry.\n\n" +
                "• Press a volume button to take a photo. Hold still until it clicks. Press it again to keep the photo.\n\n" +
                "• Shine on a photo? Tap Fix glare, move the lamp or album a little, and shoot again.\n\n" +
                "• Never pull out a photo that is stuck." +
                if (untouched.isEmpty()) "" else "\n\nPhotos are saved exactly as the camera delivers them.\n" +
                    "Camera smoothing: ${untouched["smoothing"]}\nCamera sharpening: ${untouched["sharpening"]}\nRAW: ${untouched["raw"]}",
        ).setPositiveButton("Got it", null).setNeutralButton("Settings") { _, _ -> showSettings() }.show()

    private fun chooseRole() {
        val roles = listOf(Role.FRONT, Role.BACK, Role.ANGLE, Role.PART)
        MaterialAlertDialogBuilder(this).setTitle("What are you adding?")
            .setItems(roles.map { Role.label(it) }.toTypedArray()) { _, i -> role = roles[i]; chosen = true; updateTitle() }
            .setOnCancelListener { finish() }.show()
    }

    private fun startCamera(): Job = lifecycleScope.launch {
        try {
            val provider = ProcessCameraProvider.getInstance(this@CaptureActivity).await()
            this@CaptureActivity.provider = provider
            capture = newCapture(provider)
            val view = Preview.Builder().setTargetRotation(Surface.ROTATION_0)
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(fourByThree).build()).build()
            preview.scaleType = PreviewView.ScaleType.FIT_CENTER // show exactly what will be saved
            view.surfaceProvider = preview.surfaceProvider
            provider.unbindAll()
            camera = provider.bindToLifecycle(this@CaptureActivity, CameraSelector.DEFAULT_BACK_CAMERA, view, capture)
            applyBrightness()
            updateTitle()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            // Without RAW the camera may still start, and it is off the second time, so this cannot loop.
            if (useRaw) { turnRawOff(); startCamera().join() } else showError(e)
        }
    }.also { starting = it }

    private fun turnRawOff() {
        useRaw = false
        prefs().edit().putBoolean(PREF_RAW_BROKEN, true).putBoolean(PREF_RAW_ON, false).apply()
    }

    private val fourByThree = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)

    private fun newCapture(provider: ProcessCameraProvider): ImageCapture {
        val builder = ImageCapture.Builder()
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
            )
        untouched = askForUntouchedPictures(provider, builder)
        useRaw = untouched["raw"] == "on"
        prefs().edit().putBoolean(PREF_RAW_ON, useRaw).apply()
        if (useRaw) builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
        return builder.build()
    }

    /**
     * CameraX describes every RAW file with the colour and exposure of the first one a capture object took.
     * Exposure is locked within a burst, so a fresh object per burst keeps each file's description right.
     */
    private fun renewRawCapture() {
        val provider = provider ?: return
        provider.unbind(capture)
        capture = newCapture(provider)
        camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, capture)
    }

    private suspend fun applyBrightness() {
        val cam = camera ?: return
        if (cam.cameraInfo.exposureState.isExposureCompensationSupported) {
            withTimeoutOrNull(2000) { runCatching { cam.cameraControl.setExposureCompensationIndex(brightness).await() } }
        }
    }

    /**
     * The camera chip normally smooths noise and sharpens before we receive the picture, which cannot be undone.
     * Asks it not to wherever it allows that, and returns what this phone offers.
     */
    private fun askForUntouchedPictures(provider: ProcessCameraProvider, builder: ImageCapture.Builder): Map<String, String> {
        val info = Camera2CameraInfo.from(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA))
        val request = Camera2Interop.Extender(builder)
        val noise = info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        val edge = info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        val formats = ImageCapture.getImageCaptureCapabilities(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)).supportedOutputFormats
        val smoothingOff = CaptureRequest.NOISE_REDUCTION_MODE_OFF in noise
        val sharpeningOff = CaptureRequest.EDGE_MODE_OFF in edge
        if (smoothingOff) request.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        if (sharpeningOff) request.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        return mapOf(
            "smoothing" to if (smoothingOff) "off" else "cannot be turned off",
            "sharpening" to if (sharpeningOff) "off" else "cannot be turned off",
            "raw" to when {
                ImageCapture.OUTPUT_FORMAT_RAW_JPEG !in formats -> "not offered by this phone"
                prefs().getBoolean(PREF_RAW_BROKEN, false) -> "offered, but did not work"
                else -> "on"
            },
        )
    }

    private fun stepExposure() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (busy || !state.isExposureCompensationSupported) return
        val step = (0.7f / state.exposureCompensationStep.toFloat()).roundToInt().coerceAtLeast(1)
        val next = when { brightness == 0 -> -step; brightness < 0 -> step; else -> 0 }
        brightness = next.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        lifecycleScope.launch { applyBrightness() }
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

    private class Captured(val jpeg: ByteArray, val raw: File?)

    private suspend fun takeFrame(): Captured = if (useRaw) takeRawFrame() else Captured(takeJpeg(), null)

    /** One exposure, delivered both as untouched sensor data and as a JPEG. */
    private suspend fun takeRawFrame(): Captured {
        val raw = File.createTempFile("frame", ".dng", cacheDir)
        val jpeg = File.createTempFile("frame", ".jpg", cacheDir)
        try {
            suspendCancellableCoroutine { waiting ->
                var saved = 0
                capture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(raw).build(), ImageCapture.OutputFileOptions.Builder(jpeg).build(),
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(result: ImageCapture.OutputFileResults) { if (++saved == 2 && waiting.isActive) waiting.resume(Unit) }
                        override fun onError(e: ImageCaptureException) { if (waiting.isActive) waiting.resumeWithException(e) }
                    },
                )
            }
            return Captured(withContext(Dispatchers.IO) { jpeg.readBytes() }, raw)
        } catch (e: Throwable) {
            raw.delete()
            throw e
        } finally { jpeg.delete() }
    }

    private suspend fun takeJpeg(): ByteArray = suspendCancellableCoroutine { waiting ->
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

    private fun shoot(overview: Boolean, touched: Boolean = true) {
        // Take photo sits where Keep was, so a double tap on Keep must not start another photo.
        if (busy || SystemClock.uptimeMillis() - closedAt < 400) return
        if (camera == null) {
            if (starting?.isActive == false) startCamera()
            return flash("The camera is starting. Try again in a moment.")
        }
        if (freeBytes() < MIN_FREE) return showError(IOException("The phone is almost full. Your photos are safe. Delete some videos or apps you do not need, then continue."))
        setBusy(true)
        interrupted = false
        lifecycleScope.launch {
            var target = item
            val stamp = Library.stamp()
            val frames = mutableListOf<Frame>()
            val saves = mutableListOf<Deferred<Frame>>()
            var rawFailure: Exception? = null
            var failure: Exception? = null
            var focused = false
            var tilt = 0.0
            try {
                flash("Keep the phone still…", keep = true)
                if (useRaw) try { renewRawCapture() } catch (e: Exception) {
                    if (interrupted) throw e
                    turnRawOff()
                    startCamera().join()
                }
                // An interrupted burst can leave the old exposure locked, so start from automatic again.
                lockExposure(false)
                applyBrightness()
                delay(if (touched || useRaw) 1000 else 300) // the wait for stillness below does the rest
                focused = focus()
                delay(400) // let exposure and white balance settle on the metered area
                lockExposure(true)
                withTimeoutOrNull(1500) { while (motion > 0.12f) delay(50) }
                target = target ?: withContext(Dispatchers.IO) { library.newItem(album, page, overview) }
                val total = if (overview) 2 else burst()
                for (n in 1..total) {
                    flash("Hold still  $n / $total", keep = true)
                    val shot = try {
                        withTimeoutOrNull(15_000) { takeFrame() } ?: throw IOException("The camera did not respond.")
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        val closed = (e as? ImageCaptureException)?.imageCaptureError in setOf(ImageCapture.ERROR_CAMERA_CLOSED, ImageCapture.ERROR_INVALID_CAMERA)
                        if (!useRaw || interrupted || closed) throw e
                        // Some phones claim RAW support that does not work. Never let that stop the scanning.
                        val failures = prefs().getInt(PREF_RAW_FAILURES, 0) + 1
                        prefs().edit().putInt(PREF_RAW_FAILURES, failures).apply()
                        if (prefs().getBoolean(PREF_RAW_WORKS, false) && failures < 2) throw e
                        turnRawOff()
                        throw IOException("The camera settings were adjusted for this phone. Please take the photo again.")
                    }
                    tilt = maxOf(tilt, tilt())
                    val into = target
                    val name = "${role}_${stamp}_$n.jpg"
                    // Saved in the background while the next frame is taken, which shortens the burst.
                    saves += saver.async {
                        val frame = library.saveFrame(into, name, shot.jpeg).copy(sharpness = sharpness(shot.jpeg))
                        if (shot.raw == null) return@async frame
                        try { library.saveRaw(into, frame, shot.raw) } catch (e: Exception) {
                            rawFailure = e // the JPEG is safe, so keep it
                            frame
                        } finally { shot.raw.delete() }
                    }
                }
                if (useRaw) prefs().edit().putBoolean(PREF_RAW_WORKS, true).putInt(PREF_RAW_FAILURES, 0).apply()
                sound.play(MediaActionSound.SHUTTER_CLICK) // safe to move the phone now
                flash("Saving…", keep = true)
            } catch (e: Exception) { failure = e }
            // Whatever was captured is recorded, even if the burst was interrupted.
            withContext(NonCancellable) {
                saves.forEach { save -> try { frames += save.await() } catch (e: Exception) { failure = failure ?: e } }
                failure = failure ?: rawFailure
                try {
                    if (frames.isNotEmpty()) {
                        val into = target!!
                        val shot = withContext(Dispatchers.IO) { describe(into, stamp, frames, focused, tilt) }
                        val updated = into.copy(shots = into.shots + shot)
                        withContext(Dispatchers.IO) { library.saveItem(updated) }
                        item = updated
                        lastShot = shot
                        retaking = null
                        val bytes = frames.sumOf { File(into.dir, it.file).length() + if (it.raw.isEmpty()) 0 else File(into.dir, it.raw).length() }
                        prefs().edit().putLong(PREF_FRAME_BYTES, bytes / frames.size).apply()
                    }
                } catch (e: Exception) { failure = failure ?: e }
                lockExposure(false)
                runCatching { camera?.cameraControl?.cancelFocusAndMetering() }
            }
            Motion.leave(message)
            setBusy(false)
            failure?.let {
                if (it is CancellationException) throw it
                showError(it)
                if (!interrupted) startCamera() // a request that never finished would block every later one
            }
            if (frames.isNotEmpty() && lastShot?.id == stamp) showReview(lastShot!!)
        }
    }

    private fun describe(item: Item, id: String, frames: List<Frame>, focused: Boolean, tilt: Double): Shot {
        val best = frames.indices.maxBy { frames[it].sharpness }
        val file = item.file(frames[best])
        val exif = ExifInterface(file)
        val small = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })
        val pixels = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        val info = buildMap {
            put("size", "${size.outWidth}x${size.outHeight}")
            put("focused", "$focused")
            putAll(untouched)
            put("burntOut", "%.4f".format(java.util.Locale.ROOT, ImageCheck.burntOut(pixels)))
            put("tilt", "%.1f".format(java.util.Locale.ROOT, tilt))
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
        Motion.enter(review)
        findViewById<View>(R.id.shootControls).visibility = View.INVISIBLE
        val warnings = buildList {
            if (shot.info["focused"] != "true") add("Focus was not confirmed. Zoom in and check it.")
            if (shot.frames.maxOf { it.sharpness } > 2 * shot.frames.minOf { it.sharpness }) add("The phone moved during the burst.")
            if ((shot.info["iso"]?.toIntOrNull() ?: 0) > 400) add("Too dark: bring a lamp closer to the side, or go to a window.")
            if ((shot.info["exposure"]?.toDoubleOrNull() ?: 0.0) > 0.034) add("Slow shutter: rest the phone on books and check a face is sharp.")
            if ((shot.info["burntOut"]?.toDoubleOrNull() ?: 0.0) > 0.02) add("Some areas are pure white: check for glare.")
            if ((shot.info["tilt"]?.toDoubleOrNull() ?: 0.0) > 4) add("The phone was tilted.")
        }
        // Heard from across the table: one tone for a good scan, another for one that needs a look.
        tones?.startTone(if (warnings.isEmpty()) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK)
        val header = "Saved ${shot.frames.size} frames${if (shot.frames.all { it.raw.isNotEmpty() }) " + RAW" else ""} · ${shot.info["size"]} · ISO ${shot.info["iso"] ?: "?"}"
        findViewById<TextView>(R.id.verdict).text =
            header + "\n" + if (warnings.isEmpty()) "Double-tap a face to check it is sharp." else warnings.joinToString("\n") { "⚠ $it" }
        listOf(R.id.addBack, R.id.addAngle, R.id.addPart).forEach { button(it).isEnabled = !current.isOverview }
        val view = findViewById<ZoomImageView>(R.id.reviewImage)
        view.setImageBitmap(null)
        lifecycleScope.launch {
            for (sample in listOf(4, 1)) { // a quick version first, then full detail
                val bitmap = withContext(Dispatchers.IO) { Images.decode(current.file(shot.bestFrame), sample) }
                if (lastShot === shot && review.visibility == View.VISIBLE) {
                    view.setImageBitmap(bitmap)
                    if (sample > 1) Motion.enter(view, from = 0.9f)
                }
            }
        }
    }

    private fun closeReview() {
        review.visibility = View.GONE
        findViewById<View>(R.id.shootControls).visibility = View.VISIBLE
        findViewById<ZoomImageView>(R.id.reviewImage).setImageBitmap(null)
        lastShot = null
        closedAt = SystemClock.uptimeMillis()
    }

    private fun showKept() {
        val picture = findViewById<ZoomImageView>(R.id.reviewImage)
        val flying = findViewById<ImageView>(R.id.flying)
        val title = findViewById<View>(R.id.title)
        val bitmap = (picture.drawable as? BitmapDrawable)?.bitmap ?: return
        flying.animate().cancel()
        flying.setImageDrawable(BitmapDrawable(resources, bitmap)) // its own, as the review empties the other one
        flying.layoutParams = flying.layoutParams.apply { height = picture.height }
        flying.alpha = 1f
        flying.scaleX = 1f
        flying.scaleY = 1f
        flying.translationX = 0f
        flying.translationY = 0f
        flying.visibility = View.VISIBLE
        Motion.flyInto(flying, picture, title) {
            flying.visibility = View.GONE
            flying.setImageDrawable(null)
        }
    }

    private fun keep() {
        val wholePage = item?.isOverview == true && lastShot != null
        if (lastShot != null && !fixedItem) showKept()
        closeReview()
        focusPoint = null
        if (fixedItem) return finish()
        item = null
        role = Role.FRONT
        renumber()
        if (wholePage) flash("Page $page saved.\nNow take each photo on it.\nThen tap Next page.", millis = 4000)
    }

    private fun addTo(next: String) {
        closeReview()
        focusPoint = null
        role = next
        updateTitle()
        flash(
            when (next) {
                Role.BACK -> "Only if the photo is loose: turn it over, then take it"
                Role.ANGLE -> "Move the light or album a little so the glare shifts, then take it"
                else -> "Keep the same height and slide the phone to one part. Overlap each part by a third"
            }, millis = 4000,
        )
    }

    /** The unwanted shot is only marked as rejected; nothing is deleted here. */
    private fun retake() {
        val current = item ?: return
        val shot = lastShot ?: return
        val updated = current.copy(shots = current.shots.map { if (it.id == shot.id) it.copy(rejected = true) else it })
        try { library.saveItem(updated) } catch (e: Exception) { return showError(e) }
        item = updated
        retaking = shot.id
        closeReview()
        updateTitle()
        if (updated.isOverview) flash("Tap Whole page to take it again", millis = 4000)
    }

    /** Leaving without a new shot means the old one is still wanted. False if that could not be saved. */
    private fun undoRetake(): Boolean {
        val id = retaking ?: return true
        val current = item ?: return true
        val updated = current.copy(shots = current.shots.map { if (it.id == id) it.copy(rejected = false) else it })
        try { library.saveItem(updated) } catch (e: Exception) { showError(e); return false }
        item = updated
        retaking = null
        return true
    }

    /** Volume keys, including those on wired earphones, work as a shutter so the phone need not be touched. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode !in SHUTTER_KEYS) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0 && !busy) { if (review.visibility == View.VISIBLE) keep() else shoot(overview = false, touched = false) }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent) = keyCode in SHUTTER_KEYS || super.onKeyUp(keyCode, event)

    private fun setBusy(value: Boolean) {
        busy = value
        enableShooting()
        button(R.id.shutter).text = if (value) "Hold still" else "Take photo"
        Motion.scaleTo(button(R.id.shutter), if (value) 0.94f else 1f)
    }

    private fun flash(text: String, keep: Boolean = false, millis: Long = 1500) {
        // While it is showing, only the words change, so the eye does not have to find it again.
        val showing = message.visibility == View.VISIBLE && message.alpha == 1f
        message.text = text
        message.visibility = View.VISIBLE
        if (!showing) Motion.enter(message, from = 0.9f)
        if (!keep) message.postDelayed({ if (!busy && message.text == text) Motion.leave(message) }, millis)
    }

    override fun onResume() {
        super.onResume()
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        // Locking the screen resets brightness, and an interrupted burst can leave exposure locked.
        if (camera != null && !busy) lifecycleScope.launch { lockExposure(false); applyBrightness() }
    }

    override fun onStop() { super.onStop(); interrupted = true }

    override fun onPause() { super.onPause(); sensors.unregisterListener(this) }

    override fun onDestroy() { super.onDestroy(); sound.release(); tones?.release() }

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
