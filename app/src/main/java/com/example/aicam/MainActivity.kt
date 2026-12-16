package com.example.aicam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.provider.MediaStore
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), Choreographer.FrameCallback {
    private class Cand(val r: RectF, val prior: Float, val label: String, val scene: Boolean = false, val aes: Float = 0f)
    private class Labeled(val r: RectF, val prior: Float, val label: String, val t: Long)

    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var flashView: View
    private lateinit var flashBtn: ImageView
    private lateinit var aiBtn: ImageView
    private lateinit var shutter: ShutterView
    private lateinit var recordBtn: RecordView
    private lateinit var zoomBtns: List<TextView>
    private val presets = floatArrayOf(1f, 2f, 5f, 10f)
    private var activePreset = -2

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var started = false
    private val exec = Executors.newSingleThreadExecutor()

    @Volatile private var aiOn = false
    @Volatile private var recordingActive = false
    private var flashOn = false

    private var zs: ZoomState? = null
    private var curZoom = 1f
    private var wantZoom = 1f
    private var lastSentZoom = -1f
    private var autoZoomed = false
    private var manualUntilMs = 0L

    private var lost = 0
    private var stable = 0
    private var haveBox = false
    private var shownBox: RectF? = null
    private var shownLabel = ""
    // analyzer thread only:
    private var lastBox: RectF? = null
    private val labeled = ArrayList<Labeled>()
    @Volatile private var scenePrior = 0f
    @Volatile private var sceneLabel = ""
    @Volatile private var sceneT = 0L
    @Volatile private var screenLike = false
    @Volatile private var labelBusy = false
    private var lastLabelMs = 0L
    private val labelExec = Executors.newSingleThreadExecutor()
    private val labeledLock = Any()

    private var lastFrameNs = 0L

    private val objDetector by lazy {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects().enableClassification().build()
        )
    }
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.45f).build())
    }
    private val faceDetector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.1f).build()
        )
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        flashView = findViewById(R.id.flash)
        flashBtn = findViewById(R.id.flashBtn)
        aiBtn = findViewById(R.id.aiBtn)
        shutter = findViewById(R.id.shutter)
        recordBtn = findViewById(R.id.recordBtn)
        zoomBtns = listOf(R.id.z1, R.id.z2, R.id.z5, R.id.z10).map { findViewById<TextView>(it) }

        for (v in listOf<View>(flashBtn, aiBtn, shutter, recordBtn) + zoomBtns) soft(v)
        zoomBtns.forEachIndexed { i, tv -> tv.setOnClickListener { setZoom(presets[i]) } }
        aiBtn.setOnClickListener { setAi(!aiOn) }
        flashBtn.setOnClickListener { toggleFlash() }
        recordBtn.setOnClickListener { toggleRecord() }
        shutter.setOnClickListener {
            flashView.alpha = 0.7f
            flashView.animate().alpha(0f).setDuration(220).start()
            takePhoto()
        }

        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (cam) startCamera()
        if (!cam || !mic) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onResume() {
        super.onResume()
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onPause() {
        super.onPause()
        Choreographer.getInstance().removeFrameCallback(this)
        recording?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdown()
        labelExec.shutdown()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(rc, p, g)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    /** Soft press feedback: shrink slightly on touch, spring back gently on release. */
    @SuppressLint("ClickableViewAccessibility")
    private fun soft(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(OvershootInterpolator(2f)).start()
            }
            false
        }
    }

    private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    private fun setAi(on: Boolean) {
        aiOn = on
        overlay.setActive(on)
        lost = 0; stable = 0
        aiBtn.setBackgroundResource(if (on) R.drawable.bg_circle_yellow else R.drawable.bg_circle_glass)
        aiBtn.setColorFilter(if (on) Color.BLACK else Color.WHITE)
        if (!on) {
            if (!recordingActive) { overlay.setTarget(null); haveBox = false }
            if (autoZoomed) { wantZoom = 1f; autoZoomed = false }
        }
    }

    private fun setZoom(z: Float) {
        wantZoom = z
        autoZoomed = false
        manualUntilMs = System.currentTimeMillis() + 3500
    }

    private fun toggleFlash() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) { toast("This camera has no flash"); return }
        flashOn = !flashOn
        cam.cameraControl.enableTorch(flashOn)       // light stays on for photos and videos
        flashBtn.setImageResource(if (flashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        flashBtn.setBackgroundResource(if (flashOn) R.drawable.bg_flash_on else R.drawable.bg_flash_off)
    }

    private fun startCamera() {
        if (started) return
        started = true
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                val provider = f.get()
                val prev = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                imageCapture = ic
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(exec) { analyze(it) }
                val vc = VideoCapture.withOutput(
                    Recorder.Builder().setQualitySelector(
                        QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
                    ).build()
                )
                provider.unbindAll()
                val sel = CameraSelector.DEFAULT_BACK_CAMERA
                val cam = try {
                    val c = provider.bindToLifecycle(this, sel, prev, ic, analysis, vc)
                    videoCapture = vc
                    c
                } catch (e: Exception) {
                    // some phones can't run preview + photo + analysis + video together: keep everything but video
                    provider.unbindAll()
                    videoCapture = null
                    toast("Video recording isn't supported on this phone")
                    provider.bindToLifecycle(this, sel, prev, ic, analysis)
                }
                camera = cam
                cam.cameraInfo.zoomState.observe(this) { z ->
                    if (zs == null && z != null) { curZoom = z.zoomRatio; wantZoom = curZoom }
                    zs = z
                }
            } catch (e: Exception) {
                started = false
                toast("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------------------------------------------------------------- per-frame animation

    override fun doFrame(frameTimeNanos: Long) {
        val dt = if (lastFrameNs == 0L) 0.016f else ((frameTimeNanos - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.05f)
        lastFrameNs = frameTimeNanos
        val cam = camera
        val z = zs
        var ready = false
        if (cam != null && z != null) {
            val hi = max(z.minZoomRatio, min(z.maxZoomRatio, 10f))
            val goal = wantZoom.coerceIn(z.minZoomRatio, hi)
            curZoom += (goal - curZoom) * (1f - exp(-dt * 2.6f))      // starts at once, still smooth
            if (abs(curZoom - lastSentZoom) > 0.002f) {
                cam.cameraControl.setZoomRatio(curZoom)
                lastSentZoom = curZoom
            }
            updatePresetHighlight()
            val settled = abs(curZoom - goal) / goal < 0.04f
            ready = aiOn && !recordingActive && haveBox && stable >= 6 && settled
            shutter.ready = ready
            overlay.setReady(ready)
        }
        overlay.step(dt)
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun updatePresetHighlight() {
        var idx = -1
        for (i in presets.indices) if (abs(curZoom - presets[i]) / presets[i] < 0.12f) idx = i
        if (idx == activePreset) return
        activePreset = idx
        zoomBtns.forEachIndexed { i, tv -> tv.setTextColor(if (i == idx) Color.rgb(255, 214, 10) else Color.WHITE) }
    }

    // ---------------------------------------------------------------- AI analysis

    private fun norm(l: Float, t: Float, r: Float, b: Float) =
        RectF(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))

    private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

    private fun crop(bmp: Bitmap, r: RectF): Bitmap {
        val px = r.width() * 0.08f; val py = r.height() * 0.08f
        val x = ((r.left - px) * bmp.width).toInt().coerceIn(0, bmp.width - 1)
        val y = ((r.top - py) * bmp.height).toInt().coerceIn(0, bmp.height - 1)
        val cw = (((r.right + px) * bmp.width).toInt() - x).coerceIn(1, bmp.width - x)
        val ch = (((r.bottom + py) * bmp.height).toInt() - y).coerceIn(1, bmp.height - y)
        return if (cw < 32 || ch < 32) bmp else Bitmap.createBitmap(bmp, x, y, cw, ch)
    }

    private fun geom(r: RectF): Float {
        val dx = r.centerX() - 0.5f; val dy = r.centerY() - 0.5f
        return sqrt(r.width() * r.height()) - 0.9f * (dx * dx + dy * dy)
    }

    private fun labelsOf(bmp: Bitmap): List<Pair<String, Float>> =
        Tasks.await(labeler.process(InputImage.fromBitmap(bmp, 0))).map { it.text to it.confidence }

    /** Instant first guess from the object detector's own category, until the labeller has looked. */
    private fun provisionalPrior(cat: String?): Float = when (cat) {
        "Food" -> 0.8f; "Plant" -> 0.7f; "Fashion good" -> 0.7f; "Place" -> 0.75f; "Home good" -> 0.15f; else -> 0.45f
    }

    /** Labelling runs in the background so the live tracking never waits for it. */
    private fun submitLabels(jobs: List<Pair<RectF, Bitmap>>, scene: Bitmap?) {
        labelBusy = true
        labelExec.execute {
            try {
                for ((r, bmp) in jobs) {
                    val labels = labelsOf(bmp)
                    synchronized(labeledLock) {
                        labeled.removeAll { Brain.iou(it.r, r) > 0.5f }
                        labeled.add(Labeled(RectF(r), Brain.prior(labels), cap(Brain.topLabel(labels)), System.currentTimeMillis()))
                    }
                }
                if (scene != null) {
                    val labels = labelsOf(scene)
                    scenePrior = Brain.prior(labels); sceneLabel = cap(Brain.topLabel(labels))
                    screenLike = Brain.screenLike(labels); sceneT = System.currentTimeMillis()
                }
                val n = System.currentTimeMillis()
                synchronized(labeledLock) { labeled.removeAll { n - it.t > 4000 } }
            } catch (e: Exception) {
                // labelling is a bonus; never crash because of it
            } finally {
                labelBusy = false
            }
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        try {
            val media = proxy.image
            if (media == null || !(aiOn || recordingActive)) return

            val rot = proxy.imageInfo.rotationDegrees
            val w = (if (rot % 180 == 0) proxy.width else proxy.height).toFloat()
            val h = (if (rot % 180 == 0) proxy.height else proxy.width).toFloat()
            val img = InputImage.fromMediaImage(media, rot)
            val now = System.currentTimeMillis()

            // small upright copy of the frame for the photo-quality measurements
            val full = proxy.toBitmap()
            val rotM = Matrix().apply { postRotate(rot.toFloat()) }
            val sm = Bitmap.createScaledBitmap(full, 96, 72, true)
            val up = Bitmap.createBitmap(sm, 0, 0, sm.width, sm.height, rotM, true)
            val px = IntArray(up.width * up.height)
            up.getPixels(px, 0, up.width, 0, 0, up.width, up.height)
            val frame = Frame(up.width, up.height, px)

            val faces = Tasks.await(faceDetector.process(img))
            val objs = Tasks.await(objDetector.process(img))
                .map { val b = it.boundingBox; Pair(norm(b.left / w, b.top / h, b.right / w, b.bottom / h), it.labels.firstOrNull()?.text) }
                .filter { it.first.width() * it.first.height() > 0.004f }
            val salient = Brain.salientBox(frame)

            // ask the labeller (in the background) what the best candidates really are
            if (!labelBusy && now - lastLabelMs > 250) {
                lastLabelMs = now
                val upFull = Bitmap.createBitmap(full, 0, 0, full.width, full.height, rotM, true)
                val jobs = ArrayList<Pair<RectF, Bitmap>>()
                val targets = objs.map { it.first }.sortedByDescending { geom(it) }.take(2) + listOfNotNull(salient)
                for (r in targets) {
                    val fresh = synchronized(labeledLock) { labeled.any { Brain.iou(it.r, r) > 0.5f && now - it.t < 1500 } }
                    if (!fresh) jobs.add(Pair(RectF(r), crop(upFull, r)))
                }
                val needScene = now - sceneT > 1200
                if (jobs.isNotEmpty() || needScene) submitLabels(jobs, if (needScene) upFull else null)
            }

            val snap = synchronized(labeledLock) { ArrayList(labeled) }
            fun labelFor(r: RectF) = snap.filter { Brain.iou(it.r, r) > 0.35f && now - it.t < 4000 }
                .maxByOrNull { Brain.iou(it.r, r) }

            // candidates: faces, objects, a standout blob, and (rarely) a scenic window. Boring ones never get in.
            val cands = ArrayList<Cand>()
            for (f in faces) {
                val b = f.boundingBox
                val cx = b.centerX().toFloat(); val cy = b.centerY() + b.height() * 0.45f   // head-and-shoulders
                val bw = b.width() * 2.2f; val bh = b.height() * 2.8f
                cands.add(Cand(norm((cx - bw / 2) / w, (cy - bh / 2) / h, (cx + bw / 2) / w, (cy + bh / 2) / h), 0.85f, "Person"))
            }
            if (!screenLike) {
                for ((r, cat) in objs) {
                    val l = labelFor(r)
                    val prior = l?.prior ?: provisionalPrior(cat)
                    if (prior >= 0.25f) cands.add(Cand(r, prior, l?.label ?: (cat ?: "Subject")))
                }
                if (salient != null) {
                    val l = labelFor(salient)
                    if (l != null && l.prior >= 0.3f) cands.add(Cand(salient, l.prior, l.label))
                }
                if (scenePrior >= 0.3f && now - sceneT < 4000) {
                    val (win, aes) = Brain.aesthetic(frame)
                    cands.add(Cand(win, scenePrior, sceneLabel.ifEmpty { "Scene" }, true, aes))
                }
            }

            // the photographer's eye (Pinterest taste): subject quality + pop + sharpness + composition
            // + shallow-depth separation + a clean background (+ stick with the last pick)
            val prev = lastBox
            var best: Cand? = null; var bestS = 0f
            for (c in cands) {
                var s = if (c.scene) c.aes + 0.1f * c.prior
                else 0.30f * c.prior + 0.20f * Brain.pop(frame, c.r) + 0.10f * Brain.sharp(frame, c.r) +
                    0.20f * Brain.composition(c.r) + 0.10f * Brain.separation(frame, c.r) + 0.10f * Brain.clean(frame, c.r)
                if (prev != null && Brain.iou(c.r, prev) > 0.3f) s += 0.12f
                if (s > bestS) { bestS = s; best = c }
            }
            val chosen = if (best != null && bestS >= (if (best.scene) 0.55f else 0.42f)) best else null
            lastBox = chosen?.r?.let { RectF(it) }
            runOnUiThread { onDetection(chosen?.r, chosen?.label ?: "", chosen?.scene == true, w.toInt(), h.toInt()) }
        } catch (e: Exception) {
            // one bad frame must never crash the app
        } finally {
            proxy.close()
        }
    }

    private fun onDetection(box: RectF?, label: String, isScene: Boolean, w: Int, h: Int) {
        if (!aiOn && !recordingActive) return
        val now = System.currentTimeMillis()
        if (box == null) {
            lost++; stable = 0
            if (lost >= 6) {
                haveBox = false; shownBox = null
                overlay.setTarget(null)
                if (autoZoomed && now > manualUntilMs) { wantZoom = 1f; autoZoomed = false }   // nothing found: ease back out
            }
            return
        }
        lost = 0; haveBox = true; shownLabel = label
        overlay.setSource(w, h)
        overlay.setTarget(box)                                   // box follows the subject, also while recording

        val prev = shownBox
        stable = if (prev != null && Brain.iou(box, prev) > 0.5f) stable + 1 else 0
        shownBox = RectF(box)

        // zoom starts right away (only waits for a second matching frame) and fills the screen with the subject
        if (!aiOn || recordingActive || now < manualUntilMs || stable < 1) return
        val z = zs ?: return
        val tgtFill = 0.93f
        val fill = min(tgtFill / max(box.width(), 0.01f), tgtFill / max(box.height(), 0.01f))
        val ex = max(max(abs(box.left - 0.5f), abs(box.right - 0.5f)), 0.01f)
        val ey = max(max(abs(box.top - 0.5f), abs(box.bottom - 0.5f)), 0.01f)
        val fit = min(0.47f / ex, 0.47f / ey)                    // zoom only reaches the centre, keep subject inside
        val est = (z.zoomRatio * min(fill, fit).coerceIn(0.6f, 6f)).coerceIn(1f, 10f)
        if (abs(est - wantZoom) / wantZoom > 0.06f) {
            wantZoom = est                                       // the zoom easing below makes it smooth
            autoZoomed = true
        }
    }

    // ---------------------------------------------------------------- photo + video

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())

    private fun takePhoto() {
        val ic = imageCapture ?: return
        ic.takePicture(exec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    var bmp = image.toBitmap()
                    val m = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    val cv = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_${stamp()}.jpg")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                        put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
                    }
                    contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)?.let { uri ->
                        contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    }
                    toast("Photo saved")
                } catch (e: Exception) {
                    toast("Couldn't save photo")
                } finally {
                    image.close()
                }
            }
            override fun onError(e: ImageCaptureException) { toast("Capture failed") }
        })
    }

    @SuppressLint("MissingPermission")
    private fun toggleRecord() {
        val active = recording
        if (active != null) { active.stop(); return }          // the Finalize event tidies up
        val vc = videoCapture
        if (vc == null) { toast("Video recording isn't supported on this phone"); return }
        try {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "VID_${stamp()}.mp4")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            }
            val opts = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(cv).build()
            var pending = vc.output.prepareRecording(this, opts)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                pending = pending.withAudioEnabled()
            recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
                if (ev is VideoRecordEvent.Finalize) {
                    recording = null
                    recordingActive = false
                    recordBtn.recording = false
                    if (!aiOn) { overlay.setTarget(null); haveBox = false }
                    toast(if (ev.hasError()) "Recording failed" else "Video saved")
                }
            }
            recordingActive = true
            recordBtn.recording = true
        } catch (e: Exception) {
            recording = null; recordingActive = false; recordBtn.recording = false
            toast("Couldn't start recording")
        }
    }
}
