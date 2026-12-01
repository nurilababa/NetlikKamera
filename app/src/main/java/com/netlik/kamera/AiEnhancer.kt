package com.netlik.kamera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Yapay zeka ile 4 kat büyütme + temizleme (Real-ESRGAN general x4v3).
 * Model telefonun içinde çalışır, internet gerekmez.
 */
object AiEnhancer {

    private const val TILE = 160
    private const val PAD = 10

    private var session: OrtSession? = null
    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    @Synchronized
    private fun session(ctx: Context): OrtSession {
        session?.let { return it }
        val bytes = try {
            ctx.assets.open("esrgan_x4.onnx").use { it.readBytes() }
        } catch (e: Exception) {
            throw IllegalStateException("Yapay zeka modeli bulunamadı")
        }
        val cores = max(1, Runtime.getRuntime().availableProcessors())
        val s = try {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(1)
            opts.addXnnpack(mapOf("intra_op_num_threads" to min(cores, 6).toString()))
            env.createSession(bytes, opts)
        } catch (e: Exception) {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(min(cores, 6))
            env.createSession(bytes, opts)
        }
        session = s
        return s
    }

    /** Bitmap'i 4 kat büyütür. progress: 0..100 */
    fun upscale(ctx: Context, src: Bitmap, progress: (Int) -> Unit): Bitmap {
        val sess = session(ctx)
        val inputName = sess.inputNames.first()
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w * 4, h * 4, Bitmap.Config.ARGB_8888)

        val tilesX = (w + TILE - 1) / TILE
        val tilesY = (h + TILE - 1) / TILE
        val total = tilesX * tilesY
        var done = 0
        val maxIn = (TILE + 2 * PAD) * (TILE + 2 * PAD)
        val inPx = IntArray(maxIn)
        val inF = FloatArray(maxIn * 3)
        val outPx = IntArray(TILE * 4 * TILE * 4)

        for (ty in 0 until tilesY) {
            for (tx in 0 until tilesX) {
                val x0 = tx * TILE
                val y0 = ty * TILE
                val tw = min(TILE, w - x0)
                val th = min(TILE, h - y0)
                val ex0 = max(0, x0 - PAD)
                val ey0 = max(0, y0 - PAD)
                val ex1 = min(w, x0 + tw + PAD)
                val ey1 = min(h, y0 + th + PAD)
                val ew = ex1 - ex0
                val eh = ey1 - ey0
                val plane = ew * eh

                src.getPixels(inPx, 0, ew, ex0, ey0, ew, eh)
                for (i in 0 until plane) {
                    val c = inPx[i]
                    inF[i] = ((c shr 16) and 255) / 255f
                    inF[plane + i] = ((c shr 8) and 255) / 255f
                    inF[2 * plane + i] = (c and 255) / 255f
                }
                val buf = FloatBuffer.wrap(inF, 0, plane * 3)
                OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, eh.toLong(), ew.toLong())).use { tensor ->
                    sess.run(mapOf(inputName to tensor)).use { res ->
                        val o = (res.get(0) as OnnxTensor).floatBuffer
                        val ow = ew * 4
                        val oh = eh * 4
                        val op = ow * oh
                        val offX = (x0 - ex0) * 4
                        val offY = (y0 - ey0) * 4
                        val cw = tw * 4
                        val ch = th * 4
                        for (y in 0 until ch) {
                            val srow = (offY + y) * ow + offX
                            val drow = y * cw
                            for (x in 0 until cw) {
                                val si = srow + x
                                val r = (o.get(si) * 255f).roundToInt().coerceIn(0, 255)
                                val g = (o.get(op + si) * 255f).roundToInt().coerceIn(0, 255)
                                val b = (o.get(2 * op + si) * 255f).roundToInt().coerceIn(0, 255)
                                outPx[drow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            }
                        }
                        out.setPixels(outPx, 0, cw, x0 * 4, y0 * 4, cw, ch)
                    }
                }
                done++
                progress(done * 100 / total)
            }
        }
        return out
    }
}
