package io.github.alexeygrigorev.openscan.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure enhancement kernels (item 6): every function here works on ARGB
 * [IntArray]s with explicit dimensions — no Android classes — so the math is
 * hermetically unit-tested. The Android wrapper ([ScanFilters]) only moves
 * pixels in and out of [Bitmap]s.
 *
 * Filters:
 * - DOCUMENT: illumination normalization (gain from a blurred background
 *   estimate, color-preserving per-channel) + uniform contrast stretch +
 *   mild 3×3 unsharp mask on luminance (item 10). White background, crisp
 *   dark text; stamps stay readable because hue is never touched.
 * - BLACK_WHITE: robust local paper estimate, with an adaptive ink cutoff.
 * - GRAYSCALE: luminance only.
 * - ORIGINAL: untouched.
 */
object FilterPixels {

    /** Background target after normalization (0-255). */
    const val BG_TARGET = 215

    /** Max gain applied by normalization (avoids blowing out dark scenes). */
    const val MAX_GAIN = 3.2f

    /** Unsharp amount for DOCUMENT (fraction of the local-contrast delta). */
    const val UNSHARP_AMOUNT = 0.35f

    /** Working size cap for the background-estimation copy. */
    const val BG_MAX_DIM = 600

    fun luminance(argb: Int): Int =
        ((0.299f * red(argb) + 0.587f * green(argb) + 0.114f * blue(argb))).roundToInt()

    fun applyGrayscale(pixels: IntArray): IntArray =
        IntArray(pixels.size) { i ->
            val y = luminance(pixels[i]).coerceIn(0, 255)
            argb(255, y, y, y)
        }

    /**
     * Estimate the local paper level using an upper percentile so thin text
     * does not pull the background down. Texture controls the automatic
     * cutoff; [intensity] offsets it, with higher values keeping fainter ink.
     */
    fun applyBlackWhite(pixels: IntArray, width: Int, height: Int, intensity: Int = 50): IntArray {
        require(width > 0 && height > 0 && pixels.size == width * height)
        val gray = ByteArray(pixels.size) { luminance(pixels[it]).toByte() }
        val step = (max(width, height) / 28).coerceAtLeast(8)
        val cols = (width + step - 1) / step
        val rows = (height + step - 1) / step
        val paper = FloatArray(cols * rows)
        val cutoff = FloatArray(cols * rows)
        val hist = IntArray(256)
        val adjustment = (intensity.coerceIn(0, 100) - 50) * 0.30f
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val x0 = max(0, col * step - step / 2)
                val y0 = max(0, row * step - step / 2)
                val x1 = min(width, (col + 1) * step + step / 2)
                val y1 = min(height, (row + 1) * step + step / 2)
                hist.fill(0)
                for (y in y0 until y1) {
                    for (x in x0 until x1) hist[gray[y * width + x].toInt() and 255]++
                }
                val count = (x1 - x0) * (y1 - y0)
                val bright = percentile(hist, count, 84)
                val usual = percentile(hist, count, 58)
                val i = row * cols + col
                paper[i] = bright.toFloat()
                val texture = (bright - usual).coerceAtMost(48)
                cutoff[i] = (max(12f, bright * 0.095f) + texture * 0.56f - adjustment)
                    .coerceAtLeast(7f)
            }
        }

        // Separate strong ink from borderline marks before suppressing
        // isolated weak specks. Strong, small glyphs such as decimal points
        // are preserved even when they have no adjacent text.
        val ink = ByteArray(gray.size)
        for (y in 0 until height) {
            val gy = (y + 0.5f) / step - 0.5f
            for (x in 0 until width) {
                val gx = (x + 0.5f) / step - 0.5f
                val i = y * width + x
                val background = bilinear(paper, cols, rows, gx, gy)
                val threshold = bilinear(cutoff, cols, rows, gx, gy)
                val darkness = background - (gray[i].toInt() and 255)
                ink[i] = when {
                    darkness >= threshold + 12 -> 2
                    darkness >= threshold -> 1
                    else -> 0
                }
            }
        }
        return IntArray(ink.size) { i ->
            when (ink[i].toInt()) {
                2 -> -0x1000000
                1 -> if (hasInkNeighbor(ink, width, height, i)) -0x1000000 else -1
                else -> -1
            }
        }
    }

    private fun percentile(histogram: IntArray, count: Int, percent: Int): Int {
        val target = (count * percent + 99) / 100
        var accumulated = 0
        for (i in histogram.indices) {
            accumulated += histogram[i]
            if (accumulated >= target) return i
        }
        return histogram.lastIndex
    }

    private fun hasInkNeighbor(ink: ByteArray, width: Int, height: Int, i: Int): Boolean {
        val x = i % width
        val y = i / width
        for (ny in max(0, y - 1)..min(height - 1, y + 1)) {
            for (nx in max(0, x - 1)..min(width - 1, x + 1)) {
                val neighbor = ny * width + nx
                if (neighbor != i && ink[neighbor] > 0) return true
            }
        }
        return false
    }

    /**
     * High-contrast document mode: [normalize], a uniform contrast stretch
     * (same scale on all channels — hue-preserving), then a mild unsharp
     * mask applied to luminance only.
     */
    fun applyDocument(pixels: IntArray, width: Int, height: Int): IntArray {
        val normalized = normalize(pixels, width, height)
        val stretched = stretch(normalized)
        return unsharp(stretched, width, height, UNSHARP_AMOUNT)
    }

    /**
     * Illumination normalization: per-pixel gain from a blurred background
     * estimate, applied to all channels equally (hue-preserving).
     */
    fun normalize(pixels: IntArray, width: Int, height: Int): IntArray {
        require(pixels.size == width * height) { "pixels ${pixels.size} != ${width}x$height" }
        val gains = backgroundGains(pixels, width, height)
        return IntArray(pixels.size) { i ->
            val g = gains[i]
            if (g == 1f) {
                pixels[i]
            } else {
                argb(
                    255,
                    (red(pixels[i]) * g).roundToInt().coerceIn(0, 255),
                    (green(pixels[i]) * g).roundToInt().coerceIn(0, 255),
                    (blue(pixels[i]) * g).roundToInt().coerceIn(0, 255),
                )
            }
        }
    }

    /**
     * Full-resolution gain map from a small blurred background copy:
     * bg is the box-blurred luminance, gain = BG_TARGET / bg clamped to
     * [1, MAX_GAIN], upsampled bilinearly. Visible for tests.
     */
    fun backgroundGains(pixels: IntArray, width: Int, height: Int): FloatArray {
        val scale = min(1f, BG_MAX_DIM.toFloat() / max(width, height))
        val sw = max(1, (width * scale).roundToInt())
        val sh = max(1, (height * scale).roundToInt())
        val small = boxDownscaleGray(pixels, width, height, sw, sh)
        val radius = max(4, min(sw, sh) / 8)
        val blurred = boxBlur(small, sw, sh, radius)
        val smallGains = FloatArray(sw * sh) { i ->
            (BG_TARGET.toFloat() / max(blurred[i], 1)).coerceIn(1f, MAX_GAIN)
        }
        // Bilinear upscale to full resolution.
        return FloatArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val gx = (x + 0.5f) * sw / width - 0.5f
            val gy = (y + 0.5f) * sh / height - 0.5f
            bilinear(smallGains, sw, sh, gx, gy)
        }
    }

    /** Box-average downscale to a gray image. */
    fun boxDownscaleGray(pixels: IntArray, w: Int, h: Int, sw: Int, sh: Int): IntArray {
        val out = IntArray(sw * sh)
        for (sy in 0 until sh) {
            val y0 = (sy * h / sh)
            val y1 = max(y0 + 1, ((sy + 1) * h / sh))
            for (sx in 0 until sw) {
                val x0 = (sx * w / sw)
                val x1 = max(x0 + 1, ((sx + 1) * w / sw))
                var sum = 0
                var n = 0
                for (y in y0 until min(y1, h)) {
                    for (x in x0 until min(x1, w)) {
                        sum += luminance(pixels[y * w + x])
                        n++
                    }
                }
                out[sy * sw + sx] = if (n == 0) 0 else sum / n
            }
        }
        return out
    }

    /** Separable box blur on a gray image via integral image (small inputs). */
    fun boxBlur(gray: IntArray, w: Int, h: Int, radius: Int): IntArray {
        if (radius <= 0) return gray.copyOf()
        val integral = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0L
            for (x in 0 until w) {
                row += gray[y * w + x]
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + row
            }
        }
        fun sum(x0: Int, y0: Int, x1: Int, y1: Int): Long {
            val a = integral[y0 * (w + 1) + x0]
            val b = integral[y0 * (w + 1) + x1]
            val c = integral[y1 * (w + 1) + x0]
            val d = integral[y1 * (w + 1) + x1]
            return d - b - c + a
        }
        return IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val x0 = max(0, x - radius)
            val y0 = max(0, y - radius)
            val x1 = min(w, x + radius + 1)
            val y1 = min(h, y + radius + 1)
            (sum(x0, y0, x1, y1) / ((x1 - x0) * (y1 - y0))).toInt()
        }
    }

    private fun bilinear(field: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val x0 = x.toInt().coerceIn(0, w - 1)
        val y0 = y.toInt().coerceIn(0, h - 1)
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val fx = (x - x0).coerceIn(0f, 1f)
        val fy = (y - y0).coerceIn(0f, 1f)
        val top = field[y0 * w + x0] * (1 - fx) + field[y0 * w + x1] * fx
        val bottom = field[y1 * w + x0] * (1 - fx) + field[y1 * w + x1] * fx
        return top * (1 - fy) + bottom * fy
    }

    /**
     * Uniform contrast stretch: maps the 2nd–98th luminance percentiles to
     * 0–255 with one scale for all channels (hue-preserving).
     */
    fun stretch(pixels: IntArray): IntArray {
        if (pixels.isEmpty()) return pixels
        val stride = max(1, pixels.size / 4096)
        val samples = ArrayList<Int>(4096)
        var i = 0
        while (i < pixels.size) {
            samples.add(luminance(pixels[i]))
            i += stride
        }
        samples.sort()
        val low = samples[(samples.size * 0.02).toInt().coerceIn(0, samples.size - 1)]
        val high = samples[(samples.size * 0.98).toInt().coerceIn(0, samples.size - 1)]
        if (high - low < 8) return pixels.copyOf()
        val scale = 255f / (high - low)
        return IntArray(pixels.size) { k ->
            val p = pixels[k]
            val y = luminance(p)
            val target = ((y - low) * scale).coerceIn(0f, 255f)
            val gain = if (y <= 0) 1f else target / y
            argb(
                255,
                (red(p) * gain).roundToInt().coerceIn(0, 255),
                (green(p) * gain).roundToInt().coerceIn(0, 255),
                (blue(p) * gain).roundToInt().coerceIn(0, 255),
            )
        }
    }

    /**
     * Mild unsharp mask on luminance: y += amount * (y - 3×3 mean), the delta
     * applied to all channels equally (hue-safe).
     */
    fun unsharp(pixels: IntArray, width: Int, height: Int, amount: Float): IntArray {
        if (amount <= 0f || pixels.isEmpty()) return pixels.copyOf()
        val out = IntArray(pixels.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                var sum = 0
                var n = 0
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy !in 0 until height) continue
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx !in 0 until width) continue
                        sum += luminance(pixels[yy * width + xx])
                        n++
                    }
                }
                val mean = sum / max(n, 1)
                val center = luminance(pixels[i])
                val sharpened = (center + amount * (center - mean)).roundToInt().coerceIn(0, 255)
                val delta = sharpened - center
                if (delta == 0) {
                    out[i] = pixels[i]
                } else {
                    out[i] = argb(
                        255,
                        (red(pixels[i]) + delta).coerceIn(0, 255),
                        (green(pixels[i]) + delta).coerceIn(0, 255),
                        (blue(pixels[i]) + delta).coerceIn(0, 255),
                    )
                }
            }
        }
        return out
    }

    fun red(argb: Int): Int = (argb shr 16) and 0xFF
    fun green(argb: Int): Int = (argb shr 8) and 0xFF
    fun blue(argb: Int): Int = argb and 0xFF

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        (a shl 24) or (r shl 16) or (g shl 8) or b
}
