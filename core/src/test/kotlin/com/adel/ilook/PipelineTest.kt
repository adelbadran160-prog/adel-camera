package com.adel.ilook

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class PipelineTest {
    private val dir = File("../testdata")
    private val outDir = File("build/test-out").also { it.mkdirs() }

    private fun load(name: String, longSide: Int): Img {
        val bi = ImageIO.read(File(dir, "$name.jpg"))
        val sc = longSide.toDouble() / maxOf(bi.width, bi.height)
        val w = (bi.width * sc).toInt(); val h = (bi.height * sc).toInt()
        val s = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = s.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(bi, 0, 0, w, h, null); g.dispose()
        val px = IntArray(w * h); s.getRGB(0, 0, w, h, px, 0, w)
        return Img.fromArgb(px, w, h)
    }
    private fun save(im: Img, name: String) {
        val bi = BufferedImage(im.w, im.h, BufferedImage.TYPE_INT_RGB)
        bi.setRGB(0, 0, im.w, im.h, im.toArgb(), 0, im.w)
        ImageIO.write(bi, "jpg", File(outDir, "$name.jpg"))
    }
    private fun expo(im: Img, ev: Float): Img {
        val o = Img(im.w, im.h); val g = 2f.pow(ev)
        for (ch in 0..2) for (i in 0 until im.w * im.h) o.c[ch][i] = Ops.l2s(Ops.s2l(im.c[ch][i]) * g)
        return o
    }
    private fun stats(im: Img): Triple<Float, Float, Float> {
        val l = im.luma(); var m = 0f; var d = 0; var c = 0
        for (v in l) { m += v; if (v < 0.1f) d++; if (v > 0.98f) c++ }
        return Triple(m / l.size, 100f * d / l.size, 100f * c / l.size)
    }
    private fun noise(im: Img): Float { val l = im.luma(); val g = Ops.gauss(l, im.w, im.h, 1.5f); var s = 0.0; var c = 0; for (i in l.indices) if (g[i] < 0.22f) { val d = l[i] - g[i]; s += d * d; c++ }; return if (c == 0) 0f else Math.sqrt(s / c).toFloat() }
    private fun noNan(im: Img) { for (ch in 0..2) for (v in im.c[ch]) assertTrue(!v.isNaN() && v in 0f..1f) }

    @Test fun alignmentFindsKnownShift() {
        val ref = load("face", 640)
        for ((dx, dy) in listOf(Pair(7, -5), Pair(-12, 9), Pair(0, 0), Pair(20, 14))) {
            val moved = Merge.shifted(expo(ref, 1f), dx, dy)
            val (ex, ey) = Merge.estimateShift(ref, moved)
            println("shift true=($dx,$dy) est=($ex,$ey)")
            assertTrue(abs(ex + dx) <= 1 && abs(ey + dy) <= 1)
        }
    }

    @Test fun fusionRecoversShadowsAndHighlights() {
        val report = StringBuilder()
        for (name in listOf("face", "balcony", "hill", "night", "indoor", "sanlite")) {
            val base = load(name, 1024)
            val under = Merge.shifted(expo(base, -2f), 3, -2)
            val over = Merge.shifted(expo(base, 2f), -2, 3)
            val t0 = System.currentTimeMillis()
            val fused = Merge.fuse(listOf(base, under, over), 0)
            val t1 = System.currentTimeMillis()
            val fin = Look.apply(fused, Look.AFTER_FUSION)
            val t2 = System.currentTimeMillis()
            noNan(fused); noNan(fin)
            val a = stats(base); val b = stats(fused); val c = stats(fin)
            val row = "$name | single dark%%=%.1f clip%%=%.1f | fused dark%%=%.1f clip%%=%.1f | final mean=%.2f dark%%=%.1f clip%%=%.1f | fuse %dms look %dms (1024px)".format(
                a.second, a.third, b.second, b.third, c.first, c.second, c.third, t1 - t0, t2 - t1)
            println(row); report.appendLine(row)
            save(base, "${name}_1_single"); save(fused, "${name}_2_fused"); save(fin, "${name}_3_final")
            // fusion must not make shadows or highlights worse than the single normal frame
            assertTrue(row, b.second <= a.second + 1.0f)
            assertTrue(row, b.third <= a.third + 0.5f)
            assertTrue(row, c.third <= a.third + 1.0f)
        }
        File(outDir, "report.txt").writeText(report.toString())
    }

    @Test fun lookOnlySinglePhotos() {
        for (name in listOf("face", "balcony", "hill", "night", "indoor", "sanlite", "a96")) {
            val im = load(name, 1024); val out = Look.apply(im, 1f)
            noNan(out); save(out, "${name}_look_only")
            val a = stats(im); val b = stats(out)
            println("$name look-only mean %.2f->%.2f dark%% %.1f->%.1f clip%% %.1f->%.1f".format(a.first, b.first, a.second, b.second, a.third, b.third))
            assertTrue(b.first > a.first - 0.06f)
            assertTrue("clip "+name, b.third <= a.third + 1.5f)
        }
    }

    @Test fun fullSizeSpeedAndMemory() {
        val base = load("balcony", 2560)
        val t0 = System.currentTimeMillis()
        val f = Merge.fuse(listOf(base, expo(base, -2f), expo(base, 2f)), 0)
        val r = Look.apply(f, 1f)
        println("2560px 3-frame fuse+look on this server: ${System.currentTimeMillis() - t0} ms, ${r.w}x${r.h}")
        noNan(r)
    }

    private fun upscale(im: Img, tw: Int, th: Int): Img { val o = Img(tw, th); for (c in 0..2) o.c[c] = Ops.up(im.c[c], im.w, im.h, tw, th); return o }
    private fun lowOf(im: Img, f: Int) = Fast.boxDown(im, f)

    @Test fun fastPathMatchesSlowPathAndIsFast() {
        for (name in listOf("balcony", "face", "hill", "indoor")) {
            val base = load(name, 1536)
            val frames = listOf(base, expo(base, -2f), expo(base, 2f))
            val slow = Look.apply(Merge.fuse(frames.map { lowOf(it, 1) }, 0), Look.AFTER_FUSION)
            val low = frames.map { lowOf(it, 3) }
            val fast = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), low, 0, true)
            noNan(fast); save(fast, "${name}_4_fast")
            var d = 0.0; val a = slow.luma(); val b = fast.luma(); for (i in a.indices) d += abs(a[i] - b[i])
            val sa = stats(slow); val sb = stats(fast)
            println("$name fast-vs-slow mean abs luma diff %.3f | slow dark%%=%.1f clip%%=%.1f | fast dark%%=%.1f clip%%=%.1f".format(d / a.size, sa.second, sa.third, sb.second, sb.third))
            assertTrue(d / a.size < 0.08)
            // grain metric: high-frequency energy in dark pixels (lower is cleaner)
            println("$name dark-area noise: single=%.4f fast=%.4f slow=%.4f".format(noise(base), noise(fast), noise(slow)))
        }
    }

    private fun runFast(b: Img, l: Img, lows: List<Img>, fuse: Boolean): Long {
        val full = Img(b.w, b.h, Array(3) { b.c[it].copyOf() })
        val t0 = System.currentTimeMillis()
        val out = Fast.process(full, lows, 0, fuse)
        val dt = System.currentTimeMillis() - t0
        noNan(Img(1, 1, Array(3) { out.c[it].copyOf(1) }))
        return dt
    }
    @Test fun timing12MP() {
        val b = upscale(load("balcony", 1536), 4000, 3000)
        val l = Fast.boxDown(b, 6)
        val lows = listOf(l, expo(l, -2f), expo(l, 2f))
        val cores = Runtime.getRuntime().availableProcessors()
        runFast(b, l, lows, true) // warm-up
        val a = runFast(b, l, lows, true)
        val s = runFast(b, l, listOf(l), false)
        println("12MP FAST path on $cores core(s) (JIT warm): 3-frame ${a} ms, single-frame ${s} ms, proxy ${l.w}x${l.h}")
    }

    @Test fun portraitBlurWithFakeMask() {
        // The real person mask comes from ML Kit on the phone; here a rough low-res ellipse stands in to test the blur, edge snapping and speed.
        val b = load("face", 2000)
        val mw = 256; val mh = 256 * b.h / b.w
        val mask = FloatArray(mw * mh) { i -> val x = (i % mw) / mw.toFloat() - 0.62f; val y = (i / mw) / mh.toFloat() - 0.55f; if ((x * x) / 0.05f + (y * y) / 0.2f < 1f) 1f else 0f }
        val t0 = System.currentTimeMillis()
        val o = Img(b.w, b.h, Array(3) { b.c[it].copyOf() })
        Portrait.apply(o, mask, mw, mh); val cov = Portrait.coverage(mask)
        println("portrait ${b.w}x${b.h} ${System.currentTimeMillis() - t0} ms coverage=$cov")
        noNan(o); save(b, "portrait_0_before"); save(o, "portrait_1_after")
    }

    private fun parity(name: String, im: Img): String {
        val w = im.w; val h = im.h; val l = im.luma()
        val sorted = l.copyOf().also { it.sort() }
        fun pc(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        var sat = 0.0; for (i in l.indices) { val r = im.c[0][i]; val g = im.c[1][i]; val b = im.c[2][i]; val mx = maxOf(r, g, b); val mn = minOf(r, g, b); sat += (mx - mn) / maxOf(mx, 1e-3f) }
        var ss = 0.0; var sn = 0; for (y in 0 until (h * 0.12).toInt()) for (x in (w * 0.1).toInt() until (w * 0.9).toInt()) { val i = y * w + x; val r = im.c[0][i]; val g = im.c[1][i]; val b = im.c[2][i]; ss += (maxOf(r, g, b) - minOf(r, g, b)) / maxOf(maxOf(r, g, b), 1e-3f); sn++ }
        var gs = 0.0; var gm = 0.0; var gn = 0; for (i in (h * 0.7).toInt() * w until w * h) { gm += l[i]; gn++ }; gm /= gn; for (i in (h * 0.7).toInt() * w until w * h) gs += (l[i] - gm) * (l[i] - gm)
        var gr = 0.0; for (y in 0 until h - 1) for (x in 0 until w - 1) { val i = y * w + x; gr += abs(l[i + 1] - l[i]) + abs(l[i + w] - l[i]) }
        return "%s: mean %.3f p1 %.3f p5 %.3f p50 %.3f p95 %.3f | skySat %.2f | sat %.3f | groundStd %.3f | sharp %.4f".format(name, l.average(), pc(0.01), pc(0.05), pc(0.5), pc(0.95), ss / sn, sat / l.size, Math.sqrt(gs / gn), gr / 2 / (w * h))
    }

    @Test fun stockParity() {
        val base = load("stock", 1280)
        val single = Look.apply(base, Look.SINGLE_FRAME)
        val frames = listOf(base, expo(base, -2f), expo(base, 2f))
        val fused = Look.apply(Merge.fuse(frames, 0), Look.AFTER_FUSION)
        val low = frames.map { Fast.boxDown(it, 2) }
        val fast = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), low, 0, true)
        val fastSingle = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), listOf(Fast.boxDown(base, 2)), 0, false)
        val sb = StringBuilder()
        for ((n, im) in listOf("STOCK" to base, "single-look" to single, "fused-slow" to fused, "fast-3frame" to fast, "fast-1frame" to fastSingle)) sb.appendLine(parity(n, im))
        println("PARITY\n$sb")
        save(single, "stock_single"); save(fused, "stock_fused"); save(fast, "stock_fast"); save(fastSingle, "stock_fast1")
    }

    @Test fun movingTreeGhost() {
        val base = load("stock", 1280)
        fun moved(im: Img, dx: Int, dy: Int): Img { // shift only the tree area (wind), like a real bracket
            val o = Img(im.w, im.h, Array(3) { im.c[it].copyOf() })
            for (y in 160 until 560) for (x in 100 until 520) for (c in 0..2) { val sx = (x - dx).coerceIn(0, im.w - 1); val sy = (y - dy).coerceIn(0, im.h - 1); o.c[c][y * im.w + x] = im.c[c][sy * im.w + sx] }
            return o
        }
        val frames = listOf(base, moved(expo(base, -2f), 9, 4), moved(expo(base, 2f), -8, -5))
        val low = frames.map { Fast.boxDown(it, 2) }
        val t0 = System.currentTimeMillis()
        val fast = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), low, 0, true)
        println("ghost test fast ${System.currentTimeMillis() - t0} ms")
        val ref1 = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), listOf(Fast.boxDown(base, 2)), 0, false)
        save(fast, "ghost_fast3"); save(ref1, "ghost_single")
        // smudge metric: mean abs colour+luma difference vs single-frame result in the sky just above the tree
        var d = 0.0; var n = 0
        for (y in 120 until 200) for (x in 120 until 480) for (c in 0..2) { d += abs(fast.c[c][y * base.w + x] - ref1.c[c][y * base.w + x]); n++ }
        println("GHOST sky-above-tree mean abs diff 3-frame vs single: %.4f".format(d / n))
    }

    @Test fun quickKeepsColourAndBlacks() {
        // QUICK path (single frame): the pipeline must not add a colour cast (the cyan-tint complaint)
        // and must not lift the darkest percent (the haze complaint).
        for (name in listOf("stock", "balcony", "hill", "indoor", "night", "a96")) {
            val base = load(name, 1024)
            val out = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), listOf(Fast.boxDown(base, 2)), 0, false)
            noNan(out); save(out, "${name}_quick")
            val gains = DoubleArray(3)
            for (c in 0..2) { var a = 0.0; var b = 0.0; for (i in base.c[c].indices) { a += base.c[c][i]; b += out.c[c][i] }; gains[c] = b / a }
            val spread = gains.max() - gains.min()
            val lin = base.luma().also { it.sort() }; val lout = out.luma().also { it.sort() }
            val p1in = lin[(lin.size * 0.01).toInt()]; val p1out = lout[(lout.size * 0.01).toInt()]
            println("$name QUICK gains R/G/B %.3f/%.3f/%.3f spread %.3f | p1 %.3f->%.3f".format(gains[0], gains[1], gains[2], spread, p1in, p1out))
            assertTrue("tint $name", spread < 0.06)
            assertTrue("blacks $name", p1out <= p1in + 0.03)
        }
    }

    @Test fun quickOnAdelPhonePhotos() {
        // Real captures from the phone's stock app, used as pipeline inputs. Runs only when the files exist locally (never committed).
        val names = listOf("adel_mosque", "adel_bigtree", "adel_closetree").filter { File(dir, "$it.jpg").exists() }
        org.junit.Assume.assumeTrue(names.isNotEmpty())
        for (name in names) {
            val base = load(name, 1024)
            val out = Fast.process(Img(base.w, base.h, Array(3) { base.c[it].copyOf() }), listOf(Fast.boxDown(base, 2)), 0, false)
            noNan(out); save(out, "${name}_quick")
            val gains = DoubleArray(3)
            for (c in 0..2) { var a = 0.0; var b = 0.0; for (i in base.c[c].indices) { a += base.c[c][i]; b += out.c[c][i] }; gains[c] = b / a }
            val lin = base.luma().also { it.sort() }; val lout = out.luma().also { it.sort() }
            val p1in = lin[(lin.size * 0.01).toInt()]; val p1out = lout[(lout.size * 0.01).toInt()]
            println("$name QUICK gains R/G/B %.3f/%.3f/%.3f spread %.3f | p1 %.3f->%.3f".format(gains[0], gains[1], gains[2], gains.max() - gains.min(), p1in, p1out))
        }
    }
}

class RawDumpTest {
    @Test fun rawDumpFormatsSortedAndTruncated() {
        val longVal = "x".repeat(500)
        val out = RawDump.format("title line", listOf(
            "secB" to listOf("k2" to "v2", "k1" to longVal),
            "secEmpty" to emptyList()))
        val lines = out.lines()
        assertEquals("title line", lines[0])
        assertTrue(out.contains("[secB]") && out.contains("[secEmpty]"))
        val i1 = lines.indexOfFirst { it.startsWith("k1 = ") }; val i2 = lines.indexOfFirst { it.startsWith("k2 = ") }
        assertTrue("sorted", i1 in 1 until i2)
        assertTrue("truncated", lines[i1].length < 280 && lines[i1].endsWith("chars)"))
        assertEquals("k2 = v2", lines[i2])
    }
}
