package com.netlik.kamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Netlik görüntü işleme hattı:
 * 1) Kareleri hizalayıp ortalar (gürültü azalır)
 * 2) Otomatik ışık/kontrast ve canlılık
 * 3) Kenar korumalı gürültü azaltma + keskinleştirme
 * 4) İstenen boyuta (4K / 8K) ölçekleme ve galeriye kaydetme
 */
object Processor {

    class Result(val uri: Uri, val thumb: Bitmap, val width: Int, val height: Int)

    private const val GRAY_W = 320
    private const val SEARCH = 12
    private const val BAND = 128

    fun process(
        ctx: Context,
        shots: List<ByteArray>,
        rotation: Int,
        targetLong: Int,
        crop: Float,
        ai: Boolean,
        progress: (String) -> Unit
    ): Result {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(shots[0], 0, shots[0].size, bounds)
        val c = max(1f, crop)
        val srcW = max(16, (bounds.outWidth / c).roundToInt())
        val srcH = max(16, (bounds.outHeight / c).roundToInt())
        val stacked = shots.size > 1

        // Çoklu karede bellek için çalışma boyutunu sınırla
        val cap = if (stacked) 4096 else 8192
        val srcLong = max(srcW, srcH)
        val k = if (srcLong > cap) cap.toFloat() / srcLong else 1f
        val w = (srcW * k).roundToInt()
        val h = (srcH * k).roundToInt()

        val work: Bitmap
        if (!stacked) {
            progress("İşleniyor…")
            val decoded = decode(shots[0], max(w, h), true, c)
            work = if (decoded.width == w && decoded.height == h && decoded.isMutable) decoded
            else {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(b).drawBitmap(decoded, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                decoded.recycle()
                b
            }
        } else {
            work = stack(shots, w, h, c, progress)
        }

        val out: Bitmap = if (ai) aiPipeline(ctx, work, targetLong, progress)
        else classicPipeline(work, stacked, targetLong, progress)

        progress("Kaydediliyor…")
        val thumb = makeThumb(out, rotation)
        val outW = if (rotation == 90 || rotation == 270) out.height else out.width
        val outH = if (rotation == 90 || rotation == 270) out.width else out.height
        val uri = save(ctx, out, rotation)
        out.recycle()
        return Result(uri, thumb, outW, outH)
    }

    private fun classicPipeline(work: Bitmap, stacked: Boolean, targetLong: Int, progress: (String) -> Unit): Bitmap {
        progress("Netleştiriliyor…")
        enhance(work, stacked)
        if (targetLong <= 0) return work
        val cur = max(work.width, work.height)
        return when {
            targetLong > cur * 1.05f -> {
                progress(if (targetLong >= 7680) "8K'ya büyütülüyor…" else "4K'ya büyütülüyor…")
                val s = targetLong.toFloat() / cur
                val up = Bitmap.createScaledBitmap(work, (work.width * s).roundToInt(), (work.height * s).roundToInt(), true)
                if (up !== work) work.recycle()
                if (up.isMutable) sharpenOnly(up, 0.45f)
                up
            }
            targetLong == 3840 && targetLong < cur * 0.95f -> scaleSmooth(work, targetLong, recycleSrc = true)
            else -> work
        }
    }

    private fun aiPipeline(ctx: Context, work: Bitmap, targetLong: Int, progress: (String) -> Unit): Bitmap {
        progress("Yapay zeka hazırlanıyor…")
        process3(work, buildLut(work), 0.18f, 0f, 0f, 4f) // sadece ışık ve renk
        val tgt = if (targetLong > 0) targetLong else 4096
        val inLong = min(max(work.width, work.height), max(64, tgt / 4))
        val small = scaleSmooth(work, inLong, recycleSrc = true)
        var up = AiEnhancer.upscale(ctx, small) { pct -> progress("Yapay zeka çalışıyor %$pct") }
        small.recycle()
        val cur = max(up.width, up.height)
        if (cur < tgt * 0.95f) {
            progress("Boyutlandırılıyor…")
            val s = tgt.toFloat() / cur
            val big = Bitmap.createScaledBitmap(up, (up.width * s).roundToInt(), (up.height * s).roundToInt(), true)
            if (big !== up) up.recycle()
            up = big
        }
        progress("Son rötuş…")
        if (up.isMutable) sharpenOnly(up, 0.2f)
        return up
    }

    /** Kaliteli küçültme: yarıya yarıya inerek (kırçıl kenar olmasın) */
    private fun scaleSmooth(src: Bitmap, targetLong: Int, recycleSrc: Boolean): Bitmap {
        var cur = src
        while (max(cur.width, cur.height) / 2 >= targetLong) {
            val half = Bitmap.createScaledBitmap(cur, max(1, cur.width / 2), max(1, cur.height / 2), true)
            if (cur !== src || recycleSrc) { if (half !== cur) cur.recycle() }
            cur = half
        }
        val long = max(cur.width, cur.height)
        if (long == targetLong) return cur
        val s = targetLong.toFloat() / long
        val fin = Bitmap.createScaledBitmap(cur, max(1, (cur.width * s).roundToInt()), max(1, (cur.height * s).roundToInt()), true)
        if (fin !== cur && (cur !== src || recycleSrc)) cur.recycle()
        return if (fin.isMutable) fin else fin.copy(Bitmap.Config.ARGB_8888, true).also { fin.recycle() }
    }

    // ---------- Kare birleştirme ----------

    private class Gray(val w: Int, val h: Int, val g: FloatArray)

    private fun stack(shots: List<ByteArray>, w: Int, h: Int, crop: Float, progress: (String) -> Unit): Bitmap {
        val n = w * h
        val sr = ShortArray(n)
        val sg = ShortArray(n)
        val sb = ShortArray(n)
        val work = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(work)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val row = IntArray(w * BAND)
        var ref: Gray? = null
        var used = 0

        for ((i, bytes) in shots.withIndex()) {
            progress("Kareler hizalanıyor ${i + 1}/${shots.size}")
            val bmp = decode(bytes, max(w, h), false, crop)
            val g = gray(bmp)
            var dx = 0f
            var dy = 0f
            val r = ref
            if (r == null) {
                ref = g
            } else {
                val (ax, ay, ok) = align(r, g)
                if (!ok) { bmp.recycle(); continue } // çok bulanık / kaymış kareyi atla
                dx = -ax * w.toFloat() / r.w
                dy = -ay * h.toFloat() / r.h
            }
            val m = Matrix()
            m.setScale(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bmp, m, paint)
            if (dx != 0f || dy != 0f) {
                m.postTranslate(dx, dy)
                canvas.drawBitmap(bmp, m, paint)
            }
            bmp.recycle()

            var y0 = 0
            while (y0 < h) {
                val bh = min(BAND, h - y0)
                work.getPixels(row, 0, w, 0, y0, w, bh)
                val base = y0 * w
                for (j in 0 until w * bh) {
                    val c = row[j]
                    val idx = base + j
                    sr[idx] = (sr[idx] + ((c shr 16) and 255)).toShort()
                    sg[idx] = (sg[idx] + ((c shr 8) and 255)).toShort()
                    sb[idx] = (sb[idx] + (c and 255)).toShort()
                }
                y0 += bh
            }
            used++
        }

        val cnt = max(used, 1)
        var y0 = 0
        while (y0 < h) {
            val bh = min(BAND, h - y0)
            val base = y0 * w
            for (j in 0 until w * bh) {
                val idx = base + j
                val r = (sr[idx] + cnt / 2) / cnt
                val g = (sg[idx] + cnt / 2) / cnt
                val b = (sb[idx] + cnt / 2) / cnt
                row[j] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            work.setPixels(row, 0, w, 0, y0, w, bh)
            y0 += bh
        }
        return work
    }

    private fun gray(bmp: Bitmap): Gray {
        val gh = max(1, (GRAY_W.toFloat() * bmp.height / bmp.width).roundToInt())
        val small = Bitmap.createScaledBitmap(bmp, GRAY_W, gh, true)
        val px = IntArray(GRAY_W * gh)
        small.getPixels(px, 0, GRAY_W, 0, 0, GRAY_W, gh)
        if (small !== bmp) small.recycle()
        val g = FloatArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            g[i] = ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f
        }
        return Gray(GRAY_W, gh, g)
    }

    /** Referansa göre kaymayı bulur. Döndürür: (dx, dy, kullanılabilir mi) */
    private fun align(a: Gray, b: Gray): Triple<Int, Int, Boolean> {
        if (a.w != b.w || a.h != b.h) return Triple(0, 0, false)
        var best = Double.MAX_VALUE
        var bx = 0
        var by = 0
        var samples = 0
        for (dy in -SEARCH..SEARCH) {
            for (dx in -SEARCH..SEARCH) {
                var s = 0.0
                var cnt = 0
                var y = SEARCH
                while (y < a.h - SEARCH) {
                    val ra = y * a.w
                    val rb = (y + dy) * a.w + dx
                    var x = SEARCH
                    while (x < a.w - SEARCH) {
                        s += abs(a.g[ra + x] - b.g[rb + x])
                        cnt++
                        x += 2
                    }
                    y += 2
                }
                if (s < best) { best = s; bx = dx; by = dy; samples = cnt }
            }
        }
        val meanErr = if (samples > 0) best / samples else 0.0
        // Ortalama fark çok büyükse kare çok farklı (hareket/bulanıklık): atla
        return Triple(bx, by, meanErr < 22.0)
    }

    // ---------- İyileştirme ----------

    private fun buildLut(bmp: Bitmap): IntArray {
        val lut = IntArray(256) { it }
        val hist = IntArray(256)
        val stepX = max(1, bmp.width / 240)
        val stepY = max(1, bmp.height / 180)
        var total = 0
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                val l = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
                hist[l]++
                total++
                x += stepX
            }
            y += stepY
        }
        val cut = (total * 0.004).toInt()
        var lo = 0
        var acc = 0
        for (i in 0..255) { acc += hist[i]; if (acc > cut) { lo = i; break } }
        var hi = 255
        acc = 0
        for (i in 255 downTo 0) { acc += hist[i]; if (acc > cut) { hi = i; break } }
        if (hi - lo > 24) {
            val kk = 255f / (hi - lo)
            for (i in 0..255) {
                val st = (i - lo) * kk
                val m = 0.75f * st + 0.25f * i
                lut[i] = (m + (m - 127.5f) * 0.06f).roundToInt().coerceIn(0, 255)
            }
        }
        return lut
    }

    /** Kenar korumalı gürültü azaltma + keskinleştirme + canlılık, bant bant (az bellek). */
    private fun enhance(bmp: Bitmap, stacked: Boolean) {
        val lut = buildLut(bmp)
        val vib = 0.22f
        val amt = if (stacked) 1.15f else 0.8f
        val nr = if (stacked) 0.45f else 0.6f
        val t = if (stacked) 5f else 8f
        process3(bmp, lut, vib, amt, nr, t)
    }

    private fun sharpenOnly(bmp: Bitmap, amt: Float) {
        process3(bmp, null, 0f, amt, 0f, 4f)
    }

    private fun process3(bmp: Bitmap, lut: IntArray?, vib: Float, amt: Float, nr: Float, thr: Float) {
        val w = bmp.width
        val h = bmp.height
        val margin = 2
        val cap = w * (BAND + 2 * margin)
        val buf = IntArray(cap)
        val ch = Array(3) { IntArray(cap) }
        val bl = Array(3) { IntArray(cap) }
        val tmp = IntArray(cap)
        val tmp2 = IntArray(cap)
        val lo = thr * 0.5f
        val hi = thr * 1.7f

        var y0 = 0
        while (y0 < h) {
            val bh = min(BAND, h - y0)
            val top = max(0, y0 - margin)
            val bot = min(h, y0 + bh + margin)
            val rows = bot - top
            val size = w * rows
            bmp.getPixels(buf, 0, w, 0, top, w, rows)

            for (i in 0 until size) {
                val c = buf[i]
                var r = (c shr 16) and 255
                var g = (c shr 8) and 255
                var b = c and 255
                if (lut != null) { r = lut[r]; g = lut[g]; b = lut[b] }
                if (vib > 0f) {
                    val mx = max(r, max(g, b))
                    val mn = min(r, min(g, b))
                    val m = (r + g + b) / 3f
                    val f = 1f + vib * (1f - (mx - mn) / 255f)
                    r = (m + (r - m) * f).roundToInt().coerceIn(0, 255)
                    g = (m + (g - m) * f).roundToInt().coerceIn(0, 255)
                    b = (m + (b - m) * f).roundToInt().coerceIn(0, 255)
                }
                ch[0][i] = r; ch[1][i] = g; ch[2][i] = b
            }
            for (c in 0..2) {
                blur3(ch[c], tmp2, tmp, w, rows)
                blur3(tmp2, bl[c], tmp, w, rows)
            }

            val start = (y0 - top) * w
            val end = start + bh * w
            for (i in start until end) {
                var o = 0xFF shl 24
                for (c in 0..2) {
                    val v = ch[c][i]
                    val bv = bl[c][i]
                    val d = (v - bv).toFloat()
                    val ad = abs(d)
                    var s = (ad - lo) / (hi - lo)
                    s = if (s < 0f) 0f else if (s > 1f) 1f else s * s * (3f - 2f * s)
                    val gain = (1f - nr) + (amt + nr) * s
                    val out = (bv + d * gain).roundToInt().coerceIn(0, 255)
                    o = o or (out shl (16 - 8 * c))
                }
                buf[i] = o
            }
            bmp.setPixels(buf, start, w, 0, y0, w, bh)
            y0 += bh
        }
    }

    /** 3x3 kutu bulanıklığı (yatay + dikey). */
    private fun blur3(src: IntArray, dst: IntArray, tmp: IntArray, w: Int, h: Int) {
        for (y in 0 until h) {
            val r = y * w
            for (x in 0 until w) {
                val a = src[r + max(0, x - 1)]
                val b = src[r + x]
                val c = src[r + min(w - 1, x + 1)]
                tmp[r + x] = a + b + c
            }
        }
        for (y in 0 until h) {
            val up = max(0, y - 1) * w
            val r = y * w
            val dn = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                dst[r + x] = (tmp[up + x] + tmp[r + x] + tmp[dn + x] + 4) / 9
            }
        }
    }

    // ---------- Yardımcılar ----------

    private fun decode(bytes: ByteArray, targetLong: Int, mutable: Boolean, crop: Float): Bitmap {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        val fw = b.outWidth
        val fh = b.outHeight
        val cw = max(16, (fw / crop).roundToInt())
        val ch = max(16, (fh / crop).roundToInt())
        var sample = 1
        val long = max(cw, ch)
        while (long / (sample * 2) >= targetLong) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = mutable
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        if (crop <= 1.001f) {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: throw IllegalStateException("Fotoğraf çözülemedi")
        }
        // Yakınlaştırma: sadece ortadaki bölgeyi çöz
        @Suppress("DEPRECATION")
        val dec = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        else BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        val left = (fw - cw) / 2
        val top = (fh - ch) / 2
        val bmp = dec?.decodeRegion(android.graphics.Rect(left, top, left + cw, top + ch), opts)
        dec?.recycle()
        return bmp ?: throw IllegalStateException("Fotoğraf çözülemedi")
    }

    private fun makeThumb(bmp: Bitmap, rotation: Int): Bitmap {
        val s = 240f / max(bmp.width, bmp.height)
        val small = Bitmap.createScaledBitmap(
            bmp, max(1, (bmp.width * s).roundToInt()), max(1, (bmp.height * s).roundToInt()), true
        )
        if (rotation == 0) return small
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(small, 0, 0, small.width, small.height, m, true)
    }

    private fun save(ctx: Context, bmp: Bitmap, rotation: Int): Uri {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "NETLIK_$stamp.jpg"

        // Önce geçici dosyaya yaz, yön bilgisini (EXIF) ekle, sonra galeriye kopyala
        val tmpFile = File(ctx.cacheDir, name)
        FileOutputStream(tmpFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        try {
            val exif = ExifInterface(tmpFile.absolutePath)
            val orient = when (rotation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orient.toString())
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Netlik Kamera")
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
            exif.saveAttributes()
        } catch (_: Exception) {
        }

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Netlik")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Galeriye kaydedilemedi")
        resolver.openOutputStream(uri)?.use { out ->
            tmpFile.inputStream().use { it.copyTo(out) }
        } ?: throw IllegalStateException("Galeriye yazılamadı")
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        tmpFile.delete()
        return uri
    }
}
