package com.pablo.rawcam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * RawCam: Galaxy sensor, no Samsung AI grade.
 *
 * Capture path: Camera2 RAW_SENSOR -> DNG (untouched sensor data) plus a
 * JPEG with edge enhancement / noise reduction / scene modes switched OFF,
 * graded through Pablo's iPhone Pipeline shader for the clean iPhone look.
 */
class MainActivity : Activity() {

    private data class Lens(
        val logicalId: String,
        val physicalId: String?,
        val label: String,
        val facing: Int,
        val characteristics: CameraCharacteristics
    )

    private lateinit var previewView: TextureView
    private lateinit var lensRow: LinearLayout
    private lateinit var rawBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var controlPanel: ScrollView
    private lateinit var panelTitle: TextView
    private lateinit var panelContent: LinearLayout
    private lateinit var thumbnailView: ImageView
    private lateinit var focusRing: View
    private lateinit var sunIcon: TextView
    private lateinit var flashButton: TextView
    private lateinit var chevronButton: TextView
    private lateinit var controlsTray: LinearLayout
    private lateinit var gridOverlay: GridOverlayView
    private lateinit var gridButton: Button
    private lateinit var modeRow: LinearLayout

    // iOS-chrome state
    private var rawEnabled = true
    private var flashMode = 0 // 0 off, 1 on, 2 auto
    private var lastBackLens: Lens? = null
    private var focusVisibleUntil = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSize: Size = Size(1280, 720)
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var rawSupportedOnLens = false
    private var sessionHasRaw = false

    private var lenses: List<Lens> = emptyList()
    private var currentLens: Lens? = null

    private var pipeline: PipelineSettings = PipelineSettings()
    private var evCompensation = 0

    // Pro mode state
    private var proMode = false
    private var manualIso = 200
    private var manualShutterNs = 8_333_333L // 1/120
    private var manualKelvin = 5500
    private var manualFocus = 0f // diopters, 0 = infinity

    private var captureBaseName = ""
    private var captureInFlight = false
    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null
    private var lastPhotoUri: Uri? = null
    private var openPanel: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pipeline = PipelineSettings.load(this)

        previewView = findViewById(R.id.preview)
        lensRow = findViewById(R.id.lensRow)
        rawBadge = findViewById(R.id.rawBadge)
        statusText = findViewById(R.id.statusText)
        controlPanel = findViewById(R.id.controlPanel)
        panelTitle = findViewById(R.id.panelTitle)
        panelContent = findViewById(R.id.panelContent)
        thumbnailView = findViewById(R.id.thumbnail)
        focusRing = findViewById(R.id.focusRing)
        sunIcon = findViewById(R.id.sunIcon)
        flashButton = findViewById(R.id.flashButton)
        chevronButton = findViewById(R.id.chevronButton)
        controlsTray = findViewById(R.id.controlsTray)
        gridOverlay = findViewById(R.id.gridOverlay)
        gridButton = findViewById(R.id.gridButton)
        modeRow = findViewById(R.id.modeRow)
        thumbnailView.clipToOutline = true

        val shutter = findViewById<Button>(R.id.shutterButton)
        shutter.setOnClickListener { takePhoto() }
        shutter.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.9f).scaleY(0.9f)
                    .setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        findViewById<Button>(R.id.proButton).setOnClickListener { togglePanel("pro") }
        findViewById<Button>(R.id.pipelineButton).setOnClickListener { togglePanel("look") }
        findViewById<TextView>(R.id.flipButton).setOnClickListener { flipCamera() }
        flashButton.setOnClickListener { cycleFlash() }
        chevronButton.setOnClickListener { toggleTray() }
        rawBadge.setOnClickListener { toggleRaw() }
        gridButton.setOnClickListener {
            val show = gridOverlay.visibility != View.VISIBLE
            gridOverlay.visibility = if (show) View.VISIBLE else View.GONE
            gridButton.setTextColor(
                getColor(if (show) R.color.accent else R.color.text_secondary)
            )
        }
        buildModeCarousel()
        thumbnailView.setOnClickListener {
            val uri = lastPhotoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                toast("No gallery app found")
            }
        }

        var downX = 0f
        var downY = 0f
        var lastDragY = 0f
        var evAccumulator = 0f
        previewView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    lastDragY = event.y
                    evAccumulator = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    // iOS: after tapping to focus, drag vertically for exposure.
                    if (focusRing.visibility == View.VISIBLE && !proMode) {
                        evAccumulator += (lastDragY - event.y)
                        lastDragY = event.y
                        val steps = (evAccumulator / dp(14)).toInt()
                        if (steps != 0) {
                            evAccumulator -= steps * dp(14)
                            adjustEv(steps)
                            focusVisibleUntil = System.currentTimeMillis() + 1600
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val moved = kotlin.math.abs(event.x - downX) +
                        kotlin.math.abs(event.y - downY)
                    if (moved < dp(24)) tapToFocus(event.x, event.y)
                }
            }
            true
        }
        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                if (hasCameraPermission()) openCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
                configureTransform(w, h)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                closeCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        startCameraThread()
        if (previewView.isAvailable && hasCameraPermission() && cameraDevice == null) {
            openCamera()
        }
    }

    override fun onPause() {
        closeCamera()
        stopCameraThread()
        super.onPause()
    }

    override fun onDestroy() {
        ioExecutor.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            if (previewView.isAvailable) openCamera()
        } else if (requestCode == REQUEST_CAMERA) {
            toast("Camera permission is required")
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("RawCamCamera").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    // ------------------------------------------------------------------ lenses

    private fun enumerateLenses(manager: CameraManager): List<Lens> {
        val result = mutableListOf<Lens>()
        val seenPhysical = mutableSetOf<String>()
        for (id in manager.cameraIdList) {
            val chars = try {
                manager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            result.add(Lens(id, null, lensLabel(chars, facing), facing, chars))
            seenPhysical.add(id)

            // Physical lenses behind a logical multi-camera (Samsung ultrawide /
            // tele often live here). Force them via OutputConfiguration.
            val physicalIds = chars.physicalCameraIds ?: emptySet()
            for (physicalId in physicalIds) {
                if (physicalId in seenPhysical) continue
                val physicalChars = try {
                    manager.getCameraCharacteristics(physicalId)
                } catch (_: Exception) {
                    continue
                }
                seenPhysical.add(physicalId)
                result.add(
                    Lens(
                        id, physicalId,
                        lensLabel(physicalChars, facing), facing, physicalChars
                    )
                )
            }
        }
        // Back lenses first (widest to longest), front last.
        return result.sortedWith(
            compareBy<Lens> { if (it.facing == CameraCharacteristics.LENS_FACING_FRONT) 1 else 0 }
                .thenBy { focalLength(it.characteristics) }
        )
    }

    private fun focalLength(chars: CameraCharacteristics): Float =
        chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: 0f

    private fun lensLabel(chars: CameraCharacteristics, facing: Int): String {
        if (facing == CameraCharacteristics.LENS_FACING_FRONT) return "SELFIE"
        val focal = focalLength(chars)
        // Rough 35mm-equivalent guess from focal length for a friendly label.
        return when {
            focal <= 0f -> "CAM"
            focal < 2.6f -> "0.6x"
            focal < 5.5f -> "1x"
            focal < 9f -> "2x"
            focal < 14f -> "3x"
            else -> "5x"
        }
    }

    /** iOS zoom dots: .5 / 1× / 2 / 5 pills from focal length vs main lens. */
    private fun buildLensChips() {
        lensRow.removeAllViews()
        val backLenses = lenses.filter {
            it.facing != CameraCharacteristics.LENS_FACING_FRONT
        }
        val mainFocal = backLenses.firstOrNull { it.physicalId == null }
            ?.let { focalLength(it.characteristics) }
            ?.takeIf { it > 0f }
            ?: backLenses.map { focalLength(it.characteristics) }
                .filter { it > 0f }.sorted().getOrNull(1)
            ?: 0f
        for (lens in backLenses) {
            val selected = lens == currentLens
            val focal = focalLength(lens.characteristics)
            val ratio = if (mainFocal > 0f && focal > 0f) focal / mainFocal else 0f
            val label = when {
                ratio <= 0f -> lens.label
                ratio < 0.95f -> String.format(Locale.US, ".%d", (ratio * 10).roundToInt())
                ratio < 1.45f -> if (selected) "1×" else "1"
                else -> {
                    val r = ratio.roundToInt()
                    if (selected) "${r}×" else "$r"
                }
            }
            val size = dp(if (selected) 38 else 32)
            val dot = TextView(this).apply {
                text = label
                textSize = if (selected) 13f else 11f
                gravity = Gravity.CENTER
                setTextColor(
                    getColor(if (selected) R.color.accent else R.color.text_secondary)
                )
                setBackgroundResource(
                    if (selected) R.drawable.bg_zoom_pill_selected
                    else R.drawable.bg_zoom_pill
                )
                val lp = LinearLayout.LayoutParams(size, size)
                lp.marginStart = dp(5)
                lp.marginEnd = dp(5)
                layoutParams = lp
                setOnClickListener {
                    if (lens != currentLens) switchLens(lens)
                }
            }
            lensRow.addView(dot)
        }
    }

    private fun flipCamera() {
        val current = currentLens ?: return
        if (current.facing == CameraCharacteristics.LENS_FACING_FRONT) {
            val back = lastBackLens ?: lenses.firstOrNull {
                it.facing != CameraCharacteristics.LENS_FACING_FRONT
            }
            if (back != null) switchLens(back)
        } else {
            lastBackLens = current
            val front = lenses.firstOrNull {
                it.facing == CameraCharacteristics.LENS_FACING_FRONT
            }
            if (front == null) toast("No front camera found") else switchLens(front)
        }
    }

    // ------------------------------------------------------------ iOS chrome

    private fun buildModeCarousel() {
        modeRow.removeAllViews()
        val modes = listOf("SLO-MO", "VIDEO", "PHOTO", "PORTRAIT", "PANO")
        for (mode in modes) {
            val selected = mode == "PHOTO"
            val label = TextView(this).apply {
                text = mode
                textSize = 13f
                letterSpacing = 0.04f
                gravity = Gravity.CENTER
                setTextColor(
                    getColor(if (selected) R.color.accent else R.color.text_primary)
                )
                if (selected) setTypeface(typeface, android.graphics.Typeface.BOLD)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
                lp.marginStart = dp(14)
                lp.marginEnd = dp(14)
                layoutParams = lp
                setOnClickListener {
                    if (!selected) toast("$mode coming soon — PHOTO is live")
                }
            }
            modeRow.addView(label)
        }
        // Center PHOTO like iOS.
        modeRow.post {
            val scroll = findViewById<android.widget.HorizontalScrollView>(R.id.modeScroll)
            val photo = modeRow.getChildAt(2)
            if (photo != null) {
                scroll.scrollTo(
                    photo.left + photo.width / 2 - scroll.width / 2, 0
                )
            }
        }
    }

    private fun toggleTray() {
        val show = controlsTray.visibility != View.VISIBLE
        controlsTray.visibility = if (show) View.VISIBLE else View.GONE
        chevronButton.text = if (show) "⌃" else "⌄"
        if (!show) {
            openPanel = null
            controlPanel.visibility = View.GONE
        }
    }

    private fun cycleFlash() {
        flashMode = (flashMode + 1) % 3
        flashButton.setTextColor(
            getColor(if (flashMode == 0) R.color.text_secondary else R.color.accent)
        )
        toast(
            when (flashMode) {
                1 -> "Flash on"
                2 -> "Flash auto"
                else -> "Flash off"
            }
        )
    }

    private fun toggleRaw() {
        rawEnabled = !rawEnabled
        toast(if (rawEnabled) "RAW + JPG" else "JPG only")
        closeCameraDeviceOnly()
        openCamera()
    }

    private fun adjustEv(steps: Int) {
        val range = currentLens?.characteristics
            ?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
        val next = (evCompensation + steps).coerceIn(range.lower, range.upper)
        if (next != evCompensation) {
            evCompensation = next
            refreshPreview()
        }
    }

    private fun switchLens(lens: Lens) {
        currentLens = lens
        buildLensChips()
        closeCameraDeviceOnly()
        openCamera()
    }

    // ------------------------------------------------------------------ camera

    private fun openCamera() {
        if (!hasCameraPermission()) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        if (lenses.isEmpty()) {
            lenses = enumerateLenses(manager)
            if (lenses.isEmpty()) {
                toast("No cameras found")
                return
            }
            currentLens = lenses.firstOrNull {
                it.facing == CameraCharacteristics.LENS_FACING_BACK && it.physicalId == null
            } ?: lenses.first()
            buildLensChips()
        }
        val lens = currentLens ?: return
        setupReaders(lens)
        try {
            manager.openCamera(lens.logicalId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createSession()
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice == device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice == device) cameraDevice = null
                    mainHandler.post { toast("Camera error $error") }
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            toast("Could not open camera: ${e.message}")
        } catch (e: SecurityException) {
            toast("Camera permission missing")
        }
    }

    private fun setupReaders(lens: Lens) {
        jpegReader?.close()
        rawReader?.close()
        jpegReader = null
        rawReader = null

        val map = lens.characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val jpegSize = chooseJpegSize(jpegSizes)
        jpegReader = ImageReader.newInstance(
            jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                handleJpeg(image)
            }, cameraHandler)
        }

        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
        val capabilities = lens.characteristics
            .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        rawSupportedOnLens = rawEnabled && rawSizes.isNotEmpty() &&
            capabilities.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
            )
        if (rawSupportedOnLens) {
            val rawSize = rawSizes.maxByOrNull { it.width.toLong() * it.height }!!
            rawReader = ImageReader.newInstance(
                rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    synchronized(this@MainActivity) {
                        pendingRawImage?.close()
                        pendingRawImage = image
                    }
                    maybeWriteDng()
                }, cameraHandler)
            }
        }
        updateRawBadge()
    }

    private fun chooseJpegSize(sizes: List<Size>): Size {
        if (sizes.isEmpty()) return Size(1920, 1440)
        // Largest 4:3-ish size up to ~16MP: full quality without silly files.
        val sorted = sizes.sortedByDescending { it.width.toLong() * it.height }
        return sorted.firstOrNull { it.width.toLong() * it.height <= 16_000_000L }
            ?: sorted.last()
    }

    private fun choosePreviewSize(lens: Lens): Size {
        val map = lens.characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val viewW = previewView.width.coerceAtLeast(1)
        val viewH = previewView.height.coerceAtLeast(1)
        // Preview sizes are landscape-native; match the portrait view aspect flipped.
        val targetRatio = viewH.toFloat() / viewW.toFloat()
        return sizes
            .filter { it.width <= 1920 && it.height <= 1920 }
            .minByOrNull {
                val ratio = it.width.toFloat() / it.height.toFloat()
                kotlin.math.abs(ratio - targetRatio) +
                    kotlin.math.abs(it.width - 1440) / 4000f
            } ?: sizes.first()
    }

    private fun createSession() {
        val device = cameraDevice ?: return
        val lens = currentLens ?: return
        val texture = previewView.surfaceTexture ?: return
        previewSize = choosePreviewSize(lens)
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        configureTransform(previewView.width, previewView.height)
        val previewSurface = Surface(texture)

        val wantRaw = rawSupportedOnLens && rawReader != null
        createSessionInternal(device, lens, previewSurface, wantRaw) { success ->
            if (!success && wantRaw) {
                // Some Samsung lenses advertise RAW but refuse the stream combo.
                // Fall back to clean JPEG only and say so in the UI.
                sessionHasRaw = false
                mainHandler.post {
                    toast("RAW stream refused on this lens — clean JPEG only")
                    updateRawBadge()
                }
                createSessionInternal(device, lens, previewSurface, false) { }
            }
        }
    }

    private fun createSessionInternal(
        device: CameraDevice,
        lens: Lens,
        previewSurface: Surface,
        withRaw: Boolean,
        onResult: (Boolean) -> Unit
    ) {
        val outputs = mutableListOf<OutputConfiguration>()
        fun output(surface: Surface): OutputConfiguration {
            val config = OutputConfiguration(surface)
            lens.physicalId?.let { config.setPhysicalCameraId(it) }
            return config
        }
        outputs.add(output(previewSurface))
        jpegReader?.surface?.let { outputs.add(output(it)) }
        if (withRaw) rawReader?.surface?.let { outputs.add(output(it)) }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            { command -> cameraHandler?.post(command) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    sessionHasRaw = withRaw
                    updateRawBadge()
                    startPreview()
                    onResult(true)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onResult(false)
                }
            }
        )
        try {
            device.createCaptureSession(sessionConfig)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "createCaptureSession failed", e)
            onResult(false)
        }
    }

    private fun updateRawBadge() {
        mainHandler.post {
            val rawOn = sessionHasRaw || (rawEnabled && rawSupportedOnLens)
            rawBadge.text = if (rawOn) "RAW" else "RAW OFF"
            rawBadge.setTextColor(
                getColor(if (rawOn) R.color.accent else R.color.text_secondary)
            )
            rawBadge.setBackgroundResource(
                if (rawOn) R.drawable.bg_raw_pill else R.drawable.bg_raw_pill_off
            )
            val lens = currentLens
            statusText.text = if (lens == null) "" else {
                val mp = jpegReader?.let {
                    (it.width.toLong() * it.height / 1_000_000f)
                } ?: 0f
                val rawNote = when {
                    sessionHasRaw -> "RAW + JPG"
                    !rawEnabled -> "JPG only"
                    else -> "JPG only · no RAW on this lens"
                }
                String.format(Locale.US, "%.0fMP · %s · no Samsung AI", mp, rawNote)
            }
        }
    }

    private fun closeCameraDeviceOnly() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
    }

    private fun closeCamera() {
        closeCameraDeviceOnly()
        jpegReader?.close()
        rawReader?.close()
        jpegReader = null
        rawReader = null
        synchronized(this) {
            pendingRawImage?.close()
            pendingRawImage = null
            pendingRawResult = null
        }
    }

    // ------------------------------------------------------------------ requests

    /**
     * The anti-Samsung-AI switchboard. Everything Camera2 lets us turn off
     * gets turned off: no edge enhancement (halos), no noise-reduction smear,
     * no scene/beauty/HDR modes. What is left is the sensor + our pipeline.
     */
    private fun applyCleanProcessing(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            CaptureRequest.NOISE_REDUCTION_MODE_OFF
        )
        builder.set(
            CaptureRequest.CONTROL_SCENE_MODE,
            CaptureRequest.CONTROL_SCENE_MODE_DISABLED
        )
        builder.set(
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
        )
        builder.set(
            CaptureRequest.HOT_PIXEL_MODE,
            CaptureRequest.HOT_PIXEL_MODE_FAST
        )
        builder.set(
            CaptureRequest.SHADING_MODE,
            CaptureRequest.SHADING_MODE_FAST
        )
        builder.set(
            CaptureRequest.TONEMAP_MODE,
            CaptureRequest.TONEMAP_MODE_FAST
        )
    }

    private fun applyExposureAndFocus(builder: CaptureRequest.Builder) {
        val lens = currentLens ?: return
        if (proMode && manualSensorSupported(lens)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs)
            builder.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                manualShutterNs.coerceAtLeast(33_333_333L)
            )
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocus)
            applyManualWhiteBalance(builder)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )
            builder.set(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                evCompensation
            )
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            builder.set(
                CaptureRequest.CONTROL_AWB_MODE,
                CaptureRequest.CONTROL_AWB_MODE_AUTO
            )
        }
    }

    private fun applyFlash(builder: CaptureRequest.Builder) {
        val hasFlash = currentLens?.characteristics
            ?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        if (!hasFlash || flashMode == 0) {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            return
        }
        if (proMode) {
            // AE is manual; fire the flash directly.
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                if (flashMode == 1) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            )
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
        }
    }

    private fun applyManualWhiteBalance(builder: CaptureRequest.Builder) {
        // Approximate Planckian gains: warm light needs blue gain, cool needs red.
        val t = manualKelvin.toFloat()
        val redGain = (6500f / t).coerceIn(0.6f, 2.6f)
        val blueGain = (t / 6500f).coerceIn(0.6f, 2.6f)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builder.set(
            CaptureRequest.COLOR_CORRECTION_MODE,
            CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
        )
        builder.set(
            CaptureRequest.COLOR_CORRECTION_GAINS,
            RggbChannelVector(redGain, 1f, 1f, blueGain)
        )
    }

    private fun manualSensorSupported(lens: Lens): Boolean {
        val caps = lens.characteristics
            .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        return caps.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        )
    }

    private fun startPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val texture = previewView.surfaceTexture ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(Surface(texture))
            applyCleanProcessing(builder)
            applyExposureAndFocus(builder)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "startPreview failed", e)
        }
    }

    private fun refreshPreview() {
        if (captureSession != null) startPreview()
    }

    private fun tapToFocus(viewX: Float, viewY: Float) {
        val lens = currentLens ?: return
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val sensorRect = lens.characteristics
            .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        // iOS yellow square reticle + sun beside it; drag vertically for EV.
        val ringSize = dp(76)
        focusRing.layoutParams = (focusRing.layoutParams as android.widget.FrameLayout.LayoutParams)
            .apply {
                leftMargin = (viewX - ringSize / 2).roundToInt()
                topMargin = (viewY - ringSize / 2).roundToInt()
                gravity = Gravity.TOP or Gravity.START
            }
        sunIcon.layoutParams = (sunIcon.layoutParams as android.widget.FrameLayout.LayoutParams)
            .apply {
                leftMargin = (viewX + ringSize / 2 + dp(2)).roundToInt()
                topMargin = (viewY - dp(15)).roundToInt()
                gravity = Gravity.TOP or Gravity.START
            }
        focusRing.visibility = View.VISIBLE
        sunIcon.visibility = View.VISIBLE
        focusVisibleUntil = System.currentTimeMillis() + 1600
        mainHandler.postDelayed({
            if (System.currentTimeMillis() >= focusVisibleUntil) {
                focusRing.visibility = View.GONE
                sunIcon.visibility = View.GONE
            }
        }, 1700)

        if (proMode) return // manual focus in Pro mode

        // Map view coords to sensor coords (portrait UI, landscape sensor).
        val xRatio = viewX / previewView.width.coerceAtLeast(1)
        val yRatio = viewY / previewView.height.coerceAtLeast(1)
        val sensorX = ((1f - yRatio) * sensorRect.width()).roundToInt()
        val sensorY = (xRatio * sensorRect.height()).roundToInt()
        val half = (sensorRect.width() * 0.06f).roundToInt().coerceAtLeast(40)
        val region = Rect(
            (sensorX - half).coerceIn(sensorRect.left, sensorRect.right),
            (sensorY - half).coerceIn(sensorRect.top, sensorRect.bottom),
            (sensorX + half).coerceIn(sensorRect.left, sensorRect.right),
            (sensorY + half).coerceIn(sensorRect.top, sensorRect.bottom)
        )
        val metering = arrayOf(MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX))
        try {
            val texture = previewView.surfaceTexture ?: return
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(Surface(texture))
            applyCleanProcessing(builder)
            applyExposureAndFocus(builder)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
            builder.set(
                CaptureRequest.CONTROL_AF_TRIGGER,
                CaptureRequest.CONTROL_AF_TRIGGER_START
            )
            session.capture(builder.build(), null, cameraHandler)
            startPreview()
        } catch (e: CameraAccessException) {
            Log.e(TAG, "tapToFocus failed", e)
        }
    }

    // ------------------------------------------------------------------ capture

    private fun takePhoto() {
        val device = cameraDevice
        val session = captureSession
        if (device == null || session == null) {
            toast("Camera not ready yet")
            return
        }
        if (captureInFlight) return
        captureInFlight = true
        captureBaseName = "RawCam_" + SimpleDateFormat(
            "yyyyMMdd_HHmmss", Locale.US
        ).format(Date())
        synchronized(this) {
            pendingRawImage?.close()
            pendingRawImage = null
            pendingRawResult = null
        }
        statusText.text = "Capturing…"

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            jpegReader?.surface?.let { builder.addTarget(it) }
            if (sessionHasRaw) rawReader?.surface?.let { builder.addTarget(it) }
            applyCleanProcessing(builder)
            applyExposureAndFocus(builder)
            applyFlash(builder)
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (sessionHasRaw) {
                        synchronized(this@MainActivity) { pendingRawResult = result }
                        maybeWriteDng()
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    captureInFlight = false
                    mainHandler.post {
                        statusText.text = ""
                        toast("Capture failed (${failure.reason})")
                    }
                    startPreview()
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            captureInFlight = false
            toast("Capture failed: ${e.message}")
        }
    }

    private fun jpegOrientation(): Int {
        val lens = currentLens ?: return 90
        val sensorOrientation = lens.characteristics
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotation = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (lens.facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
    }

    private fun handleJpeg(image: Image) {
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            image.close()
        }
        val baseName = captureBaseName
        val settingsSnapshot = pipeline.copy()
        ioExecutor.execute {
            var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap == null) {
                mainHandler.post {
                    captureInFlight = false
                    toast("Could not decode capture")
                }
                return@execute
            }
            bitmap = rotateByExif(bitmap, bytes)
            val graded = PipelineProcessor.process(bitmap, settingsSnapshot)
            val uri = MediaStoreSaver.saveJpeg(this, graded, baseName)
            val thumb = Bitmap.createScaledBitmap(graded, 160, 160, true)
            mainHandler.post {
                captureInFlight = false
                statusText.text = ""
                if (uri != null) {
                    lastPhotoUri = uri
                    thumbnailView.setImageBitmap(thumb)
                    toast(
                        if (sessionHasRaw) "Saved RAW + clean JPG"
                        else "Saved clean JPG"
                    )
                } else {
                    toast("Save failed")
                }
                updateRawBadge()
            }
        }
    }

    private fun rotateByExif(bitmap: Bitmap, jpegBytes: ByteArray): Bitmap {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(jpegBytes))
                .getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: OutOfMemoryError) {
            bitmap
        }
    }

    private fun maybeWriteDng() {
        val image: Image
        val result: TotalCaptureResult
        synchronized(this) {
            val img = pendingRawImage ?: return
            val res = pendingRawResult ?: return
            image = img
            result = res
            pendingRawImage = null
            pendingRawResult = null
        }
        val lens = currentLens ?: run {
            image.close()
            return
        }
        val baseName = captureBaseName
        ioExecutor.execute {
            val entry = MediaStoreSaver.createDngEntry(this, baseName)
            if (entry == null) {
                image.close()
                mainHandler.post { toast("DNG save failed") }
                return@execute
            }
            val (uri, stream) = entry
            try {
                DngCreator(lens.characteristics, result).use { creator ->
                    creator.setOrientation(
                        when (jpegOrientation()) {
                            90 -> ExifInterface.ORIENTATION_ROTATE_90
                            180 -> ExifInterface.ORIENTATION_ROTATE_180
                            270 -> ExifInterface.ORIENTATION_ROTATE_270
                            else -> ExifInterface.ORIENTATION_NORMAL
                        }
                    )
                    stream.use { creator.writeImage(it, image) }
                }
                MediaStoreSaver.finishDng(this, uri)
            } catch (e: Exception) {
                Log.e(TAG, "DNG write failed", e)
                MediaStoreSaver.discard(this, uri)
                mainHandler.post { toast("DNG write failed — JPG still saved") }
            } finally {
                image.close()
            }
        }
    }

    // ------------------------------------------------------------------ preview transform

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth == 0 || viewHeight == 0) return
        val rotation = windowManager.defaultDisplay.rotation
        val matrix = Matrix()
        val viewRect = android.graphics.RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = android.graphics.RectF(
            0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat()
        )
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / previewSize.height,
                viewWidth.toFloat() / previewSize.width
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            // Portrait: center-crop the landscape buffer into the portrait view.
            val scale = maxOf(
                viewWidth.toFloat() / previewSize.height,
                viewHeight.toFloat() / previewSize.width
            )
            matrix.postScale(scale, scale, centerX, centerY)
        }
        previewView.setTransform(matrix)
    }

    // ------------------------------------------------------------------ panels

    private fun togglePanel(name: String) {
        if (openPanel == name) {
            openPanel = null
            controlPanel.visibility = View.GONE
            return
        }
        openPanel = name
        panelContent.removeAllViews()
        when (name) {
            "look" -> buildLookPanel()
            "pro" -> buildProPanel()
        }
        controlPanel.visibility = View.VISIBLE
    }

    private fun buildLookPanel() {
        panelTitle.text = "iPHONE PIPELINE"
        addNote("Clean iPhone-style grade on every JPG. The DNG stays untouched sensor data.")
        addSlider("Denoise", pipeline.denoise, 0.35f, 0.65f) {
            pipeline.denoise = it
            pipeline.save(this)
        }
        addSlider("Shadow lift", pipeline.shadowLift, 0.25f, 0.45f) {
            pipeline.shadowLift = it
            pipeline.save(this)
        }
        addSlider("Highlight roll", pipeline.highlightRoll, 0.30f, 0.50f) {
            pipeline.highlightRoll = it
            pipeline.save(this)
        }
        addSlider("Vibrance", pipeline.vibrance, 0.12f, 0.22f) {
            pipeline.vibrance = it
            pipeline.save(this)
        }
        addSlider("Sharpness", pipeline.sharpness, 0.20f, 0.35f) {
            pipeline.sharpness = it
            pipeline.save(this)
        }
        addSlider("Warmth", pipeline.warmth, 0.03f, 0.08f) {
            pipeline.warmth = it
            pipeline.save(this)
        }
        val reset = Button(this).apply {
            text = "RESET TO YOUR DEFAULTS"
            textSize = 12f
            setTextColor(getColor(R.color.accent))
            setBackgroundResource(R.drawable.bg_chip)
            setOnClickListener {
                pipeline = PipelineSettings()
                pipeline.save(this@MainActivity)
                buildLookPanelRefresh()
            }
        }
        panelContent.addView(reset)
    }

    private fun buildLookPanelRefresh() {
        panelContent.removeAllViews()
        buildLookPanel()
    }

    private fun buildProPanel() {
        panelTitle.text = "PRO"
        val lens = currentLens
        val manualOk = lens != null && manualSensorSupported(lens)

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val autoBtn = Button(this).apply {
            text = "AUTO"
            textSize = 12f
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(
                getColor(if (!proMode) R.color.accent else R.color.text_primary)
            )
            setOnClickListener {
                proMode = false
                refreshPreview()
                panelContent.removeAllViews()
                buildProPanel()
            }
        }
        val proBtn = Button(this).apply {
            text = "MANUAL"
            textSize = 12f
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(
                getColor(if (proMode) R.color.accent else R.color.text_primary)
            )
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = dp(8)
            layoutParams = lp
            setOnClickListener {
                if (!manualOk) {
                    toast("This lens does not expose manual sensor control")
                    return@setOnClickListener
                }
                proMode = true
                refreshPreview()
                panelContent.removeAllViews()
                buildProPanel()
            }
        }
        modeRow.addView(autoBtn)
        modeRow.addView(proBtn)
        panelContent.addView(modeRow)

        if (!proMode) {
            val range = lens?.characteristics
                ?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = lens?.characteristics
                ?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            if (range != null && step != null) {
                addNote("Exposure compensation (EV). Tap preview to focus.")
                addIntSlider(
                    "EV",
                    evCompensation,
                    range.lower,
                    range.upper
                ) { value ->
                    evCompensation = value
                    refreshPreview()
                }
            } else {
                addNote("Tap preview to focus. EV not exposed on this lens.")
            }
            return
        }

        if (lens == null || !manualOk) {
            addNote("Manual sensor control is not exposed on this lens.")
            return
        }

        val isoRange: Range<Int>? = lens.characteristics
            .get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        if (isoRange != null) {
            manualIso = manualIso.coerceIn(isoRange.lower, isoRange.upper)
            addLogSlider(
                "ISO",
                manualIso.toFloat(),
                isoRange.lower.toFloat(),
                isoRange.upper.toFloat()
            ) { value ->
                manualIso = value.roundToInt().coerceIn(isoRange.lower, isoRange.upper)
                refreshPreview()
                manualIso.toString()
            }
        }

        val exposureRange: Range<Long>? = lens.characteristics
            .get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (exposureRange != null) {
            val minNs = exposureRange.lower.coerceAtLeast(100_000L)
            val maxNs = exposureRange.upper.coerceAtMost(1_000_000_000L)
            manualShutterNs = manualShutterNs.coerceIn(minNs, maxNs)
            addLogSlider(
                "Shutter",
                manualShutterNs.toFloat(),
                minNs.toFloat(),
                maxNs.toFloat()
            ) { value ->
                manualShutterNs = value.toLong().coerceIn(minNs, maxNs)
                refreshPreview()
                shutterLabel(manualShutterNs)
            }
        }

        addIntSlider("White balance (K)", manualKelvin, 2500, 8000) { value ->
            manualKelvin = value
            refreshPreview()
        }

        val minFocus = lens.characteristics
            .get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (minFocus > 0f) {
            addSlider("Focus (0 = infinity)", manualFocus, 0f, minFocus) { value ->
                manualFocus = value
                refreshPreview()
            }
        }
    }

    private fun shutterLabel(ns: Long): String {
        val seconds = ns / 1_000_000_000.0
        return if (seconds >= 1.0) {
            String.format(Locale.US, "%.1fs", seconds)
        } else {
            "1/${(1.0 / seconds).roundToInt()}"
        }
    }

    private fun addNote(text: String) {
        val note = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(10)
            layoutParams = lp
        }
        panelContent.addView(note)
    }

    private fun addSlider(
        label: String,
        value: Float,
        min: Float,
        max: Float,
        onChange: (Float) -> Unit
    ) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
        }
        fun render(v: Float) {
            header.text = String.format(Locale.US, "%s  %.3f", label, v)
        }
        render(value)
        val seek = SeekBar(this).apply {
            this.max = 1000
            progress = (((value - min) / (max - min)) * 1000).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = min + (max - min) * (p / 1000f)
                    render(v)
                    onChange(v)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        row.addView(header)
        row.addView(seek)
        panelContent.addView(row)
    }

    private fun addIntSlider(
        label: String,
        value: Int,
        min: Int,
        max: Int,
        onChange: (Int) -> Unit
    ) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            text = "$label  $value"
        }
        val seek = SeekBar(this).apply {
            this.max = (max - min).coerceAtLeast(1)
            progress = (value - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = min + p
                    header.text = "$label  $v"
                    onChange(v)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        row.addView(header)
        row.addView(seek)
        panelContent.addView(row)
    }

    /** Logarithmic slider for ISO / shutter; [format] returns the value label. */
    private fun addLogSlider(
        label: String,
        value: Float,
        min: Float,
        max: Float,
        format: (Float) -> String
    ) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
        }
        val logMin = ln(min)
        val logMax = ln(max)
        fun valueAt(p: Int): Float = exp(logMin + (logMax - logMin) * (p / 1000f))
        header.text = "$label  ${format(value)}"
        val seek = SeekBar(this).apply {
            this.max = 1000
            progress = (((ln(value) - logMin) / (logMax - logMin)) * 1000)
                .roundToInt().coerceIn(0, 1000)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    header.text = "$label  ${format(valueAt(p))}"
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        row.addView(header)
        row.addView(seek)
        panelContent.addView(row)
    }

    // ------------------------------------------------------------------ helpers

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAG = "RawCam"
        private const val REQUEST_CAMERA = 1001
    }
}
