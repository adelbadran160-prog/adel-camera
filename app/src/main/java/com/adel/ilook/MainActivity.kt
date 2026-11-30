package com.adel.ilook

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.android.gms.tasks.Tasks
import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.Settings
import android.util.Size as USize
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Size
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPointFactory
import android.view.View
import android.view.ViewGroup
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    enum class Mode(val label: String) {
        QUICK("سريع"), ILOOK("جودة عالية"), PORTRAIT("بورتريه"), OPPO_HDR("HDR"), OPPO_NIGHT("ليل")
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
    private var mode = Mode.ILOOK
    private var busy = false
    @Volatile private var lastUri: Uri? = null
    @Volatile private var note: String? = null
    private val available = linkedSetOf(Mode.QUICK, Mode.ILOOK, Mode.PORTRAIT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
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
            .setJpegQuality(97)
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
            available.remove(mode); mode = Mode.ILOOK; refreshModeStyle(); bind()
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

    private fun setEv(index: Int, done: () -> Unit) {
        val cam = camera ?: return done()
        val fut = cam.cameraControl.setExposureCompensationIndex(index)
        fut.addListener({ ui.postDelayed(done, 320) }, ContextCompat.getMainExecutor(this))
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
        if (busy || imageCapture == null) return
        busy = true; shutter.alpha = 0.4f
        when (mode) {
            Mode.PORTRAIT -> { say("بصوّر بورتريه… ثبّت التليفون"); takeOne { s -> finish0(); enqueue(listOf(s), false, true) } }
            Mode.QUICK -> { say("بصوّر…"); takeOne { s -> finish0(); enqueue(listOf(s), false) } }
            Mode.OPPO_HDR, Mode.OPPO_NIGHT -> {
                say(if (mode == Mode.OPPO_NIGHT) "ثبّت التليفون… وضع الليل" else "بصوّر HDR…")
                takeOne { s -> finish0(); if (s == null) say("التصوير فشل، جرّب تاني") else worker.execute { saveJpeg(s.bytes, "OPPO"); say(null) } }
            }
            Mode.ILOOK -> bracket()
        }
    }

    private fun bracket() {
        val cam = camera ?: return finish0()
        val st = cam.cameraInfo.exposureState
        if (!st.isExposureCompensationSupported) { say("الجهاز مش بيدعم تغيير التعريض، هصوّر لقطة واحدة"); takeOne { s -> finish0(); enqueue(listOf(s), false) }; return }
        val step = st.exposureCompensationStep.toFloat().let { if (it <= 0f) 1f else it }
        val rng = st.exposureCompensationRange
        val idx = floatArrayOf(0f, -2f, 2f).map { (it / step).roundToInt().coerceIn(rng.lower, rng.upper) }
        val shots = arrayOfNulls<Shot>(3)
        fun next(i: Int) {
            if (i == 3) { setEv(0) {}; finish0(); say(null); enqueue(shots.toList(), true); return }
            say("لقطة ${i + 1} من 3 — ثبّت التليفون")
            setEv(idx[i]) { takeOne { s -> shots[i] = s; ui.post { next(i + 1) } } }
        }
        next(0)
    }

    /** Capture is done; processing and saving run in the background so the user can shoot again. */
    private fun enqueue(shots: List<Shot?>, fuse: Boolean, portrait: Boolean = false) {
        val ref = shots.firstOrNull()
        if (ref == null) { say("التصوير فشل، جرّب تاني"); return }
        pending++; ui.post { updatePending() }
        worker.execute {
            try {
                // show the shot instantly (small decode of the reference frame), refine later
                val quick = decode(ref, 400)
                ui.post { thumb.setImageBitmap(quick); thumb.visibility = View.VISIBLE; thumb.alpha = 0.6f }
                val allOk = shots.all { it != null }
                val smp = run { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(ref.bytes, 0, ref.bytes.size, o); var k = 1; while (max(o.outWidth, o.outHeight) / k > PROXY) k *= 2; k }
                val lows = if (fuse && allOk) shots.map { toImg(decode(it!!, 0, smp)) } else listOf(toImg(decode(ref, 0, smp)))
                val full = toImg(decode(ref, LONG_SIDE))
                val out = Fast.process(full, lows, 0, fuse && allOk && lows.size == 3 && lows.all { it.w == lows[0].w && it.h == lows[0].h })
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
