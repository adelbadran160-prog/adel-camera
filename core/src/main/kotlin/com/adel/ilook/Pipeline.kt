package com.adel.ilook

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Planar RGB float image, values 0..1 in sRGB. Pure JVM so it can be unit tested off-device. */
class Img(val w: Int, val h: Int, val c: Array<FloatArray>) {
    constructor(w: Int, h: Int) : this(w, h, Array(3) { FloatArray(w * h) })

    fun luma(): FloatArray {
        val o = FloatArray(w * h)
        for (i in o.indices) o[i] = 0.299f * c[0][i] + 0.587f * c[1][i] + 0.114f * c[2][i]
        return o
    }

    fun toArgb(): IntArray {
        val o = IntArray(w * h)
        for (i in o.indices) {
            val r = (c[0][i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val g = (c[1][i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val b = (c[2][i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            o[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return o
    }

    companion object {
        fun fromArgb(px: IntArray, w: Int, h: Int): Img {
            val im = Img(w, h)
            for (i in px.indices) {
                val p = px[i]
                im.c[0][i] = ((p shr 16) and 255) / 255f
                im.c[1][i] = ((p shr 8) and 255) / 255f
                im.c[2][i] = (p and 255) / 255f
            }
            return im
        }
    }
}

object Ops {
    inline fun par(n: Int, crossinline f: (Int) -> Unit) { if (n < 64) { for (i in 0 until n) f(i) } else IntStream.range(0, n).parallel().forEach { f(it) } }
    fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        if (r <= 0) return a.copyOf()
        val t = FloatArray(a.size)
        val o = FloatArray(a.size)
        val n = (2 * r + 1).toFloat()
        par(h) { y ->
            val row = y * w
            var s = 0f
            for (k in -r..r) s += a[row + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                t[row + x] = s / n
                s += a[row + (x + r + 1).coerceAtMost(w - 1)] - a[row + (x - r).coerceAtLeast(0)]
            }
        }
        // column pass in strips of 16 columns (cache friendly), strips run in parallel
        val strips = (w + 15) / 16
        par(strips) { sidx ->
            val x0 = sidx * 16; val x1 = min(w, x0 + 16)
            val acc = FloatArray(x1 - x0)
            for (k in -r..r) { val yy = k.coerceIn(0, h - 1) * w; for (x in x0 until x1) acc[x - x0] += t[yy + x] }
            for (y in 0 until h) {
                val ya = (y + r + 1).coerceAtMost(h - 1) * w; val yb = (y - r).coerceAtLeast(0) * w
                for (x in x0 until x1) { o[y * w + x] = acc[x - x0] / n; acc[x - x0] += t[ya + x] - t[yb + x] }
            }
        }
        return o
    }

    /** Gaussian approximation: three box blurs. */
    fun gauss(a: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        if (sigma < 0.4f) return a.copyOf()
        val wIdeal = sqrt(12.0 * sigma * sigma / 3 + 1)
        var wl = wIdeal.toInt(); if (wl % 2 == 0) wl--
        val wu = wl + 2
        val m = ((12.0 * sigma * sigma - 3.0 * wl * wl - 12.0 * wl - 9) / (-4.0 * wl - 4)).roundToInt()
        var cur = a
        for (i in 0 until 3) cur = boxBlur(cur, w, h, ((if (i < m) wl else wu) - 1) / 2)
        return cur
    }

    fun down(a: FloatArray, w: Int, h: Int): Triple<FloatArray, Int, Int> {
        val b = gauss(a, w, h, 1.0f)
        val w2 = (w + 1) / 2; val h2 = (h + 1) / 2
        val o = FloatArray(w2 * h2)
        for (y in 0 until h2) for (x in 0 until w2) o[y * w2 + x] = b[min(y * 2, h - 1) * w + min(x * 2, w - 1)]
        return Triple(o, w2, h2)
    }

    fun up(a: FloatArray, w: Int, h: Int, tw: Int, th: Int): FloatArray {
        val o = FloatArray(tw * th)
        par(th) { y ->
            val fy = (y + 0.5f) * h / th - 0.5f
            val y0 = fy.toInt().coerceIn(0, h - 1); val y1 = (y0 + 1).coerceAtMost(h - 1)
            val wy = (fy - y0).coerceIn(0f, 1f)
            for (x in 0 until tw) {
                val fx = (x + 0.5f) * w / tw - 0.5f
                val x0 = fx.toInt().coerceIn(0, w - 1); val x1 = (x0 + 1).coerceAtMost(w - 1)
                val wx = (fx - x0).coerceIn(0f, 1f)
                val top = a[y0 * w + x0] * (1 - wx) + a[y0 * w + x1] * wx
                val bot = a[y1 * w + x0] * (1 - wx) + a[y1 * w + x1] * wx
                o[y * tw + x] = top * (1 - wy) + bot * wy
            }
        }
        return o
    }

    fun s2l(x: Float): Float = if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
    fun l2s(x0: Float): Float {
        val x = x0.coerceIn(0f, 1f)
        return if (x <= 0.0031308f) x * 12.92f else 1.055f * x.pow(1 / 2.4f) - 0.055f
    }

    fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3 - 2 * t) }
    fun percentile(a: FloatArray, p: Float): Float {
        val step = max(1, a.size / 60000)
        val s = FloatArray((a.size + step - 1) / step)
        var j = 0; var i = 0
        while (i < a.size) { s[j++] = a[i]; i += step }
        s.sort()
        return s[((s.size - 1) * p).toInt().coerceIn(0, s.size - 1)]
    }
}

/** Multi-frame work: alignment and exposure fusion (Mertens, with ghost suppression). */
object Merge {
    var MAX_LEVELS = 4
    private fun lumaPyr(im: Img, minSide: Int): List<Triple<FloatArray, Int, Int>> {
        val out = ArrayList<Triple<FloatArray, Int, Int>>()
        var cur = Triple(im.luma(), im.w, im.h)
        out.add(cur)
        while (min(cur.second, cur.third) > minSide) { cur = Ops.down(cur.first, cur.second, cur.third); out.add(cur) }
        return out
    }

    private fun norm(a: FloatArray): FloatArray {
        var m = 0.0; for (v in a) m += v; m /= a.size
        var s = 0.0; for (v in a) s += (v - m) * (v - m)
        val sd = sqrt(s / a.size).coerceAtLeast(1e-4)
        return FloatArray(a.size) { ((a[it] - m) / sd).toFloat() }
    }

    /** Integer translation (dx,dy) such that img shifted by (dx,dy) matches ref. Coarse-to-fine. */
    fun estimateShift(ref: Img, img: Img): Pair<Int, Int> {
        val pr = lumaPyr(ref, 48); val pi = lumaPyr(img, 48)
        val n = min(pr.size, pi.size)
        var dx = 0; var dy = 0
        for (lvl in n - 1 downTo 0) {
            val (ra, w, h) = pr[lvl]; val (ia, _, _) = pi[lvl]
            val rn = norm(ra); val inn = norm(ia)
            val range = if (lvl == n - 1) 6 else 1
            dx *= 2; dy *= 2
            if (lvl == n - 1) { dx = 0; dy = 0 }
            var best = Float.MAX_VALUE; var bx = dx; var by = dy
            for (sy in dy - range..dy + range) for (sx in dx - range..dx + range) {
                var e = 0f; var cnt = 0
                val m = 4
                var y = m
                while (y < h - m) {
                    var x = m
                    while (x < w - m) {
                        val yy = y - sy; val xx = x - sx
                        if (yy in 0 until h && xx in 0 until w) {
                            val d = rn[y * w + x] - inn[yy * w + xx]; e += d * d; cnt++
                        }
                        x++
                    }
                    y++
                }
                if (cnt > 0) { e /= cnt; if (e < best) { best = e; bx = sx; by = sy } }
            }
            dx = bx; dy = by
        }
        return Pair(dx, dy)
    }

    fun shifted(im: Img, dx: Int, dy: Int): Img {
        if (dx == 0 && dy == 0) return im
        val o = Img(im.w, im.h)
        for (ch in 0 until 3) for (y in 0 until im.h) {
            val sy = (y - dy).coerceIn(0, im.h - 1)
            for (x in 0 until im.w) o.c[ch][y * im.w + x] = im.c[ch][sy * im.w + (x - dx).coerceIn(0, im.w - 1)]
        }
        return o
    }

    /** Frames are in sRGB; frames[refIndex] is the normal exposure. Returns the fused image. */
    fun fuse(frames: List<Img>, refIndex: Int): Img {
        require(frames.isNotEmpty())
        if (frames.size == 1) return frames[0]
        val ref = frames[refIndex]
        val w = ref.w; val h = ref.h
        val aligned = frames.mapIndexed { i, f ->
            if (i == refIndex) f else { val (dx, dy) = estimateShift(ref, f); shifted(f, dx, dy) }
        }
        val refL = ref.luma()
        // exposure matching: bring every frame to the reference brightness (linear light) before blending,
        // so blended frames agree in low frequencies and no glow appears across edges. Headroom above 1 is kept.
        val matched = aligned.mapIndexed { i, f ->
            if (i == refIndex) f else {
                val l = f.luma(); var sum = 0.0; var n = 0; var k = 0
                while (k < l.size) {
                    if (l[k] in 0.15f..0.85f && refL[k] in 0.15f..0.85f) { sum += Math.log((Ops.s2l(refL[k]) + 1e-4) / (Ops.s2l(l[k]) + 1e-4)); n++ }
                    k += 5
                }
                val gain = if (n > 100) Math.exp(sum / n).toFloat().coerceIn(0.2f, 5f) else 1f
                val o = Img(w, h)
                for (ch in 0 until 3) { val src = f.c[ch]; val dst = o.c[ch]
                    for (q in dst.indices) { val x = Ops.s2l(src[q]) * gain; dst[q] = if (x <= 1f) Ops.l2s(x) else 1f + (x - 1f) * 0.3f } }
                o
            }
        }
        val brighter = BooleanArray(aligned.size) { j -> aligned[j].luma().average() > refL.average() }
        // weights
        val weights = ArrayList<FloatArray>()
        for ((i, f) in aligned.withIndex()) {
            val l = f.luma()
            val wt = FloatArray(w * h)
            val lap = FloatArray(w * h)
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val k = y * w + x
                lap[k] = abs(4 * l[k] - l[k - 1] - l[k + 1] - l[k - w] - l[k + w])
            }
            // ghost mask: compare to ref after matching mean/std over well exposed overlap
            var ghost: FloatArray? = null
            if (i != refIndex) {
                var sx = 0.0; var sy2 = 0.0; var sxx = 0.0; var sxy = 0.0; var n = 0
                var k = 0
                while (k < l.size) {
                    if (l[k] in 0.12f..0.88f && refL[k] in 0.12f..0.88f) {
                        sx += l[k]; sy2 += refL[k]; sxx += l[k] * l[k]; sxy += l[k] * refL[k]; n++
                    }
                    k += 7
                }
                var a = 1.0; var b = 0.0
                if (n > 50) {
                    val vx = sxx / n - (sx / n) * (sx / n)
                    if (vx > 1e-6) { a = (sxy / n - sx / n * sy2 / n) / vx; b = sy2 / n - a * sx / n }
                }
                a = a.coerceIn(0.3, 3.0)
                val g = FloatArray(w * h)
                for (q in g.indices) {
                    val ok = l[q] in 0.1f..0.9f && refL[q] in 0.1f..0.9f
                    g[q] = if (ok) abs((a * l[q] + b - refL[q]).toFloat()) else 0f
                }
                ghost = Ops.gauss(g, w, h, 3f)
            }
            for (k in wt.indices) {
                val r = f.c[0][k]; val g = f.c[1][k]; val bl = f.c[2][k]
                val mean = (r + g + bl) / 3f
                val sat = sqrt(((r - mean) * (r - mean) + (g - mean) * (g - mean) + (bl - mean) * (bl - mean)) / 3f)
                val e = exp(-(l[k] - 0.5f) * (l[k] - 0.5f) / (2 * 0.2f * 0.2f)) *
                    exp(-(0.5f - 0.5f) * 0f)
                var v = (lap[k] + 0.02f) * (sat + 0.02f) * (e + 0.001f)
                if (ghost != null) v *= exp(-(ghost[k] * ghost[k]) / (2 * 0.06f * 0.06f)).coerceAtLeast(0.02f)
                if (i == refIndex) v *= 1.15f
                else {
                    val rl = refL[k]
                    val gate = if (brighter[i]) 1f - Ops.smooth(0.15f, 0.38f, rl) else Ops.smooth(0.80f, 0.93f, rl)
                    v *= gate.coerceAtLeast(0.002f)
                }
                wt[k] = v
            }
            weights.add(wt)
        }
        val sum = FloatArray(w * h)
        for (wt in weights) for (k in sum.indices) sum[k] += wt[k]
        for (wt in weights) for (k in sum.indices) wt[k] /= sum[k].coerceAtLeast(1e-9f)
        // edge-aware weight refinement (guided filter, guide = reference luma): weights follow real edges, so no glow across them
        val gr = max(4, max(w, h) / 90)
        for (i in weights.indices) weights[i] = Fast.guided(refL, weights[i], w, h, gr, 0.0025f)
        for (k in sum.indices) { var t = 0f; for (i in weights.indices) { weights[i][k] = weights[i][k].coerceIn(0f, 1f); t += weights[i][k] }; sum[k] = t }
        for (wt in weights) for (k in sum.indices) wt[k] /= sum[k].coerceAtLeast(1e-6f)

        val levels = min(MAX_LEVELS, max(2, (Math.log(min(w, h) / 16.0) / Math.log(2.0)).toInt()))
        val result = Array(3) { arrayOfNulls<FloatArray>(levels) }
        val dims = IntArray(levels * 2)
        for ((i, f) in matched.withIndex()) {
            // Gaussian pyramid of weights
            val wp = ArrayList<FloatArray>(); val wd = ArrayList<Pair<Int, Int>>()
            var cw = weights[i]; var cwW = w; var cwH = h
            wp.add(cw); wd.add(Pair(cwW, cwH))
            for (l in 1 until levels) { val (a, nw, nh) = Ops.down(cw, cwW, cwH); cw = a; cwW = nw; cwH = nh; wp.add(a); wd.add(Pair(nw, nh)) }
            for (ch in 0 until 3) {
                var g = f.c[ch]; var gw = w; var gh = h
                for (l in 0 until levels) {
                    val last = l == levels - 1
                    val lapl: FloatArray
                    var ng: FloatArray? = null; var nw = 0; var nh = 0
                    if (!last) {
                        val t = Ops.down(g, gw, gh); ng = t.first; nw = t.second; nh = t.third
                        val u = Ops.up(ng, nw, nh, gw, gh)
                        lapl = FloatArray(g.size) { g[it] - u[it] }
                    } else lapl = g
                    if (result[ch][l] == null) { result[ch][l] = FloatArray(lapl.size); dims[l * 2] = gw; dims[l * 2 + 1] = gh }
                    val acc = result[ch][l]!!; val ww = wp[l]
                    for (k in acc.indices) acc[k] += ww[k] * lapl[k]
                    if (!last) { g = ng!!; gw = nw; gh = nh }
                }
            }
        }
        val out = Img(w, h)
        for (ch in 0 until 3) {
            var cur = result[ch][levels - 1]!!
            for (l in levels - 2 downTo 0) {
                val u = Ops.up(cur, dims[(l + 1) * 2], dims[(l + 1) * 2 + 1], dims[l * 2], dims[l * 2 + 1])
                val lp = result[ch][l]!!
                cur = FloatArray(lp.size) { lp[it] + u[it] }
            }
            for (k in cur.indices) { val v = cur[k]; out.c[ch][k] = (if (v > 0.85f) 0.85f + 0.15f * Math.tanh(((v - 0.85f) / 0.15f).toDouble()).toFloat() else v).coerceIn(0f, 1f) }
        }
        return out
    }
}

/** Tone mapping, skin-safe colour and edge-only sharpening. Same maths as the Python reference look2.py. */
object Look {
    /** Strength after multi-frame fusion: fusion already lifts shadows and holds highlights. */
    const val AFTER_FUSION = 0.55f
    const val SINGLE_FRAME = 1.0f
    private val ln2 = Math.log(2.0).toFloat()
    private fun log2(x: Float) = (Math.log(x.toDouble()) / Math.log(2.0)).toFloat()

    fun apply(src: Img, k: Float = 1f): Img = finishFull(tone(src, k), k)

    /** Global+local tone, contrast, colour. Cheap enough to run on a small proxy. */
    fun tone(src: Img, k: Float, bpRef: Float? = null): Img {
        val w = src.w; val h = src.h; val n = w * h
        val lin = Array(3) { ch -> FloatArray(n) { Ops.s2l(src.c[ch][it]) } }
        var L = FloatArray(n) { 0.2126f * lin[0][it] + 0.7152f * lin[1][it] + 0.0722f * lin[2][it] }
        // auto exposure toward median 0.40 (sRGB), capped
        val med = Ops.percentile(FloatArray(n) { Ops.l2s(L[it]) }, 0.5f).coerceAtLeast(0.02f)
        val ev = (log2(Ops.s2l(0.40f) / Ops.s2l(med))).coerceIn(0f, 0.25f) * 0.45f * k
        val g0 = 2f.pow(ev)
        for (ch in 0 until 3) for (i in 0 until n) lin[ch][i] *= g0
        L = FloatArray(n) { 0.2126f * lin[0][it] + 0.7152f * lin[1][it] + 0.0722f * lin[2][it] }
        // local tone: lift shadows, hold highlights, keep detail
        val logL = FloatArray(n) { log2(L[it] + 1e-4f) }
        // edge-preserving base layer (guided filter with itself as guide): bright/dark borders keep their own base, so no halos
        val base = Fast.guided(logL, logL, w, h, max(6, max(w, h) / 28), 0.30f)
        val lo = Ops.percentile(base, 0.05f); val hi = Ops.percentile(base, 0.95f); val mid = (lo + hi) / 2
        for (i in 0 until n) {
            val sh = ((mid - base[i]) / (mid - lo + 1e-4f)).coerceIn(0f, 1f)
            val hl = ((base[i] - mid) / (hi - mid + 1e-4f)).coerceIn(0f, 1f)
            val nb = base[i] + 0.26f * k * sh.pow(1.8f) - 0.05f * k * hl
            val detail = logL[i] - base[i]
            val nL = 2f.pow(nb + detail * (1f + 0.10f * k))
            val gain = (nL / (L[i] + 1e-4f)).coerceIn(0.6f, 3.5f)
            lin[0][i] *= gain; lin[1][i] *= gain; lin[2][i] *= gain
        }
        // highlight shoulder in linear light: smooth roll-off instead of hard clipping
        for (ch in 0 until 3) for (i in 0 until n) {
            val x = lin[ch][i]
            if (x > 0.7f) lin[ch][i] = 0.7f + 0.3f * Math.tanh(((x - 0.7f) / 0.3f).toDouble()).toFloat()
        }
        val s = Array(3) { ch -> FloatArray(n) { Ops.l2s(lin[ch][it]) } }
        // mild contrast, shadow safe
        for (ch in 0 until 3) for (i in 0 until n) {
            var t = s[ch][i].coerceIn(0f, 1f).pow(1f - 0.02f * k)
            t += 0.30f * k * (t - 0.5f) * (1 - t) * t * 2
            s[ch][i] = t.coerceIn(0f, 1f)
        }
        // faint warmth
        for (i in 0 until n) { s[0][i] = min(1f, s[0][i] * (1 + 0.012f * k)); s[2][i] = s[2][i] * (1 - 0.015f * k) }
        // vibrance with skin protection
        val skin = FloatArray(n)
        for (i in 0 until n) {
            val r = s[0][i]; val g = s[1][i]; val b = s[2][i]
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val sat = (mx - mn) / (mx + 1e-4f)
            skin[i] = if (r > g && g > b && r - b > 0.04f && sat > 0.12f && sat < 0.65f) 1f else 0f
        }
        val skinS = Ops.gauss(skin, w, h, 3f)
        for (i in 0 until n) {
            val r = s[0][i]; val g = s[1][i]; val b = s[2][i]
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val sat = (mx - mn) / (mx + 1e-4f)
            val amt = 0.30f * k * (1 - sat) * (1 - 0.8f * skinS[i])
            val gr = 0.299f * r + 0.587f * g + 0.114f * b
            s[0][i] = (gr + (r - gr) * (1 + amt)).coerceIn(0f, 1f)
            s[1][i] = (gr + (g - gr) * (1 + amt)).coerceIn(0f, 1f)
            s[2][i] = (gr + (b - gr) * (1 + amt)).coerceIn(0f, 1f)
        }
        // keep true blacks: do not let the shadow work raise the darkest 1% above the source
        run {
            val inY = FloatArray(n) { 0.299f * src.c[0][it] + 0.587f * src.c[1][it] + 0.114f * src.c[2][it] }
            val outY = FloatArray(n) { 0.299f * s[0][it] + 0.587f * s[1][it] + 0.114f * s[2][it] }
            val target = bpRef ?: Ops.percentile(inY, 0.01f)
            val bp = (Ops.percentile(outY, 0.01f) - target).coerceIn(0f, 0.10f)
            if (bp > 0.002f) for (ch in 0 until 3) for (i in 0 until n) s[ch][i] = ((s[ch][i] - bp) / (1f - bp)).coerceIn(0f, 1f)
        }
        return Img(w, h, s)
    }

    /** Dark-area denoise, clarity, edge-only sharpening, shoulder. Full quality (extra clarity + chroma smoothing). */
    fun finishFull(s: Img, k: Float): Img {
        val w = s.w; val h = s.h; val n = w * h
        val out = Img(w, h)
        val Y = FloatArray(n) { 255f * (0.299f * s.c[0][it] + 0.587f * s.c[1][it] + 0.114f * s.c[2][it]) }
        val dn = Ops.gauss(Y, w, h, 0.9f)
        for (i in 0 until n) { val d = (1 - Y[i] / 70f).coerceIn(0f, 1f) * 0.5f; Y[i] = Y[i] * (1 - d) + dn[i] * d }
        val wide = Ops.gauss(Y, w, h, 20f)
        for (i in 0 until n) Y[i] += 0.28f * k * (Y[i] - wide[i])
        val fine = Ops.gauss(Y, w, h, 1.4f)
        val cs = Array(3) { ch -> Ops.gauss(FloatArray(n) { s.c[ch][it] * 255f - 255f * (0.299f * s.c[0][it] + 0.587f * s.c[1][it] + 0.114f * s.c[2][it]) }, w, h, 1.0f) }
        for (i in 0 until n) {
            val m = (abs(Y[i] - fine[i]) / 6f).coerceIn(0f, 1f)
            var v = Y[i] + 0.62f * (Y[i] - fine[i]) * m
            if (v > 225f) v = 225f + 28f * Math.tanh(((v - 225f) / 28f).toDouble()).toFloat()
            for (ch in 0 until 3) out.c[ch][i] = ((v + cs[ch][i]) / 255f).coerceIn(0f, 1f)
        }
        return out
    }

    /** Fast finish for full-resolution frames: one blur, in place, no extra clarity or chroma pass. */
    fun finishFast(s: Img, boost: FloatArray? = null): Img {
        val w = s.w; val h = s.h; val n = w * h
        val Y = FloatArray(n) { 255f * (0.299f * s.c[0][it] + 0.587f * s.c[1][it] + 0.114f * s.c[2][it]) }
        val fine = Ops.gauss(Y, w, h, 1.3f)
        Ops.par(h) { y ->
            for (i in y * w until (y + 1) * w) {
                val d = Y[i] - fine[i]
                val dark = ((1 - Y[i] / 70f).coerceIn(0f, 1f) * (0.5f + 0.4f * (boost?.get(i) ?: 0f))).coerceAtMost(0.75f)
                val m = (abs(d) / (6f + 10f * dark)).coerceIn(0f, 1f)   // noisy dark areas: sharpen less
                var v = fine[i] * dark + Y[i] * (1 - dark) + 0.62f * d * m * (1 - dark)      // denoise dark areas, sharpen edges
                if (v > 225f) v = 225f + 28f * Math.tanh(((v - 225f) / 28f).toDouble()).toFloat()
                val dv = (v - Y[i]) / 255f
                for (ch in 0 until 3) s.c[ch][i] = (s.c[ch][i] + dv).coerceIn(0f, 1f)
            }
        }
        return s
    }
}

/** Fast path: fuse and tone-map on a small proxy, then apply the result to the full-resolution reference frame.
 *  The luminance gain is edge-snapped to the full-res image with a guided filter (no halos at strong edges),
 *  and noise that the shadow lift would amplify is smoothed in proportion to the gain. */
object Fast {
    fun boxDown(im: Img, f: Int): Img {
        if (f <= 1) return im
        val w2 = im.w / f; val h2 = im.h / f
        val o = Img(w2, h2); val inv = 1f / (f * f)
        for (ch in 0 until 3) for (y in 0 until h2) for (x in 0 until w2) {
            var s = 0f
            for (dy in 0 until f) { val row = (y * f + dy) * im.w + x * f; for (dx in 0 until f) s += im.c[ch][row + dx] }
            o.c[ch][y * w2 + x] = s * inv
        }
        return o
    }

    private fun lumaAt(im: Img, j: Int): Float { val k = j.coerceAtMost(im.w * im.h - 1); return 0.299f * im.c[0][k] + 0.587f * im.c[1][k] + 0.114f * im.c[2][k] }

    /** He et al. guided filter: smooth p following the edges of guide I. */
    fun guided(I: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val mI = Ops.boxBlur(I, w, h, r); val mp = Ops.boxBlur(p, w, h, r)
        val Ip = FloatArray(I.size) { I[it] * p[it] }; val II = FloatArray(I.size) { I[it] * I[it] }
        val mIp = Ops.boxBlur(Ip, w, h, r); val mII = Ops.boxBlur(II, w, h, r)
        val a = FloatArray(I.size); val b = FloatArray(I.size)
        for (i in a.indices) {
            val v = mII[i] - mI[i] * mI[i]; val cv = mIp[i] - mI[i] * mp[i]
            a[i] = cv / (v + eps); b[i] = mp[i] - a[i] * mI[i]
        }
        val ma = Ops.boxBlur(a, w, h, r); val mb = Ops.boxBlur(b, w, h, r)
        return FloatArray(I.size) { ma[it] * I[it] + mb[it] }
    }

    fun process(full: Img, lowFrames: List<Img>, lowRef: Int, fuse: Boolean): Img {
        val ref = lowFrames[lowRef]
        val fused = if (fuse && lowFrames.size > 1) Merge.fuse(lowFrames, lowRef) else ref
        val k = if (fuse && lowFrames.size > 1) Look.AFTER_FUSION else Look.SINGLE_FRAME
        val refY = FloatArray(ref.w * ref.h) { 0.299f * ref.c[0][it] + 0.587f * ref.c[1][it] + 0.114f * ref.c[2][it] }
        val toned = Look.tone(fused, k, Ops.percentile(refY, 0.01f) + (if (k < 0.99f) 0.012f else 0f))
        val lw = ref.w; val lh = ref.h; val w = full.w; val h = full.h; val n = w * h
        // per-channel ratios on the proxy
        val ratio = Array(3) { ch -> Ops.gauss(FloatArray(lw * lh) { ((toned.c[ch][it] + 0.02f) / (ref.c[ch][it] + 0.02f)).coerceIn(0.25f, 6f) }, lw, lh, 1.5f) }
        val rl = FloatArray(lw * lh) { (ratio[0][it] * 0.299f + ratio[1][it] * 0.587f + ratio[2][it] * 0.114f) }
        // edge-snap the luminance gain with a guided filter at half resolution (keeps memory and time down)
        val mw = w / 2; val mh = h / 2
        val rlG: FloatArray
        run {
            val lumaMid = FloatArray(mw * mh) { i ->
                val x = (i % mw) * 2; val y = (i / mw) * 2; val j = y * w + x
                0.25f * (lumaAt(full, j) + lumaAt(full, j + 1) + lumaAt(full, j + w) + lumaAt(full, j + w + 1))
            }
            val rlMid = Ops.up(rl, lw, lh, mw, mh)
            val g = guided(lumaMid, rlMid, mw, mh, max(6, max(mw, mh) / 120), 0.0008f)
            for (i in g.indices) g[i] = g[i].coerceIn(0.25f, 6f)
            rlG = Ops.up(g, mw, mh, w, h)
        }
        for (ch in 0 until 3) {
            // clamp the per-channel colour shift so ratio noise cannot paint a colour veil (the cyan-tint source) over the full-res frame
            val chromaRatio = FloatArray(lw * lh) { (ratio[ch][it] / rl[it].coerceAtLeast(1e-3f)).coerceIn(0.94f, 1.06f) }
            val cu = Ops.up(chromaRatio, lw, lh, w, h)
            val dst = full.c[ch]
            Ops.par(h) { y -> for (i in y * w until (y + 1) * w) dst[i] = ((dst[i] + 0.02f) * rlG[i] * cu[i] - 0.02f).coerceIn(0f, 1f) }
        }
        // shadow-lift noise control: smooth chroma (quarter res) and luma where the gain was > 1 and the pixel is dark
        val f4 = 4
        val small = boxDown(full, f4)
        val sl = Img(small.w, small.h)
        val sY = small.luma()
        val cs = Array(3) { ch -> Ops.gauss(FloatArray(small.w * small.h) { small.c[ch][it] - sY[it] }, small.w, small.h, 2.0f) }
        val csUp = Array(3) { ch -> Ops.up(cs[ch], small.w, small.h, w, h) }
        val boost = FloatArray(n) { ((rlG[it] - 1f) / 1.5f).coerceIn(0f, 1f) }
        Ops.par(h) { y ->
            for (i in y * w until (y + 1) * w) {
                val Yn = 0.299f * full.c[0][i] + 0.587f * full.c[1][i] + 0.114f * full.c[2][i]
                val wgt = ((1 - Yn / 0.55f).coerceIn(0f, 1f) * (0.35f + 0.65f * boost[i])).coerceIn(0f, 0.7f)
                for (ch in 0 until 3) {
                    val cNow = full.c[ch][i] - Yn
                    full.c[ch][i] = (Yn + cNow * (1 - wgt) + csUp[ch][i] * wgt).coerceIn(0f, 1f)
                }
            }
        }
        return Look.finishFast(full, boost)
    }
}


/** Portrait: soft background blur using a person mask (any resolution), edges snapped to the photo with a guided filter.
 *  Memory-light: only small arrays are allocated; the full-size image is composited in place, row by row. */
object Portrait {
    /** Mean of a mask (0..1), used to decide whether a person was found at all. */
    fun coverage(mask: FloatArray): Float { var s = 0.0; for (v in mask) s += v; return (s / mask.size).toFloat() }

    private fun samp(a: FloatArray, aw: Int, ah: Int, x: Int, y: Int, w: Int, h: Int): Float {
        val fx = ((x + 0.5f) * aw / w - 0.5f).coerceIn(0f, aw - 1f); val fy = ((y + 0.5f) * ah / h - 0.5f).coerceIn(0f, ah - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(x0 + 1, aw - 1); val y1 = min(y0 + 1, ah - 1)
        val tx = fx - x0; val ty = fy - y0
        return (a[y0 * aw + x0] * (1 - tx) + a[y0 * aw + x1] * tx) * (1 - ty) + (a[y1 * aw + x0] * (1 - tx) + a[y1 * aw + x1] * tx) * ty
    }

    /** mask: 1 = person, size mw x mh, same framing as img. img is changed in place. */
    fun apply(img: Img, mask: FloatArray, mw: Int, mh: Int) {
        val w = img.w; val h = img.h
        val hw = w / 2; val hh = h / 2
        val m0 = Ops.up(mask, mw, mh, hw, hh)
        for (i in m0.indices) { val t = ((m0[i] - 0.25f) / 0.5f).coerceIn(0f, 1f); m0[i] = t * t * (3 - 2 * t) }
        val guide = FloatArray(hw * hh) { i ->
            val x = (i % hw) * 2; val y = (i / hw) * 2; val j = y * w + x
            0.25f * (lum(img, j) + lum(img, j + 1) + lum(img, j + w) + lum(img, j + w + 1))
        }
        val mr = Fast.guided(guide, m0, hw, hh, max(4, max(hw, hh) / 220), 0.0006f)
        for (i in mr.indices) mr[i] = mr[i].coerceIn(0f, 1f)
        val qw = w / 4; val qh = h / 4
        val sigma = max(w, h) / 90f / 4f
        val mq = Ops.up(mr, hw, hh, qw, qh)
        val wq = FloatArray(qw * qh) { 1f - mq[it] }
        val den = Ops.gauss(wq, qw, qh, sigma)
        val blurred = Array(3) { ch ->
            val src = img.c[ch]
            val q = FloatArray(qw * qh) { i -> val x = (i % qw) * 4; val y = (i / qw) * 4; val j = (y + 2).coerceAtMost(h - 1) * w + (x + 2).coerceAtMost(w - 1); src[j] * wq[i] }
            val num = Ops.gauss(q, qw, qh, sigma)
            FloatArray(qw * qh) { num[it] / den[it].coerceAtLeast(1e-3f) }
        }
        Ops.par(h) { y ->
            for (x in 0 until w) {
                val a = samp(mr, hw, hh, x, y, w, h).coerceIn(0f, 1f)
                if (a < 0.999f) {
                    val i = y * w + x
                    for (ch in 0 until 3) img.c[ch][i] = (img.c[ch][i] * a + samp(blurred[ch], qw, qh, x, y, w, h) * (1 - a)).coerceIn(0f, 1f)
                }
            }
        }
    }
    private fun lum(im: Img, j: Int): Float { val k = j.coerceAtMost(im.w * im.h - 1); return 0.299f * im.c[0][k] + 0.587f * im.c[1][k] + 0.114f * im.c[2][k] }
}
