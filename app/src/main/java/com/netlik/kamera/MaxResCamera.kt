package com.netlik.kamera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sensörün tam çözünürlüğü (ör. 50 MP) için doğrudan Camera2 ile çekim.
 * CameraX çoğu telefonda birleştirilmiş (12 MP) modu verir; tam çözünürlük
 * için ya "maksimum çözünürlük" modu ya da yüksek çözünürlük listesi gerekir.
 */
object MaxResCamera {

    class Info(
        val cameraId: String,
        val size: Size,
        val maxPixelMode: Boolean,
        val sensorOrientation: Int
    ) {
        val megapixels: Int get() = ((size.width.toLong() * size.height + 500_000) / 1_000_000).toInt()
    }

    private const val ULTRA_HIGH_RES_CAP = 16 // REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR

    private fun area(s: Size) = s.width.toLong() * s.height

    /** Bu yöndeki kamera için normalden büyük bir JPEG çözünürlüğü var mı? */
    fun find(ctx: Context, backFacing: Boolean): Info? {
        val mgr = ctx.getSystemService(CameraManager::class.java) ?: return null
        val wanted = if (backFacing) CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        var best: Info? = null
        for (id in mgr.cameraIdList) {
            val ch = try { mgr.getCameraCharacteristics(id) } catch (e: Exception) { continue }
            if (ch.get(CameraCharacteristics.LENS_FACING) != wanted) continue
            val orient = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val normalMax = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) } ?: continue

            var cand: Info? = null
            if (Build.VERSION.SDK_INT >= 31) {
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                if (caps.contains(ULTRA_HIGH_RES_CAP)) {
                    val mmap = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    val s = mmap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) }
                    if (s != null && area(s) > area(normalMax) * 1.3) cand = Info(id, s, true, orient)
                }
            }
            if (cand == null) {
                val hi = map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) }
                if (hi != null && area(hi) > area(normalMax) * 1.3) cand = Info(id, hi, false, orient)
            }
            if (cand != null && (best == null || area(cand.size) > area(best.size))) best = cand
            // Varsayılan (ilk) kamerayı tercih et
            if (best != null) break
        }
        return best
    }

    /** Tam çözünürlükte JPEG çeker. CameraX önce serbest bırakılmış olmalı. */
    @SuppressLint("MissingPermission")
    suspend fun capture(ctx: Context, info: Info): ByteArray {
        val mgr = ctx.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("Kamera servisi yok")
        val thread = HandlerThread("netlik-50mp").apply { start() }
        val handler = Handler(thread.looper)
        val exec = Executor { handler.post(it) }
        val jpeg = ImageReader.newInstance(info.size.width, info.size.height, ImageFormat.JPEG, 2)
        val meter = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)
        meter.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, handler)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            device = try {
                open(mgr, info.cameraId, handler)
            } catch (e: Exception) {
                delay(600) // CameraX kamerayı henüz bırakmamış olabilir
                open(mgr, info.cameraId, handler)
            }
            val dev = device!!
            session = createSession(dev, jpeg, meter, info.maxPixelMode, exec)
            val sess = session!!

            // Netleme ve pozlamanın oturması için küçük akış
            val meterReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(meter.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }.build()
            sess.setRepeatingRequest(meterReq, null, handler)
            delay(1300)

            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpeg.surface)
                if (info.maxPixelMode && Build.VERSION.SDK_INT >= 31) {
                    set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, 0)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            }.build()

            return withTimeout(10_000) { shot(sess, req, jpeg, handler) }
        } finally {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            jpeg.close()
            meter.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun open(mgr: CameraManager, id: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { cont ->
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Kamera bağlantısı koptu"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Kamera hatası $error"))
                }
            }, handler)
        }

    @Suppress("DEPRECATION")
    private suspend fun createSession(
        dev: CameraDevice, jpeg: ImageReader, meter: ImageReader, maxMode: Boolean, exec: Executor
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (cont.isActive) cont.resume(s)
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("50 MP oturumu kurulamadı"))
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val outJ = OutputConfiguration(jpeg.surface)
            val outM = OutputConfiguration(meter.surface)
            if (Build.VERSION.SDK_INT >= 31 && maxMode) {
                outJ.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                outM.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
            }
            dev.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(outM, outJ), exec, cb)
            )
        } else {
            dev.createCaptureSession(listOf(meter.surface, jpeg.surface), cb, null)
        }
    }

    private suspend fun shot(
        sess: CameraCaptureSession, req: CaptureRequest, reader: ImageReader, handler: Handler
    ): ByteArray = suspendCancellableCoroutine { cont ->
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                if (cont.isActive) cont.resume(bytes)
            } finally {
                img.close()
            }
        }, handler)
        sess.capture(req, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("50 MP çekim başarısız (${failure.reason})"))
            }
        }, handler)
    }

    /** Ekranda göstermek için tüm kameraların çözünürlük raporu. */
    fun report(ctx: Context): String {
        val mgr = ctx.getSystemService(CameraManager::class.java) ?: return "Kamera servisi yok"
        val sb = StringBuilder()
        sb.append("Telefon: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append("\nAndroid ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        val listed = mgr.cameraIdList.toList()
        val ids = (listed + (0..15).map { it.toString() }).distinct()
        for (id in ids) {
            val ch = try { mgr.getCameraCharacteristics(id) } catch (e: Exception) { continue }
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "arka"
                CameraCharacteristics.LENS_FACING_FRONT -> "ön"
                else -> "harici"
            }
            sb.append("\n— Kamera ").append(id).append(" (").append(facing)
            if (id !in listed) sb.append(", gizli")
            sb.append(")\n")
            ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let {
                sb.append("Sensör: ").append(it.width).append('×').append(it.height)
                    .append(" (").append(it.width.toLong() * it.height / 1_000_000).append(" MP)\n")
            }
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) }?.let {
                sb.append("Normal JPEG: ").append(it).append('\n')
            }
            map?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) }?.let {
                sb.append("Yüksek çöz. JPEG: ").append(it).append('\n')
            }
            map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { area(it) }?.let {
                sb.append("RAW: ").append(it).append('\n')
            }
            if (Build.VERSION.SDK_INT >= 31) {
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                sb.append("Tam çözünürlük modu: ").append(if (caps.contains(ULTRA_HIGH_RES_CAP)) "VAR" else "yok").append('\n')
                ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let {
                    sb.append("Tam sensör: ").append(it.width).append('×').append(it.height).append('\n')
                }
                val mmap = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                mmap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { area(it) }?.let {
                    sb.append("Tam çöz. JPEG: ").append(it).append('\n')
                }
                mmap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { area(it) }?.let {
                    sb.append("Tam çöz. RAW: ").append(it).append('\n')
                }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                val phys = ch.physicalCameraIds
                if (phys.isNotEmpty()) sb.append("Alt kameralar: ").append(phys.joinToString()).append('\n')
            }
            val zoom = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            if (zoom != null) sb.append("Donanım zoom: ").append(String.format("%.1fx", zoom)).append('\n')
        }
        return sb.toString()
    }
}
