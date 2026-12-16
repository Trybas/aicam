package com.example.aicam

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Downscaled, upright copy of the camera frame used for cheap photo-quality measurements. */
class Frame(val w: Int, val h: Int, val px: IntArray) {
    val gray = IntArray(w * h) { i ->
        val c = px[i]; (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
    }
}

/**
 * The "photographer's eye": decides what is worth shooting.
 * score = what it is (label) + how much it pops + how sharp it is + how well it is composed.
 */
object Brain {
    private val boring = listOf(
        "monitor", "screen", "laptop", "computer", "keyboard", "desk", "table", "furniture", "office", "wall",
        "ceiling", "floor", "door", "shelf", "cable", "text", "font", "paper", "document", "electronic",
        "output device", "display", "television", "peripheral", "mouse", "netbook", "plastic", "room",
        "interior", "tile", "carpet", "curtain", "rectangle", "technology", "gadget", "wood", "box"
    )
    private val great = listOf(
        "sports car", "supercar", "super car", "luxury", "performance car", "automotive design", "motorcycle",
        "sunset", "sunrise", "mountain", "skyline", "landmark", "tower", "bridge", "castle", "temple", "cathedral",
        "waterfall", "beach", "sea", "ocean", "lake", "landscape", "flower", "bird", "dog", "cat", "wildlife",
        "horse", "butterfly", "fireworks", "aurora", "glacier", "forest", "statue", "sculpture", "painting",
        "food", "dish", "cuisine", "dessert", "cake", "coffee", "cocktail", "person", "smile", "fashion",
        "jewellery", "jewelry", "watch", "guitar", "piano", "art", "face", "child", "baby", "candle", "vase", "tea", "croissant", "bread", "pastry", "sunglasses", "perfume", "cosmetics", "sneaker", "ceramic", "bouquet", "houseplant", "succulent", "cactus", "fountain", "arch", "lantern", "bicycle", "architecture", "skyscraper", "cupcake", "ice cream", "fruit"
    )
    private val ok = listOf(
        "car", "vehicle", "building", "architecture", "tree", "plant", "sky", "cloud", "water", "bicycle",
        "boat", "aircraft", "airplane", "train", "street", "city", "road", "bottle", "cup", "bag", "shoe",
        "toy", "book", "chair", "fruit", "vegetable", "drink", "house", "garden", "skyscraper", "facade", "urban", "downtown", "alley", "metropolis", "daytime"
    )

    private fun hit(list: List<String>, label: String): Boolean {
        val words = label.split(' ', '-')
        return list.any { if (it.contains(' ')) label.contains(it) else words.contains(it) }
    }

    /** 0..1: how photo-worthy these labels are. Screens, desks and walls score near zero. */
    fun prior(labels: List<Pair<String, Float>>): Float {
        var best = 0f
        var boringConf = 0f
        for ((t, c) in labels) {
            val l = t.lowercase()
            val p = when {
                hit(boring, l) -> { boringConf = max(boringConf, c); 0.05f }
                hit(great, l) -> 0.95f
                hit(ok, l) -> 0.6f
                else -> 0.45f
            }
            best = max(best, p * c)
        }
        val top = labels.maxByOrNull { it.second }
        val topBoring = top != null && top.second >= 0.5f && hit(boring, top.first.lowercase())
        return if (topBoring && boringConf >= 0.5f) min(best, 0.2f) else best
    }

    private val screens = listOf(
        "monitor", "screen", "screenshot", "display", "television", "laptop", "computer", "electronic",
        "multimedia", "netbook", "tablet", "gadget", "technology", "web page", "website"
    )

    /** True when the camera is looking at a screen: those are never worth photographing. */
    fun screenLike(labels: List<Pair<String, Float>>): Boolean =
        labels.any { (t, c) -> c >= 0.5f && hit(screens, t.lowercase()) }

    /** Best single label for display. */
    fun topLabel(labels: List<Pair<String, Float>>): String =
        labels.maxByOrNull { it.second }?.first ?: ""

    private fun inside(f: Frame, r: RectF): IntArray {
        val x0 = (r.left * f.w).toInt().coerceIn(0, f.w - 1); val x1 = (r.right * f.w).toInt().coerceIn(x0 + 1, f.w)
        val y0 = (r.top * f.h).toInt().coerceIn(0, f.h - 1); val y1 = (r.bottom * f.h).toInt().coerceIn(y0 + 1, f.h)
        return intArrayOf(x0, y0, x1, y1)
    }

    /** How much the subject stands out from its surroundings (colour difference + saturation). */
    fun pop(f: Frame, r: RectF): Float {
        val a = inside(f, r)
        val grow = RectF(r.left - r.width() * 0.4f, r.top - r.height() * 0.4f, r.right + r.width() * 0.4f, r.bottom + r.height() * 0.4f)
        val g = inside(f, grow)
        var ar = 0L; var ag = 0L; var ab = 0L; var an = 0
        var br = 0L; var bg = 0L; var bb = 0L; var bn = 0
        var sat = 0f
        for (y in g[1] until g[3]) for (x in g[0] until g[2]) {
            val c = f.px[y * f.w + x]
            val r8 = (c shr 16) and 255; val g8 = (c shr 8) and 255; val b8 = c and 255
            if (x >= a[0] && x < a[2] && y >= a[1] && y < a[3]) {
                ar += r8; ag += g8; ab += b8; an++
                val mx = max(r8, max(g8, b8)); val mn = min(r8, min(g8, b8))
                sat += (mx - mn) / max(mx, 1).toFloat()
            } else { br += r8; bg += g8; bb += b8; bn++ }
        }
        if (an == 0 || bn == 0) return 0f
        val dr = ar / an - br / bn; val dg = ag / an - bg / bn; val db = ab / an - bb / bn
        val dist = (sqrt((dr * dr + dg * dg + db * db).toFloat()) / 441f * 2.4f).coerceIn(0f, 1f)
        return 0.55f * dist + 0.45f * (sat / an).coerceIn(0f, 1f)
    }

    /** Edge energy inside the box: in-focus subjects score high, blurry ones low. */
    fun sharp(f: Frame, r: RectF): Float {
        val a = inside(f, r)
        var sum = 0.0; var n = 0
        for (y in max(a[1], 1) until min(a[3], f.h - 1)) for (x in max(a[0], 1) until min(a[2], f.w - 1)) {
            val i = y * f.w + x
            val l = 4 * f.gray[i] - f.gray[i - 1] - f.gray[i + 1] - f.gray[i - f.w] - f.gray[i + f.w]
            sum += (l * l).toDouble(); n++
        }
        if (n == 0) return 0f
        return (sqrt(sum / n).toFloat() / 22f).coerceIn(0f, 1f)
    }

    /** Rule of thirds + a sensible subject size. */
    fun composition(r: RectF): Float {
        val cx = r.centerX(); val cy = r.centerY()
        var d = 1f
        for (px in floatArrayOf(0.33f, 0.67f)) for (py in floatArrayOf(0.33f, 0.67f))
            d = min(d, sqrt((cx - px) * (cx - px) + (cy - py) * (cy - py)))
        d = min(d, sqrt((cx - 0.5f) * (cx - 0.5f) + (cy - 0.5f) * (cy - 0.5f)) * 1.15f)
        val pos = 1f - (d / 0.45f).coerceIn(0f, 1f)
        val a = r.width() * r.height()
        val size = when {
            a < 0.08f -> a / 0.08f
            a > 0.55f -> (1f - (a - 0.55f) / 0.4f).coerceIn(0f, 1f)
            else -> 1f
        }
        return 0.55f * pos + 0.45f * size
    }

    fun iou(a: RectF, b: RectF): Float {
        val inter = max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val uni = a.width() * a.height() + b.width() * b.height() - inter
        return if (uni <= 0f) 0f else inter / uni
    }

    private fun sumL(a: LongArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Long {
        val W = w + 1
        return a[y1 * W + x1] - a[y0 * W + x1] - a[y1 * W + x0] + a[y0 * W + x0]
    }
    private fun sumI(a: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Int {
        val W = w + 1
        return a[y1 * W + x1] - a[y0 * W + x1] - a[y1 * W + x0] + a[y0 * W + x0]
    }

    /**
     * Pinterest-style framing for scenes (e.g. looking up between buildings): searches many windows
     * and keeps the one with clean negative space, strong dark/light contrast, clear lines and symmetry.
     * Returns the window and its 0..1 aesthetic score.
     */
    fun aesthetic(f: Frame): Pair<RectF, Float> {
        val w = f.w; val h = f.h; val W = w + 1
        val iG = LongArray(W * (h + 1)); val iG2 = LongArray(W * (h + 1)); val iE = LongArray(W * (h + 1))
        val iS = IntArray(W * (h + 1)); val iD = IntArray(W * (h + 1)); val iB = IntArray(W * (h + 1))
        for (y in 0 until h) {
            var rg = 0L; var rg2 = 0L; var re = 0L; var rs = 0; var rd = 0; var rb = 0
            for (x in 0 until w) {
                val g = f.gray[y * w + x]
                val gx = if (x + 1 < w) abs(g - f.gray[y * w + x + 1]) else 0
                val gy = if (y + 1 < h) abs(g - f.gray[(y + 1) * w + x]) else 0
                val e = gx + gy
                rg += g; rg2 += g.toLong() * g; re += e
                if (e < 6) rs++
                if (g < 80) rd++
                if (g > 170) rb++
                val i = (y + 1) * W + (x + 1); val up = y * W + (x + 1)
                iG[i] = iG[up] + rg; iG2[i] = iG2[up] + rg2; iE[i] = iE[up] + re
                iS[i] = iS[up] + rs; iD[i] = iD[up] + rd; iB[i] = iB[up] + rb
            }
        }
        var best = RectF(0f, 0f, 1f, 1f); var bestS = -1f
        for (s in floatArrayOf(0.5f, 0.6f, 0.7f)) {
            val ww = max((w * s).toInt(), 8); val wh = max((h * s).toInt(), 8)
            val stepX = max(1, (w - ww) / 6); val stepY = max(1, (h - wh) / 8)
            var y0 = 0
            while (y0 + wh <= h) {
                var x0 = 0
                while (x0 + ww <= w) {
                    val x1 = x0 + ww; val y1 = y0 + wh; val n = (ww * wh).toFloat()
                    val mean = sumL(iG, w, x0, y0, x1, y1) / n
                    val std = sqrt(max(sumL(iG2, w, x0, y0, x1, y1) / n - mean * mean, 0f))
                    val contrast = (std / 60f).coerceIn(0f, 1f)
                    val sf = sumI(iS, w, x0, y0, x1, y1) / n                       // share of clean, smooth area (sky, walls)
                    val clean = 1f - (abs(sf - 0.45f) / 0.45f).coerceIn(0f, 1f)
                    val df = sumI(iD, w, x0, y0, x1, y1) / n; val bf = sumI(iB, w, x0, y0, x1, y1) / n
                    val bimodal = (min(df, bf) * 2.5f).coerceIn(0f, 1f)           // dark subject against bright space
                    val lines = (sumL(iE, w, x0, y0, x1, y1) / n / 18f).coerceIn(0f, 1f)
                    var diff = 0; var cnt = 0
                    var yy = y0
                    while (yy < y1) {
                        var xx = x0
                        while (xx < x0 + ww / 2) {
                            diff += abs(f.gray[yy * w + xx] - f.gray[yy * w + (x1 - 1 - (xx - x0))]); cnt++
                            xx += 2
                        }
                        yy += 2
                    }
                    val sym = (1f - (diff / max(cnt, 1).toFloat()) / 70f).coerceIn(0f, 1f)
                    val cx = (x0 + ww / 2f) / w - 0.5f; val cy = (y0 + wh / 2f) / h - 0.5f
                    val score = 0.25f * clean + 0.20f * contrast + 0.20f * bimodal + 0.20f * sym + 0.15f * lines +
                        0.08f * (1f - s) - 0.3f * (cx * cx + cy * cy)
                    if (score > bestS) { bestS = score; best = RectF(x0 / w.toFloat(), y0 / h.toFloat(), x1 / w.toFloat(), y1 / h.toFloat()) }
                    x0 += stepX
                }
                y0 += stepY
            }
        }
        return Pair(best, bestS.coerceIn(0f, 1f))
    }

    /** Edge energy in the ring around the subject (blurry, clean surroundings = nice depth, Pinterest style). */
    private fun ringEdge(f: Frame, r: RectF): Float {
        val a = inside(f, r)
        val g = inside(f, RectF(r.left - r.width() * 0.4f, r.top - r.height() * 0.4f, r.right + r.width() * 0.4f, r.bottom + r.height() * 0.4f))
        var sum = 0.0; var n = 0
        for (y in max(g[1], 1) until min(g[3], f.h - 1)) for (x in max(g[0], 1) until min(g[2], f.w - 1)) {
            if (x >= a[0] && x < a[2] && y >= a[1] && y < a[3]) continue
            val i = y * f.w + x
            val l = 4 * f.gray[i] - f.gray[i - 1] - f.gray[i + 1] - f.gray[i - f.w] - f.gray[i + f.w]
            sum += (l * l).toDouble(); n++
        }
        if (n == 0) return 0.5f
        return (sqrt(sum / n).toFloat() / 22f).coerceIn(0f, 1f)
    }

    /** Subject sharper than its background (shallow depth of field). */
    fun separation(f: Frame, r: RectF): Float = (sharp(f, r) - ringEdge(f, r)).coerceIn(0f, 1f)

    /** Calm, uncluttered background = room for the subject to breathe. */
    fun clean(f: Frame, r: RectF): Float = (1f - ringEdge(f, r)).coerceIn(0f, 1f)

    /** A single blob that stands out from the background colour (flower, mug, sneaker...). */
    fun salientBox(f: Frame): RectF? {
        val w = f.w; val h = f.h
        var br = 0L; var bg = 0L; var bb = 0L; var n = 0
        fun add(x: Int, y: Int) { val c = f.px[y * w + x]; br += (c shr 16) and 255; bg += (c shr 8) and 255; bb += c and 255; n++ }
        for (x in 0 until w) { add(x, 0); add(x, h - 1) }
        for (y in 0 until h) { add(0, y); add(w - 1, y) }
        val mr = br / n.toFloat(); val mg = bg / n.toFloat(); val mb = bb / n.toFloat()
        val d = FloatArray(w * h)
        var sum = 0f
        for (i in d.indices) {
            val c = f.px[i]
            val dr = ((c shr 16) and 255) - mr; val dg = ((c shr 8) and 255) - mg; val db = (c and 255) - mb
            d[i] = sqrt(dr * dr + dg * dg + db * db); sum += d[i]
        }
        val mean = sum / d.size
        var v = 0f
        for (x in d) v += (x - mean) * (x - mean)
        val std = sqrt(v / d.size)
        val thr = mean + 0.9f * std
        var cnt = 0f; var cx = 0f; var cy = 0f
        for (y in 0 until h) for (x in 0 until w) if (d[y * w + x] > thr) { cnt++; cx += x; cy += y }
        if (cnt < 0.02f * w * h) return null
        cx /= cnt; cy /= cnt
        var sx = 0f; var sy = 0f
        for (y in 0 until h) for (x in 0 until w) if (d[y * w + x] > thr) { sx += (x - cx) * (x - cx); sy += (y - cy) * (y - cy) }
        sx = sqrt(sx / cnt); sy = sqrt(sy / cnt)
        val hw = max(1.8f * sx, w * 0.08f); val hh = max(1.8f * sy, h * 0.08f)
        val r = RectF(
            ((cx - hw) / w).coerceIn(0f, 1f), ((cy - hh) / h).coerceIn(0f, 1f),
            ((cx + hw) / w).coerceIn(0f, 1f), ((cy + hh) / h).coerceIn(0f, 1f)
        )
        val area = r.width() * r.height()
        return if (area < 0.04f || area > 0.55f) null else r
    }
}
