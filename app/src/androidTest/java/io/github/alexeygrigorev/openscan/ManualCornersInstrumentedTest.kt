package io.github.alexeygrigorev.openscan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.alexeygrigorev.openscan.scan.Images
import io.github.alexeygrigorev.openscan.scan.ManualCorners
import io.github.alexeygrigorev.openscan.scan.PageCorners
import io.github.alexeygrigorev.openscan.scan.ScanPipeline
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic fixtures only: these tests do not stand in for the private gold evaluation. */
@RunWith(AndroidJUnit4::class)
class ManualCornersInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container get() = (context.applicationContext as OpenScanApp).container
    private val repo get() = container.repository

    private fun fixture(): Bitmap = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888).also {
        val c = Canvas(it)
        c.drawColor(Color.BLUE)
        c.drawRect(40f, 60f, 360f, 540f, Paint().apply { color = Color.WHITE })
        c.drawRect(120f, 180f, 280f, 420f, Paint().apply { color = Color.RED })
    }

    @Test fun savedCropUsesEditedQuadAndReopensOnSourceAfterRotation() = runBlocking<Unit> {
        val doc = repo.createDocument("Corner geometry test")
        try {
            val bitmap = fixture()
            val page = repo.importPageBitmap(doc, bitmap)
            bitmap.recycle()
            val source = repo.loadCornerEditor(page.id)
            assertTrue(source.usedStoredPage)
            repo.redetectPage(page.id)
            val afterDetection = repo.loadCornerEditor(page.id)
            assertFalse("Re-detect must retain a source for manual correction", afterDetection.usedStoredPage)
            assertEquals(400, afterDetection.bitmap.width)
            assertEquals(600, afterDetection.bitmap.height)
            afterDetection.bitmap.recycle()
            val q = floatArrayOf(40f, 60f, 359f, 60f, 359f, 539f, 40f, 539f)
            repo.applyManualCorners(page.id, q, 400, 600)
            source.bitmap.recycle()
            var saved = repo.getPage(page.id)!!
            assertArrayEquals(q, PageCorners.decode(saved.userCorners), 0.01f)
            val crop = Images.decodeScaled(File(saved.filePath), 3200)!!
            assertEquals(319, crop.width)
            assertEquals(479, crop.height)
            assertTrue(Color.red(crop.getPixel(crop.width / 2, crop.height / 2)) > 200)
            assertTrue(Color.green(crop.getPixel(5, 5)) > 150)
            crop.recycle()
            var reopened = repo.loadCornerEditor(page.id)
            assertFalse(reopened.usedStoredPage)
            assertEquals(400, reopened.bitmap.width)
            assertArrayEquals(q, reopened.quad, 0.01f)
            reopened.bitmap.recycle()
            // A second, wider edit must recover margins from the source.
            val expanded = floatArrayOf(20f, 30f, 379f, 30f, 379f, 569f, 20f, 569f)
            repo.applyManualCorners(page.id, expanded, 400, 600)
            saved = repo.getPage(page.id)!!
            assertEquals(359 to 539, Images.bounds(File(saved.filePath)))
            repo.rotatePage(saved)
            reopened = repo.loadCornerEditor(page.id)
            assertEquals(600, reopened.bitmap.width)
            assertEquals(400, reopened.bitmap.height)
            assertArrayEquals(floatArrayOf(30f, 20f, 569f, 20f, 569f, 379f, 30f, 379f), reopened.quad, 0.01f)
            assertTrue(ManualCorners.valid(reopened.quad, 600, 400))
            reopened.bitmap.recycle()
        } finally {
            repo.deleteDocument(doc)
        }
    }

    @Test fun dragApplyCancelAndPageActionsInRealUi() = runBlocking<Unit> {
        val title = "Manual corner UI proof"
        val doc = repo.createDocument(title)
        // Optional private input is supplied on-device; no real image enters the repository.
        val realPath = InstrumentationRegistry.getArguments().getString("cornerImage")
        val bitmap = realPath?.let { Images.decodeScaled(File(it), 3200) ?: error("Cannot decode private input") }
            ?: fixture()
        val width = bitmap.width
        val height = bitmap.height
        val original = File(context.cacheDir, "corner-ui-source.jpg")
        Images.saveJpeg(bitmap, original)
        val q = if (realPath != null) ScanPipeline.detectQuad(bitmap) ?: ManualCorners.fullFrame(width, height)
            else floatArrayOf(40f, 60f, 359f, 60f, 359f, 539f, 40f, 539f)
        val autoCrop = ScanPipeline.crop(bitmap, q)
        val page = repo.importPageBitmap(doc, autoCrop, original = original,
            autoCorners = q, imageWidth = width, imageHeight = height)
        if (autoCrop !== bitmap) autoCrop.recycle()
        bitmap.recycle()
        original.delete()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        fun waitText(text: String) = device.wait(Until.findObject(By.text(text)), 10_000)
            ?: error("Missing UI text: $text")
        fun proof(name: String) {
            val dir = File(context.filesDir, if (realPath == null) "corner-proof" else "corner-proof-real").apply { mkdirs() }
            device.waitForIdle()
            assertTrue(device.takeScreenshot(File(dir, "$name.png")))
        }
        try {
            device.executeShellCommand("am start -f 0x10008000 -n ${context.packageName}/.MainActivity")
            waitText(title).click()
            waitText("Page 1")
            assertFalse(device.hasObject(By.descContains("Recognize text")))
            assertFalse(device.hasObject(By.descContains("Rotate")))
            proof("overview")
            waitText("Page 1").click()
            assertNotNull(device.wait(Until.findObject(By.desc("Rotate 90 degrees")), 10_000))
            assertFalse(device.hasObject(By.descContains("Recognize text")))
            proof("single-page")
            device.findObject(By.desc("Edit corners")).click()
            waitText("Crop preview")
            val photo = device.findObject(By.desc("Photo with four draggable corners")).visibleBounds
            val scale = minOf(photo.width().toFloat() / width, photo.height().toFloat() / height)
            for (corner in 0..3) {
                val x = photo.centerX() - width / 2f * scale + q[corner * 2] * scale
                val y = photo.centerY() - height / 2f * scale + q[corner * 2 + 1] * scale
                val dx = if (corner == 0 || corner == 3) 64 else -64
                val dy = if (corner < 2) 64 else -64
                device.swipe(x.toInt(), y.toInt(), (x + dx).toInt(), (y + dy).toInt(), 30)
            }
            proof("drag-preview")
            waitText("Apply").click()
            assertTrue(device.wait(Until.gone(By.text("Crop preview")), 10_000))
            val saved = repo.getPage(page.id)!!
            val edited = PageCorners.decode(saved.userCorners)!!
            for (corner in 0..3) {
                assertTrue("Dragging handle $corner must change its saved position",
                    kotlin.math.abs(edited[corner * 2] - q[corner * 2]) > 1 &&
                    kotlin.math.abs(edited[corner * 2 + 1] - q[corner * 2 + 1]) > 1)
            }
            assertEquals(width, saved.imageWidth)
            assertNotEquals(page.filePath, saved.filePath)
            device.findObject(By.desc("Edit corners")).click()
            waitText("Crop preview")
            waitText("Cancel").click()
            assertTrue(device.wait(Until.gone(By.text("Crop preview")), 10_000))
            assertArrayEquals(edited, PageCorners.decode(repo.getPage(page.id)!!.userCorners), 0.01f)
            proof("saved-page")
        } finally {
            repo.deleteDocument(doc)
        }
    }
}
