package io.github.alexeygrigorev.openscan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.alexeygrigorev.openscan.scan.ScanPipeline
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.hypot

/** Procedural fixtures keep private documents out of the regression tests. */
@RunWith(AndroidJUnit4::class)
class ScanPipelineBoundaryInstrumentedTest {
    @Test
    fun printedTableDoesNotReplaceTheFrameFillingPage() {
        val image = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.rgb(239, 229, 225))
        val ink = Paint().apply { color = Color.BLACK; strokeWidth = 3f }
        for (y in 180..460 step 40) canvas.drawLine(120f, y.toFloat(), 850f, y.toFloat(), ink)
        for (y in 740..1040 step 30) canvas.drawLine(180f, y.toFloat(), 820f, y.toFloat(), ink)
        for (x in 180..820 step 160) canvas.drawLine(x.toFloat(), 740f, x.toFloat(), 1040f, ink)
        try {
            assertCorners(image, floatArrayOf(0f, 0f, 999f, 0f, 999f, 1399f, 0f, 1399f))
        } finally {
            image.recycle()
        }
    }

    @Test
    fun blankNeutralDeskDoesNotReplaceASmallCard() {
        val image = Bitmap.createBitmap(1280, 960, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.rgb(225, 225, 225))
        val paint = Paint().apply { color = Color.WHITE }
        canvas.drawRect(330f, 280f, 950f, 680f, paint)
        paint.color = Color.BLACK
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        canvas.drawRect(330f, 280f, 950f, 680f, paint)
        for (y in 350..550 step 50) canvas.drawLine(400f, y.toFloat(), 850f, y.toFloat(), paint)
        try {
            assertCorners(image, floatArrayOf(330f, 280f, 950f, 280f, 950f, 680f, 330f, 680f))
        } finally {
            image.recycle()
        }
    }

    @Test
    fun paleReceiptOnPaleTableIsNotMergedIntoTheFrame() {
        val image = receiptOnTable(onWarmTable = true)
        try {
            // The text block sits inside the receipt, so its margins are estimated, not measured.
            assertCorners(image, floatArrayOf(400f, 220f, 760f, 220f, 760f, 1180f, 400f, 1180f), 0.06)
        } finally {
            image.recycle()
        }
    }

    @Test
    fun sparseReceiptBackOnPaleTableIsNotMergedIntoTheFrame() {
        val image = receiptOnTable(onWarmTable = true, sparseBack = true)
        try {
            assertCorners(image, floatArrayOf(400f, 220f, 760f, 220f, 760f, 1180f, 400f, 1180f), 0.06)
        } finally {
            image.recycle()
        }
    }

    @Test
    fun fullBleedPageWithSparseTextStaysFrameWide() {
        val image = receiptOnTable(onWarmTable = false, sparseBack = true)
        try {
            assertCorners(image, floatArrayOf(0f, 0f, 999f, 0f, 999f, 1399f, 0f, 1399f))
        } finally {
            image.recycle()
        }
    }

    /**
     * A receipt barely paler than its surround: a warm tinted table (frame paperness below a
     * full-bleed page) or neutral paper edge to edge (a sparse full-bleed page). When [sparseBack]
     * is true, wide header/footer notes are connected through narrow mid-page handwriting and a
     * faint bleed-through block, leaving large smooth paper margins inside the bounding box
     * (texture fill ~0.60, < 0.85) with no Canny-visible outer border.
     */
    private fun receiptOnTable(onWarmTable: Boolean, sparseBack: Boolean = false): Bitmap {
        val image = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(if (onWarmTable) Color.rgb(214, 200, 182) else Color.rgb(205, 202, 198))
        val paint = Paint()
        paint.color = if (onWarmTable) Color.rgb(221, 209, 192) else Color.rgb(213, 211, 208)
        canvas.drawRect(400f, 220f, 760f, 1180f, paint)
        if (!sparseBack) {
            paint.color = Color.rgb(40, 40, 40)
            paint.strokeWidth = 3f
            for (y in 300..1100 step 26) {
                canvas.drawLine(430f, y.toFloat(), 730f - (y % 5) * 18f, y.toFloat(), paint)
            }
        } else {
            paint.color = Color.rgb(65, 80, 125)
            paint.strokeWidth = 3f
            // Wide top handwritten lines
            for (y in 280..420 step 30) {
                canvas.drawLine(430f, y.toFloat(), 725f - (y % 3) * 15f, y.toFloat(), paint)
            }
            // Narrow center column (signature + faint QR bleed-through), leaving wide blank left/right paper gaps (fill ~0.55)
            for (y in 450..1020 step 30) {
                canvas.drawLine(520f, y.toFloat(), 640f, y.toFloat(), paint)
            }
            // Wide bottom footer lines
            paint.color = if (onWarmTable) Color.rgb(155, 145, 132) else Color.rgb(155, 152, 148)
            for (y in 1050..1120 step 30) {
                canvas.drawLine(430f, y.toFloat(), 725f, y.toFloat(), paint)
            }
        }
        return image
    }

    @Test
    fun clippedSpreadFollowsBrightSpineInPortraitAndLandscape() {
        val image = spreadFixture(brightSpine = true)
        val turned = Bitmap.createBitmap(image, 0, 0, image.width, image.height,
            android.graphics.Matrix().apply { postRotate(90f) }, true)
        try {
            assertCorners(image, floatArrayOf(0f, 0f, 700f, 0f, 999f, 1399f, 0f, 1399f))
            assertCorners(turned, floatArrayOf(0f, 0f, 1399f, 0f, 1399f, 700f, 0f, 999f))
        } finally {
            image.recycle()
            turned.recycle()
        }
    }

    @Test
    fun diagonalPrintedRuleDoesNotSplitANeutralSheet() {
        val image = spreadFixture(brightSpine = false)
        try {
            assertCorners(image, floatArrayOf(0f, 0f, 999f, 0f, 999f, 1399f, 0f, 1399f))
        } finally {
            image.recycle()
        }
    }

    private fun spreadFixture(brightSpine: Boolean): Bitmap {
        val image = Bitmap.createBitmap(1000, 1400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(if (brightSpine) Color.rgb(165, 200, 230) else Color.rgb(239, 229, 225))
        val paint = Paint().apply { color = Color.rgb(45, 55, 65); strokeWidth = 3f }
        for (y in 150..1150 step 80) {
            canvas.drawLine(80f, y.toFloat(), 600f, y.toFloat(), paint)
            canvas.drawLine(900f, y.toFloat(), 980f, y.toFloat(), paint)
        }
        paint.color = if (brightSpine) Color.WHITE else Color.BLACK
        paint.strokeWidth = 7f
        canvas.drawLine(700f, 0f, 999f, 1399f, paint)
        return image
    }

    private fun assertCorners(image: Bitmap, expected: FloatArray, toleranceFrac: Double = 0.02) {
        val quad = ScanPipeline.detectQuad(image)
        assertNotNull("document quad", quad)
        val tolerance = toleranceFrac * hypot(image.width.toDouble(), image.height.toDouble())
        for (i in 0..3) {
            val distance = hypot((quad!![2 * i] - expected[2 * i]).toDouble(),
                (quad[2 * i + 1] - expected[2 * i + 1]).toDouble())
            assertTrue("corner $i distance $distance > $tolerance", distance <= tolerance)
        }
    }
}
