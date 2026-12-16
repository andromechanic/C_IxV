@file:Suppress("UnsafeOptInUsageError")

package com.lenscam.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.os.Bundle
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private enum class Mode { VIDEO, PHOTO, PORTRAIT }

    /** One zoom chip. [ratio] is the effective zoom relative to the main camera. */
    private data class LensOption(val label: String, val cameraId: String?, val zoom: Float, val ratio: Float)

    private data class VideoQ(val label: String, val quality: Quality, val fps: Int)

    private val videoQualities = listOf(
        VideoQ("4K 30", Quality.UHD, 30),
        VideoQ("4K 60", Quality.UHD, 60),
        VideoQ("1080p 30", Quality.FHD, 30),
        VideoQ("1080p 60", Quality.FHD, 60)
    )

    private lateinit var previewView: PreviewView
    private lateinit var focusRing: View
    private lateinit var flashOverlay: View
    private lateinit var levelLine: View
    private lateinit var flashBtn: TextView
    private lateinit var lookBtn: TextView
    private lateinit var hrBtn: TextView
    private lateinit var qualityBtn: TextView
    private lateinit var timerTv: TextView
    private lateinit var evLabel: TextView
    private lateinit var processingLabel: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var shutterInner: View
    private lateinit var modeViews: Map<Mode, TextView>

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var zoomLive: LiveData<ZoomState>? = null

    private var mode = Mode.PHOTO
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var lookStyle: ImageLook.Style? = ImageLook.Style.STANDARD
    private var pendingJobs = 0

    // Device knowledge (filled from the phone's real camera list)
    private var lenses: List<BackLens> = emptyList()
    private var mainEq = DeviceProfile.DEFAULT_MAIN_MM
    private var selectedCameraId: String? = null
    private var currentId: String? = null
    private var hrOn = false
    private var hrSize: Size? = null
    private var videoQIdx = 0

    private var evIndex = 0f
    private var focusUntil = 0L

    private var options: List<LensOption> = emptyList()
    private val chipViews = mutableListOf<TextView>()
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var sensors: SensorManager

    private val levelListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val gx = e.values[0]
            val gy = e.values[1]
            val gz = e.values[2]
            val upright = abs(gz) < 5f && gy > 5f
            val roll = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
            if (!upright || abs(roll) > 15f) {
                levelLine.visibility = View.GONE
                return
            }
            levelLine.visibility = View.VISIBLE
            levelLine.rotation = roll
            levelLine.setBackgroundColor(if (abs(roll) < 1f) Color.parseColor("#FFD60A") else Color.WHITE)
        }

        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r[Manifest.permission.CAMERA] == true) startCamera()
            else {
                Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        sensors = getSystemService(SensorManager::class.java)

        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        focusRing = findViewById(R.id.focusRing)
        flashOverlay = findViewById(R.id.flashOverlay)
        levelLine = findViewById(R.id.levelLine)
        flashBtn = findViewById(R.id.flashBtn)
        lookBtn = findViewById(R.id.lookBtn)
        hrBtn = findViewById(R.id.hrBtn)
        qualityBtn = findViewById(R.id.qualityBtn)
        timerTv = findViewById(R.id.timerTv)
        evLabel = findViewById(R.id.evLabel)
        processingLabel = findViewById(R.id.processingLabel)
        zoomRow = findViewById(R.id.zoomRow)
        shutterInner = findViewById(R.id.shutterInner)
        modeViews = mapOf(
            Mode.VIDEO to findViewById(R.id.modeVideo),
            Mode.PHOTO to findViewById(R.id.modePhoto),
            Mode.PORTRAIT to findViewById(R.id.modePortrait)
        )
        modeViews.forEach { (m, v) -> v.setOnClickListener { setMode(m) } }

        findViewById<View>(R.id.shutter).setOnClickListener {
            if (mode == Mode.VIDEO) toggleRecording() else takePhoto()
        }
        val flip = findViewById<View>(R.id.flipBtn)
        flip.setOnClickListener {
            if (recording != null) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            selectedCameraId = null
            hrOn = false
            bindCamera(defaultZoom())
        }
        flip.setOnLongClickListener { showDeviceReport(); true }

        flashBtn.setOnClickListener {
            flashMode = if (mode == Mode.VIDEO) {
                if (flashMode == ImageCapture.FLASH_MODE_ON) ImageCapture.FLASH_MODE_OFF
                else ImageCapture.FLASH_MODE_ON
            } else when (flashMode) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            applyFlash()
        }
        lookBtn.setOnClickListener {
            lookStyle = when (lookStyle) {
                ImageLook.Style.STANDARD -> ImageLook.Style.VIVID
                ImageLook.Style.VIVID -> null
                else -> ImageLook.Style.STANDARD
            }
            updateTopButtons()
        }
        hrBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            hrOn = !hrOn
            updateTopButtons()
            bindCamera(null)
        }
        qualityBtn.setOnClickListener {
            if (recording != null) return@setOnClickListener
            videoQIdx = (videoQIdx + 1) % videoQualities.size
            updateTopButtons()
            bindCamera(null)
        }
        updateFlashLabel()
        updateModeUi()
        updateTopButtons()
        setupGestures()

        lenses = DeviceProfile.backLenses(this)
        mainEq = DeviceProfile.mainEquiv(lenses)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera()
        else permissionLauncher.launch(
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        )
    }

    override fun onResume() {
        super.onResume()
        val s = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (s != null) sensors.registerListener(levelListener, s, SensorManager.SENSOR_DELAY_UI)
    }

    override fun onPause() {
        super.onPause()
        sensors.unregisterListener(levelListener)
    }

    // ---------- modes / UI ----------

    private fun defaultZoom(): Float =
        if (mode == Mode.PORTRAIT && lensFacing == CameraSelector.LENS_FACING_BACK) 50f / mainEq else 1f

    private fun setMode(m: Mode) {
        if (recording != null || m == mode) return
        mode = m
        flashMode = ImageCapture.FLASH_MODE_OFF
        selectedCameraId = null
        if (m != Mode.PHOTO) hrOn = false
        updateFlashLabel()
        updateModeUi()
        updateTopButtons()
        bindCamera(defaultZoom())
    }

    private fun updateModeUi() {
        modeViews.forEach { (m, v) ->
            v.setTextColor(if (m == mode) Color.parseColor("#FFD60A") else Color.WHITE)
        }
        shutterInner.backgroundTintList =
            ColorStateList.valueOf(if (mode == Mode.VIDEO) Color.parseColor("#FF3B30") else Color.WHITE)
    }

    private fun updateTopButtons() {
        val photoLike = mode != Mode.VIDEO
        lookBtn.visibility = if (photoLike) View.VISIBLE else View.GONE
        lookBtn.text = "Look: " + (lookStyle?.label ?: "Original")
        lookBtn.setTextColor(if (lookStyle != null) Color.parseColor("#FFD60A") else Color.WHITE)
        lookBtn.alpha = if (hrOn) 0.4f else 1f
        hrBtn.visibility = if (mode == Mode.PHOTO && hrSize != null) View.VISIBLE else View.GONE
        hrBtn.setTextColor(if (hrOn) Color.parseColor("#FFD60A") else Color.WHITE)
        qualityBtn.visibility = if (mode == Mode.VIDEO) View.VISIBLE else View.GONE
        qualityBtn.text = videoQualities[videoQIdx].label
    }

    private fun updateFlashLabel() {
        flashBtn.text = if (mode == Mode.VIDEO) {
            if (flashMode == ImageCapture.FLASH_MODE_ON) "🔦 On" else "🔦 Off"
        } else when (flashMode) {
            ImageCapture.FLASH_MODE_AUTO -> "⚡ Auto"
            ImageCapture.FLASH_MODE_ON -> "⚡ On"
            else -> "⚡ Off"
        }
    }

    private fun applyFlash() {
        if (mode == Mode.VIDEO) camera?.cameraControl?.enableTorch(flashMode == ImageCapture.FLASH_MODE_ON)
        else imageCapture?.flashMode = flashMode
        updateFlashLabel()
    }

    // ---------- camera binding ----------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindCamera(defaultZoom())
        }, ContextCompat.getMainExecutor(this))
    }

    private fun buildSelector(): CameraSelector {
        val b = CameraSelector.Builder().requireLensFacing(lensFacing)
        val sid = selectedCameraId
        if (sid != null && lensFacing == CameraSelector.LENS_FACING_BACK) {
            b.addCameraFilter(CameraFilter { infos ->
                infos.filter { Camera2CameraInfo.from(it).cameraId == sid }.ifEmpty { infos }
            })
        }
        return b.build()
    }

    private fun bindCamera(initialZoom: Float?) {
        val p = provider ?: return
        val vq = videoQualities[videoQIdx]
        val aspect = if (mode == Mode.VIDEO) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        try {
            p.unbindAll()
            val selector = buildSelector()
            if (mode == Mode.VIDEO) {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.fromOrderedList(
                            listOf(vq.quality, Quality.FHD, Quality.HD),
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    ).build()
                val vcBuilder = VideoCapture.Builder(recorder)
                    .setTargetFrameRate(Range(vq.fps, vq.fps))
                Camera2Interop.Extender(vcBuilder).setCaptureRequestOption(   // gyro-based EIS
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
                val vc = vcBuilder.build()
                videoCapture = vc
                imageCapture = null
                camera = p.bindToLifecycle(this, selector, preview, vc)
            } else {
                // Default: the sensor's binned ~12.5 MP mode (what the stock app shoots).
                // 50MP toggle: the largest JPEG size the phone exposes to apps.
                val strategy = if (hrOn && hrSize != null)
                    ResolutionStrategy(hrSize!!, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                else ResolutionStrategy(Size(4000, 3000), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                val capture = ImageCapture.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(strategy).build()
                    )
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setFlashMode(flashMode)
                    .build()
                imageCapture = capture
                videoCapture = null
                camera = p.bindToLifecycle(this, selector, preview, capture)
            }
        } catch (e: Exception) {
            if (selectedCameraId != null) {       // that lens can't be opened by apps; go back to default
                selectedCameraId = null
                bindCamera(initialZoom)
            } else {
                Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_LONG).show()
            }
            return
        }
        val cam = camera ?: return
        evIndex = 0f
        currentId = try { Camera2CameraInfo.from(cam.cameraInfo).cameraId } catch (_: Exception) { null }
        hrSize = lenses.firstOrNull { it.id == currentId }?.maxJpeg?.takeIf {
            it.width.toLong() * it.height >= 40_000_000L && it.width * 3 == it.height * 4
        }
        if (hrSize == null) hrOn = false
        updateTopButtons()
        cam.cameraControl.enableTorch(mode == Mode.VIDEO && flashMode == ImageCapture.FLASH_MODE_ON)
        if (initialZoom != null && initialZoom != 1f) {
            val st = cam.cameraInfo.zoomState.value
            cam.cameraControl.setZoomRatio(initialZoom.coerceIn(st?.minZoomRatio ?: 1f, st?.maxZoomRatio ?: 1f))
        } else if (initialZoom != null) cam.cameraControl.setZoomRatio(1f)
        buildZoomChips()
    }

    // ---------- lens chips ----------

    private fun computeOptions(): List<LensOption> {
        val cam = camera ?: return emptyList()
        if (lensFacing != CameraSelector.LENS_FACING_BACK) return emptyList()
        val st = cam.cameraInfo.zoomState.value ?: return emptyList()
        val portraitMm = listOf(35f, 50f, 85f)
        val logicalMulti = st.minZoomRatio <= 0.8f && st.maxZoomRatio >= 2.5f

        if (logicalMulti || lenses.size < 2) {
            // One logical camera: the firmware switches lenses as zoom changes.
            val list = mutableListOf<LensOption>()
            if (mode == Mode.PORTRAIT) {
                for (mm in portraitMm) {
                    val z = (mm / mainEq).coerceIn(st.minZoomRatio, st.maxZoomRatio)
                    list.add(LensOption("${mm.toInt()}", null, z, z))
                }
            } else {
                if (st.minZoomRatio < 0.95f) list.add(LensOption(formatZoom(st.minZoomRatio), null, st.minZoomRatio, st.minZoomRatio))
                list.add(LensOption("1", null, 1f, 1f))
                for (z in listOf(2f, 3f, 5f, 10f)) if (st.maxZoomRatio >= z) list.add(LensOption(formatZoom(z), null, z, z))
            }
            return list
        }

        // The phone exposes separate cameras: pick the lens per chip.
        val sorted = lenses.sortedBy { it.equivMm }
        val list = mutableListOf<LensOption>()
        if (mode == Mode.PORTRAIT) {
            for (mm in portraitMm) {
                val lens = sorted.lastOrNull { it.equivMm <= mm * 1.05f } ?: sorted.first()
                list.add(LensOption("${mm.toInt()}", lens.id, (mm / lens.equivMm).coerceAtLeast(1f), mm / mainEq))
            }
        } else {
            for (lens in sorted) {
                val r = lens.equivMm / mainEq
                list.add(LensOption(formatZoom(r), lens.id, 1f, r))
            }
            val main = sorted.minByOrNull { abs(it.equivMm - mainEq) }
            if (main != null) list.add(LensOption("2", main.id, 2f, 2f))
        }
        return list.sortedBy { it.ratio }
    }

    private fun buildZoomChips() {
        zoomRow.removeAllViews()
        chipViews.clear()
        options = computeOptions()
        zoomLive?.removeObservers(this)
        val cam = camera ?: return
        if (options.size < 2) return
        val dp = resources.displayMetrics.density
        for (o in options) {
            val tv = TextView(this).apply {
                text = o.label
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.chip_bg)
                minWidth = (40 * dp).toInt()
                setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()
                ).apply {
                    marginStart = (5 * dp).toInt()
                    marginEnd = (5 * dp).toInt()
                }
                setOnClickListener { selectOption(o) }
            }
            zoomRow.addView(tv)
            chipViews.add(tv)
        }
        zoomLive = cam.cameraInfo.zoomState
        zoomLive?.observe(this) { s -> refreshChips(s.zoomRatio) }
    }

    private fun selectOption(o: LensOption) {
        val target = o.cameraId
        if (target != null && target != currentId) {
            selectedCameraId = target
            bindCamera(o.zoom)
        } else {
            camera?.cameraControl?.setZoomRatio(o.zoom)
        }
    }

    private fun refreshChips(cur: Float) {
        val lensEq = lenses.firstOrNull { it.id == currentId }?.equivMm
        val curRatio = if (options.any { it.cameraId != null } && lensEq != null) lensEq / mainEq * cur else cur
        options.forEachIndexed { i, o ->
            val tv = chipViews.getOrNull(i) ?: return@forEachIndexed
            val active = abs(curRatio - o.ratio) < 0.08f * o.ratio
            tv.setTextColor(if (active) Color.parseColor("#FFD60A") else Color.WHITE)
            tv.text = when {
                !active -> o.label
                mode == Mode.PORTRAIT -> "${(curRatio * mainEq).roundToInt()}mm"
                else -> formatZoom(curRatio) + "x"
            }
        }
    }

    private fun formatZoom(z: Float): String =
        if (z < 1f || z % 1f != 0f) String.format(Locale.US, "%.1f", z) else z.toInt().toString()

    // ---------- gestures: pinch zoom, tap focus, drag for exposure ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return true
                    val cur = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    cam.cameraControl.setZoomRatio(cur * d.scaleFactor)
                    return true
                }
            })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                focusAt(e.x, e.y)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dX: Float, dY: Float): Boolean {
                if (System.currentTimeMillis() > focusUntil) return false
                adjustExposure(-dY / 40f)
                return true
            }
        })
        previewView.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress) gestures.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }

    private fun adjustExposure(delta: Float) {
        val cam = camera ?: return
        val st = cam.cameraInfo.exposureState
        if (!st.isExposureCompensationSupported) return
        val range = st.exposureCompensationRange
        evIndex = (evIndex + delta).coerceIn(range.lower.toFloat(), range.upper.toFloat())
        val idx = evIndex.roundToInt()
        cam.cameraControl.setExposureCompensationIndex(idx)
        val ev = idx * st.exposureCompensationStep.toFloat()
        evLabel.text = String.format(Locale.US, "☀ %+.1f", ev)
        evLabel.animate().cancel()
        evLabel.alpha = 1f
        evLabel.animate().alpha(0f).setStartDelay(1200).setDuration(300).start()
        focusUntil = System.currentTimeMillis() + 3000
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        cam.cameraControl.startFocusAndMetering(
            FocusMeteringAction.Builder(point).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        )
        evIndex = 0f
        cam.cameraControl.setExposureCompensationIndex(0)
        focusUntil = System.currentTimeMillis() + 3000

        val loc = IntArray(2)
        previewView.getLocationInWindow(loc)
        focusRing.x = loc[0] + x - focusRing.width / 2f
        focusRing.y = loc[1] + y - focusRing.height / 2f
        focusRing.animate().cancel()
        focusRing.scaleX = 1.4f
        focusRing.scaleY = 1.4f
        focusRing.alpha = 1f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(200).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(2000).setDuration(300).start()
        }.start()
    }

    // ---------- photo / portrait ----------

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val tmp = File.createTempFile("cap", ".jpg", cacheDir)
        val portrait = mode == Mode.PORTRAIT
        val style = if (hrOn) null else lookStyle     // 50MP files are saved untouched

        flashOverlay.animate().cancel()
        flashOverlay.alpha = 0.8f
        flashOverlay.animate().alpha(0f).setDuration(180).start()

        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(tmp).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    pendingJobs++
                    processingLabel.visibility = View.VISIBLE
                    worker.execute {
                        val msg = try {
                            PhotoPipeline.process(this@MainActivity, tmp, portrait, style)
                        } catch (t: Throwable) {
                            "Save failed: ${t.message}"
                        }
                        tmp.delete()
                        runOnUiThread {
                            pendingJobs--
                            if (pendingJobs <= 0) processingLabel.visibility = View.GONE
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                override fun onError(e: ImageCaptureException) {
                    tmp.delete()
                    Toast.makeText(this@MainActivity, "Capture failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                }
            })
    }

    // ---------- video ----------

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        val vc = videoCapture ?: return
        val current = recording
        if (current != null) {
            current.stop()
            return
        }
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "LensCam_$name")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/LensCam")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(this, out)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) pending = pending.withAudioEnabled()

        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    timerTv.text = "00:00"
                    timerTv.visibility = View.VISIBLE
                    shutterInner.animate().scaleX(0.55f).scaleY(0.55f).setDuration(150).start()
                }
                is VideoRecordEvent.Status -> {
                    val s = ev.recordingStats.recordedDurationNanos / 1_000_000_000L
                    timerTv.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    timerTv.visibility = View.GONE
                    shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                    Toast.makeText(
                        this,
                        if (ev.hasError()) "Video error (${ev.error})" else "Video saved to Movies/LensCam",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    // ---------- device report (long-press the flip button) ----------

    private fun showDeviceReport() {
        val text = DeviceProfile.report(this) +
            "\nACTIVE: camera id=$currentId  hrSize=$hrSize  mainEq=%.1fmm".format(mainEq)
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setPadding(32, 16, 32, 16)
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Device report")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("LensCam report", text))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }
}
