package com.bookscanner.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.bookscanner.app.camera.LumaGrid
import com.bookscanner.app.camera.PageTurnDetector
import com.bookscanner.app.ocr.OcrEngine
import com.bookscanner.app.ocr.PageScan
import com.bookscanner.app.store.ExportResult
import com.bookscanner.app.store.Project
import com.bookscanner.app.store.ProjectStore
import com.bookscanner.app.text.RawPage
import com.bookscanner.app.text.TextCleaner
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

class ScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PROJECT_ID = "projectId"
        private const val TAG = "ScanActivity"
        private const val MAX_PHOTO_SIDE = 3264
    }

    private sealed class Outcome {
        class Added(val label: Int, val total: Int, val thumb: Bitmap, val savedPublic: Boolean) : Outcome()
        class Skipped(val reason: String) : Outcome()
    }

    private lateinit var store: ProjectStore
    private lateinit var project: Project
    private lateinit var ocr: OcrEngine

    private lateinit var previewView: PreviewView
    private lateinit var flashOverlay: View
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var pageCounter: TextView
    private lateinit var statusText: TextView
    private lateinit var steadyProgress: ProgressBar
    private lateinit var lastThumb: ImageView
    private lateinit var lastInfo: TextView
    private lateinit var pauseButton: MaterialButton
    private lateinit var torchButton: MaterialButton

    private val detector = PageTurnDetector()
    private val mutex = Mutex()
    private val queue = Channel<Bitmap>(Channel.UNLIMITED)
    private val pending = AtomicInteger(0)
    private val captureInFlight = AtomicBoolean(false)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null

    @Volatile private var paused = false
    @Volatile private var finishing = false
    @Volatile private var processing = false
    private var torchOn = false
    private var shownStatus: String? = null
    private var shownProgress = -1

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, "The camera permission is needed to scan pages.", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rotation
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        store = ProjectStore(this)
        val loaded = intent.getStringExtra(EXTRA_PROJECT_ID)?.let { store.load(it) }
        if (loaded == null) {
            Toast.makeText(this, "Document not found", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        project = loaded
        ocr = OcrEngine()

        previewView = findViewById(R.id.previewView)
        flashOverlay = findViewById(R.id.flashOverlay)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        pageCounter = findViewById(R.id.pageCounter)
        statusText = findViewById(R.id.statusText)
        steadyProgress = findViewById(R.id.steadyProgress)
        lastThumb = findViewById(R.id.lastThumb)
        lastInfo = findViewById(R.id.lastInfo)
        pauseButton = findViewById(R.id.pauseButton)
        torchButton = findViewById(R.id.torchButton)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER

        val pad = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad)
            bottomBar.setPadding(pad + bars.left, pad, pad + bars.right, pad + bars.bottom)
            insets
        }

        findViewById<MaterialButton>(R.id.undoButton).setOnClickListener { undo() }
        findViewById<MaterialButton>(R.id.finishButton).setOnClickListener { finishScanning() }
        findViewById<MaterialButton>(R.id.snapButton).setOnClickListener {
            detector.markCaptured()
            takePhoto()
        }
        pauseButton.setOnClickListener {
            paused = !paused
            pauseButton.setText(if (paused) R.string.resume else R.string.pause)
            setStatus(if (paused) "Paused, auto capture is off" else "Hold the phone still over the page", 0)
        }
        torchButton.setOnClickListener { toggleTorch() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finishScanning()
        })

        startProcessingLoop()
        refreshCounter()
        showLastThumb()
        lastInfo.text = if (project.pages.isEmpty()) {
            "Point the camera at the first page and hold still."
        } else {
            "Continuing \"${project.name}\". Show the next page."
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }

    override fun onStop() {
        orientationListener.disable()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        queue.close()
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
        if (::ocr.isInitialized) ocr.close()
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()

                val ratio43 = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                val previewSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio43)
                    .build()
                val analysisSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio43)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
                // ~12 MP is plenty for OCR and avoids huge 50 MP bitmaps
                val captureSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio43)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(4032, 3024),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()

                val preview = Preview.Builder().setResolutionSelector(previewSelector).build()
                preview.setSurfaceProvider(previewView.surfaceProvider)

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image -> analyzeFrame(image) }

                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(captureSelector)
                    .build()
                imageCapture = capture

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture
                )
                torchButton.visibility =
                    if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.GONE
                setStatus("Hold the phone still over the page", 0)
            } catch (e: Exception) {
                Log.e(TAG, "Camera start failed", e)
                setStatus("Camera error: ${e.message}", 0)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            if (paused || finishing || captureInFlight.get()) return
            val grid = LumaGrid.from(image)
            when (val s = detector.onFrame(grid, SystemClock.elapsedRealtime())) {
                PageTurnDetector.Signal.Capture -> runOnUiThread { takePhoto() }
                is PageTurnDetector.Signal.Steadying ->
                    postStatus("Hold steady…", (s.progress * 100).toInt())
                PageTurnDetector.Signal.Moving ->
                    postStatus("Hold the phone still over the page", 0)
                PageTurnDetector.Signal.WaitingForTurn ->
                    postStatus(if (processing) "Reading text… turn the page" else "Captured. Turn the page", 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame analysis failed", e)
        } finally {
            image.close()
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (finishing || !captureInFlight.compareAndSet(false, true)) return
        flashAndVibrate()
        pending.incrementAndGet()
        refreshCounter()

        capture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bitmap: Bitmap? = try {
                    uprightBitmap(image)
                } catch (t: Throwable) {
                    Log.e(TAG, "Could not decode photo", t)
                    null
                } finally {
                    image.close()
                }
                captureInFlight.set(false)
                if (bitmap == null || queue.trySend(bitmap).isFailure) {
                    bitmap?.recycle()
                    captureFailed("Photo failed, trying again")
                }
            }

            override fun onError(exception: ImageCaptureException) {
                Log.e(TAG, "Capture failed", exception)
                captureInFlight.set(false)
                captureFailed("Photo failed, trying again")
            }
        })
    }

    private fun captureFailed(message: String) {
        pending.decrementAndGet()
        detector.rearm()
        runOnUiThread {
            refreshCounter()
            lastInfo.text = message
        }
    }

    /** JPEG from the camera -> upright bitmap, at most MAX_PHOTO_SIDE pixels on the long side. */
    private fun uprightBitmap(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val scale = min(1f, MAX_PHOTO_SIDE.toFloat() / max(raw.width, raw.height))
        if (rotation == 0 && scale >= 1f) return raw
        val m = Matrix()
        if (scale < 1f) m.postScale(scale, scale)
        if (rotation != 0) m.postRotate(rotation.toFloat())
        val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (out !== raw) raw.recycle()
        return out
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        torchButton.alpha = if (torchOn) 1f else 0.7f
    }

    // -------------------------------------------------------------- processing

    private fun startProcessingLoop() {
        lifecycleScope.launch(Dispatchers.Default) {
            for (photo in queue) {
                processing = true
                try {
                    processPhoto(photo)
                } catch (t: Throwable) {
                    Log.e(TAG, "Processing failed", t)
                    withContext(Dispatchers.Main) { lastInfo.text = "Could not read that page: ${t.message}" }
                } finally {
                    photo.recycle()
                    pending.decrementAndGet()
                    processing = false
                    withContext(Dispatchers.Main) { refreshCounter() }
                }
            }
        }
    }

    private suspend fun processPhoto(photo: Bitmap) {
        val scans = ocr.scan(photo)
        for (scan in scans) {
            val outcome = mutex.withLock { withContext(Dispatchers.IO) { addPage(scan) } }
            withContext(Dispatchers.Main) {
                when (outcome) {
                    is Outcome.Added -> {
                        lastThumb.setImageBitmap(outcome.thumb)
                        lastInfo.text = buildString {
                            append("Added page — ${outcome.label} —")
                            if (!outcome.savedPublic) append("\n(saved in app only, Downloads not writable)")
                        }
                    }
                    is Outcome.Skipped -> lastInfo.text = outcome.reason
                }
                refreshCounter()
            }
        }
    }

    /** Runs under [mutex] on the IO dispatcher. */
    private fun addPage(scan: PageScan): Outcome {
        if (TextCleaner.wordCount(scan.lines) < 3) {
            return Outcome.Skipped("No text found, photo skipped")
        }
        val recent = project.pages.takeLast(4)
        if (recent.any { TextCleaner.similarity(it.lines, scan.lines) >= 0.6f }) {
            return Outcome.Skipped("Same page again, skipped")
        }
        val id = UUID.randomUUID().toString()
        val thumbName = "thumb_$id.jpg"
        try {
            FileOutputStream(File(store.dir(project), thumbName)).use {
                scan.thumbnail.compress(Bitmap.CompressFormat.JPEG, 80, it)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Thumbnail not saved", e)
        }
        project.pages.add(RawPage(id, scan.width, scan.height, scan.lines, thumbName))
        store.save(project)
        val result = store.exportDocx(project)
        val label = result.cleanPages.lastOrNull()?.label ?: project.pages.size
        return Outcome.Added(label, project.pages.size, scan.thumbnail, result.publicUri != null)
    }

    private fun undo() {
        lifecycleScope.launch {
            val result: ExportResult? = mutex.withLock {
                withContext(Dispatchers.IO) {
                    if (store.removeLastPage(project)) store.exportDocx(project) else null
                }
            }
            if (result == null) {
                Toast.makeText(this@ScanActivity, "Nothing to undo", Toast.LENGTH_SHORT).show()
            } else {
                lastInfo.text = "Last page removed. Show the page again to rescan it."
                showLastThumb()
                refreshCounter()
                detector.rearm()
            }
        }
    }

    private fun finishScanning() {
        if (finishing) return
        finishing = true
        setStatus("Saving the document…", 0)
        lifecycleScope.launch {
            while (pending.get() > 0) delay(200)
            val result = mutex.withLock { withContext(Dispatchers.IO) { store.exportDocx(project) } }
            showFinishedDialog(result)
        }
    }

    private fun showFinishedDialog(result: ExportResult) {
        val where = if (result.publicUri != null) {
            "Downloads/BookScanner/${project.fileName}"
        } else {
            "inside the app (Downloads was not writable). Use Share to send it."
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Document saved")
            .setMessage("${project.pages.size} pages\nSaved to $where")
            .setPositiveButton("Open") { _, _ ->
                DocActions.open(this, store, project)
                finish()
            }
            .setNeutralButton("Share") { _, _ ->
                DocActions.share(this, store, project)
                finish()
            }
            .setNegativeButton("Done") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    // ---------------------------------------------------------------------- UI

    private fun flashAndVibrate() {
        flashOverlay.animate().cancel()
        flashOverlay.alpha = 0.85f
        flashOverlay.animate().alpha(0f).setDuration(300).start()
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed", e)
        }
    }

    private fun refreshCounter() {
        val n = project.pages.size
        val p = pending.get()
        pageCounter.text = if (p > 0) "Pages: $n  (+$p reading)" else "Pages: $n"
    }

    private fun showLastThumb() {
        val last = project.pages.lastOrNull()
        val file = last?.let { store.thumbFile(project, it) }
        if (file != null && file.exists()) {
            lastThumb.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
        } else {
            lastThumb.setImageDrawable(null)
        }
    }

    private fun postStatus(text: String, progress: Int) {
        runOnUiThread { setStatus(text, progress) }
    }

    private fun setStatus(text: String, progress: Int) {
        if (finishing && !text.startsWith("Saving")) return
        if (text != shownStatus) {
            statusText.text = text
            shownStatus = text
        }
        if (progress != shownProgress) {
            steadyProgress.progress = progress
            shownProgress = progress
        }
    }
}
