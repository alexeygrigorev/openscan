package io.github.alexeygrigorev.openscan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.alexeygrigorev.openscan.scan.Images
import io.github.alexeygrigorev.openscan.scan.ManualCorners
import io.github.alexeygrigorev.openscan.scan.PageCorners
import io.github.alexeygrigorev.openscan.scan.ScanPipeline
import io.github.alexeygrigorev.openscan.ui.BatchScanViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end verification of both OpenScan receipt journeys in the foss build:
 * 1) Saved legacy document upgraded in-place -> Edit page -> Re-detect corners (real UI),
 * 2) Batch capture flow (analysis frame -> still capture -> review refine -> save).
 *
 * Committed assertions use synthetic fixtures only; optional private probe inputs
 * run exclusively on-device when `-e probeIndex <path>` is supplied.
 */
@RunWith(AndroidJUnit4::class)
class ReceiptJourneysInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val container get() = (context.applicationContext as OpenScanApp).container
    private val repo get() = container.repository
    private val device get() = UiDevice.getInstance(instrumentation)

    @Test
    fun probePrivateJourneys() = runBlocking {
        val probeIndexPath = InstrumentationRegistry.getArguments().getString("probeIndex")
        assumeNotNull(probeIndexPath)
        val index = JSONObject(File(probeIndexPath!!).readText())
        val cases = index.getJSONArray("cases")
        val outDir = File(context.filesDir, "journey-probe").apply {
            deleteRecursively()
            mkdirs()
        }
        val outCases = JSONArray()

        for (i in 0 until cases.length()) {
            val spec = cases.getJSONObject(i)
            val label = spec.getString("label")
            val imageFile = File(spec.getString("image"))
            val mode = spec.optString("mode", "v027_with_original")
            val record = JSONObject().put("label", label).put("mode", mode)

            val raw = Images.decodeScaled(imageFile, 3200)
                ?: error("Cannot decode probe image: ${imageFile.absolutePath}")
            val rawW = raw.width
            val rawH = raw.height
            record.put("rawW", rawW).put("rawH", rawH)

            val sidecar = spec.optJSONObject("sidecar")
            val sidecarW = sidecar?.optInt("imageWidth", rawW) ?: rawW
            val sidecarH = sidecar?.optInt("imageHeight", rawH) ?: rawH
            val legacyAuto = sidecar?.optJSONArray("autoCorners")?.toFloatArray()
                ?.let { ManualCorners.scale(it, sidecarW, sidecarH, rawW, rawH) }
            val legacyRefined = sidecar?.optJSONArray("refinedCorners")?.toFloatArray()
                ?.let { ManualCorners.scale(it, sidecarW, sidecarH, rawW, rawH) }

            // --- Journey 1: Saved legacy page -> Edit page -> Re-detect corners (live UI) ---
            val title = "Probe-$label-${System.currentTimeMillis()}"
            val docId = repo.createDocument(title)
            try {
                val seededPage = when (mode) {
                    "legacy_no_original" -> {
                        repo.importPageBitmap(docId, raw, detected = true, original = null)
                    }
                    else -> {
                        val originalTmp = File(context.cacheDir, "probe-orig-$i.jpg")
                        Images.saveJpeg(raw, originalTmp)
                        val seedQuad = (legacyRefined ?: legacyAuto ?: ManualCorners.fullFrame(rawW, rawH))
                            .coerceIntoFrame(rawW, rawH)
                        val nearFullCrop = ScanPipeline.crop(raw, seedQuad)
                        try {
                            repo.importPageBitmap(
                                documentId = docId,
                                bitmap = nearFullCrop,
                                detected = true,
                                original = originalTmp,
                                autoCorners = legacyAuto?.coerceIntoFrame(rawW, rawH),
                                refinedCorners = legacyRefined?.coerceIntoFrame(rawW, rawH),
                                userCorners = null,
                                imageWidth = rawW,
                                imageHeight = rawH,
                            )
                        } finally {
                            if (nearFullCrop !== raw) nearFullCrop.recycle()
                            originalTmp.delete()
                        }
                    }
                }

                val beforeBounds = Images.bounds(File(seededPage.filePath)) ?: (0 to 0)
                val uiResult = exerciseSavedPageRedetectUi(title, "$outDir/${label}_ui")
                val afterPage = repo.getPage(seededPage.id)!!
                val afterBounds = Images.bounds(File(afterPage.filePath)) ?: (0 to 0)

                // Save cropped result to private outDir for local inspection
                File(afterPage.filePath).copyTo(File(outDir, "${label}_redetect_page.jpg"), overwrite = true)

                record.put(
                    "savedPageRedetect",
                    JSONObject()
                        .put("dialogTitle", uiResult.first)
                        .put("dialogMessage", uiResult.second)
                        .put("fileChanged", afterPage.filePath != seededPage.filePath)
                        .put("beforeW", beforeBounds.first)
                        .put("beforeH", beforeBounds.second)
                        .put("afterW", afterBounds.first)
                        .put("afterH", afterBounds.second)
                        .put("needsCheck", afterPage.needsCheck ?: false)
                        .put("autoCorners", afterPage.autoCorners ?: JSONObject.NULL)
                        .put("refinedCorners", afterPage.refinedCorners ?: JSONObject.NULL),
                )
            } finally {
                repo.deleteDocument(docId)
            }

            // --- Journey 2: Capture flow (analysis -> still -> stop/refine -> save) ---
            val captureJson = exerciseCaptureJourney(raw, File(outDir, "${label}_capture_page.jpg"))
            record.put("captureFlow", captureJson)
            raw.recycle()
            outCases.put(record)
        }

        File(outDir, "probe-results.json").writeText(
            JSONObject().put("cases", outCases).toString(2)
        )
    }

    @Test
    fun denseAndSparseReceiptsCropOnBothJourneysWhilePreservingCroppedLegacyPages() = runBlocking {
        val proofDirArg = InstrumentationRegistry.getArguments().getString("uiProofDir")
        val proofDir = proofDirArg?.let { File(context.filesDir, it).apply { deleteRecursively(); mkdirs() } }

        // 1. Dense printed pale receipt on pale warm table: both capture and saved-page UI re-detect crop it.
        verifyReceiptBothJourneys(
            label = "dense",
            frame = syntheticReceiptOnWarmTable(sparseBack = false),
            proofDir = proofDir,
        )

        // 2. Sparse back-of-receipt (handwritten header + middle signature + lower faint block) on warm table:
        //    both capture and saved-page UI re-detect must also crop to the receipt instead of keeping full frame.
        verifyReceiptBothJourneys(
            label = "sparse",
            frame = syntheticReceiptOnWarmTable(sparseBack = true),
            proofDir = proofDir,
        )

        // 3. Already correctly cropped legacy page (no kept original): Re-detect corners keeps it untouched.
        val cropped = syntheticCroppedReceipt()
        val legacyTitle = "Legacy cropped receipt"
        val legacyDoc = repo.createDocument(legacyTitle)
        try {
            val seeded = repo.importPageBitmap(legacyDoc, cropped, detected = true, original = null)
            val beforePath = seeded.filePath
            val beforeBounds = Images.bounds(File(beforePath))!!
            val (_, message) = exerciseSavedPageRedetectUi(legacyTitle, proofDir?.let { "${it.absolutePath}/legacy" })
            assertTrue("Expected kept-as-is message, got: $message", message.contains("No better crop found — kept as is."))
            assertTrue("Expected no-original note, got: $message", message.contains("No original was kept"))
            val after = repo.getPage(seeded.id)!!
            assertEquals("Cropped legacy page file must be preserved", beforePath, after.filePath)
            assertEquals(beforeBounds, Images.bounds(File(after.filePath)))
        } finally {
            cropped.recycle()
            repo.deleteDocument(legacyDoc)
        }
    }

    private suspend fun verifyReceiptBothJourneys(
        label: String,
        frame: Bitmap,
        proofDir: File?,
    ) {
        try {
            val frameW = frame.width
            val frameH = frame.height

            // Journey A: Capture flow
            val captureOut = File(context.cacheDir, "synth-cap-$label.jpg")
            try {
                val cap = exerciseCaptureJourney(frame, captureOut)
                val savedW = cap.getInt("savedW")
                val savedH = cap.getInt("savedH")
                assertTrue(
                    "Capture flow ($label) should crop width tightly (<55% of $frameW), got ${savedW}x${savedH}",
                    savedW in (0.25 * frameW).roundToInt()..(0.55 * frameW).roundToInt(),
                )
                assertTrue(
                    "Capture flow ($label) should crop height (<85% of $frameH), got ${savedW}x${savedH}",
                    savedH in (0.50 * frameH).roundToInt()..(0.85 * frameH).roundToInt(),
                )
            } finally {
                captureOut.delete()
            }

            // Journey B: Saved legacy page with kept original + redundant near-full crop -> Edit page -> Re-detect corners
            val title = "Saved $label receipt"
            val docId = repo.createDocument(title)
            try {
                val origTmp = File(context.cacheDir, "synth-orig-$label.jpg")
                Images.saveJpeg(frame, origTmp)
                val nearFull = floatArrayOf(4f, 4f, frameW - 5f, 4f, frameW - 5f, frameH - 5f, 4f, frameH - 5f)
                val redundantCrop = ScanPipeline.crop(frame, nearFull)
                val seeded = try {
                    repo.importPageBitmap(
                        documentId = docId,
                        bitmap = redundantCrop,
                        detected = true,
                        original = origTmp,
                        autoCorners = nearFull,
                        refinedCorners = nearFull,
                        imageWidth = frameW,
                        imageHeight = frameH,
                    )
                } finally {
                    if (redundantCrop !== frame) redundantCrop.recycle()
                    origTmp.delete()
                }

                val (_, dialogMsg) = exerciseSavedPageRedetectUi(
                    docTitle = title,
                    screenshotPrefix = proofDir?.let { "${it.absolutePath}/$label" },
                )
                assertEquals("Crop updated from the kept photo.", dialogMsg)

                val updated = repo.getPage(seeded.id)!!
                assertNotEquals("Saved page file must be replaced on re-detect ($label)", seeded.filePath, updated.filePath)
                val (afterW, afterH) = Images.bounds(File(updated.filePath))!!
                assertTrue(
                    "Saved-page re-detect ($label) should crop width tightly (<55% of $frameW), got ${afterW}x${afterH}",
                    afterW in (0.25 * frameW).roundToInt()..(0.55 * frameW).roundToInt(),
                )
                assertTrue(
                    "Saved-page re-detect ($label) should crop height (<85% of $frameH), got ${afterW}x${afterH}",
                    afterH in (0.50 * frameH).roundToInt()..(0.85 * frameH).roundToInt(),
                )
            } finally {
                repo.deleteDocument(docId)
            }
        } finally {
            frame.recycle()
        }
    }

    private fun exerciseSavedPageRedetectUi(docTitle: String, screenshotPrefix: String?): Pair<String, String> {
        device.executeShellCommand("am start -f 0x10008000 -n ${context.packageName}/.MainActivity")
        val docObj = device.wait(Until.findObject(By.text(docTitle)), 10_000)
            ?: error("Document not visible in library: $docTitle")
        docObj.click()

        val pageTile = device.wait(Until.findObject(By.text("Page 1")), 10_000)
            ?: error("Page 1 tile not visible in document screen")
        screenshotPrefix?.let { snap("${it}_01_document.png") }
        pageTile.click()

        val redetectBtn = device.wait(Until.findObject(By.desc("Re-detect corners")), 10_000)
            ?: error("Re-detect corners action not visible on Edit page")
        assertNotNull("Scanned page preview should finish decoding", device.wait(Until.findObject(By.desc("Scanned page")), 10_000))
        device.waitForIdle()
        screenshotPrefix?.let { snap("${it}_02_edit_before.png") }

        redetectBtn.click()
        val titleObj = device.wait(Until.findObject(By.text("Corners re-detected")), 15_000)
            ?: error("Corners re-detected dialog did not appear")
        device.waitForIdle()
        val msgObj = device.findObject(By.textContains("crop"))
            ?: device.findObject(By.textContains("Crop"))
            ?: error("Dialog body text missing")
        val titleText = titleObj.text
        val bodyText = msgObj.text
        screenshotPrefix?.let { snap("${it}_03_redetect_dialog.png") }

        val okBtn = device.findObject(By.text("OK")) ?: error("OK button missing")
        okBtn.click()
        assertTrue(device.wait(Until.gone(By.text("Corners re-detected")), 10_000))
        assertNotNull("Updated scanned page preview should finish decoding", device.wait(Until.findObject(By.desc("Scanned page")), 10_000))
        Thread.sleep(200)
        screenshotPrefix?.let { snap("${it}_04_edit_after.png") }
        return titleText to bodyText
    }

    private suspend fun exerciseCaptureJourney(raw: Bitmap, destCropCopy: File): JSONObject {
        val store = ViewModelStore()
        val vm = withContext(Dispatchers.Main) {
            ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                        BatchScanViewModel(null, repo, container.settings, context.applicationContext) as T
                },
            )[BatchScanViewModel::class.java]
        }
        var createdDocId: Long? = null
        try {
            // 1. Feed live viewfinder analysis frame (960x1280 upright, matching CameraX 1280x720 selector)
            val analysisScale = 1280f / maxOf(raw.width, raw.height)
            val analysisW = (raw.width * analysisScale).roundToInt().coerceAtLeast(1)
            val analysisH = (raw.height * analysisScale).roundToInt().coerceAtLeast(1)
            val analysisBmp = Bitmap.createScaledBitmap(raw, analysisW, analysisH, true)
                .copy(Bitmap.Config.ARGB_8888, false)
            vm.onAnalysisFrame(analysisBmp, nowElapsed = 10_000L)
            withTimeout(15_000L) {
                while (vm.detection.value == null) delay(50)
            }
            val liveDet = vm.detection.value

            // 2. Capture full-resolution still
            val stillCopy = raw.copy(Bitmap.Config.ARGB_8888, false)
            withContext(Dispatchers.Main) { vm.onStillCaptured(stillCopy) }
            withTimeout(15_000L) {
                while (vm.pages.value.isEmpty() || vm.savingCapture.value) delay(50)
            }

            // 3. Stop capture -> enter Review phase (triggers CaptureRefine.refine)
            withContext(Dispatchers.Main) { vm.stop() }
            withTimeout(20_000L) {
                while (vm.pages.value.first().refinedQuad == null) delay(50)
            }
            val reviewed = vm.pages.value.first()

            // 4. Save batch into repository
            val latch = CountDownLatch(1)
            var savedDoc = -1L
            var addedCount = 0
            var failedCount = 0
            withContext(Dispatchers.Main) {
                vm.save { docId, added, failed ->
                    savedDoc = docId
                    addedCount = added
                    failedCount = failed
                    latch.countDown()
                }
            }
            assertTrue("Timed out waiting for BatchScanViewModel.save", latch.await(25, TimeUnit.SECONDS))
            createdDocId = savedDoc.takeIf { it > 0 }
            assertEquals(1, addedCount)
            assertEquals(0, failedCount)

            val savedPages = repo.getPages(savedDoc)
            assertEquals(1, savedPages.size)
            val savedPage = savedPages.first()
            val (savedW, savedH) = Images.bounds(File(savedPage.filePath)) ?: (0 to 0)
            File(savedPage.filePath).copyTo(destCropCopy, overwrite = true)

            return JSONObject()
                .put("liveQuad", liveDet?.quad?.toJsonArray() ?: JSONObject.NULL)
                .put("liveFrameW", liveDet?.frameWidth ?: 0)
                .put("liveFrameH", liveDet?.frameHeight ?: 0)
                .put("reviewRefinedQuad", reviewed.refinedQuad?.toJsonArray() ?: JSONObject.NULL)
                .put("reviewNeedsCheck", reviewed.needsCheck)
                .put("savedW", savedW)
                .put("savedH", savedH)
                .put("autoCorners", savedPage.autoCorners ?: JSONObject.NULL)
                .put("refinedCorners", savedPage.refinedCorners ?: JSONObject.NULL)
        } finally {
            withContext(Dispatchers.Main) { store.clear() }
            createdDocId?.let { repo.deleteDocument(it) }
        }
    }

    private fun snap(absPath: String) {
        val f = File(absPath)
        f.parentFile?.mkdirs()
        device.waitForIdle()
        device.takeScreenshot(f)
    }

    /**
     * Synthetic pale receipt on a pale warm table with dark foreign clutter at the corner
     * (keeping frame paperness < 0.85, like a real desk with a cable/laptop corner).
     * When [sparseBack] is true, draws sparse handwritten-style strokes at the top,
     * a signature scribble at mid-page, and a faint bleed-through block near the bottom
     * with smooth blank paper gaps in between (matching the back of a receipt).
     */
    private fun syntheticReceiptOnWarmTable(sparseBack: Boolean): Bitmap {
        val w = 1000
        val h = 1400
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.rgb(214, 200, 182))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Dark laptop/cable corner at bottom-right and top-right so scene paperness < 0.85
        paint.color = Color.rgb(42, 42, 45)
        canvas.drawRect(880f, 1120f, 1000f, 1400f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 14f
        canvas.drawArc(860f, 80f, 1120f, 520f, 90f, 180f, false, paint)

        // Pale receipt sheet [330..690, 200..1190] — no Canny-visible border, matching real pale-on-pale receipts
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(221, 209, 192)
        canvas.drawRect(330f, 200f, 690f, 1190f, paint)

        if (!sparseBack) {
            paint.color = Color.rgb(40, 40, 40)
            paint.strokeWidth = 3f
            for (y in 260..1130 step 24) {
                canvas.drawLine(365f, y.toFloat(), 655f - (y % 5) * 16f, y.toFloat(), paint)
            }
        } else {
            // Wide top handwritten notes, narrow center signature + bleed-through column, wide footer
            // -> connected texture component with large smooth paper margins inside its box (fill ~0.55 < 0.85)
            paint.color = Color.rgb(65, 80, 125)
            paint.strokeWidth = 3f
            for (y in 260..410 step 30) {
                canvas.drawLine(365f, y.toFloat(), 655f - (y % 3) * 15f, y.toFloat(), paint)
            }
            for (y in 440..1040 step 30) {
                canvas.drawLine(450f, y.toFloat(), 570f, y.toFloat(), paint)
            }
            paint.color = Color.rgb(155, 145, 132)
            for (y in 1070..1130 step 30) {
                canvas.drawLine(365f, y.toFloat(), 655f, y.toFloat(), paint)
            }
        }
        return image
    }

    private fun syntheticCroppedReceipt(): Bitmap {
        val image = Bitmap.createBitmap(500, 960, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.rgb(232, 228, 222))
        val paint = Paint()
        paint.color = Color.rgb(45, 45, 45)
        paint.strokeWidth = 3f
        for (y in 70..890 step 28) {
            canvas.drawLine(45f, y.toFloat(), 450f - (y % 4) * 20f, y.toFloat(), paint)
        }
        return image
    }

    private fun JSONArray.toFloatArray(): FloatArray =
        FloatArray(length()) { idx -> getDouble(idx).toFloat() }

    private fun FloatArray.toJsonArray(): JSONArray =
        JSONArray().also { arr -> forEach { v -> arr.put((v * 10f).roundToInt() / 10.0) } }

    private fun FloatArray.coerceIntoFrame(w: Int, h: Int): FloatArray =
        FloatArray(size) { i ->
            val limit = (if (i % 2 == 0) w else h) - 1f
            this[i].coerceIn(0f, limit)
        }
}
