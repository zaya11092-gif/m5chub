package com.zaya.m5chub.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.exifinterface.media.ExifInterface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import com.zaya.m5chub.ai.ObicoDetector
import com.zaya.m5chub.AppPrefs
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale

/**
 * Owns the camera use-cases, the layer-change timelapse, and the failure detector.
 * The PreviewView + ImageCapture are provided by the CameraScreen composable.
 *
 * Heat notes: the capture use case runs at 720p MINIMIZE_LATENCY (never full-res
 * MAXIMIZE_QUALITY — binding a max-res still use case continuously overheats
 * phones), and the analyzer is throttled to ~15fps.
 */
class CameraEngine private constructor(private val context: Context) {

    companion object {
        /** One engine per process — the UI and BackendService share the camera. */
        @Volatile
        private var instance: CameraEngine? = null
        fun get(context: Context): CameraEngine =
            instance ?: synchronized(this) {
                instance ?: CameraEngine(context.applicationContext).also { instance = it }
            }
    }

    // App-scoped collector for printer events — timelapse capture must work even
    // when the UI is closed (a SharedFlow with no subscriber drops every event).
    private val eventScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    init {
        eventScope.launch {
            com.zaya.m5chub.NativeBridge.printEvents.collect { ev ->
                if (ev.started) onPrintStart(ev.filename) else onPrintEnd(ev.ok)
            }
        }
        eventScope.launch {
            com.zaya.m5chub.NativeBridge.layerEvents.collect { onLayerChange(it.current, it.total) }
        }
        // Primary source: our own websocket to the in-process ankerctl backend.
        // This sees print start/stop and layer changes no matter where the print
        // was started (printer touchscreen, PC ankerctl, this phone) — the
        // Python→Chaquopy bridge above is only a secondary feed.
        eventScope.launch {
            val watchRepo = com.zaya.m5chub.data.PrinterRepo(eventScope)
            watchRepo.connect()
            var wasPrinting = false
            watchRepo.state.collect { s ->
                if (s.printing && !wasPrinting) {
                    android.util.Log.i("CameraEngine", "watcher: print started '${s.filename}'")
                    onPrintStart(s.filename.ifBlank { "print" })
                }
                if (!s.printing && wasPrinting) {
                    android.util.Log.i("CameraEngine", "watcher: print ended (ok)")
                    onPrintEnd(true)
                }
                if (s.currentLayer > 0) onLayerChange(s.currentLayer, s.totalLayers)
                wasPrinting = s.printing
            }
        }
    }

    var imageCapture: ImageCapture? = null
    var previewView: PreviewView? = null

    val timelapseRoot: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "timelapses").apply { mkdirs() }

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundPreview: Preview? = null
    private var analyzerExecutor: java.util.concurrent.ExecutorService? = null
    private var lastAnalyzeAt = 0L

    // Latest analysis frame as JPEG, for the LAN webcam stream (WebcamServer).
    val latestJpeg = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)

    /** Bumped each time a new stream frame is encoded (consumers wait on this). */
    val frameSeq = java.util.concurrent.atomic.AtomicLong(0)

    /** Set once the LAN stream server wants frames; skips JPEG encoding otherwise. */
    var streamRequested = false

    /** Bind capture+analysis always; add preview when a view is supplied. */
    fun rebind(context: Context, lifecycleOwner: androidx.lifecycle.LifecycleOwner, view: PreviewView?) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            lastBindContext = context
            lastBindOwner = lifecycleOwner
            lastBindView = view
            previewView = view
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(1280, 720),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                        ).build())
                .also { if (nightActive && !nightTorch) applyNightInterop(it) }
                .build()
            imageCapture = capture
            analyzerExecutor?.shutdown()
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
            analyzerExecutor = exec
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                        ).build())
                .also { if (nightActive && !nightTorch) applyNightInterop(it) }
                .build()
            analysis.setAnalyzer(exec) { img ->
                runCatching {
                    // throttle to ~15fps: cap analyzer CPU (and heat)
                    val now = System.currentTimeMillis()
                    if (now - lastAnalyzeAt >= 50) {
                        lastAnalyzeAt = now
                        val rot = img.imageInfo.rotationDegrees
                        val bmp = img.toBitmap()
                        processFrame(bmp)
                        publishStreamFrame(bmp, rot)
                        bmp.recycle()
                    }
                }.onFailure { e ->
                    // a silent per-frame failure would freeze the whole preview
                    android.util.Log.e("CameraEngine", "analyzer frame failed", e)
                }
                img.close()
            }
            val useCases = mutableListOf<androidx.camera.core.UseCase>(capture, analysis)
            boundPreview = null
            if (view != null) {
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(view.surfaceProvider)
                useCases.add(0, preview)
                boundPreview = preview
            }
            provider.unbindAll()
            cameraRef = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA,
                *useCases.toTypedArray())
            applyTorch() // re-apply torch state after every (re)bind
        }, androidx.core.content.ContextCompat.getMainExecutor(context))
    }

    // ================= auto-framing (build plate) =================

    /**
     * Detects the bright build plate in the analysis frame every ~2.5 s and
     * smoothly drives the camera zoom so the plate fills ~80% of the view.
     * Works for preview, the LAN stream and timelapse stills alike (zoom is
     * applied at the camera session level).
     */
    @Volatile var autoFrame = false
    private var lastPlateCheck = 0L

    private fun detectPlate(bitmap: Bitmap) {
        val now = System.currentTimeMillis()
        if (now - lastPlateCheck < 2500) return
        lastPlateCheck = now
        val cam = cameraRef ?: return
        val zs = cam.cameraInfo.zoomState.value ?: return
        val W = 160; val H = 120
        val small = Bitmap.createScaledBitmap(bitmap, W, H, true)
        val px = IntArray(W * H)
        small.getPixels(px, 0, W, 0, 0, W, H)
        small.recycle()
        val luma = IntArray(W * H) { i ->
            ((px[i] shr 16 and 0xFF) * 30 + (px[i] shr 8 and 0xFF) * 59 + (px[i] and 0xFF) * 11) / 100
        }

        // Otsu threshold: separate the bright plate (or printer shell) from the rest,
        // adapting to whatever lighting we have.
        val hist = IntArray(256)
        for (l in luma) hist[l]++
        val total = W * H
        var sumAll = 0L
        for (v in 0..255) sumAll += v.toLong() * hist[v]
        var wB = 0; var sumB = 0L; var bestVar = -1f; var thresh = 128
        for (v in 0..255) {
            wB += hist[v]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += v.toLong() * hist[v]
            val mB = sumB.toFloat() / wB
            val mF = (sumAll - sumB).toFloat() / wF
            val between = wB.toFloat() * wF * (mB - mF) * (mB - mF)
            if (between > bestVar) { bestVar = between; thresh = v }
        }

        // flood fill: largest connected bright region = candidate plate
        val visited = BooleanArray(total)
        var bestArea = 0; var bestIdx = -1
        val stack = IntArray(total)
        for (start in 0 until total) {
            if (visited[start] || luma[start] <= thresh) continue
            var sp = 0; stack[sp++] = start; visited[start] = true
            var area = 0; var minX = W; var maxX = 0; var minY = H; var maxY = 0
            while (sp > 0) {
                val i = stack[--sp]
                val x = i % W; val y = i / W
                area++
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (x > 0 && !visited[i - 1] && luma[i - 1] > thresh) { visited[i - 1] = true; stack[sp++] = i - 1 }
                if (x < W - 1 && !visited[i + 1] && luma[i + 1] > thresh) { visited[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && !visited[i - W] && luma[i - W] > thresh) { visited[i - W] = true; stack[sp++] = i - W }
                if (y < H - 1 && !visited[i + W] && luma[i + W] > thresh) { visited[i + W] = true; stack[sp++] = i + W }
            }
            if (area > bestArea) { bestArea = area; bestIdx = minY * W + minX; 
                lastBlobMinX = minX; lastBlobMaxX = maxX; lastBlobMinY = minY; lastBlobMaxY = maxY }
        }
        if (bestIdx < 0 || bestArea < total * 0.04f) return // nothing plate-sized visible

        // shape sanity: the plate (possibly foreshortened) is a fairly coherent blob
        val bw = lastBlobMaxX - lastBlobMinX + 1
        val bh = lastBlobMaxY - lastBlobMinY + 1
        val bboxArea = bw * bh
        val fill = bestArea.toFloat() / bboxArea
        if (fill < 0.35f) return // ragged shape — probably not the plate; don't touch zoom

        val spanX = (bw.toFloat() / W).coerceAtLeast(0.15f)
        val spanY = (bh.toFloat() / H).coerceAtLeast(0.12f)
        // fill ~80% of the frame; fit the larger span so the whole plate stays visible
        val target = (0.8f / maxOf(spanX, spanY)).coerceIn(1.0f, 3.0f)
            .coerceAtMost(zs.maxZoomRatio)
        val cur = zs.zoomRatio
        if (Math.abs(target - cur) > 0.08f) {
            runCatching { cam.cameraControl.setZoomRatio(target) }
                .onFailure { android.util.Log.e("CameraEngine", "auto-frame zoom failed", it) }
            android.util.Log.i("CameraEngine",
                "auto-frame: blob ${bw}x${bh} fill=${"%.2f".format(fill)} zoom $cur -> $target")
        }
    }

    // blob bbox scratch (filled during flood fill)
    private var lastBlobMinX = 0; private var lastBlobMaxX = 0
    private var lastBlobMinY = 0; private var lastBlobMaxY = 0

    // ================= night mode =================

    /** 0 = off, 1 = auto (detect darkness), 2 = always on. */
    @Volatile var nightMode = 0
    /** Whether the LED torch may be used when night vision engages. */
    @Volatile var nightTorch = false

    /**
     * True while the camera runs in real night-vision mode: use cases are rebuilt
     * with manual AE off, high sensor sensitivity and a long exposure time
     * (Camera2 interop), plus optional torch.
     */
    @Volatile var nightActive = false
        private set

    private var cameraRef: androidx.camera.core.Camera? = null
    private var lastBindContext: Context? = null
    private var lastBindOwner: androidx.lifecycle.LifecycleOwner? = null
    private var lastBindView: PreviewView? = null
    private var lastNightCheck = 0L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** (mean luma 0-255, dark-pixel fraction) of a small sample of the frame. */
    private fun frameStats(bitmap: Bitmap): Pair<Int, Float> {
        val small = Bitmap.createScaledBitmap(bitmap, 32, 24, true)
        val px = IntArray(32 * 24)
        small.getPixels(px, 0, 32, 0, 0, 32, 24)
        small.recycle()
        var sum = 0L
        var darkPx = 0
        for (p in px) {
            val l = ((p shr 16 and 0xFF) * 30 + (p shr 8 and 0xFF) * 59 + (p and 0xFF) * 11) / 100
            sum += l
            if (l < 30) darkPx++
        }
        return Pair((sum / px.size).toInt(), darkPx.toFloat() / px.size)
    }

    // no-torch fallback: ISO 6400, 1/10 s manual long exposure (AE off)
    private val NIGHT_ISO = 6400
    private val NIGHT_EXPOSURE_NS = 100_000_000L

    /** Applies manual night exposure to a CameraX use case builder. */
    private fun applyNightInterop(builder: androidx.camera.core.ImageCapture.Builder) {
        val ext = androidx.camera.camera2.interop.Camera2Interop.Extender(builder)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE,
            android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE_OFF)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_SENSITIVITY, NIGHT_ISO)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME, NIGHT_EXPOSURE_NS)
    }

    private fun applyNightInterop(builder: androidx.camera.core.ImageAnalysis.Builder) {
        val ext = androidx.camera.camera2.interop.Camera2Interop.Extender(builder)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE,
            android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE_OFF)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_SENSITIVITY, NIGHT_ISO)
        ext.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME, NIGHT_EXPOSURE_NS)
    }

    /**
     * Engage/disengage night vision.
     *
     * Strategy (most reliable first):
     *  - torch allowed  → keep auto-exposure ON and just turn the LED torch on;
     *    the flashlight illuminates the scene and AE adapts — works on every device.
     *  - no torch       → rebuild use cases with manual exposure: AE off, ISO 6400,
     *    1/15 s shutter (Camera2 interop; devices that ignore it fall back to AE).
     */
    private fun applyNight(bright: Boolean) {
        if (nightActive == bright) return
        nightActive = bright
        android.util.Log.i("CameraEngine",
            "night mode ${if (bright) "ON (torch=${nightTorch})" else "OFF"}")
        val ctx = lastBindContext ?: return
        val owner = lastBindOwner ?: return
        mainHandler.post {
            runCatching { rebind(ctx, owner, lastBindView) }
                .onFailure { android.util.Log.e("CameraEngine", "night rebind failed", it) }
        }
    }

    /** Torch follows the night state; re-applied after every rebind. */
    private fun applyTorch() {
        val cam = cameraRef ?: return
        val want = nightActive && nightTorch
        runCatching { cam.cameraControl.enableTorch(want) }
            .onFailure { android.util.Log.e("CameraEngine", "enableTorch($want) failed", it) }
        android.util.Log.i("CameraEngine", "torch -> $want")
    }

    /**
     * Immediate update when the user flips the torch switch: rebuild the use cases
     * (manual exposure on/off) and re-apply the torch.
     */
    fun applyTorchNow() {
        mainHandler.post {
            val ctx = lastBindContext
            val owner = lastBindOwner
            if (nightActive && ctx != null && owner != null) {
                runCatching { rebind(ctx, owner, lastBindView) }
                    .onFailure { android.util.Log.e("CameraEngine", "torch rebind failed", it) }
            } else {
                applyTorch()
            }
        }
    }

    /** Mean-luma darkness detection with hysteresis, checked ~every 2 s. */
    private fun checkNight(bitmap: Bitmap) {
        when (nightMode) {
            0 -> { applyNight(false); return }
            2 -> { applyNight(true); return }
        }
        val now = System.currentTimeMillis()
        // model-driven night mode: dark_scene confidence from the multi-task model
        if (modelNightConf >= 0 && now - modelNightAt < 8000) {
            val dark = when {
                nightActive && nightTorch -> {
                    // our torch lights the scene (conf reads ~0) — hold, unless the
                    // frame is far brighter than the torch alone could make it
                    val (luma, darkFrac) = frameStats(bitmap)
                    modelNightConf > 0.15f || !(darkFrac < 0.05f && luma > 140)
                }
                nightActive -> modelNightConf > 0.30f
                else -> modelNightConf > 0.60f
            }
            if (dark != nightActive) {
                android.util.Log.i("CameraEngine",
                    "night check (model): conf=${"%.2f".format(modelNightConf)} -> ${if (dark) "DARK" else "LIGHT"}")
                applyNight(dark)
            }
            return
        }
        if (now - lastNightCheck < 2000) return
        lastNightCheck = now
        val small = Bitmap.createScaledBitmap(bitmap, 32, 24, true)
        val px = IntArray(32 * 24)
        small.getPixels(px, 0, 32, 0, 0, 32, 24)
        small.recycle()
        var sum = 0L
        var darkPx = 0
        for (p in px) {
            val l = ((p shr 16 and 0xFF) * 30 + (p shr 8 and 0xFF) * 59 + (p and 0xFF) * 11) / 100
            sum += l
            if (l < 30) darkPx++ // near-black pixels: the room is unlit
        }
        val luma = (sum / px.size).toInt()
        val darkFrac = darkPx.toFloat() / px.size
        // Hue histogram, not mean luma: auto-exposure brightens a dark room enough
        // that the MEAN rises above any fixed threshold, but the pixels stay dark
        // hues. Lights off = a majority of the frame is near-black.
        // hysteresis: engage at >55% dark pixels, release below 30%.
        // While OUR torch is lighting the scene, don't release — the brightness we
        // see is ours, not the room lights. Only stand down if the frame is much
        // brighter than the torch alone can make it (real lights turned on).
        val dark = when {
            nightActive && nightTorch -> !(darkFrac < 0.05f && luma > 140)
            nightActive -> darkFrac > 0.30f || luma < 25
            else -> darkFrac > 0.55f || (darkFrac > 0.40f && luma < 25)
        }
        if (dark != nightActive) {
            android.util.Log.i("CameraEngine",
                "night check: darkFrac=${"%.2f".format(darkFrac)} luma=$luma -> ${if (dark) "DARK" else "LIGHT"}")
            applyNight(dark)
        }
    }

    /** Unbind only the preview use case; analysis keeps running for timelapse/stream. */
    fun unbindPreview() {
        val provider = cameraProvider ?: return
        boundPreview?.let { provider.unbind(it) }
        boundPreview = null
    }

    /** Rotate for display, downscale and JPEG-encode the analysis frame for streaming. */
    private fun publishStreamFrame(bmp: Bitmap, rotationDegrees: Int) {
        if (!streamRequested) return // nobody listening — skip the JPEG encode
        // heat: JPEG encode is the second-biggest CPU burner — cap the stream at ~10 fps
        val nowEnc = System.currentTimeMillis()
        if (nowEnc - lastStreamEncodeAt < 100) return
        lastStreamEncodeAt = nowEnc
        runCatching {
            var out = bmp
            val rotated: Bitmap? = if (rotationDegrees != 0) {
                val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { out = it }
            } else null
            if (out.width > 640) {
                val h = out.height * 640 / out.width
                out = Bitmap.createScaledBitmap(out, 640, h, true)
            }
            // digital crop around the plate (auto-framing)
            val crop = streamCrop
            if (crop != null) {
                val cropped = cropBitmap(out, crop)
                if (out !== bmp) out.recycle()
                out = cropped
            }
            // night vision: mild lift on top of the manual exposure boost
            if (nightActive) {
                val boosted = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(boosted)
                val paint = android.graphics.Paint().apply {
                    colorFilter = android.graphics.ColorMatrixColorFilter(
                        android.graphics.ColorMatrix().apply { setScale(1.4f, 1.4f, 1.4f, 1f) })
                }
                canvas.drawBitmap(out, 0f, 0f, paint)
                if (out !== bmp) out.recycle()
                out = boosted
            }
            val bos = java.io.ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 60, bos)
            latestJpeg.set(bos.toByteArray())
            frameSeq.incrementAndGet()
            if (rotated != null && rotated !== bmp) rotated.recycle()
        }
    }

    // ================= timelapse gallery =================

    data class TimelapseVideo(val file: File, val name: String, val sizeMb: Double, val date: Long)

    fun galleryVideos(): List<TimelapseVideo> =
        timelapseRoot.listFiles { f -> f.extension == "mp4" }
            ?.sortedByDescending { it.lastModified() }
            ?.map { TimelapseVideo(it, it.name, it.length() / 1e6, it.lastModified()) }
            ?: emptyList()

    fun inProgressInfo(): Pair<Int, String?> {
        val inProg = File(timelapseRoot, "in_progress")
        val dirs = timelapseRoot.listFiles { d -> d.isDirectory }
        var best: Pair<Int, String?> = 0 to null
        (dirs ?: emptyArray()).forEach { d ->
            if (d.name != "in_progress") {
                val n = d.listFiles { f -> f.extension == "jpg" }?.size ?: 0
                if (n > best.first) best = n to d.name
            }
        }
        return best
    }

    fun deleteVideo(f: File) = f.delete()

    private var framesDir: File? = null
    private var frameCount = 0
    private var printName = "unknown"
    private var capturing = false

    // detection
    var detectionEnabled = false
    var detectionSensitivity = 3 // 1..5
    private var lastAnalysis: ByteArray? = null
    var onDetectionAlert: ((String) -> Unit)? = null
    // AI (Obico) detection
    var useAiModel: Boolean = false
    private var aiDetector: ObicoDetector? = null
    private var aiDetectorFailed = false
    private var aiConsecutiveHits = 0
    private var aiLastHitAt = 0L
    private var lastAiAt = 0L
    private var lastStreamEncodeAt = 0L
    private var alertCooldown = 0L

    // ================= captures =================

    private var lastCapturedLayer = -1

    fun onPrintStart(filename: String) {
        if (capturing) return // already capturing (dedupe: bridge + watcher both fire)
        android.util.Log.i("CameraEngine", "timelapse: print start '$filename'")
        printName = filename.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(48).ifBlank { "print" }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        framesDir = File(timelapseRoot, "${ts}_$printName").apply { mkdirs() }
        frameCount = 0
        lastCapturedLayer = -1
        capturing = true
    }

    fun onPrintEnd(successful: Boolean) {
        if (!capturing) return // dedupe
        android.util.Log.i("CameraEngine", "timelapse: print end (ok=$successful, frames=$frameCount)")
        capturing = false
        val dir = framesDir ?: return
        val frames = dir.listFiles { f -> f.extension == "jpg" }?.sortedBy { it.name } ?: return
        if (frames.size >= 5) {
            val out = File(timelapseRoot, "${dir.name}.mp4")
            Thread {
                val ok = runCatching { assembleMp4(frames, out, fps = 10) }
                    .onFailure { android.util.Log.e("CameraEngine", "timelapse: assemble failed", it) }
                    .isSuccess
                android.util.Log.i("CameraEngine",
                    "timelapse: assembled ${out.name} (${out.length() / 1e6} MB) ok=$ok")
            }.start()
        } else {
            android.util.Log.w("CameraEngine", "timelapse: only ${frames.size} frames — not assembling")
        }
    }

    fun onLayerChange(current: Int, total: Int) {
        if (!capturing) return
        if (current == lastCapturedLayer) return // one photo per layer, even with two event sources
        lastCapturedLayer = current
        if (imageCapture == null) {
            android.util.Log.w("CameraEngine", "timelapse: no imageCapture bound — frame skipped")
            return
        }
        // don't snap immediately: wait until the scene settles (printhead parked /
        // same visual position as the previous layer) before taking the photo
        pendingLayerCapture = true
        pendingLayerNum = current
        pendingSince = System.currentTimeMillis()
        settleFrames = 0
    }

    // ---- layer-settle snapshot logic ----
    @Volatile private var pendingLayerCapture = false
    private var pendingLayerNum = 0
    private var pendingSince = 0L
    private var settleFrames = 0
    private var settlePrevFrame: ByteArray? = null
    private var lastSettleCheck = 0L

    /** Mean abs luma diff vs the previous analyzer frame (0-255 scale). */
    /**
     * Mean abs luma diff vs the previous frame. When the model has a plate box,
     * only the print region is judged — background/gantry motion can't delay the
     * layer snapshot; this is the object-detection-guided version of "same
     * printhead position each layer". Buffer stays full-frame sized so a moving
     * crop doesn't reset the comparison.
     */
    private fun frameDiff(bitmap: Bitmap): Double {
        val crop = smoothBox
        val small = Bitmap.createScaledBitmap(bitmap, 64, 48, true)
        val px = IntArray(64 * 48)
        small.getPixels(px, 0, 64, 0, 0, 64, 48)
        small.recycle()
        val cur = ByteArray(px.size)
        for (i in px.indices)
            cur[i] = (((px[i] shr 16 and 0xFF) * 30 + (px[i] shr 8 and 0xFF) * 59 + (px[i] and 0xFF) * 11) / 100).toByte()
        val prev = settlePrevFrame
        settlePrevFrame = cur
        if (prev == null) return 255.0
        // judge only inside the plate box when the model provides one
        var sum = 0L; var count = 0
        val x0: Int; val y0: Int; val x1: Int; val y1: Int
        if (crop != null) {
            x0 = (crop[0] * 64).toInt().coerceIn(0, 63)
            y0 = (crop[1] * 48).toInt().coerceIn(0, 47)
            x1 = (crop[2] * 64).toInt().coerceIn(x0 + 4, 64)
            y1 = (crop[3] * 48).toInt().coerceIn(y0 + 4, 48)
        } else { x0 = 0; y0 = 0; x1 = 64; y1 = 48 }
        for (y in y0 until y1) {
            val row = y * 64
            for (x in x0 until x1) {
                val i = row + x
                sum += Math.abs(cur[i] - prev[i])
                count++
            }
        }
        if (count == 0) return 255.0
        return sum.toDouble() / count
    }

    /**
     * Called per analyzer frame. When a layer-change capture is pending, waits
     * until the frame is stable (printhead parked in a consistent spot) for
     * several consecutive frames, then takes the snapshot. A 45 s timeout keeps
     * a layer from being lost if the scene never fully settles.
     */
    private fun maybeCaptureSettledLayer(bitmap: Bitmap) {
        if (!capturing || !pendingLayerCapture) return
        val now = System.currentTimeMillis()
        if (now - lastSettleCheck < 100) return // ~10fps is plenty for settle detection
        lastSettleCheck = now
        val diff = frameDiff(bitmap)
        if (diff < 3.5) settleFrames++ else settleFrames = 0
        val timeout = now - pendingSince > 45_000
        if (settleFrames >= 5 || timeout) {
            pendingLayerCapture = false
            settleFrames = 0
            settlePrevFrame = null
            android.util.Log.i("CameraEngine",
                "timelapse: layer $pendingLayerNum snapshot (settled=${settleFrames >= 5})")
            captureFrame("layer_${pendingLayerNum.toString().padStart(5, '0')}.jpg")
        }
    }

    /**
     * Assemble videos for any frame directories left behind without an end event
     * (app killed mid-print, websocket dropped, cancelled print whose end event was
     * missed). Safe to call at startup — skips dirs that already have their mp4.
     */
    fun sweepOrphanCaptures() {
        Thread {
            val dirs = timelapseRoot.listFiles { d -> d.isDirectory } ?: return@Thread
            for (dir in dirs) {
                if (capturing && dir == framesDir) continue // active capture, not orphaned
                val frames = dir.listFiles { f -> f.extension == "jpg" }
                    ?.sortedBy { it.name } ?: continue
                val mp4 = File(timelapseRoot, "${dir.name}.mp4")
                if (frames.size >= 5 && !mp4.exists()) {
                    android.util.Log.i("CameraEngine",
                        "timelapse: orphan sweep — assembling ${dir.name} (${frames.size} frames)")
                    runCatching { assembleMp4(frames, mp4, fps = 10) }
                        .onSuccess { android.util.Log.i("CameraEngine", "timelapse: orphan ${dir.name} assembled") }
                        .onFailure { android.util.Log.e("CameraEngine", "timelapse: orphan assemble failed", it) }
                }
                if (frames.isEmpty() && !mp4.exists()) dir.deleteRecursively() // empty junk
            }
        }.start()
    }

    fun captureManual() {
        captureFrame("manual_${System.currentTimeMillis()}.jpg")
    }

    private fun captureFrame(name: String) {
        val ic = imageCapture ?: return
        val file = File(framesDir ?: timelapseRoot, name)
        val out = ImageCapture.OutputFileOptions.Builder(file).build()
        ic.takePicture(out, androidx.core.content.ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    frameCount++
                }
                override fun onError(exc: ImageCaptureException) {
                    android.util.Log.e("CameraEngine", "timelapse: capture '$name' failed: ${exc.message}", exc)
                }
            })
    }

    // ================= analysis =================

    // ---- multi-task model (m5c_multi.onnx): 0=plate, 1=failure, 2=dark_scene ----

    private var multiDetector: ObicoDetector? = null
    private var multiFailed = false
    private var lastMultiAt = 0L
    private var lastMultiHits: List<ObicoDetector.Detection> = emptyList()
    @Volatile var modelNightConf = -1f // model's dark_scene confidence; -1 = unavailable
    private var modelNightAt = 0L

    private fun multiDetector(): ObicoDetector? {
        if (multiFailed) return null
        if (multiDetector == null) {
            val assetExists = runCatching {
                context.assets.open("ai/m5c_multi.onnx").use { it.read() }
                true
            }.getOrDefault(false)
            if (!assetExists) { multiFailed = true; return null }
            multiDetector = runCatching { ObicoDetector(context, "ai/m5c_multi.onnx") }
                .onSuccess { android.util.Log.i("CameraEngine", "multi-task model loaded (plate/failure/dark)") }
                .onFailure { multiFailed = true; android.util.Log.e("CameraEngine", "multi model load failed", it) }
                .getOrNull()
        }
        return multiDetector
    }

    /**
     * Per-frame pipeline. The multi-task model (when present) drives failure
     * detection, night mode and auto-framing from one inference; the heuristics
     * below are fallbacks.
     */
    fun processFrame(bitmap: Bitmap) {
        maybeCaptureSettledLayer(bitmap)
        if (autoFrame) stepZoom()
        val det = multiDetector()
        val now = System.currentTimeMillis()
        if (det != null) {
            val interval = if (capturing && detectionEnabled) 900L else 1800L
            if (now - lastMultiAt >= interval) {
                lastMultiAt = now
                val hits = runCatching { det.detect(bitmap, confThresh = 0.30f) }
                    .onFailure { android.util.Log.e("CameraEngine", "multi inference failed", it) }
                    .getOrDefault(emptyList())
                lastMultiHits = hits
                // night: dark_scene confidence (EMA-smoothed)
                val dark = hits.filter { it.cls == 2 }.maxOfOrNull { it.conf } ?: 0f
                modelNightConf = if (modelNightConf < 0) dark else modelNightConf * 0.6f + dark * 0.4f
                modelNightAt = now
                checkNight(bitmap)
                // drop the digital crop if the plate hasn't been seen for a while
                if (autoFrame && System.currentTimeMillis() - lastPlateSeen > 10_000) {
                    streamCrop = null
                }
                // auto-frame: plate box drives zoom
                val plate = hits.filter { it.cls == 0 && it.conf > 0.3 }.maxByOrNull { it.conf }
                if (autoFrame && plate == null &&
                    System.currentTimeMillis() - lastNoPlateLog > 15_000) {
                    lastNoPlateLog = System.currentTimeMillis()
                    val best = hits.maxByOrNull { it.conf }
                    android.util.Log.w("CameraEngine",
                        "auto-frame: no plate detection (best hit: cls=${best?.cls} conf=${best?.conf})")
                }
                if (autoFrame && plate != null) {
                    applyPlateZoom(plate, bitmap.width, bitmap.height)
                }
                // failure alerts
                if (detectionEnabled && capturing) {
                    val failures = hits.filter { it.cls == 1 }
                    if (failures.isNotEmpty()) {
                        aiConsecutiveHits++
                        if (aiConsecutiveHits >= 2 && now - aiLastHitAt > 60_000) {
                            aiLastHitAt = now
                            val best = failures.maxByOrNull { it.conf }!!
                            onDetectionAlert?.invoke(
                                "AI FAILURE DETECTED (confidence ${"%.0f".format(best.conf * 100)}%) — " +
                                    "review the print or stop it.")
                        }
                    } else {
                        aiConsecutiveHits = 0
                    }
                }
            }
            // heuristics only fill gaps when the model hasn't run recently
            if (now - lastMultiAt < 6000) return
        }
        analyzeFrame(bitmap)
        checkNight(bitmap)
        if (autoFrame) detectPlate(bitmap)
    }

    /**
     * Digital crop around the plate (fractions x1,y1,x2,y2). Camera zoom can only
     * center-zoom; the plate sits low in a front mount, so the stream and timelapse
     * are cropped to the plate region for true pan+zoom framing. Null = full frame.
     */
    @Volatile var streamCrop: FloatArray? = null
    private var cropAtPrint: FloatArray? = null
    private var lastPlateSeen = 0L
    private var zoomTarget = 1.0f
    private var smoothBox: FloatArray? = null
    private var lastNoPlateLog = 0L

    /** Zoom (modest — resolution only) and set the digital crop for the plate box. */
    private fun applyPlateZoom(d: ObicoDetector.Detection, frameW: Int, frameH: Int) {
        lastPlateSeen = System.currentTimeMillis()
        // EMA-smooth the plate box so the crop doesn't jitter between detections
        val raw = floatArrayOf(d.left / frameW.toFloat(), d.top / frameH.toFloat(),
            d.right / frameW.toFloat(), d.bottom / frameH.toFloat())
        smoothBox = smoothBox?.let { s -> FloatArray(4) { i -> s[i] * 0.65f + raw[i] * 0.35f } } ?: raw
        val b = smoothBox!!
        val spanX = ((b[2] - b[0])).coerceAtLeast(0.15f)
        val spanY = ((b[3] - b[1])).coerceAtLeast(0.12f)
        cameraRef?.cameraInfo?.zoomState?.value?.let { zs ->
            val newTarget = (0.8f / maxOf(spanX, spanY)).coerceIn(1.0f, 1.8f)
                .coerceAtMost(zs.maxZoomRatio)
            if (Math.abs(newTarget - zoomTarget) > 0.1f) {
                android.util.Log.i("CameraEngine",
                    "auto-frame: plate ${"%.0f".format(spanX * 100)}x${"%.0f".format(spanY * 100)}%, zoom target $zoomTarget -> $newTarget")
            }
            zoomTarget = newTarget
        }
        // digital crop: smoothed plate box + ~25% margin, clamped to the frame
        val mx = maxOf((b[2] - b[0]) * 0.25f, 24f / frameW)
        val my = maxOf((b[3] - b[1]) * 0.25f, 24f / frameH)
        val x1 = (b[0] - mx).coerceIn(0f, 1f)
        val y1 = (b[1] - my).coerceIn(0f, 1f)
        val x2 = (b[2] + mx).coerceIn(0f, 1f)
        val y2 = (b[3] + my).coerceIn(0f, 1f)
        streamCrop = floatArrayOf(x1, y1, x2, y2)
    }

    /**
     * Exponential-ease the camera zoom toward zoomTarget. Throttled to one
     * command per 120 ms — a per-frame command storm can stall the sensor.
     */
    private fun stepZoom() {
        val cam = cameraRef ?: return
        val now = System.currentTimeMillis()
        if (now - lastZoomStep < 120) return
        val zs = cam.cameraInfo.zoomState.value ?: return
        val cur = zs.zoomRatio
        val t = zoomTarget
        if (Math.abs(t - cur) < 0.02f) return
        lastZoomStep = now
        val next = cur + (t - cur) * 0.22f // 22% of the gap per step ≈ smooth glide
        runCatching { cam.cameraControl.setZoomRatio(next) }
            .onFailure { android.util.Log.e("CameraEngine", "auto-frame zoom step failed", it) }
    }
    private var lastZoomStep = 0L

    /** Crop helper: fractions -> pixel rect inside the bitmap. */
    // reusable scratch buffer for the stream crop — avoids a fresh 640x480
    // allocation (and the GC churn behind it) every single frame
    private var cropScratch: Bitmap? = null

    private fun cropBitmap(bmp: Bitmap, crop: FloatArray): Bitmap {
        val x = (crop[0] * bmp.width).toInt().coerceIn(0, bmp.width - 8)
        val y = (crop[1] * bmp.height).toInt().coerceIn(0, bmp.height - 8)
        val w = ((crop[2] - crop[0]) * bmp.width).toInt().coerceIn(8, bmp.width - x)
        val h = ((crop[3] - crop[1]) * bmp.height).toInt().coerceIn(8, bmp.height - y)
        var scratch = cropScratch
        if (scratch == null || scratch.width != w || scratch.height != h || scratch.isRecycled) {
            cropScratch?.recycle()
            scratch = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cropScratch = scratch
        }
        val canvas = android.graphics.Canvas(scratch)
        canvas.drawBitmap(bmp, android.graphics.Rect(x, y, x + w, y + h),
            android.graphics.Rect(0, 0, w, h), null)
        return scratch
    }

    /** Analyze the latest captured/preview frame for failure anomalies (fallback paths). */
    fun analyzeFrame(bitmap: Bitmap) {
        if (!detectionEnabled || !capturing) return

        if (useAiModel) {
            // heat: ONNX 416x416 inference is expensive — cap it at ~1.25 fps
            val nowAi = System.currentTimeMillis()
            if (nowAi - lastAiAt < 800) return
            lastAiAt = nowAi
            val det = aiDetector()
            if (det != null) {
                val hits = runCatching { det.detect(bitmap, confThresh = 0.35f) }.getOrDefault(emptyList())
                val now = System.currentTimeMillis()
                if (hits.isNotEmpty()) {
                    aiConsecutiveHits++
                    if (aiConsecutiveHits >= 2 && now - aiLastHitAt > 60_000) {
                        aiLastHitAt = now
                        val best = hits.maxByOrNull { it.conf }!!
                        onDetectionAlert?.invoke(
                            "AI FAILURE DETECTED (confidence ${"%.0f".format(best.conf * 100)}%) — " +
                                "review the print or stop it.")
                    }
                } else {
                    aiConsecutiveHits = 0
                }
                return
            }
        }
        // heuristic fallback below
        val small = Bitmap.createScaledBitmap(bitmap, 64, 48, true)
        val bytes = ByteArray(64 * 48)
        val px = IntArray(64 * 48)
        small.getPixels(px, 0, 64, 0, 0, 64, 48)
        for (i in px.indices) bytes[i] = (((px[i] shr 16 and 0xFF) * 30 + (px[i] shr 8 and 0xFF) * 59 + (px[i] and 0xFF) * 11) / 100).toByte()
        val prev = lastAnalysis
        lastAnalysis = bytes
        if (prev == null) return

        // mean abs diff — sudden large global change mid-print = anomaly (dragged blob / layer shift / object gone)
        var diff = 0L
        for (i in bytes.indices) diff += Math.abs(bytes[i] - prev[i])
        val meanDiff = diff.toDouble() / bytes.size
        // threshold scales with sensitivity (5 = most sensitive)
        val threshold = 26.0 - detectionSensitivity * 3.0
        val now = System.currentTimeMillis()
        if (meanDiff > threshold && now - alertCooldown > 30_000) {
            alertCooldown = now
            onDetectionAlert?.invoke("Anomaly detected (frame change ${"%.1f".format(meanDiff)}) — review print or stop it.")
        }
    }

    private fun aiDetector(): ObicoDetector? {
        if (aiDetectorFailed) return null
        if (aiDetector == null) {
            aiDetector = runCatching { ObicoDetector(context) }
                .onSuccess { android.util.Log.i("CameraEngine", "Obico AI model loaded (416x416)") }
                .onFailure {
                    aiDetectorFailed = true
                    android.util.Log.e("CameraEngine", "Obico AI model load failed", it)
                }
                .getOrNull()
        }
        return aiDetector
    }

    /** Pre-loads the AI model so the first detection is fast. */
    fun warmupAi() {
        Thread { aiDetector() }.start()
    }

    // ================= mp4 assembly =================

    private fun assembleMp4(frames: List<File>, out: File, fps: Int) {
        if (out.exists()) out.delete()
        val first = decodeSquare(frames[0], 640)
        val w = first.width
        val h = first.height
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        var track = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()

        var frameIdx = 0L
        for (f in frames) {
            val bmp = decodeSquare(f, 640)
            val nv21 = argbToNv21(bmp)
            val sw = swapToSemiPlanar(nv21, w, h)
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val buf = codec.getInputBuffer(idx)!!
                buf.clear(); buf.put(sw)
                codec.queueInputBuffer(idx, 0, sw.size, frameIdx * 1_000_000 / fps, 0)
                frameIdx++
            }
            while (true) {
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat); muxer.start(); muxerStarted = true
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    if (muxerStarted && info.size > 0) muxer.writeSampleData(track, ob, info)
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else break
            }
            bmp.recycle()
        }
        // EOS
        codec.queueInputBuffer(codec.dequeueInputBuffer(10_000), 0, 0, frameIdx * 1_000_000 / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var tries = 0
        while (tries++ < 100) {
            val oi = codec.dequeueOutputBuffer(info, 10_000)
            if (oi >= 0) {
                val ob = codec.getOutputBuffer(oi)!!
                if (muxerStarted && info.size > 0) muxer.writeSampleData(track, ob, info)
                codec.releaseOutputBuffer(oi, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break
        }
        codec.stop(); codec.release()
        muxer.stop(); muxer.release()
    }

    private fun decodeSquare(f: File, target: Int): Bitmap {
        val bmp = BitmapFactory.decodeFile(f.absolutePath)
        val rot = when (runCatching {
            ExifInterface(f.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        }.getOrDefault(1)) {
            90 -> 90f; 3 -> 180f; 270 -> 270f; 6 -> 90f; 8 -> 270f
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val m = Matrix().apply { postRotate(rot) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        val w = if (rotated.width >= rotated.height) target else target * rotated.width / rotated.height
        val h = if (rotated.height > rotated.width) target else target * rotated.height / rotated.width
        val scaled = Bitmap.createScaledBitmap(rotated, w, h, true)
        // ensure even dims
        val ew = w - (w % 2); val eh = h - (h % 2)
        return if (ew != w || eh != h) Bitmap.createScaledBitmap(scaled, ew, eh, true) else scaled
    }

    private fun argbToNv21(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)
        var yi = 0; var ui = ySize; var vi = ySize + ySize / 4
        for (y in 0 until h) for (x in 0 until w) {
            val p = argb[yi]
            val r = p shr 16 and 0xFF; val g = p shr 8 and 0xFF; val b = p and 0xFF
            val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
            out[yi++] = yy.coerceIn(0, 255).toByte()
            if (y % 2 == 0 && x % 2 == 0) {
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                out[ui++] = u.coerceIn(0, 255).toByte()
                out[vi++] = v.coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /** NV12(Y+UV interleaved) → NV21-style semi-planar (Y + VU) that YUV420SemiPlanar expects on most encoders. */
    private fun swapToSemiPlanar(nv21: ByteArray, w: Int, h: Int): ByteArray {
        val ySize = w * h
        val out = nv21.copyOf()
        // input built as Y + U plane + V plane; semiplanar wants Y + interleaved VU
        val uSize = ySize / 4
        for (i in 0 until uSize) {
            out[ySize + 2 * i] = nv21[ySize + uSize + i]         // V
            out[ySize + 2 * i + 1] = nv21[ySize + i]             // U
        }
        return out
    }
}
