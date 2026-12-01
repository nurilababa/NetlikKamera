package com.netlik.kamera

import kotlin.math.max
import kotlin.math.min

/**
 * Netlik "Pro" lensleri. Aynı fonksiyon hem canlı vizörde hem de kaydedilen
 * fotoğrafta kullanılır, böylece ekranda ne görüyorsan o kaydedilir.
 */
object Looks {

    class Lens(val id: Int, val pro: String, val name: String, val badge: String)

    const val NONE = 0
    const val MIDNIGHT = 1
    const val BLUESKY = 2
    const val SUNSET = 3
    const val COOL_DUST = 4

    val all = listOf(
        Lens(NONE, "Normal", "Lens yok", ""),
        Lens(MIDNIGHT, "Pro 1", "Gece Yarısı", "P1"),
        Lens(BLUESKY, "Pro 2", "Bluesky", "P2"),
        Lens(SUNSET, "Pro 3", "Sunset", "P3"),
        Lens(COOL_DUST, "Pro 4", "Cool Dust", "P4"),
    )

    fun byId(id: Int): Lens = all.firstOrNull { it.id == id } ?: all[0]

    private fun ss(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Fotoğraf boyutundan bağımsız, sabit desenli ince film greni (-1..1) */
    private fun grain(x: Int, y: Int): Float {
        var n = x * 374761393 + y * 668265263
        n = (n xor (n ushr 13)) * 1274126177
        n = n xor (n ushr 16)
        return ((n and 1023) / 511.5f) - 1f
    }

    /**
     * Bir satırı işler. px: ARGB pikseller (yerinde değişir), off: satır başı,
     * w: satır genişliği, y/h: satırın görüntüdeki yeri (vinyet için),
     * grainScale: büyük fotoğrafta gren boyutu (1 = her piksel).
     */
    fun applyRow(
        lens: Int, px: IntArray, off: Int, w: Int, y: Int, h: Int,
        strength: Float, grainScale: Int = 1
    ) {
        if (lens == NONE || strength <= 0f) return
        val ny = (y.toFloat() / max(1, h - 1)) - 0.5f
        val gs = max(1, grainScale)
        for (x in 0 until w) {
            val i = off + x
            val c = px[i]
            val r0 = ((c shr 16) and 255) / 255f
            val g0 = ((c shr 8) and 255) / 255f
            val b0 = (c and 255) / 255f
            val nx = (x.toFloat() / max(1, w - 1)) - 0.5f
            val d = (nx * nx + ny * ny) * 2f // köşede ~1
            val gr = grain(x / gs, y / gs)

            var r: Float
            var g: Float
            var b: Float
            val l = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
            val mx = max(r0, max(g0, b0))
            val mn = min(r0, min(g0, b0))
            val sat = mx - mn

            when (lens) {
                MIDNIGHT -> {
                    // Bulut: parlak + renksiz bölgeler. Gökyüzü: maviye çalan bölgeler.
                    val cloud = ss(0.38f, 0.78f, l) * (1f - ss(0.10f, 0.32f, sat))
                    val sky = ss(0.02f, 0.14f, b0 - max(r0, g0)) * ss(0.20f, 0.55f, l)
                    val shadow = 1f - ss(0.0f, 0.38f, l)

                    // 1) Gece pozlaması: ışığı düşür, soğuk ay ışığı tonu
                    val dark = l * 0.55f
                    r = mix(r0 * 0.50f, dark * 0.75f, 0.35f)
                    g = mix(g0 * 0.58f, dark * 0.95f, 0.35f)
                    b = mix(b0 * 0.80f, dark * 1.45f, 0.35f)

                    // 2) Gölgeler gece mavisine (siyah değil lacivert)
                    r += 0.010f * shadow
                    g += 0.026f * shadow
                    b += 0.075f * shadow

                    // 3) Açık gökyüzü → derin gece yarısı mavisi
                    val skyL = 0.35f + 0.65f * l
                    r = mix(r, 0.035f * skyL, sky * 0.85f)
                    g = mix(g, 0.065f * skyL, sky * 0.85f)
                    b = mix(b, 0.215f * skyL, sky * 0.85f)

                    // 4) Bulutlar şehir ışığıyla yanan turuncu; dokusu korunur
                    val glow = 0.30f + 0.85f * l
                    val cr = min(1f, 1.00f * glow)
                    val cg = 0.47f * glow + 0.10f * l * l
                    val cb = 0.14f * glow
                    r = mix(r, cr, cloud * 0.92f)
                    g = mix(g, cg, cloud * 0.92f)
                    b = mix(b, cb, cloud * 0.92f)

                    // 5) Bulutların en parlak kenarları kehribar parıltı
                    val hot = ss(0.80f, 0.98f, l) * cloud
                    r = mix(r, 1.00f, hot * 0.35f)
                    g = mix(g, 0.78f, hot * 0.35f)
                    b = mix(b, 0.48f, hot * 0.35f)

                    // 6) Lambalar / ışık kaynakları sıcak kalsın
                    val lamp = ss(0.85f, 1.0f, mx) * (1f - cloud)
                    r = mix(r, r0, lamp * 0.9f)
                    g = mix(g, g0 * 0.85f, lamp * 0.9f)
                    b = mix(b, b0 * 0.6f, lamp * 0.9f)

                    // 7) Güçlü vinyet + ince gren
                    val v = 1f - 0.55f * ss(0.25f, 1.05f, d)
                    r *= v; g *= v; b *= v
                    val gn = gr * 0.018f
                    r += gn; g += gn; b += gn * 1.2f
                }

                BLUESKY -> {
                    // Polarize filtre etkisi: gökyüzü koyu ve doygun mavi, bulutlar bembeyaz
                    val blue = ss(0.02f, 0.16f, b0 - r0) * ss(0.15f, 0.45f, l)
                    val cloud = ss(0.55f, 0.85f, l) * (1f - ss(0.08f, 0.25f, sat))
                    r = r0 * 0.97f
                    g = g0 * 1.00f
                    b = b0 * 1.04f
                    // Mavi bölgeleri derinleştir ve doygunlaştır
                    val m = (r + g + b) / 3f
                    val sb = 1f + 0.55f * blue
                    r = m + (r - m) * sb
                    g = m + (g - m) * sb
                    b = m + (b - m) * sb
                    val deep = 1f - 0.16f * blue
                    r *= deep * (1f - 0.12f * blue); g *= deep; b *= deep
                    // Bulutlar temiz beyaz
                    r = mix(r, min(1f, l * 1.06f), cloud * 0.6f)
                    g = mix(g, min(1f, l * 1.06f), cloud * 0.6f)
                    b = mix(b, min(1f, l * 1.08f), cloud * 0.6f)
                    // Genel canlılık + hafif kontrast
                    val m2 = (r + g + b) / 3f
                    val vib = 1f + 0.22f * (1f - sat)
                    r = m2 + (r - m2) * vib
                    g = m2 + (g - m2) * vib
                    b = m2 + (b - m2) * vib
                    r = (r - 0.5f) * 1.06f + 0.5f
                    g = (g - 0.5f) * 1.06f + 0.5f
                    b = (b - 0.5f) * 1.06f + 0.5f
                }

                SUNSET -> {
                    // Altın saat: sıcak ışık, mor-pembe gökyüzü, şeftali bulutlar
                    val blue = ss(0.02f, 0.14f, b0 - r0) * ss(0.20f, 0.60f, l)
                    val cloud = ss(0.45f, 0.82f, l) * (1f - ss(0.10f, 0.30f, sat))
                    val hl = ss(0.45f, 0.95f, l)
                    val sh = 1f - ss(0.0f, 0.45f, l)
                    r = r0 * 1.10f
                    g = g0 * 0.98f
                    b = b0 * 0.80f
                    // Gökyüzü → pembe-mor
                    r = mix(r, 0.82f * (0.4f + 0.7f * l), blue * 0.7f)
                    g = mix(g, 0.36f * (0.4f + 0.7f * l), blue * 0.7f)
                    b = mix(b, 0.58f * (0.4f + 0.7f * l), blue * 0.7f)
                    // Bulutlar şeftali / altın
                    r = mix(r, min(1f, 1.05f * (0.35f + 0.7f * l)), cloud * 0.75f)
                    g = mix(g, 0.66f * (0.35f + 0.7f * l), cloud * 0.75f)
                    b = mix(b, 0.42f * (0.35f + 0.7f * l), cloud * 0.75f)
                    // Ayrık ton: parlaklar altın, gölgeler erik
                    r = mix(r, 1.00f * l + 0.10f, hl * 0.22f)
                    g = mix(g, 0.74f * l + 0.04f, hl * 0.22f)
                    b = mix(b, 0.38f * l, hl * 0.22f)
                    r += 0.05f * sh; b += 0.05f * sh; g -= 0.01f * sh
                    // Hafif mat + sıcak vinyet
                    r = 0.03f + r * 0.97f
                    val v = 1f - 0.30f * ss(0.3f, 1.05f, d)
                    r *= v; g *= v * 0.98f; b *= v * 0.95f
                }

                COOL_DUST -> {
                    // Soğuk, tozlu, mat film: soluk renk, kalkık siyahlar, camgöbeği gölgeler
                    val m = l
                    r = mix(m, r0, 0.62f)
                    g = mix(m, g0, 0.62f)
                    b = mix(m, b0, 0.62f)
                    val sh = 1f - ss(0.0f, 0.5f, l)
                    val hl = ss(0.55f, 1.0f, l)
                    r = mix(r, 0.14f + 0.6f * l, sh * 0.30f)
                    g = mix(g, 0.27f + 0.6f * l, sh * 0.30f)
                    b = mix(b, 0.31f + 0.6f * l, sh * 0.30f)
                    r = mix(r, 0.90f * l + 0.04f, hl * 0.25f)
                    g = mix(g, 0.94f * l + 0.04f, hl * 0.25f)
                    b = mix(b, 0.97f * l + 0.05f, hl * 0.25f)
                    // Düşük kontrast + mat siyahlar
                    r = 0.065f + ((r - 0.5f) * 0.88f + 0.5f) * 0.87f
                    g = 0.070f + ((g - 0.5f) * 0.88f + 0.5f) * 0.87f
                    b = 0.080f + ((b - 0.5f) * 0.88f + 0.5f) * 0.87f
                    // Toz pusu + belirgin gren
                    val haze = 0.035f * (1f - l)
                    r += haze * 0.8f; g += haze * 0.9f; b += haze
                    val gn = gr * 0.028f
                    r += gn; g += gn; b += gn
                    val v = 1f - 0.22f * ss(0.35f, 1.05f, d)
                    r *= v; g *= v; b *= v
                }

                else -> { r = r0; g = g0; b = b0 }
            }

            val s = strength
            val fr = (mix(r0, r, s) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val fg = (mix(g0, g, s) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val fb = (mix(b0, b, s) * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
        }
    }
}
