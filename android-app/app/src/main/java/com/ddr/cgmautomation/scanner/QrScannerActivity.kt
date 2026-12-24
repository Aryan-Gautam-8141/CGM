package com.ddr.cgmautomation.scanner

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.util.Size
import com.ddr.cgmautomation.R
import com.ddr.cgmautomation.databinding.ActivityQrScannerBinding
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.ScannedDeviceIds
import com.ddr.cgmautomation.parser.TraxSmartParser
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class LiveScanAccumulator {
    var lockedImei: String = ""
        private set
    var lockedIccid: String = ""
        private set
    var pendingOcrImei: String = ""
        private set
    var pendingOcrIccid: String = ""
        private set
    private var ocrImeiHits = 0
    private var ocrIccidHits = 0

    @Synchronized
    fun recordBarcodeTexts(values: List<String>): Boolean {
        if (values.isEmpty()) return false
        val combined = buildList {
            if (lockedImei.isNotEmpty()) add("IMEI: $lockedImei")
            if (lockedIccid.isNotEmpty()) add("ICCID: $lockedIccid")
            addAll(values)
        }
        val parsed = TraxSmartParser.extractImeiAndIccid(combined)
        var changed = false
        if (lockedImei.isEmpty() && parsed.imei.isNotEmpty() && GpsBullParser.isValidImei(parsed.imei)) {
            lockedImei = parsed.imei
            pendingOcrImei = ""
            ocrImeiHits = 0
            changed = true
        }
        if (lockedIccid.isEmpty() && parsed.iccid.isNotEmpty() && TraxSmartParser.isValidIccid(parsed.iccid)) {
            lockedIccid = parsed.iccid
            pendingOcrIccid = ""
            ocrIccidHits = 0
            changed = true
        }
        return changed
    }

    // Require 2 matching OCR reads before locking an OCR-only ID so blurry frames cannot auto-submit bad digits.
    @Synchronized
    fun recordOcrTexts(values: List<String>): Boolean {
        if (values.isEmpty()) return false
        val parsed = TraxSmartParser.extractImeiAndIccid(values)
        var changed = false
        if (lockedImei.isEmpty() && parsed.imei.isNotEmpty() && GpsBullParser.isValidImei(parsed.imei)) {
            if (parsed.imei == pendingOcrImei) {
                ocrImeiHits += 1
            } else {
                pendingOcrImei = parsed.imei
                ocrImeiHits = 1
            }
            if (ocrImeiHits >= 2) {
                lockedImei = parsed.imei
                pendingOcrImei = ""
                changed = true
            }
        }
        if (lockedIccid.isEmpty() && parsed.iccid.isNotEmpty() && TraxSmartParser.isValidIccid(parsed.iccid)) {
            if (parsed.iccid == pendingOcrIccid) {
                ocrIccidHits += 1
            } else {
                pendingOcrIccid = parsed.iccid
                ocrIccidHits = 1
            }
            if (ocrIccidHits >= 2) {
                lockedIccid = parsed.iccid
                pendingOcrIccid = ""
                changed = true
            }
        }
        return changed
    }

    @Synchronized
    fun isComplete(): Boolean = lockedImei.isNotEmpty() && lockedIccid.isNotEmpty()

    @Synchronized
    fun hasAny(): Boolean = lockedImei.isNotEmpty() || lockedIccid.isNotEmpty()

    @Synchronized
    fun pendingOcrHint(): Boolean = pendingOcrImei.isNotEmpty() || pendingOcrIccid.isNotEmpty()

    @Synchronized
    fun snapshot(): ScannedDeviceIds = ScannedDeviceIds(imei = lockedImei, iccid = lockedIccid)
}

class QrScannerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQrScannerBinding
    private val accumulator = LiveScanAccumulator()
    private val frameBusy = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val clientsClosed = AtomicBoolean(false)
    private val inFlightFrames = AtomicInteger(0)
    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "trax-live-scan").apply { isDaemon = true }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    @Volatile
    private var barcodeScanner: BarcodeScanner? = null
    @Volatile
    private var textRecognizer: TextRecognizer? = null
    private var torchEnabled = false
    private var zoomed2x = false
    private var lastOcrAtMs = 0L
    private var openedAtMs = 0L

    companion object {
        const val EXTRA_IMEI = "extra_imei"
        const val EXTRA_ICCID = "extra_iccid"
        private const val OCR_START_DELAY_MS = 600L
        private const val OCR_INTERVAL_MS = 650L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQrScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        openedAtMs = SystemClock.elapsedRealtime()

        ViewCompat.setOnApplyWindowInsetsListener(binding.scannerRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.scannerTopBar.setPadding(
                binding.scannerTopBar.paddingLeft,
                bars.top + 10,
                binding.scannerTopBar.paddingRight,
                10
            )
            binding.scannerBottomBar.setPadding(
                binding.scannerBottomBar.paddingLeft,
                12,
                binding.scannerBottomBar.paddingRight,
                bars.bottom + 18
            )
            insets
        }

        val barcodeOptions = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_QR_CODE,
                Barcode.FORMAT_CODE_128,
                Barcode.FORMAT_CODE_39,
                Barcode.FORMAT_EAN_13,
                Barcode.FORMAT_DATA_MATRIX,
                Barcode.FORMAT_PDF417
            )
            .build()
        barcodeScanner = BarcodeScanning.getClient(barcodeOptions)
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        binding.btnScanClose.setOnClickListener {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }

        binding.btnScanTorch.setOnClickListener {
            val cam = activeCamera ?: return@setOnClickListener
            if (!cam.cameraInfo.hasFlashUnit()) return@setOnClickListener
            val next = !torchEnabled
            runCatching { cam.cameraControl.enableTorch(next) }.onSuccess {
                torchEnabled = next
                binding.btnScanTorch.text = if (torchEnabled) "Flash Off" else "Flash"
            }
        }

        binding.btnScanZoom.setOnClickListener {
            val cam = activeCamera ?: return@setOnClickListener
            val state = cam.cameraInfo.zoomState.value ?: return@setOnClickListener
            val next = !zoomed2x
            val target = if (next) 2.0f.coerceIn(state.minZoomRatio, state.maxZoomRatio) else state.minZoomRatio
            runCatching { cam.cameraControl.setZoomRatio(target) }.onSuccess {
                zoomed2x = next
                binding.btnScanZoom.text = if (zoomed2x) "Zoom 1x" else "Zoom 2x"
            }
        }

        binding.btnUseScanned.setOnClickListener {
            returnResultAndFinish()
        }

        binding.previewView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                v.performClick()
                val cam = activeCamera ?: return@setOnTouchListener true
                val point = binding.previewView.meteringPointFactory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                cam.cameraControl.startFocusAndMetering(action)
            }
            true
        }

        startCamera()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            val provider = runCatching { future.get() }.getOrElse { err ->
                binding.tvScanStatus.text = "Camera failed: ${err.message ?: "Unable to start"}"
                return@addListener
            }
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                analyzeFrame(imageProxy)
            }

            runCatching {
                provider.unbindAll()
                val camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                activeCamera = camera
                binding.btnScanTorch.visibility = if (camera.cameraInfo.hasFlashUnit()) View.VISIBLE else View.INVISIBLE
                val zoomState = camera.cameraInfo.zoomState.value
                binding.btnScanZoom.visibility = if (zoomState != null && zoomState.maxZoomRatio > 1.2f) View.VISIBLE else View.GONE
            }.onFailure { err ->
                binding.tvScanStatus.text = "Camera bind error: ${err.message ?: "Unavailable"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun finishFrame(imageProxy: ImageProxy) {
        frameBusy.set(false)
        runCatching { imageProxy.close() }
        if (inFlightFrames.decrementAndGet() <= 0 && finished.get()) {
            closeClientsIfIdle()
        }
    }

    private fun closeClientsIfIdle() {
        if (inFlightFrames.get() > 0 || !clientsClosed.compareAndSet(false, true)) return
        val bs = barcodeScanner
        val tr = textRecognizer
        barcodeScanner = null
        textRecognizer = null
        runCatching { bs?.close() }
        runCatching { tr?.close() }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyzeFrame(imageProxy: ImageProxy) {
        // Increment before checking finished so onDestroy cannot close ML Kit clients mid-dispatch.
        inFlightFrames.incrementAndGet()
        if (finished.get() || clientsClosed.get() || !frameBusy.compareAndSet(false, true)) {
            runCatching { imageProxy.close() }
            if (inFlightFrames.decrementAndGet() <= 0 && finished.get()) {
                closeClientsIfIdle()
            }
            return
        }
        try {
            val mediaImage = imageProxy.image
            val scanner = barcodeScanner
            if (mediaImage == null || scanner == null) {
                finishFrame(imageProxy)
                return
            }
            val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
            val nowMs = SystemClock.elapsedRealtime()
            val shouldRunOcr = !accumulator.isComplete() &&
                (nowMs - openedAtMs) >= OCR_START_DELAY_MS &&
                (nowMs - lastOcrAtMs) >= OCR_INTERVAL_MS

            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    val rawValues = barcodes.mapNotNull { it.rawValue?.takeIf(String::isNotBlank) }
                    if (rawValues.isNotEmpty()) {
                        val changed = accumulator.recordBarcodeTexts(rawValues)
                        if (changed) {
                            runOnUiThread { updateStatusAndMaybeFinish() }
                        }
                    }
                    if (shouldRunOcr && !finished.get() && !accumulator.isComplete()) {
                        lastOcrAtMs = nowMs
                        runOcrOnFrame(image, imageProxy)
                    } else {
                        finishFrame(imageProxy)
                    }
                }
                .addOnFailureListener {
                    if (shouldRunOcr && !finished.get() && !accumulator.isComplete()) {
                        lastOcrAtMs = nowMs
                        runOcrOnFrame(image, imageProxy)
                    } else {
                        finishFrame(imageProxy)
                    }
                }
        } catch (_: Throwable) {
            finishFrame(imageProxy)
        }
    }

    private fun runOcrOnFrame(image: InputImage, imageProxy: ImageProxy) {
        val recognizer = textRecognizer
        if (recognizer == null || finished.get()) {
            finishFrame(imageProxy)
            return
        }
        try {
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val lines = buildList {
                        if (visionText.text.isNotBlank()) add(visionText.text)
                        for (b in visionText.textBlocks) {
                            if (b.text.isNotBlank()) add(b.text)
                        }
                    }
                    if (lines.isNotEmpty()) {
                        val locked = accumulator.recordOcrTexts(lines)
                        val hasPending = accumulator.pendingOcrHint()
                        if (locked || hasPending) {
                            runOnUiThread { updateStatusAndMaybeFinish() }
                        }
                    }
                }
                .addOnCompleteListener {
                    finishFrame(imageProxy)
                }
        } catch (_: Throwable) {
            finishFrame(imageProxy)
        }
    }

    private fun updateStatusAndMaybeFinish() {
        if (finished.get() || isFinishing || isDestroyed) return
        val ids = accumulator.snapshot()
        if (ids.imei.isNotEmpty() && ids.iccid.isNotEmpty()) {
            binding.viewReticle.setBackgroundResource(R.drawable.bg_scan_reticle_locked)
            binding.tvScanStatus.text = "Scanned IMEI & ICCID!"
            binding.tvScanFound.text = "IMEI: ${ids.imei}  •  ICCID: ${ids.iccid}"
            binding.scannerRoot.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.VIRTUAL_KEY
                }
            )
            returnResultAndFinish()
            return
        }
        if (ids.imei.isNotEmpty() || ids.iccid.isNotEmpty()) {
            binding.viewReticle.setBackgroundResource(R.drawable.bg_scan_reticle_locked)
            binding.btnUseScanned.visibility = View.VISIBLE
            when {
                ids.imei.isNotEmpty() -> {
                    binding.tvScanStatus.text = "IMEI locked ✓  Scan ICCID barcode now"
                    binding.tvScanFound.text = "IMEI: ${ids.imei}"
                    binding.btnUseScanned.text = "Use IMEI Only"
                }
                else -> {
                    binding.tvScanStatus.text = "ICCID locked ✓  Scan IMEI barcode now"
                    binding.tvScanFound.text = "ICCID: ${ids.iccid}"
                    binding.btnUseScanned.text = "Use ICCID Only"
                }
            }
        } else if (accumulator.pendingOcrHint()) {
            binding.tvScanStatus.text = "Hold steady to confirm label text..."
        }
    }

    private fun returnResultAndFinish() {
        if (!finished.compareAndSet(false, true)) return
        val ids = accumulator.snapshot()
        val data = Intent()
            .putExtra(EXTRA_IMEI, ids.imei)
            .putExtra(EXTRA_ICCID, ids.iccid)
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    override fun onDestroy() {
        finished.set(true)
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        activeCamera = null
        closeClientsIfIdle()
        analysisExecutor.shutdownNow()
        super.onDestroy()
    }
}
