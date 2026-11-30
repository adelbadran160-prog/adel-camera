package com.adel.ilook

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.android.gms.tasks.Tasks
import android.net.Uri
import android.provider.Settings
import android.util.Size as USize
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPointFactory
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    enum class Mode(val label: String) {
        QUICK("سريع"), PORTRAIT("بورتريه"), OPPO_HDR("HDR"), OPPO_NIGHT("ليل")
    }

    private lateinit var previewView: PreviewView
    private lateinit var status: TextView
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private var pending = 0
    private val modeViews = HashMap<Mode, TextView>()
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val worker2 = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var mode = Mode.QUICK
    private var busy = false
    private var diagBox: FrameLayout? = null
    private var rawBusy = false
    @Volatile private var lastRawResult: android.hardware.camera2.TotalCaptureResult? = null
    @Volatile private var lastUri: Uri? = null
    @Volatile private var note: String? = null
    private val available = linkedSetOf(Mode.QUICK, Mode.PORTRAIT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { saveText("CRASH_${System.currentTimeMillis()}.txt", "crash on thread " + t.name + "\n" + android.util.Log.getStackTraceString(e)) } catch (x: Throwable) { }
            prevHandler?.uncaughtException(t, e) ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
        buildUi()
        worker2.execute { if (hasCrashReport()) { say("فيه تقرير خطأ من المرة اللي فاتت في Download/Adel — ابعته لنا لو سمحت"); ui.postDelayed({ say(null) }, 8000) } }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else ActivityCompat.requestPermissions(this, permsNeeded(), 10)
        worker2.execute { loadLast() }
    }

    private fun permsNeeded(): Array<String> =
        if (Build.VERSION.SDK_INT <= 28) arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE) else arrayOf(Manifest.permission.CAMERA)

    override fun onResume() {
        super.onResume()
        if (provider == null && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { say(null); startCamera() }
    }

    /** Show the newest photo this app saved (own files need no storage permission). */
    private fun loadLast() {
        try {
            val proj = arrayOf(MediaStore.Images.Media._ID)
            val sel: String?; val args: Array<String>?
            if (Build.VERSION.SDK_INT >= 29) { sel = MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?"; args = arrayOf("Pictures/Adel%") } else { sel = null; args = null }
            contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, sel, args, MediaStore.Images.Media.DATE_ADDED + " DESC")?.use { c ->
                if (c.moveToFirst()) {
                    val uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                    val bm = if (Build.VERSION.SDK_INT >= 29) contentResolver.loadThumbnail(uri, USize(200, 200), null) else null
                    if (lastUri == null) { lastUri = uri; if (bm != null) ui.post { thumb.setImageBitmap(bm); thumb.visibility = View.VISIBLE } }
                }
            }
        } catch (e: Throwable) { /* no thumbnail on start, not critical */ }
    }

    /** Open the last saved photo in the viewer: content URI + read grant, then the gallery app, then a chooser. */
    private fun openLast() {
        val u = lastUri ?: run { say("لسه مفيش صورة اتحفظت"); ui.postDelayed({ say(null) }, 1800); return }
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (e: Throwable) { }
        try {
            startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (e: Throwable) { }
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "افتح الصورة بـ"))
        } catch (e: Throwable) { say("ما لقيتش تطبيق يفتح الصور. الصور في Pictures/Adel") }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else {
            say("محتاج إذن الكاميرا. اضغط هنا وفعّله من الإعدادات")
            ui.post { status.setOnClickListener { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10)); setBackgroundColor(0xAA000000.toInt()); visibility = View.GONE
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        val diag = TextView(this).apply {
            text = "فحص"; textSize = 12f; setTextColor(0xCCFFFFFF.toInt()); gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(14).toFloat(); setColor(0x55000000) }
            setOnClickListener { showDiag() }
        }
        val rawBtn = TextView(this).apply {
            text = "RAW"; textSize = 12f; setTextColor(0xCCFFFFFF.toInt()); gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(14).toFloat(); setColor(0x55000000) }
            setOnClickListener { rawProbe() }
        }
        val corner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(diag); addView(rawBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) }) }
        root.addView(corner, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(10); rightMargin = dp(10) })
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(14), 0, dp(26)); setBackgroundColor(0xE6000000.toInt()) }
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0) }
        for (m in Mode.values()) {
            val tv = TextView(this).apply {
                text = m.label; textSize = 14f; setTextColor(0xCCFFFFFF.toInt()); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                setPadding(dp(14), dp(7), dp(14), dp(7)); visibility = if (m in available) View.VISIBLE else View.GONE
                setOnClickListener { if (!busy) setMode(m) }
            }
            modeViews[m] = tv; modes.addView(tv, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(2); rightMargin = dp(2) })
        }
        val strip = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(modes, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)); isFillViewport = true }
        bottom.addView(strip, LinearLayout.LayoutParams(-1, -2))
        shutter = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT); setStroke(dp(4), Color.WHITE) }
            val inner = View(this@MainActivity).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) } }
            addView(inner, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER))
            setOnTouchListener { v, e ->
                when (e.action) { MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start(); MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }
                false
            }
            setOnClickListener { shoot() }
        }
        bottom.addView(shutter, LinearLayout.LayoutParams(dp(78), dp(78)).apply { topMargin = dp(16) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE
            background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(12).toFloat(); setStroke(dp(2), 0xCCFFFFFF.toInt()) }
            clipToOutline = true
        }
        thumb.setOnClickListener { openLast() }
        root.addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(28); bottomMargin = dp(39) })
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val z = cam.cameraInfo.zoomState.value ?: return true
                cam.cameraControl.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio)); return true
            }
        })
        previewView.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP && e.pointerCount == 1 && !scale.isInProgress) {
                val cam = camera
                if (cam != null) {
                    val pt = previewView.meteringPointFactory.createPoint(e.x, e.y)
                    cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                }
                v.performClick()
            }
            true
        }
        setContentView(root)
        refreshModeStyle()
    }

    private fun refreshModeStyle() {
        for ((m, tv) in modeViews) {
            tv.visibility = if (m in available) View.VISIBLE else View.GONE
            tv.setTextColor(if (m == mode) 0xFFFFD54F.toInt() else 0xCCFFFFFF.toInt())
            tv.background = if (m == mode) GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(18).toFloat(); setColor(0x33FFFFFF) } else null
        }
    }

    private fun say(t: String?) { ui.post { if (t == null) status.visibility = View.GONE else { status.text = t; status.visibility = View.VISIBLE } } }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = f.get()
            val ef = ExtensionsManager.getInstanceAsync(this, provider!!)
            ef.addListener({
                extensions = ef.get()
                val back = CameraSelector.DEFAULT_BACK_CAMERA
                if (extensions!!.isExtensionAvailable(back, ExtensionMode.HDR)) available.add(Mode.OPPO_HDR)
                if (extensions!!.isExtensionAvailable(back, ExtensionMode.NIGHT)) available.add(Mode.OPPO_NIGHT)
                refreshModeStyle(); bind()
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun setMode(m: Mode) { mode = m; refreshModeStyle(); bind() }

    private fun bind() {
        val p = provider ?: return
        var selector = CameraSelector.DEFAULT_BACK_CAMERA
        val ext = when (mode) { Mode.OPPO_HDR -> ExtensionMode.HDR; Mode.OPPO_NIGHT -> ExtensionMode.NIGHT; else -> -1 }
        if (ext != -1) selector = extensions!!.getExtensionEnabledCameraSelector(selector, ext)
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val b = ImageCapture.Builder()
            .setCaptureMode(if (mode == Mode.OPPO_NIGHT) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(4096, 3072), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build())
        if (ext == -1) applyQualityOptions(b)
        val capture = b.build()
        try {
            p.unbindAll()
            camera = p.bindToLifecycle(this, selector, preview, capture)
            imageCapture = capture
        } catch (e: Exception) {
            say("ما قدرتش أفتح الوضع ده: ${e.javaClass.simpleName}")
            available.remove(mode); mode = Mode.QUICK; refreshModeStyle(); bind()
        }
    }

    /** Ask the camera pipeline for its highest quality processing, but only for modes this phone lists as supported. */
    @SuppressLint("UnsafeOptInUsageError")
    private fun applyQualityOptions(b: ImageCapture.Builder) {
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: return
            val c = mgr.getCameraCharacteristics(id)
            val x = Camera2Interop.Extender(b)
            fun has(key: CameraCharacteristics.Key<IntArray>, v: Int) = c.get(key)?.contains(v) == true
            if (has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY))
                x.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_HIGH_QUALITY))
                x.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            if (has(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY))
                x.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
            if (has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
                x.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            if (has(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
                x.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (has(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY))
                x.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        } catch (e: Throwable) { /* keep CameraX defaults */ }
    }

    class Shot(val bytes: ByteArray, val rot: Int)

    private fun takeOne(cb: (Shot?) -> Unit) {
        val cap = imageCapture ?: return cb(null)
        cap.takePicture(worker2, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val shot = try {
                    val buf = image.planes[0].buffer; val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    Shot(bytes, image.imageInfo.rotationDegrees)
                } catch (e: Throwable) { null } finally { image.close() }
                cb(shot)
            }
            override fun onError(exception: ImageCaptureException) { cb(null) }
        })
    }

    private fun decode(shot: Shot, maxLong: Int, sampleOverride: Int = 0): Bitmap {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(shot.bytes, 0, shot.bytes.size, o)
        var smp = 1
        if (sampleOverride > 0) smp = sampleOverride else while (max(o.outWidth, o.outHeight) / (smp * 2) >= maxLong) smp *= 2
        var bmp = BitmapFactory.decodeByteArray(shot.bytes, 0, shot.bytes.size, BitmapFactory.Options().apply { inSampleSize = smp })!!
        if (shot.rot != 0) { val m = Matrix(); m.postRotate(shot.rot.toFloat()); bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true) }
        return bmp
    }

    private fun toImg(b: Bitmap): Img { val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); return Img.fromArgb(px, b.width, b.height) }

    private fun shoot() {
        if (busy || rawBusy || imageCapture == null) return
        busy = true; shutter.alpha = 0.4f
        when (mode) {
            Mode.PORTRAIT -> { say("بصوّر بورتريه… ثبّت التليفون"); takeOne { s -> finish0(); enqueue(s, true) } }
            Mode.QUICK -> { say("بصوّر…"); takeOne { s -> finish0(); enqueue(s, false) } }
            Mode.OPPO_HDR, Mode.OPPO_NIGHT -> {
                say(if (mode == Mode.OPPO_NIGHT) "ثبّت التليفون… وضع الليل" else "بصوّر HDR…")
                takeOne { s -> finish0(); if (s == null) say("التصوير فشل، جرّب تاني") else worker.execute { saveJpeg(s.bytes, "OPPO"); say(null) } }
            }
        }
    }

    /** Capture is done; processing and saving run in the background so the user can shoot again. */
    private fun enqueue(ref: Shot?, portrait: Boolean) {
        if (ref == null) { say("التصوير فشل، جرّب تاني"); return }
        pending++; ui.post { updatePending() }
        worker.execute {
            try {
                // show the shot instantly (small decode of the frame), refine later
                val quick = decode(ref, 400)
                ui.post { thumb.setImageBitmap(quick); thumb.visibility = View.VISIBLE; thumb.alpha = 0.6f }
                val smp = run { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(ref.bytes, 0, ref.bytes.size, o); var k = 1; while (max(o.outWidth, o.outHeight) / k > PROXY) k *= 2; k }
                val low = toImg(decode(ref, 0, smp))
                val full = toImg(decode(ref, LONG_SIDE))
                val out = Fast.process(full, listOf(low), 0, false)
                if (portrait) {
                    try {
                        val sb = decode(ref, 640)
                        val opts = SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build()
                        val res = Tasks.await(Segmentation.getClient(opts).process(InputImage.fromBitmap(sb, 0)))
                        val fb = res.buffer.asFloatBuffer(); val mw = res.width; val mh = res.height
                        val mask = FloatArray(mw * mh) { fb.get() }
                        val cov = Portrait.coverage(mask)
                        if (cov < 0.03f || cov > 0.92f) note = "ما لقيتش شخص واضح في الصورة، اتحفظت من غير تغبيش"
                        else Portrait.apply(out, mask, mw, mh)
                    } catch (t: Throwable) { note = "البورتريه ماشتغلش (${t.javaClass.simpleName})، اتحفظت من غير تغبيش" }
                }
                val bmp = Bitmap.createBitmap(out.toArgb(), out.w, out.h, Bitmap.Config.ARGB_8888)
                saveBitmap(bmp, "Adel")
                val t = Bitmap.createScaledBitmap(bmp, 200, 200 * bmp.height / bmp.width, true)
                ui.post { thumb.setImageBitmap(t); thumb.alpha = 1f }
            } catch (t: Throwable) {
                say("حصلت مشكلة في المعالجة: ${t.javaClass.simpleName}")
            } finally { ui.post { pending--; updatePending() } }
        }
    }

    private fun updatePending() { if (pending > 0) say("بعالج $pending صورة…") else { say(note ?: "اتحفظت. اضغط على الصورة الصغيرة عشان تفتحها"); note = null; ui.postDelayed({ if (pending == 0) say(null) }, 4000) } }

    private fun hasCrashReport(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID), MediaStore.Downloads.DISPLAY_NAME + " LIKE 'CRASH_%'", null, null)?.use { it.moveToFirst() } == true
            } else {
                java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Adel").listFiles()?.any { it.name.startsWith("CRASH_") } == true
            }
        } catch (e: Throwable) { false }
    }

    // ---------- device diagnostics ----------

    private fun hwLevelName(v: Int?) = when (v) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY (قديم)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED (محدود)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL (كامل)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3 (أعلى مستوى)"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL (خارجي)"
        else -> "غير معروف"
    }

    private fun capName(v: Int) = when (v) {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "تحكم يدوي بالحساس"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "معالجة يدوية"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "تصوير متتالي"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "إعادة معالجة PRIVATE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "إعادة معالجة YUV"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "قراءة إعدادات الحساس"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "كاميرات متعددة منطقية"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "حساس فائق الدقة"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "فيديو سريع"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "تتبع حركة"
        else -> "قدرة $v"
    }

    private fun extAvail(ext: ExtensionsManager?, m: Int): String {
        if (ext == null) return "غير جاهز بعد"
        return try { if (ext.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA, m)) "متاحة" else "غير متاحة" } catch (e: Throwable) { "تعذّر الفحص" }
    }

    private fun probeCameraUnit(): String {
        val found = ArrayList<String>()
        for (cls in listOf(
            "com.oplus.cameraunit.CameraUnitManager",
            "com.oplus.cameraunit.CameraUnitClient",
            "com.oppo.cameraunit.CameraUnitManager",
            "com.coloros.cameraunit.CameraUnitManager"
        )) try { Class.forName(cls); found.add(cls.substringAfterLast('.')) } catch (e: Throwable) { }
        for (feat in listOf("oppo.cameraunit", "com.oplus.cameraunit", "oplus.camera.unit"))
            try { if (packageManager.hasSystemFeature(feat)) found.add("feature:$feat") } catch (e: Throwable) { }
        return if (found.isEmpty()) "لم يُعثر عليه بهذا الفحص (غير مؤكد: الفحص يجرّب أسماء معروفة فقط)"
        else "موجود مؤشرات: " + found.joinToString("، ")
    }

    private fun buildDiagReport(): String {
        val sb = StringBuilder()
        sb.appendLine("تقرير فحص الكاميرا — تطبيق عادل 0.5.2")
        sb.appendLine("الجهاز: ${Build.MANUFACTURER} ${Build.MODEL} — أندرويد ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("إصدار CameraX في التطبيق: ${BuildConfig.CAMERAX_VERSION}")
        val camNow = camera
        sb.appendLine("RAW عبر CameraX: " + if (camNow == null) "غير معروف (الكاميرا لم تفتح بعد)" else try {
            val s = ImageCapture.getImageCaptureCapabilities(camNow.cameraInfo).supportedOutputFormats
            if (s.contains(ImageCapture.OUTPUT_FORMAT_RAW)) "مدعوم (RAW)" else if (s.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)) "مدعوم (RAW+JPEG)" else "غير مدعوم"
        } catch (e: Throwable) { "تعذّر الفحص" })
        sb.appendLine("")
        sb.appendLine("— إضافات الكاميرا (معالجة الشركة من داخل التطبيق) —")
        val ext = extensions
        sb.appendLine("HDR: " + extAvail(ext, ExtensionMode.HDR))
        sb.appendLine("ليلي: " + extAvail(ext, ExtensionMode.NIGHT))
        sb.appendLine("بوكيه: " + extAvail(ext, ExtensionMode.BOKEH))
        sb.appendLine("تجميل الوجه: " + extAvail(ext, ExtensionMode.FACE_RETOUCH))
        sb.appendLine("تلقائي: " + extAvail(ext, ExtensionMode.AUTO))
        sb.appendLine("")
        sb.appendLine("— الكاميرات التي يعرضها النظام —")
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in mgr.cameraIdList) {
                val c = mgr.getCameraCharacteristics(id)
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "خلفية"
                    CameraCharacteristics.LENS_FACING_FRONT -> "أمامية"
                    else -> "خارجية"
                }
                sb.appendLine("كاميرا $id ($facing):")
                sb.appendLine("  مستوى الدعم: " + hwLevelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)))
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                sb.appendLine("  القدرات: " + if (caps.isEmpty()) "أساسية فقط" else caps.joinToString("، ") { capName(it) })
                val px = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                if (px != null) sb.appendLine("  الحساس: ${px.width}×${px.height} (%.1f ميجابكسل)".format(px.width * px.height / 1e6f))
                val foc = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                if (foc != null) sb.appendLine("  البعد البؤري: " + foc.joinToString("، ") { "%.2f مم".format(it) })
                val aper = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                if (aper != null) sb.appendLine("  فتحة العدسة: " + aper.joinToString("، ") { "f/%.1f".format(it) })
                val sens = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (sens != null) sb.appendLine("  حجم الحساس: %.2f×%.2f مم".format(sens.width, sens.height))
                if (Build.VERSION.SDK_INT >= 28) {
                    val phys = c.physicalCameraIds
                    if (phys.isNotEmpty()) sb.appendLine("  كاميرات فرعية: " + phys.joinToString("، "))
                }
                if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                    val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val raw = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    sb.appendLine("  أحجام RAW: " + if (raw.isNullOrEmpty()) "لا شيء" else raw.take(3).joinToString("، ") { "${it.width}×${it.height}" } + " (${raw.size} حجم)")
                } else sb.appendLine("  RAW: غير مدعوم")
                sb.appendLine("")
            }
        } catch (e: Throwable) { sb.appendLine("تعذّر قراءة خصائص الكاميرا: ${e.javaClass.simpleName}") }
        sb.appendLine("— معالج أوبو الخاص (CameraUnit) —")
        sb.appendLine(probeCameraUnit())
        sb.appendLine("")
        sb.appendLine("ملاحظة: هذا الفحص يقرأ ما يعرضه النظام للتطبيقات فقط.")
        return sb.toString()
    }

    private fun showDiag() {
        if (diagBox != null) return
        say("بفحص الجهاز…")
        worker2.execute {
            val report = try { buildDiagReport() } catch (t: Throwable) { "فشل الفحص: ${t.javaClass.simpleName}" }
            ui.post {
                say(null)
                val box = FrameLayout(this).apply { setBackgroundColor(0xF2000000.toInt()); layoutDirection = View.LAYOUT_DIRECTION_RTL }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(30), dp(18), dp(18)) }
                val tv = TextView(this).apply {
                    text = report; setTextColor(Color.WHITE); textSize = 13f
                    typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
                }
                col.addView(ScrollView(this).apply { addView(tv) }, LinearLayout.LayoutParams(-1, 0, 1f))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                val btnCopy = TextView(this).apply {
                    text = "نسخ التقرير"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(18).toFloat(); setColor(0xFF2E5AAC.toInt()) }
                    setOnClickListener {
                        try {
                            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("camera diag", report))
                            say("اتنسخ التقرير، تقدر تبعته"); ui.postDelayed({ say(null) }, 2000)
                        } catch (e: Throwable) { say("النسخ ما نجحش") }
                    }
                }
                val btnClose = TextView(this).apply {
                    text = "إغلاق"; textSize = 14f; setTextColor(0xCCFFFFFF.toInt()); gravity = Gravity.CENTER
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    setOnClickListener { (box.parent as? FrameLayout)?.removeView(box); diagBox = null }
                }
                row.addView(btnCopy); row.addView(btnClose)
                col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
                box.addView(col, FrameLayout.LayoutParams(-1, -1))
                (previewView.parent as FrameLayout).addView(box, FrameLayout.LayoutParams(-1, -1))
                diagBox = box
            }
        }
    }

    // ---------- RAW probe (phase 0): one DNG + one JPEG + full metadata dump ----------

    private fun outOpts(name: String, mime: String): ImageCapture.OutputFileOptions? {
        if (Build.VERSION.SDK_INT < 29) return null
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Adel"); put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v).build()
    }

    private fun publishSaved(uri: Uri?) {
        if (uri != null && Build.VERSION.SDK_INT >= 29) contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun rawFail(ts: Long, msg: String, watch: Runnable?) {
        if (watch != null) ui.removeCallbacks(watch)
        say(msg)
        worker2.execute { try { saveText("RAWPROBE_${ts}_partial.txt", buildRawReport()) } catch (x: Throwable) { } }
        rawBusy = false
        ui.post { shutter.alpha = 1f; ui.postDelayed({ say(null) }, 5000); bind() }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun rawProbe() {
        if (rawBusy || busy) return
        try {
            if (Build.VERSION.SDK_INT < 29) { say("فحص RAW يحتاج أندرويد 10 أو أحدث"); ui.postDelayed({ say(null) }, 2500); return }
            val cam = camera
            val p = provider
            if (cam == null || p == null) { say("الكاميرا مش جاهزة بعد"); ui.postDelayed({ say(null) }, 2000); return }
            val supports = try { ImageCapture.getImageCaptureCapabilities(cam.cameraInfo).supportedOutputFormats } catch (e: Throwable) { null }
            if (supports == null || !(supports.contains(ImageCapture.OUTPUT_FORMAT_RAW) || supports.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG))) {
                say("الموبايل لا يدعم التقاط RAW من داخل التطبيق"); ui.postDelayed({ say(null) }, 2500); return
            }
            rawBusy = true; shutter.alpha = 0.4f
            val ts = System.currentTimeMillis()
            val rawOpts = outOpts("RAWPROBE_$ts.dng", "image/x-adobe-dng")
            if (rawOpts == null) { rawFail(ts, "ما قدرتش أفتح مكان الحفظ", null); return }
            say("ثبّت التليفون على مشهد فيه تفاصيل… هصوّر RAW خلال ثانية")
            val fmt = if (supports.contains(ImageCapture.OUTPUT_FORMAT_RAW)) ImageCapture.OUTPUT_FORMAT_RAW else ImageCapture.OUTPUT_FORMAT_RAW_JPEG
            val b = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setOutputFormat(fmt)
            val x = Camera2Interop.Extender(b)
            x.setSessionCaptureCallback(object : android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: android.hardware.camera2.CameraCaptureSession, request: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) { lastRawResult = result }
            })
            val rawCap = b.build()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            try {
                p.unbindAll()
                camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, rawCap)
            } catch (e: Throwable) { rawFail(ts, "ما قدرتش أفتح وضع RAW: ${e.javaClass.simpleName}", null); return }
            val watch = Runnable { if (rawBusy) rawFail(ts, "التقاط RAW مش بيستجيب على الموبايل ده (مهلة 12 ثانية)", null) }
            ui.postDelayed(watch, 12000)
            ui.postDelayed({
                if (!rawBusy) return@postDelayed
                try {
                    rawCap.takePicture(rawOpts, worker2, object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                            if (!rawBusy) return
                            ui.removeCallbacks(watch)
                            publishSaved(res.savedUri)
                            finishRaw(ts)
                        }
                        override fun onError(e: ImageCaptureException) {
                            if (!rawBusy) return
                            rawFail(ts, "فشل التقاط RAW (كود ${e.imageCaptureError})", watch)
                        }
                    })
                } catch (e: Throwable) { if (rawBusy) rawFail(ts, "فشل الالتقاط: ${e.javaClass.simpleName}", watch) }
            }, 1200)
        } catch (e: Throwable) {
            say("خطأ أثناء فحص RAW: ${e.javaClass.simpleName}")
            rawBusy = false; shutter.alpha = 1f
            ui.postDelayed({ say(null) }, 4000)
            ui.post { bind() }
        }
    }

    private fun finishRaw(ts: Long) {
        worker2.execute {
            try {
                saveText("RAWPROBE_$ts.txt", buildRawReport())
                say("اتحفظت صورة RAW في Pictures/Adel وتقرير في Download/Adel — ابعتهم لنا")
            } catch (t: Throwable) { say("اتحفظت الصورة لكن التقرير النصي فشل — ابعت الصورة") }
            ui.postDelayed({ say(null) }, 6000)
            rawBusy = false
            ui.post { shutter.alpha = 1f; bind() }
        }
    }

    private fun saveText(name: String, text: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Adel"); put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("no uri")
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } else {
            val dir = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Adel").apply { mkdirs() }
            java.io.File(dir, name).writeText(text)
        }
    }

    private fun dumpVal(v: Any?): String = when (v) {
        null -> "null"
        is FloatArray -> v.take(40).joinToString(" ") + if (v.size > 40) " …(${v.size})" else ""
        is IntArray -> v.take(40).joinToString(" ") + if (v.size > 40) " …(${v.size})" else ""
        is LongArray -> v.take(40).joinToString(" ") + if (v.size > 40) " …(${v.size})" else ""
        is DoubleArray -> v.take(40).joinToString(" ") + if (v.size > 40) " …(${v.size})" else ""
        is Array<*> -> v.take(40).joinToString(" ") + if (v.size > 40) " …(${v.size})" else ""
        else -> v.toString()
    }

    private fun buildRawReport(): String {
        val staticPairs = ArrayList<Pair<String, String>>()
        fun stat(label: String, v: Any?) { staticPairs.add(label to dumpVal(v)) }
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: "0"
            val c = mgr.getCameraCharacteristics(id)
            stat("camera_id", id)
            stat("SENSOR_INFO_PIXEL_ARRAY_SIZE", c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
            stat("SENSOR_INFO_ACTIVE_ARRAY_SIZE", c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
            stat("SENSOR_INFO_PHYSICAL_SIZE", c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
            stat("SENSOR_INFO_COLOR_FILTER_ARRANGEMENT", c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))
            stat("SENSOR_BLACK_LEVEL_PATTERN", c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN))
            stat("SENSOR_REFERENCE_ILLUMINANT1", c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
            stat("SENSOR_COLOR_TRANSFORM1", c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
            stat("SENSOR_COLOR_TRANSFORM2", c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
            stat("SENSOR_FORWARD_MATRIX1", c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
            stat("SENSOR_FORWARD_MATRIX2", c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
            stat("SENSOR_INFO_SENSITIVITY_RANGE", c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE))
            stat("SENSOR_MAX_ANALOG_SENSITIVITY", c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY))
            stat("LENS_INFO_AVAILABLE_FOCAL_LENGTHS", c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS))
            stat("LENS_INFO_AVAILABLE_APERTURES", c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES))
            if (Build.VERSION.SDK_INT >= 28) {
                stat("SENSOR_CALIBRATION_TRANSFORM1", c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
                stat("SENSOR_CALIBRATION_TRANSFORM2", c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))
                stat("LENS_INTRINSIC_CALIBRATION", c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION))
            }
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
            stat("RAW_SENSOR sizes", rawSizes?.joinToString("، ") { "${it.width}x${it.height}" })
            val biggest = rawSizes?.maxByOrNull { it.width.toLong() * it.height }
            if (biggest != null) stat("RAW_SENSOR min frame dur ns", map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, biggest))
        } catch (e: Throwable) { staticPairs.add("static_error" to e.javaClass.simpleName) }
        val capturePairs = ArrayList<Pair<String, String>>()
        val r = lastRawResult
        if (r == null) capturePairs.add("warning" to "no TotalCaptureResult recorded")
        else try { for (k in r.keys) capturePairs.add(k.name to try { dumpVal(r.get(k)) } catch (e: Throwable) { "err" }) } catch (e: Throwable) { capturePairs.add("capture_error" to e.javaClass.simpleName) }
        return RawDump.format(
            "RAW probe — تطبيق عادل 0.5.2\nالجهاز: ${Build.MANUFACTURER} ${Build.MODEL} — أندرويد ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) — CameraX ${BuildConfig.CAMERAX_VERSION}",
            listOf("static characteristics" to staticPairs, "last capture result (all keys)" to capturePairs))
    }

    private fun newUri(tag: String): android.net.Uri? {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${tag}_${System.currentTimeMillis()}.jpg"); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) { put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Adel"); put(MediaStore.Images.Media.IS_PENDING, 1) }
        }
        return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
    }
    private fun publish(uri: Uri) {
        if (Build.VERSION.SDK_INT >= 29) contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        lastUri = uri
    }
    private fun saveBitmap(bmp: Bitmap, tag: String) {
        val uri = newUri(tag) ?: run { say("ما قدرتش أحفظ الصورة"); return }
        contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        publish(uri)
    }
    private fun saveJpeg(bytes: ByteArray, tag: String) {
        val uri = newUri(tag) ?: run { say("ما قدرتش أحفظ الصورة"); return }
        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        publish(uri)
        try { val o = BitmapFactory.Options().apply { inSampleSize = 16 }; val bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o); if (bm != null) ui.post { thumb.setImageBitmap(bm); thumb.visibility = View.VISIBLE; thumb.alpha = 1f } } catch (e: Throwable) { }
        say("اتحفظت في المعرض: Pictures/Adel، اضغط على الصورة الصغيرة عشان تفتحها")
    }

    private fun finish0() { ui.post { busy = false; shutter.alpha = 1f } }

    companion object { const val LONG_SIDE = 4096; const val PROXY = 700 }
}
