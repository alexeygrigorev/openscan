package io.github.alexeygrigorev.openscan.data

import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import io.github.alexeygrigorev.openscan.scan.FeedbackUploader
import io.github.alexeygrigorev.openscan.scan.Images
import io.github.alexeygrigorev.openscan.scan.ManualCorners
import io.github.alexeygrigorev.openscan.scan.PageCorners
import io.github.alexeygrigorev.openscan.scan.PageImporter
import io.github.alexeygrigorev.openscan.scan.PageRedetect
import io.github.alexeygrigorev.openscan.scan.ScanPipeline
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * All document/page state changes go through here: the database rows and the
 * private-storage files always move together.
 */
class DocumentsRepository(
    private val dao: OpenScanDao,
    private val files: DocumentFiles,
    private val importer: PageImporter,
    private val feedbackUploader: FeedbackUploader,
) {

    fun observeDocuments(): Flow<List<DocumentSummary>> = dao.observeDocuments()
    fun observeDocument(id: Long): Flow<DocumentEntity?> = dao.observeDocument(id)
    fun observePages(documentId: Long): Flow<List<PageEntity>> = dao.observePages(documentId)

    suspend fun createDocument(title: String = defaultTitle()): Long =
        dao.insertDocument(
            DocumentEntity(title = title, createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis())
        )

    /**
     * Imports one page. [detected] marks scanner captures whose document
     * bounds were detected on-device (gallery imports are "manual"); it only
     * annotates the opt-in telemetry upload, never the import itself.
     * [autoCorners]/[refinedCorners]/[userCorners] are the training/eval
     * corner triple in the [imageWidth]×[imageHeight] coordinate space
     * (nulls when unknown); dims are 0 when unknown.
     */
    suspend fun importPage(
        documentId: Long,
        source: Uri,
        detected: Boolean = false,
        autoCorners: FloatArray? = null,
        refinedCorners: FloatArray? = null,
        userCorners: FloatArray? = null,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
    ): PageEntity = withContext(Dispatchers.IO) {
        val position = dao.getPages(documentId).size
        val file = files.pageFile(documentId)
        importer.import(source, file)
        val page = PageEntity(
            documentId = documentId,
            position = position,
            filePath = file.absolutePath,
            createdAt = System.currentTimeMillis(),
            autoCorners = PageCorners.encode(autoCorners),
            refinedCorners = PageCorners.encode(refinedCorners),
            userCorners = PageCorners.encode(userCorners),
            cornerSchema = cornerSchemaFor(autoCorners, refinedCorners, userCorners),
            imageWidth = imageWidth.takeIf { hasCorners(autoCorners, refinedCorners, userCorners) },
            imageHeight = imageHeight.takeIf { hasCorners(autoCorners, refinedCorners, userCorners) },
        )
        val id = dao.insertPage(page)
        dao.touchDocument(documentId, System.currentTimeMillis())
        // Opt-in telemetry: durable enqueue, best-effort; never blocks or
        // fails this import. The uploader no-ops unless the toggle is on.
        feedbackUploader.enqueuePage(
            pageJpeg = file,
            detected = detected,
            autoCorners = autoCorners,
            refinedCorners = refinedCorners,
            userCorners = userCorners,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            filterId = null,
            pageId = id,
            documentId = documentId,
        )
        page.copy(id = id)
    }

    suspend fun getDocument(id: Long): DocumentEntity? = dao.getDocument(id)
    suspend fun getPages(documentId: Long): List<PageEntity> = dao.getPages(documentId)
    suspend fun getPage(id: Long): PageEntity? = dao.getPage(id)

    /**
     * Imports an already-processed page (the foss batch capture saves the
     * perspective-warped bitmap directly, skipping a decode/re-encode
     * round trip). Same contract as [importPage]: [detected] only annotates
     * the opt-in telemetry upload. [original], when given, is the unprocessed
     * camera frame the bitmap was cropped from; it is kept next to the page
     * (keyed by page id) so the crop can be redone or the capture shared for
     * debugging later. Keeping it is best-effort: a failed copy never fails
     * the import.
     */
    suspend fun importPageBitmap(
        documentId: Long,
        bitmap: Bitmap,
        detected: Boolean = false,
        original: File? = null,
        autoCorners: FloatArray? = null,
        refinedCorners: FloatArray? = null,
        userCorners: FloatArray? = null,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
    ): PageEntity =
        withContext(Dispatchers.IO) {
            val position = dao.getPages(documentId).size
            val file = files.pageFile(documentId)
            Images.saveJpeg(bitmap, file)
            val page = PageEntity(
                documentId = documentId,
                position = position,
                filePath = file.absolutePath,
                createdAt = System.currentTimeMillis(),
                autoCorners = PageCorners.encode(autoCorners),
                refinedCorners = PageCorners.encode(refinedCorners),
                userCorners = PageCorners.encode(userCorners),
                cornerSchema = cornerSchemaFor(autoCorners, refinedCorners, userCorners),
                imageWidth = imageWidth.takeIf { hasCorners(autoCorners, refinedCorners, userCorners) },
                imageHeight = imageHeight.takeIf { hasCorners(autoCorners, refinedCorners, userCorners) },
            )
            val id = dao.insertPage(page)
            original?.takeIf { it.exists() }?.let { source ->
                runCatching { source.copyTo(files.originalFile(documentId, id), overwrite = false) }
            }
            dao.touchDocument(documentId, System.currentTimeMillis())
            // Opt-in telemetry: durable enqueue, best-effort; never blocks or
            // fails this import. The uploader no-ops unless the toggle is on.
            feedbackUploader.enqueuePage(
                pageJpeg = file,
                detected = detected,
                autoCorners = autoCorners,
                refinedCorners = refinedCorners,
                userCorners = userCorners,
                imageWidth = imageWidth,
                imageHeight = imageHeight,
                filterId = null,
                pageId = id,
                documentId = documentId,
            )
            page.copy(id = id)
        }

    /** Updates the stored corner triple for a page (re-crop / re-edit). */
    suspend fun setPageCorners(
        pageId: Long,
        autoCorners: FloatArray?,
        refinedCorners: FloatArray?,
        userCorners: FloatArray?,
        imageWidth: Int,
        imageHeight: Int,
    ) {
        dao.setPageCorners(
            id = pageId,
            auto = PageCorners.encode(autoCorners),
            refined = PageCorners.encode(refinedCorners),
            user = PageCorners.encode(userCorners),
            schema = cornerSchemaFor(autoCorners, refinedCorners, userCorners),
            width = imageWidth,
            height = imageHeight,
        )
    }

    suspend fun setPageFilter(pageId: Long, filterId: String?) {
        dao.setPageFilter(pageId, filterId)
    }

    suspend fun setDocumentFilter(documentId: Long, filterId: String?) {
        dao.setDocumentFilter(documentId, filterId)
    }

    /** Visible upload status for Settings (item 0). */
    fun observeUploads(): Flow<List<UploadEntry>> = dao.observeUploads()

    fun observeUploadStats(): Flow<io.github.alexeygrigorev.openscan.scan.UploadStats> =
        dao.observeUploads().map { io.github.alexeygrigorev.openscan.scan.UploadStats.from(it) }

    /** Manual retry of failed/queued uploads from Settings. */
    fun retryUploads() {
        feedbackUploader.retryNow()
    }

    /** Debug-archive upload into the developer-share queue (item 1). */
    suspend fun enqueueArchive(archiveZip: File, documentId: Long?) {
        feedbackUploader.enqueueArchive(archiveZip, documentId)
    }

    /** Flushes due uploads (app start, toggle re-enabled). */
    fun flushUploads() {
        feedbackUploader.drain()
    }

    suspend fun renameDocument(id: Long, title: String) {
        dao.renameDocument(id, title.trim().ifEmpty { defaultTitle() }, System.currentTimeMillis())
    }

    suspend fun deleteDocument(id: Long) {
        dao.deleteDocument(id) // pages cascade
        files.deleteDocumentFiles(id)
    }

    suspend fun deletePage(page: PageEntity) {
        dao.deletePage(page.id)
        files.deletePageFile(page.filePath)
        files.deleteOriginalFile(page.documentId, page.id)
        dao.touchDocument(page.documentId, System.currentTimeMillis())
    }

    /**
     * Moves a page [delta] slots in the document (−1 = up, +1 = down) and
     * persists the full re-indexed order.
     */
    suspend fun movePage(page: PageEntity, delta: Int) {
        val current = dao.getPages(page.documentId)
        val updated = PageOrdering.move(current, page.id, delta)
        if (updated == current) return
        dao.persistPageOrder(updated)
        dao.touchDocument(page.documentId, System.currentTimeMillis())
    }

    /** Bakes a 90° clockwise rotation into the stored page JPEG. */
    suspend fun rotatePage(page: PageEntity) = withContext(Dispatchers.IO) {
        val source = files.pageFile(page.filePath)
        val bitmap = Images.decodeScaled(source, maxDim = 2600)
            ?: return@withContext
        val matrix = Matrix().apply { postRotate(90f) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        val dest = files.pageFile(page.documentId)
        Images.saveJpeg(rotated, dest)
        val original = files.originalFile(page.documentId, page.id)
        var geometryWidth = rotated.width
        var geometryHeight = rotated.height
        var auto: String? = null
        var refined: String? = null
        var user: String? = null
        if (original.exists()) {
            val full = Images.decodeScaled(original, 3200)
                ?: error("Cannot decode original image")
            val turned = Bitmap.createBitmap(full, 0, 0, full.width, full.height, matrix, true)
            try {
                geometryWidth = turned.width
                geometryHeight = turned.height
                fun turn(raw: String?): String? {
                    if ((page.imageWidth ?: 0) <= 0 || (page.imageHeight ?: 0) <= 0) return null
                    val q = PageCorners.decode(raw) ?: return null
                    val scaled = ManualCorners.scale(
                        q, page.imageWidth!!, page.imageHeight!!, full.width, full.height,
                    )
                    // New TL = old BL, new TR = old TL, and so on.
                    return PageCorners.encode(FloatArray(8) { i ->
                        val old = ((i / 2 + 3) % 4) * 2
                        if (i % 2 == 0) full.height - 1f - scaled[old + 1] else scaled[old]
                    })
                }
                auto = turn(page.autoCorners)
                refined = turn(page.refinedCorners)
                user = turn(page.userCorners)
                val temporary = File(original.parentFile, "${page.id}-rotating.jpg")
                Images.saveJpeg(turned, temporary)
                Files.move(temporary.toPath(), original.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                if (turned !== full) turned.recycle()
                full.recycle()
            }
        }
        if (rotated !== bitmap) bitmap.recycle()
        rotated.recycle()
        dao.saveCrop(page.id, dest.absolutePath, auto, refined, user,
            if (auto != null || refined != null || user != null) PageCorners.SCHEMA_VERSION else null,
            geometryWidth, geometryHeight, false)
        files.deletePageFile(page.filePath)
        dao.touchDocument(page.documentId, System.currentTimeMillis())
    }

    companion object {
        fun defaultTitle(): String =
            SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date())

        /** Schema marker for the stored corner triple: null when all three are null. */
        private fun hasCorners(vararg quads: FloatArray?): Boolean = quads.any { it != null }

        /** Corner-format version marker: null when there is nothing to version. */
        fun cornerSchemaFor(vararg quads: FloatArray?): Int? =
            if (quads.any { it != null }) {
                PageCorners.SCHEMA_VERSION
            } else {
                null
            }
    }

    data class CornerEditSource(
        val bitmap: Bitmap,
        val quad: FloatArray,
        val usedStoredPage: Boolean,
    )

    /** Loads the same source and coordinate space that saving will use. */
    suspend fun loadCornerEditor(pageId: Long): CornerEditSource = withContext(Dispatchers.IO) {
        val page = dao.getPage(pageId) ?: error("Page not found")
        val original = files.originalFile(page.documentId, pageId).takeIf { it.exists() }
        val bitmap = Images.decodeScaled(
            original ?: File(page.filePath), 3200,
        ) ?: error("Cannot decode page image")
        val stored = if (original != null) {
            PageCorners.decode(page.userCorners)
                ?: PageCorners.decode(page.refinedCorners)
                ?: PageCorners.decode(page.autoCorners)
        } else null
        val quad = if (stored != null && (page.imageWidth ?: 0) > 0 && (page.imageHeight ?: 0) > 0) {
            ManualCorners.scale(
                stored, page.imageWidth!!, page.imageHeight!!, bitmap.width, bitmap.height,
            ).also { q ->
                for (i in q.indices) q[i] = q[i].coerceIn(
                    0f, (if (i % 2 == 0) bitmap.width else bitmap.height).toFloat() - 1,
                )
            }
        } else ManualCorners.fullFrame(bitmap.width, bitmap.height)
        CornerEditSource(bitmap, quad, original == null)
    }

    /** Applies the editor's exact quad; keeps the source so further edits are reversible. */
    suspend fun applyManualCorners(pageId: Long, quad: FloatArray, width: Int, height: Int) =
        withContext(Dispatchers.IO) {
            require(ManualCorners.valid(quad, width, height)) {
                "Keep all four corners inside the photo without crossing the edges."
            }
            val page = dao.getPage(pageId) ?: error("Page not found")
            val original = files.originalFile(page.documentId, pageId)
            val hadOriginal = original.exists()
            if (!hadOriginal) File(page.filePath).copyTo(original)
            val source = Images.decodeScaled(original, 3200)
                ?: error("Cannot decode source image")
            try {
                check(source.width == width && source.height == height) { "Source changed; reopen the editor." }
                val cropped = ScanPipeline.crop(source, quad)
                val dest = files.pageFile(page.documentId)
                try {
                    Images.saveJpeg(cropped, dest)
                } finally {
                    if (cropped !== source) cropped.recycle()
                }
                fun scaled(raw: String?): String? {
                    if (!hadOriginal || (page.imageWidth ?: 0) <= 0 || (page.imageHeight ?: 0) <= 0) return null
                    val q = PageCorners.decode(raw) ?: return null
                    return PageCorners.encode(
                        ManualCorners.scale(
                            q, page.imageWidth!!, page.imageHeight!!, width, height,
                        ),
                    )
                }
                dao.saveCrop(
                    pageId, dest.absolutePath, scaled(page.autoCorners), scaled(page.refinedCorners),
                    PageCorners.encode(quad),
                    PageCorners.SCHEMA_VERSION, width, height, false,
                )
                dao.touchDocument(page.documentId, System.currentTimeMillis())
                files.deletePageFile(page.filePath)
            } finally {
                source.recycle()
            }
        }

    /** Outcome of a single-page re-detect (item 11). */
    data class RedetectOutcome(
        val cropChanged: Boolean,
        val needsCheck: Boolean,
        val usedStoredPage: Boolean,
    )

    /** Outcome of a whole-document re-detect (item 11). */
    data class RedetectSummary(
        val attempted: Int,
        val cropsChanged: Int,
        val flagged: Int,
        val failed: Int,
        val usedStoredPage: Int,
    )

    /**
     * Re-runs the current detection + refinement over a saved page (item 11):
     * over the kept original frame when present, otherwise over the stored
     * page itself (older versions, play flavor, gallery imports and
     * keep-originals-off rows have no originals). Re-warps on a genuine
     * plausible crop, otherwise keeps the crop and records the fresh corners.
     * Never throws: failures surface as [RedetectOutcome] via exception —
     * callers show them, nothing is half-written.
     */
    suspend fun redetectPage(pageId: Long): RedetectOutcome = withContext(Dispatchers.IO) {
        val page = dao.getPage(pageId) ?: error("Page not found")
        val original = files.originalFile(page.documentId, pageId).takeIf { it.exists() }
        val sourceFile = original ?: File(page.filePath)
        val source = Images.decodeScaled(
            sourceFile, PageRedetect.REDETECT_MAX_DIM
        ) ?: error("Cannot decode page image")
        if (original == null) sourceFile.copyTo(files.originalFile(page.documentId, pageId))
        try {
            val result = PageRedetect.redetect(source)
            val warped = result.bitmap
            if (warped != null) {
                val dest = files.pageFile(page.documentId)
                Images.saveJpeg(warped, dest)
                if (warped !== source) warped.recycle()
                source.recycle()
                dao.setPageFile(pageId, dest.absolutePath)
                files.deletePageFile(page.filePath)
            } else {
                source.recycle()
            }
            dao.setPageCorners(
                id = pageId,
                auto = PageCorners.encode(result.auto),
                refined = PageCorners.encode(result.refined),
                user = null,
                schema = cornerSchemaFor(result.auto, result.refined, null),
                width = result.width,
                height = result.height,
            )
            dao.setNeedsCheck(pageId, result.needsCheck)
            RedetectOutcome(
                cropChanged = result.cropChanged,
                needsCheck = result.needsCheck,
                usedStoredPage = original == null,
            )
        } catch (t: Throwable) {
            runCatching { source.recycle() }
            throw t
        }
    }

    /**
     * Re-detects every page of a document (item 11). Pages decode or fail
     * independently: one bad file never aborts the rest.
     */
    suspend fun redetectDocument(documentId: Long): RedetectSummary = withContext(Dispatchers.IO) {
        val pages = dao.getPages(documentId)
        var changed = 0
        var flagged = 0
        var failed = 0
        var stored = 0
        for (page in pages) {
            try {
                val outcome = redetectPage(page.id)
                if (outcome.cropChanged) changed++
                if (outcome.needsCheck) flagged++
                if (outcome.usedStoredPage) stored++
            } catch (_: Throwable) {
                failed++
            }
        }
        dao.touchDocument(documentId, System.currentTimeMillis())
        RedetectSummary(
            attempted = pages.size,
            cropsChanged = changed,
            flagged = flagged,
            failed = failed,
            usedStoredPage = stored,
        )
    }
}
