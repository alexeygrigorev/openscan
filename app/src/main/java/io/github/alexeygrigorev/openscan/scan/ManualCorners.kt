package io.github.alexeygrigorev.openscan.scan

/** Geometry shared by the editor and save path. Coordinates are in source pixels. */
object ManualCorners {
    fun fullFrame(width: Int, height: Int) = floatArrayOf(
        0f, 0f, width.toFloat() - 1, 0f,
        width.toFloat() - 1, height.toFloat() - 1, 0f, height.toFloat() - 1,
    )

    /** Reject crossed, collapsed, non-finite and out-of-image quadrilaterals. */
    fun valid(quad: FloatArray, width: Int, height: Int): Boolean {
        if (quad.size != 8 || width < 2 || height < 2) return false
        for (i in 0..3) {
            val x = quad[i * 2]
            val y = quad[i * 2 + 1]
            if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 ||
                x > width - 1 || y > height - 1) return false
            val j = (i + 1) % 4
            val k = (i + 2) % 4
            val cross = (quad[j * 2] - x) * (quad[k * 2 + 1] - quad[j * 2 + 1]) -
                (quad[j * 2 + 1] - y) * (quad[k * 2] - quad[j * 2])
            if (cross <= 1f) return false
        }
        return true
    }

    fun scale(quad: FloatArray, fromWidth: Int, fromHeight: Int, width: Int, height: Int) =
        FloatArray(8) { i ->
            quad[i] * (if (i % 2 == 0) width.toFloat() / fromWidth else height.toFloat() / fromHeight)
        }
}
