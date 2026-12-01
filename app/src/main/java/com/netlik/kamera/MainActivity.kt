package com.netlik.kamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.graphics.Bitmap
import android.graphics.Matrix
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import java.util.concurrent.Executors
import android.util.Size

class MainActivity : ComponentActivity() {

    private lateinit var preview: PreviewView
    private lateinit var modeBtn: TextView
    private lateinit var sizeBtn: TextView
    private lateinit var mpText: TextView
    private lateinit var zoomText: TextView
    private lateinit var hintText: TextView
    private lateinit var statusText: TextView
    private lateinit var thumb: ImageView
    private lateinit var shutter: View
    private lateinit var lensBadge: TextView
    private lateinit var lensOverlay: ImageView
    private lateinit var lensRow: LinearLayout
    private lateinit var strengthText: TextView
    private lateinit var flash: View
    private lateinit var zoomRow: LinearLayout
    private lateinit var menuPanel: View
    private lateinit var infoPanel: View
    private lateinit var maxSwitch: Switch
    private lateinit var maxNote: TextView

    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var busy = false
    private var lastUri: Uri? = null
    private var normalMp = ""

    private var maxInfo: MaxResCamera.Info? = null
    @Volatile private var lens = Looks.NONE
    @Volatile private var strength = 1f
    private val lensChips = ArrayList<TextView>()
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val frames = arrayOfNulls<Bitmap>(2)
    private var frameIdx = 0
    private var frameBuf = IntArray(0)
    private var frameBytes = ByteArray(0)
    private var maxOn = true

    // Yakınlaştırma: kamera donanımı + dijital kırpma, toplam en fazla 200x
    private var zoom = 1f
    private var camZoom = 1f
    private val zoomSteps = floatArrayOf(1f, 2f, 5f, 10f, 20f, 50f, 100f, 200f)
    private val chipViews = ArrayList<TextView>()

    private val modes = intArrayOf(1, 4, 8)
    private val modeNames = arrayOf("TEK KARE", "SÜPER 4", "SÜPER 8")
    private val sizeNames = arrayOf("KAMERA", "4K", "8K")
    private var modeIdx = 1
    private var sizeIdx = 1

    private val prefs by lazy { getSharedPreferences("ayar", MODE_PRIVATE) }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) startCamera()
            else showStatus("Kamera izni olmadan çalışamam. Ayarlardan izin ver.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        modeBtn = findViewById(R.id.modeBtn)
        sizeBtn = findViewById(R.id.sizeBtn)
        mpText = findViewById(R.id.mpText)
        zoomText = findViewById(R.id.zoomText)
        hintText = findViewById(R.id.hintText)
        statusText = findViewById(R.id.statusText)
        thumb = findViewById(R.id.thumb)
        shutter = findViewById(R.id.shutter)
        lensBadge = findViewById(R.id.lensBadge)
        lensOverlay = findViewById(R.id.lensOverlay)
        lensRow = findViewById(R.id.lensRow)
        strengthText = findViewById(R.id.strengthText)
        flash = findViewById(R.id.flash)
        zoomRow = findViewById(R.id.zoomRow)
        menuPanel = findViewById(R.id.menuPanel)
        infoPanel = findViewById(R.id.infoPanel)
        maxSwitch = findViewById(R.id.maxSwitch)
        maxNote = findViewById(R.id.maxNote)

        modeIdx = prefs.getInt("mode", 1).coerceIn(0, 2)
        sizeIdx = prefs.getInt("size", 1).coerceIn(0, 2)
        lens = prefs.getInt("lens", Looks.NONE)
        strength = prefs.getInt("strength", 100) / 100f
        maxOn = prefs.getBoolean("max", true)
        updateChips()

        modeBtn.setOnClickListener {
            modeIdx = (modeIdx + 1) % modes.size
            prefs.edit().putInt("mode", modeIdx).apply()
            updateChips()
            hint(
                when (modeIdx) {
                    0 -> if (maxUsable()) "Tek kare · ${maxInfo?.megapixels} MP tam sensör" else "Tek kare: en hızlı çekim"
                    1 -> "Süper 4: 4 kare birleşir, daha temiz"
                    else -> "Süper 8: karanlıkta en iyisi. Sabit tut!"
                }
            )
        }
        sizeBtn.setOnClickListener {
            sizeIdx = (sizeIdx + 1) % sizeNames.size
            prefs.edit().putInt("size", sizeIdx).apply()
            updateChips()
            hint(
                when (sizeIdx) {
                    0 -> "Kameranın kendi çözünürlüğü"
                    1 -> "4K: 3840 piksel"
                    else -> "8K: 7680 piksel"
                }
            )
        }
        shutter.setOnClickListener { shoot() }
        findViewById<View>(R.id.flipBtn).setOnClickListener {
            if (busy) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            zoom = 1f
            startCamera()
        }
        thumb.setOnClickListener { openLast() }
        setupMenu()
        setupZoomChips()
        setupTouch()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    infoPanel.visibility == View.VISIBLE -> infoPanel.visibility = View.GONE
                    menuPanel.visibility == View.VISIBLE -> menuPanel.visibility = View.GONE
                    else -> finish()
                }
            }
        })

        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT < 29) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startCamera() else permLauncher.launch(missing.toTypedArray())
    }

    // ---------- Menü (3 nokta) ----------

    private fun setupMenu() {
        maxSwitch.isChecked = maxOn
        setupLenses()
        maxSwitch.setOnCheckedChangeListener { _, on ->
            maxOn = on
            prefs.edit().putBoolean("max", on).apply()
            updateMp()
        }
        findViewById<View>(R.id.moreBtn).setOnClickListener {
            if (busy) return@setOnClickListener
            menuPanel.visibility = if (menuPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.closeBtn).setOnClickListener { menuPanel.visibility = View.GONE }
        findViewById<View>(R.id.infoBtn).setOnClickListener {
            findViewById<TextView>(R.id.infoText).text = try {
                MaxResCamera.report(this)
            } catch (e: Exception) {
                "Bilgi alınamadı: ${e.message}"
            }
            infoPanel.visibility = View.VISIBLE
        }
        findViewById<View>(R.id.infoClose).setOnClickListener { infoPanel.visibility = View.GONE }
    }

    private fun setupLenses() {
        for (l in Looks.all) {
            val tv = TextView(this)
            tv.text = if (l.id == Looks.NONE) "Normal\nlens yok" else "${l.pro}\n${l.name}"
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.textSize = 14f
            tv.gravity = android.view.Gravity.CENTER
            tv.setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(60f))
            lp.marginEnd = dp(8f)
            tv.layoutParams = lp
            tv.setOnClickListener { selectLens(l.id) }
            lensRow.addView(tv)
            lensChips.add(tv)
        }
        val bar = findViewById<SeekBar>(R.id.strengthBar)
        bar.progress = (strength * 100).toInt()
        strengthText.text = "%${bar.progress}"
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                strength = p / 100f
                strengthText.text = "%$p"
                prefs.edit().putInt("strength", p).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        selectLens(lens, announce = false)
    }

    private fun selectLens(id: Int, announce: Boolean = true) {
        lens = id
        prefs.edit().putInt("lens", id).apply()
        val l = Looks.byId(id)
        for ((i, tv) in lensChips.withIndex()) {
            tv.setBackgroundResource(if (Looks.all[i].id == id) R.drawable.chip_on else R.drawable.chip)
        }
        lensBadge.text = l.badge
        lensBadge.visibility = if (id == Looks.NONE) View.GONE else View.VISIBLE
        if (id == Looks.NONE) lensOverlay.visibility = View.GONE
        if (announce) hint(if (id == Looks.NONE) "Lens kapalı" else "${l.pro} · ${l.name}")
    }

    /** Canlı vizör: küçük kareye lensi uygulayıp kameranın üstünde gösterir. */
    private fun analyze(image: androidx.camera.core.ImageProxy) {
        val l = lens
        if (l == Looks.NONE) {
            image.close()
            return
        }
        try {
            val w = image.width
            val h = image.height
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            val buf = plane.buffer
            if (frameBytes.size < buf.remaining()) frameBytes = ByteArray(buf.remaining())
            val len = buf.remaining()
            buf.get(frameBytes, 0, len)
            if (frameBuf.size != w * h) frameBuf = IntArray(w * h)
            for (y in 0 until h) {
                var bi = y * rowStride
                val ro = y * w
                for (x in 0 until w) {
                    val r = frameBytes[bi].toInt() and 255
                    val g = frameBytes[bi + 1].toInt() and 255
                    val b = frameBytes[bi + 2].toInt() and 255
                    frameBuf[ro + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    bi += 4
                }
                Looks.applyRow(l, frameBuf, ro, w, y, h, strength, 1)
            }
            val rot = image.imageInfo.rotationDegrees
            frameIdx = 1 - frameIdx
            var bmp = frames[frameIdx]
            if (bmp == null || bmp.width != w || bmp.height != h) {
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                frames[frameIdx] = bmp
            }
            bmp!!.setPixels(frameBuf, 0, w, 0, 0, w, h)
            val shown = bmp
            val front = lensFacing == CameraSelector.LENS_FACING_FRONT
            runOnUiThread {
                if (lens == Looks.NONE) return@runOnUiThread
                val vw = lensOverlay.width.toFloat()
                val vh = lensOverlay.height.toFloat()
                if (vw > 0 && vh > 0) {
                    val m = Matrix()
                    m.postTranslate(-w / 2f, -h / 2f)
                    m.postRotate(rot.toFloat())
                    val rw = if (rot % 180 == 0) w else h
                    val rh = if (rot % 180 == 0) h else w
                    val sc = max(vw / rw, vh / rh)
                    m.postScale(if (front) -sc else sc, sc)
                    m.postTranslate(vw / 2f, vh / 2f)
                    lensOverlay.imageMatrix = m
                }
                lensOverlay.setImageBitmap(shown)
                lensOverlay.visibility = View.VISIBLE
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun maxUsable() = maxOn && maxInfo != null

    private fun updateMaxNote() {
        val mi = maxInfo
        if (mi != null) {
            maxSwitch.isEnabled = true
            maxNote.text = "Bu kamera ${mi.megapixels} MP (${mi.size.width}×${mi.size.height}) verebiliyor. " +
                "TEK KARE modunda kullanılır; çekim 2–3 saniye sürer."
        } else {
            maxSwitch.isEnabled = false
            maxNote.text = "Telefonun bu kamerada tam çözünürlüğü başka uygulamalara açmıyor. " +
                "\"Kamera bilgisi\" ekranının görüntüsünü bana gönder, birlikte bakalım."
        }
    }

    private fun updateChips() {
        modeBtn.text = modeNames[modeIdx]
        sizeBtn.text = sizeNames[sizeIdx]
        if (::mpText.isInitialized) updateMp()
    }

    private fun updateMp() {
        val mi = maxInfo
        mpText.text = if (mi != null && maxOn && modeIdx == 0) "${mi.megapixels} MP · tam sensör" else normalMp
    }

    // ---------- Kamera ----------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = try {
                future.get()
            } catch (e: Exception) {
                showStatus("Kamera açılamadı: ${e.message}")
                return@addListener
            }
            provider = p
            maxInfo = try {
                MaxResCamera.find(this, lensFacing == CameraSelector.LENS_FACING_BACK)
            } catch (e: Exception) {
                null
            }
            updateMaxNote()
            val ok = bindCamera(p, highRes = true, analysis = true) ||
                bindCamera(p, highRes = false, analysis = true) ||
                bindCamera(p, highRes = false, analysis = false)
            if (!ok) showStatus("Kamera açılamadı")
            updateMp()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera(p: ProcessCameraProvider, highRes: Boolean, analysis: Boolean): Boolean {
        return try {
            val aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            val pv = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                .build()
            pv.setSurfaceProvider(preview.surfaceProvider)

            val selBuilder = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspect)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            if (highRes) {
                selBuilder.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            }
            val ic = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(selBuilder.build())
                .setJpegQuality(100)
                .build()

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            p.unbindAll()
            camera = if (analysis) {
                val ia = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspect)
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                            )
                            .build()
                    )
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                ia.setAnalyzer(analysisExec) { img -> analyze(img) }
                p.bindToLifecycle(this, selector, pv, ic, ia)
            } else {
                p.bindToLifecycle(this, selector, pv, ic)
            }
            imageCapture = ic

            val res = ic.resolutionInfo?.resolution
            normalMp = if (res != null) {
                val mp = res.width.toLong() * res.height / 1_000_000.0
                String.format("%.0f MP", mp)
            } else ""
            applyZoom()
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---------- Yakınlaştırma ----------

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun setupZoomChips() {
        for (z in zoomSteps) {
            val tv = TextView(this)
            tv.text = if (z < 10f) "${z.toInt()}x" else "${z.toInt()}x"
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.textSize = 14f
            tv.gravity = android.view.Gravity.CENTER
            tv.setPadding(dp(14f), 0, dp(14f), 0)
            tv.setBackgroundResource(R.drawable.chip)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36f))
            lp.marginEnd = dp(8f)
            tv.layoutParams = lp
            tv.setOnClickListener { setZoom(z) }
            zoomRow.addView(tv)
            chipViews.add(tv)
        }
    }

    private fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, 200f)
        applyZoom()
    }

    private fun applyZoom() {
        val maxCam = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        camZoom = min(zoom, max(1f, maxCam))
        camera?.cameraControl?.setZoomRatio(camZoom)
        val extra = zoom / camZoom
        preview.scaleX = extra
        preview.scaleY = extra
        lensOverlay.scaleX = extra
        lensOverlay.scaleY = extra
        zoomText.text = if (zoom < 10f) String.format("%.1fx", zoom) else String.format("%.0fx", zoom)
        for ((i, tv) in chipViews.withIndex()) {
            tv.setBackgroundResource(if (kotlin.math.abs(zoomSteps[i] - zoom) < 0.05f) R.drawable.chip_on else R.drawable.chip)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        var scaling = false
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                scaling = true
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(zoom * d.scaleFactor)
                return true
            }
        })
        preview.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) scaling = false
            if (ev.actionMasked == MotionEvent.ACTION_UP && !scaling) {
                val cam = camera
                if (cam != null) {
                    val point = preview.meteringPointFactory.createPoint(ev.x, ev.y)
                    cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                    hint("Netlendi")
                }
                v.performClick()
            }
            true
        }
    }

    // ---------- Çekim ----------

    private fun shoot() {
        if (busy) return
        val ic = imageCapture ?: return
        menuPanel.visibility = View.GONE
        busy = true
        shutter.alpha = 0.4f
        val useMax = maxUsable() && modeIdx == 0
        val count = modes[modeIdx]
        val lensNow = lens
        val strengthNow = strength
        val target = when (sizeIdx) {
            1 -> 3840
            2 -> 7680
            else -> 0
        }

        lifecycleScope.launch {
            try {
                val shots: List<ByteArray>
                val rotation: Int
                val crop: Float
                val mi = maxInfo
                if (useMax && mi != null) {
                    val r = captureMax(mi)
                    shots = listOf(r)
                    rotation = mi.sensorOrientation
                    crop = zoom // 50 MP çekimde donanım zoom yok, tamamı kırpma
                } else {
                    val r = captureBurst(ic, count)
                    shots = r.first
                    rotation = r.second
                    crop = zoom / camZoom
                }
                showStatus("İşleniyor…")
                val result = withContext(Dispatchers.Default) {
                    Processor.process(this@MainActivity, shots, rotation, target, crop, lensNow, strengthNow) { msg ->
                        runOnUiThread { showStatus(msg) }
                    }
                }
                lastUri = result.uri
                thumb.setImageBitmap(result.thumb)
                val mp = result.width.toLong() * result.height / 1_000_000
                showStatus("Kaydedildi · ${result.width}×${result.height} ($mp MP)")
                delay(1800)
                hideStatus()
            } catch (oom: OutOfMemoryError) {
                showStatus("Bellek yetmedi. 4K seçip tekrar dene.")
                delay(3000)
                hideStatus()
            } catch (e: Exception) {
                showStatus("Hata: ${e.message ?: "bilinmiyor"}")
                delay(3500)
                hideStatus()
            } finally {
                busy = false
                shutter.alpha = 1f
            }
        }
    }

    private suspend fun captureBurst(ic: ImageCapture, count: Int): Pair<List<ByteArray>, Int> {
        val shots = ArrayList<ByteArray>(count)
        var rotation = 0
        for (i in 0 until count) {
            if (count > 1) showStatus("Sabit tut… ${i + 1}/$count")
            val (bytes, rot) = capture(ic)
            shots.add(bytes)
            rotation = rot
            if (i == 0) flashEffect()
        }
        return Pair(shots, rotation)
    }

    private suspend fun captureMax(mi: MaxResCamera.Info): ByteArray {
        showStatus("${mi.megapixels} MP çekiliyor… sabit tut")
        provider?.unbindAll()
        camera = null
        delay(400)
        try {
            val bytes = MaxResCamera.capture(this, mi)
            flashEffect()
            return bytes
        } finally {
            startCamera()
        }
    }

    private suspend fun capture(ic: ImageCapture): Pair<ByteArray, Int> =
        suspendCancellableCoroutine { cont ->
            ic.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            val buf = image.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            val rot = image.imageInfo.rotationDegrees
                            image.close()
                            cont.resume(Pair(bytes, rot))
                        } catch (e: Exception) {
                            image.close()
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        cont.resumeWithException(exception)
                    }
                }
            )
        }

    private fun flashEffect() {
        flash.alpha = 0.8f
        flash.animate().alpha(0f).setDuration(220).start()
    }

    private fun openLast() {
        val uri = lastUri ?: return
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/jpeg")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            hint("Galeri açılamadı. Fotoğraflar DCIM/Netlik klasöründe.")
        }
    }

    private fun showStatus(msg: String) {
        statusText.text = msg
        statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusText.visibility = View.GONE
    }

    private fun hint(msg: String) {
        hintText.text = msg
        hintText.visibility = View.VISIBLE
        hintText.removeCallbacks(hideHint)
        hintText.postDelayed(hideHint, 2500)
    }

    private val hideHint = Runnable { hintText.visibility = View.GONE }
}
