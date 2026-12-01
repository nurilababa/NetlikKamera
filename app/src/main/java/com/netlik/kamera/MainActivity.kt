package com.netlik.kamera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : ComponentActivity() {

    private lateinit var preview: PreviewView
    private lateinit var modeBtn: TextView
    private lateinit var sizeBtn: TextView
    private lateinit var mpText: TextView
    private lateinit var hintText: TextView
    private lateinit var statusText: TextView
    private lateinit var thumb: ImageView
    private lateinit var shutter: View
    private lateinit var flipBtn: TextView
    private lateinit var flash: View

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var busy = false
    private var lastUri: Uri? = null

    // Kare sayısı seçenekleri ve çıkış boyutu seçenekleri
    private val modes = intArrayOf(1, 4, 8)
    private val modeNames = arrayOf("TEK KARE", "SÜPER 4", "SÜPER 8")
    private val sizeNames = arrayOf("KAMERA", "4K", "8K")
    private var modeIdx = 1
    private var sizeIdx = 1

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
        hintText = findViewById(R.id.hintText)
        statusText = findViewById(R.id.statusText)
        thumb = findViewById(R.id.thumb)
        shutter = findViewById(R.id.shutter)
        flipBtn = findViewById(R.id.flipBtn)
        flash = findViewById(R.id.flash)

        val prefs = getSharedPreferences("ayar", MODE_PRIVATE)
        modeIdx = prefs.getInt("mode", 1).coerceIn(0, 2)
        sizeIdx = prefs.getInt("size", 1).coerceIn(0, 2)
        updateChips()

        modeBtn.setOnClickListener {
            modeIdx = (modeIdx + 1) % modes.size
            prefs.edit().putInt("mode", modeIdx).apply()
            updateChips()
            hint(
                when (modeIdx) {
                    0 -> "Tek kare: en hızlı çekim"
                    1 -> "Süper 4: 4 kare birleşir, daha temiz"
                    else -> "Süper 8: 8 kare, karanlıkta en iyisi. Sabit tut!"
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
                    else -> "8K: 7680 piksel (dosya büyük olur)"
                }
            )
        }
        shutter.setOnClickListener { shoot() }
        flipBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            startCamera()
        }
        thumb.setOnClickListener { openLast() }
        setupTapToFocus()

        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT < 29) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startCamera() else permLauncher.launch(missing.toTypedArray())
    }

    private fun updateChips() {
        modeBtn.text = modeNames[modeIdx]
        sizeBtn.text = sizeNames[sizeIdx]
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try {
                future.get()
            } catch (e: Exception) {
                showStatus("Kamera açılamadı: ${e.message}")
                return@addListener
            }
            // Önce sensörün en yüksek çözünürlük modunu dene, olmazsa normal moda geç
            if (!bindCamera(provider, highRes = true)) {
                if (!bindCamera(provider, highRes = false)) {
                    showStatus("Kamera açılamadı")
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera(provider: ProcessCameraProvider, highRes: Boolean): Boolean {
        return try {
            run {
                val aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY

                val pv = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build()
                    )
                    .build()
                pv.setSurfaceProvider(preview.surfaceProvider)

                // Sensörün verebildiği en yüksek çözünürlüğü iste
                val selBuilder = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                if (highRes) {
                    selBuilder.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                }
                val captureSelector = selBuilder.build()
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(captureSelector)
                    .setJpegQuality(100)
                    .build()

                val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, pv, ic)
                imageCapture = ic

                val res = ic.resolutionInfo?.resolution
                mpText.text = if (res != null) {
                    val mp = res.width.toLong() * res.height / 1_000_000.0
                    String.format("%.0f MP · %d×%d", mp, res.width, res.height)
                } else ""
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        preview.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val cam = camera
                if (cam != null) {
                    val point = preview.meteringPointFactory.createPoint(ev.x, ev.y)
                    cam.cameraControl.startFocusAndMetering(
                        FocusMeteringAction.Builder(point).build()
                    )
                    hint("Netlendi")
                }
                v.performClick()
            }
            true
        }
    }

    private fun shoot() {
        val ic = imageCapture ?: return
        if (busy) return
        busy = true
        shutter.alpha = 0.4f
        val count = modes[modeIdx]

        lifecycleScope.launch {
            try {
                val shots = ArrayList<ByteArray>(count)
                var rotation = 0
                for (i in 0 until count) {
                    if (count > 1) showStatus("Sabit tut… ${i + 1}/$count")
                    val (bytes, rot) = capture(ic)
                    shots.add(bytes)
                    rotation = rot
                    if (i == 0) flashEffect()
                }
                showStatus("İşleniyor…")
                val target = when (sizeIdx) {
                    1 -> 3840
                    2 -> 7680
                    else -> 0
                }
                val result = withContext(Dispatchers.Default) {
                    Processor.process(this@MainActivity, shots, rotation, target) { msg ->
                        runOnUiThread { showStatus(msg) }
                    }
                }
                shots.clear()
                lastUri = result.uri
                thumb.setImageBitmap(result.thumb)
                showStatus("Kaydedildi · ${result.width}×${result.height}")
                delay(1600)
                hideStatus()
            } catch (oom: OutOfMemoryError) {
                showStatus("Bellek yetmedi. 4K veya Süper 4 seçip tekrar dene.")
                delay(3000)
                hideStatus()
            } catch (e: Exception) {
                showStatus("Hata: ${e.message ?: "bilinmiyor"}")
                delay(3000)
                hideStatus()
            } finally {
                busy = false
                shutter.alpha = 1f
            }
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
