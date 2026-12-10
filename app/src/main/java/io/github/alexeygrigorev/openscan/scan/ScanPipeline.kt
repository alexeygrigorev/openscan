package io.github.alexeygrigorev.openscan.scan

import android.graphics.Bitmap
import android.graphics.Canvas
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The app's independently testable scan component: bitmap in → document quad
 * + perspective-warped bitmap out (picture in → scanned picture out).
 * Self-contained OpenCV-only detection/warping with no GMS dependency; used
 * by the androidTest eval benchmark (DocumentEvalBenchmark) to measure the
 * full pipeline geometry over a corpus of real document photos.
 */
object ScanPipeline {

    /** One scan: the detected document quad and the warped, cropped page bitmap. */
    data class ScanResult(val quad: FloatArray, val cropped: Bitmap)

    /**
     * Optional debug sink: when set, [QuadDetector.detect] reports its scored
     * candidate pool per photo (same fields as the Python twin's debug_pool),
     * plus the rescue decision and final quad. Test/eval tooling only —
     * null in production.
     */
    var quadDebugSink: ((List<Map<String, Any?>>) -> Unit)? = null

    /** Returns TL, TR, BR, BL corner coordinates in source-bitmap space, or null. */
    fun detectQuad(src: Bitmap): FloatArray? = QuadDetector.detect(src)

    /** Perspective-warps [src] through [quad] (TL, TR, BR, BL) into a rect bitmap. */
    fun crop(src: Bitmap, quad: FloatArray): Bitmap = Perspective.warpToRect(src, quad)

    /** Convenience: detect + crop, or null if no document is found. */
    fun scan(src: Bitmap): ScanResult? {
        val quad = detectQuad(src) ?: return null
        return ScanResult(quad, crop(src, quad))
    }
}

/** Paper-mask quad detection, self-contained so the benchmark needs no GMS and no native libs. */
private object QuadDetector {

    // Tuning constants mirror the offline Python harness (improved.py) 1:1.
    private const val WORK = 1000.0
    private val CANNY_SETS = listOf(40.0 to 120.0, 20.0 to 80.0, 70.0 to 180.0)
    private val CLAHE_SET = 30.0 to 90.0 // extra Canny set on contrast-normalized gray
    private const val MIN_AREA_FRAC = 0.012
    private const val SUPPORT_TAU = 0.30
    private const val PAPER_STRONG = 0.05 // paperness floor for crisp-edge quads (saturated
    // documents with sharply bordered edges still pass)
    private const val PAPER_WEAK = 0.40   // floor for quads without edge evidence
    private const val PAPERLESS_FLOOR = 0.12 // on scenes with no papery area at all
    private const val PAPERLESS_SCENE = 0.08 // (frame paperness below this) crisp-edge
    // quads must reach the higher floor — bright bands on paperless scenes
    // (pap ~0) are reads of texture, not documents
    private const val FRAME_AF_DAMP = 0.85
    private const val BIG_AF = 0.88       // quads at least this big with weak edge support
    private const val BIG_AF_DAMP = 0.25  // are damped: bright desk merged with the document
    private const val PAP_FILL_FLOOR = 0.85 // paperish candidates (pap >= floor, sup >= 0.35)
    // get fill = max(fill, pap) — a quad full of paper is trusted on
    // containment even when its edge contour is sparse
    private const val SLIVER_AF = 0.10    // winners smaller than this on papery borders
    // are promoted to the frame
    private const val RESCUE_AF = 0.10    // winners smaller than this (or merged
    // near-full-frame quads with no boundary evidence) trigger the texture rescue
    private const val FRAME_PAP_MAX = 0.85 // a frame-wide winner below this paperness holds
    // foreign objects, so it is not a full-bleed page
    private const val COMPACT_TEXTURE_AF_MIN = 0.12 // a texture blob promoted over such a
    private const val COMPACT_TEXTURE_AF_MAX = 0.65 // frame winner must be document-sized,
    private const val COMPACT_TEXTURE_FILL = 0.50   // non-ragged (sparse handwriting/backs leave
    // smooth paper gaps inside the texture mask, down to TEXTURE_MIN_FILL),
    private const val COMPACT_TEXTURE_PAP = 0.75    // and papery across its squared box
    private const val COMPACT_BOX_MAX_GROWTH = 1.35
    private const val TEXTURE_WIN = 17      // local-std window (px)
    private const val TEXTURE_STD_THRESH = 3.0 // gray std-dev over the window that
    // counts as textured (ruled lines ≈ 2–6, text/crumple folds ≫; smooth desk < 1)
    private const val TEXTURE_MIN_FRAC = 0.02 // texture components below this area
    // fraction are ignored
    private const val TEXTURE_MAX_COMPS = 3
    private const val TEXTURE_MIN_FILL = 0.5 // ragged multi-object merges are not documents
    private const val EXTEND_SUP_GATE = 0.45 // extension veto: only winners with
    // perimeter support >= this are eligible — v22 lowers 0.60 -> 0.45: a
    // medium-support winner (leaky mask hull, sup ~0.5) whose extension still
    // inflates area >= EXTEND_AREA_RATIO has walked past the true edge into
    // bright papery-looking background (sunlit couch), and the pre-extension
    // quad is the better read. Original boundary-complete-winner rationale and
    // the v20 0.65 -> 0.60 history: low-support partial reads are what
    // extension exists to repair, and mask-hull winners carry systematically
    // coarser support (ID card on a floral table, sup 0.62, grew 1.88x over
    // papery petals); all provenance scenes sit >= 0.83.
    private const val AMAX_BLOCK = 25 // v20: adaptive-local-mean mask — documents too
    private const val AMAX_C = 15     // dim/unevenly lit for the global bright mask are
    // still locally brighter than their surroundings (card shot indoors on a
    // patterned table); components of this mask are extra candidates
    private const val AMAX_MAX_COMPS = 2
    private const val EXTEND_AREA_RATIO = 1.8 // veto extension when it would grow a
    // boundary-complete winner by this factor: the quad already sits on its true
    // edge lines, so huge growth is annexed papery background (receipt on a
    // papery-looking table, card read merged with its desk)

    /** One scored proposal: quad + the evidence it was scored against. */
    private class Cand(
        val q: DoubleArray,
        val score: Double,
        val pap: Double,
        val af: Double,
        val sup: Double,
        val fill: Double,
        val edgesIdx: Int,
        val texture: Boolean = false,
        val src: String = "",
    )

    /** Returns TL, TR, BR, BL corner coordinates in source-bitmap space, or null. */
    fun detect(src: Bitmap): FloatArray? {
        if (!OpenCVLoader.initLocal()) error("OpenCV native library failed to load")
        val dbg = if (ScanPipeline.quadDebugSink != null) ArrayList<Map<String, Any?>>() else null
        val rgba = Mat()
        org.opencv.android.Utils.bitmapToMat(src, rgba)
        val scale = WORK / maxOf(src.width, src.height)
        val small = Mat()
        // round-half-even keeps the work size identical to the Python harness
        Imgproc.resize(
            rgba, small,
            Size(halfEven(src.width * scale), halfEven(src.height * scale)),
            0.0, 0.0, Imgproc.INTER_AREA,
        )
        rgba.release()
        val gray = Mat()
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
        val hsv = Mat()
        val rgb = Mat()
        Imgproc.cvtColor(small, rgb, Imgproc.COLOR_RGBA2RGB)
        Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)
        rgb.release()

        val sh = small.rows()
        val sw = small.cols()
        val frameArea = sw.toDouble() * sh
        val frameQ = doubleArrayOf(
            0.0, 0.0, sw - 1.0, 0.0, sw - 1.0, sh - 1.0, 0.0, sh - 1.0,
        )
        // Paperness of the whole scene: drives the paperless-scene paperness
        // floor in add() (improved.py computes the same value once per photo).
        val scenePap = paperishScore(frameQ, hsv)

        // Raw + dilated edges per Canny set: raw for refinement, dilated for
        // support sampling (band = 3 px). The last pass runs Canny on
        // contrast-normalized gray (CLAHE) so washed-out scenes still yield
        // document-boundary edges.
        val grayC = Mat()
        Imgproc.createCLAHE(3.0, Size(8.0, 8.0)).apply(gray, grayC)
        val passes = ArrayList<Triple<Double, Double, Mat>>(CANNY_SETS.size + 1)
        for (set in CANNY_SETS) passes.add(Triple(set.first, set.second, gray))
        passes.add(Triple(CLAHE_SET.first, CLAHE_SET.second, grayC))

        val rawEdges = arrayOfNulls<Mat>(passes.size)
        val dilEdges = arrayOfNulls<Mat>(passes.size)
        val cands = ArrayList<Cand>()

        for ((idx, pass) in passes.withIndex()) {
            val (lo, hi, src) = pass
            val edges = Mat()
            Imgproc.Canny(src, edges, lo, hi)
            Imgproc.dilate(edges, edges, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
            rawEdges[idx] = edges
            val dil = Mat()
            Imgproc.dilate(edges, dil, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0)))
            dilEdges[idx] = edges.let { dil }

            val contours = ArrayList<MatOfPoint>()
            Imgproc.findContours(edges, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for ((q, ca) in gatherCandidates(contours, frameArea)) {
                val qa = polyArea(q)
                if (qa <= 0.0) continue
                val sup = edgeSupport(q, dil)
                if (sup < 0.30) continue
                add(cands, q, min(1.0, ca / qa), sup, idx, frameQ, frameArea, scenePap, hsv, lastResort = false, dbg = dbg, src = "pass$idx")
            }
        }
        grayC.release()

        // Bright-paper mask: support is inherently weak (paper edges are exactly
        // the low-contrast case that motivated this path), so no support gate.
        paperMaskQuad(hsv, sw, sh)?.let { pm ->
            add(cands, pm, 1.0, edgeSupport(pm, dilEdges[0]!!), 0, frameQ, frameArea, scenePap, hsv, lastResort = false, dbg = dbg, src = "papermask")
        }

        // v21: neutral-bright mask. Paper is neutral (low saturation) while warm
        // backgrounds (beige couch, wood) are not even when equally bright — the
        // plain paper mask (S <= 90) merges the page with such backgrounds into a
        // near-frame hull. This stricter mask (V >= 155, S <= 55) isolates the
        // page there. Its hull must carry real boundary edges (sup >= 0.30):
        // a hull spanning page plus leaked bright background cuts through
        // texture-less couch that owns no edge line, and is dropped — on scenes
        // where bright couch patches pass the color test this gate is what keeps
        // the mask from electing a frame-sized non-document.
        neutralMaskQuad(hsv, sw, sh)?.let { qn0 ->
            val loIdx = CANNY_SETS.indices.minByOrNull { CANNY_SETS[it].first } ?: 0
            // v22: mask hulls inherit every bright blob the component touched
            // (sunlit couch strips are photometrically identical to paper); a
            // hull side with no edge evidence under it is pulled inward onto the
            // nearest strong edge line before the hull becomes a candidate.
            val qn = snapMaskQuad(qn0, rawEdges[loIdx]!!, sw, sh)
            val sn = edgeSupport(qn, dilEdges[0]!!)
            if (sn >= 0.30) {
                add(cands, qn, 1.0, sn, 0, frameQ, frameArea, scenePap, hsv, lastResort = false, dbg = dbg, src = "nmask")
            } else {
                dbg?.add(mapOf("rejected" to "nmask sup $sn < 0.30", "src" to "nmask"))
            }
        }

        // v20: adaptive-local-mean mask components — documents too dim or too
        // unevenly lit for the global bright mask (white card shot indoors on a
        // patterned table) are still locally brighter than their surroundings.
        // Same add() contract as the paper mask: fill 1.0, no support gate.
        val am = Mat()
        Imgproc.adaptiveThreshold(
            gray, am, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY,
            AMAX_BLOCK, AMAX_C.toDouble(),
        )
        Imgproc.morphologyEx(am, am, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
        val amContours = ArrayList<MatOfPoint>()
        Imgproc.findContours(am, amContours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        am.release()
        for ((ai, ac) in amContours.sortedByDescending { Imgproc.contourArea(it) }
            .take(AMAX_MAX_COMPS).withIndex()
        ) {
            if (Imgproc.contourArea(ac) < 0.04 * frameArea) break
            hullQuad(ac)?.let { qam ->
                add(cands, qam, 1.0, edgeSupport(qam, dilEdges[0]!!), 0, frameQ, frameArea, scenePap, hsv, lastResort = false, dbg = dbg, src = "amax$ai")
            }
        }

        // v20: internal-contour candidates — a document whose border touches
        // clutter merges with it in the RETR_EXTERNAL passes; its own closed
        // boundary survives as a RETR_LIST contour of a slightly fatter edge
        // map. Normal support gate applies: these must carry real boundary
        // evidence. Both the loosest pass and the first pass are mined:
        // low-contrast borders only close at low Canny thresholds.
        val edgesLoIdx = CANNY_SETS.indices.minByOrNull { CANNY_SETS[it].first } ?: 0
        val seenQ = HashSet<String>()
        for ((bi, baseIdx) in listOf(edgesLoIdx, 0).withIndex()) {
            var qi = 0
            for ((qil, fillIl) in innerListQuads(rawEdges[baseIdx]!!, frameArea, MIN_AREA_FRAC * 1.5)) {
                val key = qil.joinToString(",") { "%.1f".format(it) }
                if (!seenQ.add(key)) continue
                val supIl = edgeSupport(qil, dilEdges[baseIdx]!!)
                if (supIl >= 0.30) {
                    add(cands, qil, fillIl, supIl, baseIdx, frameQ, frameArea, scenePap, hsv, lastResort = false, dbg = dbg, src = "ilist${bi}_${qi}")
                }
                qi++
            }
        }

        // Last resort: minAreaRect of the dominant contour — only when the
        // contour actually fills its rect and looks like paper, otherwise it
        // is scattered edge junk (a person, a table-tennis player).
        rawEdges[0]?.let { bestEdges ->
            val contours0 = ArrayList<MatOfPoint>()
            Imgproc.findContours(bestEdges, contours0, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val big = contours0.maxByOrNull { Imgproc.contourArea(it) }
            if (big != null && Imgproc.contourArea(big) > 0.015 * frameArea) {
                val rot = Imgproc.minAreaRect(MatOfPoint2f(*big.toArray()))
                if (rot.size.width >= 1 && rot.size.height >= 1) {
                    val pts = Array(4) { org.opencv.core.Point() }
                    rot.points(pts)
                    val q = orderCorners(pts.map { it.x to it.y })
                    val qa = max(polyArea(q), 1e-6)
                    val fill = min(1.0, Imgproc.contourArea(big) / qa)
                    // Loose fill is fine — side extension grows the rect back
                    // over the paper, and the frame-promotion above handles
                    // sliver rects.
                    add(cands, q, fill, edgeSupport(q, dilEdges[0]!!), 0, frameQ, frameArea, scenePap, hsv, lastResort = true, dbg = dbg, src = "lastresort")
                }
            }
        }

        // Very last resort: the frame itself, but only when the photo borders
        // look like paper (document fills / overflows the frame).
        val framePaperish = frameIsPaperish(hsv, sw, sh)
        if (cands.isEmpty() && framePaperish) {
            add(cands, frameQ, 1.0, edgeSupport(frameQ, dilEdges[0]!!), 0, frameQ, frameArea, scenePap, hsv, lastResort = true, dbg = dbg, src = "frame")
        }

        if (cands.isEmpty()) {
            gray.release(); hsv.release()
            rawEdges.forEach { it?.release() }
            dilEdges.forEach { it?.release() }
            return null
        }
        cands.sortByDescending { it.score }
        var best = cands[0]
        // Texture rescue: a sliver winner or a merged near-full-frame quad with no
        // boundary evidence means the scene starved the edge pipeline (document on
        // a smooth uniform surface — white notebook on white desk, crumpled receipt
        // on a plain table). Such documents are the only papery-textured regions in
        // the frame even when their boundaries carry almost no contrast, so add
        // local-std texture-mask candidates and re-pick.
        if (best.af < RESCUE_AF || (best.af > 0.90 && best.sup < 0.20)) {
            dbg?.add(
                mapOf(
                    "rescue" to "fired",
                    "winner_af" to Math.round(best.af * 1000.0) / 1000.0,
                    "winner_sup" to Math.round(best.sup * 100.0) / 100.0,
                )
            )
            for ((q, fill) in textureMaskQuads(small, hsv, frameArea)) {
                add(
                    cands, q, fill, edgeSupport(q, dilEdges[0]!!), 0,
                    frameQ, frameArea, scenePap, hsv, lastResort = false, texture = true,
                    dbg = dbg, src = "texture",
                )
            }
            cands.sortByDescending { it.score }
            best = cands[0]
            // A merged frame-wide winner outranks the compact texture read on
            // scenes where the table is as pale as the paper (white receipt on
            // a white desk): the frame hull scores on area alone. When the
            // frame also holds foreign objects (pap < FRAME_PAP_MAX — a
            // full-bleed page is paper edge to edge) and a solid papery texture
            // blob exists, that blob is the document.
            if (!best.texture && best.af > 0.90 && best.sup < 0.20 && best.pap < FRAME_PAP_MAX) {
                cands.asSequence()
                    .filter {
                        it.texture && it.af in COMPACT_TEXTURE_AF_MIN..COMPACT_TEXTURE_AF_MAX &&
                            it.fill >= COMPACT_TEXTURE_FILL && it.pap >= COMPACT_TEXTURE_PAP
                    }
                    .mapNotNull { cand ->
                        // The hull's 4-vertex fit can cut a blank corner of the
                        // page (text-free receipt header); squaring restores it,
                        // while diagonal/ragged noise that balloons > 1.35x or
                        // annexes non-paper clutter in its box is rejected.
                        val box = boundingRect(cand.q, sw, sh) ?: return@mapNotNull null
                        if (paperishScore(box, hsv) < COMPACT_TEXTURE_PAP) return@mapNotNull null
                        cand to box
                    }
                    .maxByOrNull { (cand, _) -> cand.score }
                    ?.let { (compact, box) ->
                        dbg?.add(mapOf("promoted" to "compact texture over frame hull"))
                        best = Cand(
                            box, compact.score, compact.pap, polyArea(box) / frameArea,
                            compact.sup, compact.fill, 0, true, compact.src,
                        )
                    }
            }
        } else {
            dbg?.add(
                mapOf(
                    "rescue" to "not fired",
                    "winner_af" to Math.round(best.af * 1000.0) / 1000.0,
                    "winner_sup" to Math.round(best.sup * 100.0) / 100.0,
                )
            )
        }
        // t1245u-hard2: a sparse large contour (fill≪1) often latched onto an
        // interior edge — notebook spine/gutter (aa466bb3) or a text column —
        // while a solid paper/neutral-mask hull of the same page sits in the
        // pool at lower score (BIG_AF damp). Promote the solid hull when its
        // top/bottom stay within 8% of the sparse winner's: that recovers the
        // missing page without absorbing a paper-stack below a top-sheet read
        // (b3fc10ce, where papermask reaches frame-bottom past the top sheet).
        if (best.fill < 0.15 && best.af >= 0.55) {
            fun ySpan(q: DoubleArray): Pair<Double, Double> {
                var minY = q[1]; var maxY = q[1]
                for (i in 1..3) {
                    val y = q[2 * i + 1]
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                return minY to maxY
            }
            val (bMinY, bMaxY) = ySpan(best.q)
            val yTol = 0.08 * sh
            val solid = cands.firstOrNull { c ->
                c !== best &&
                    c.fill >= 0.95 && c.pap >= 0.85 &&
                    c.af >= 0.90 && c.af >= best.af + 0.04 &&
                    run {
                        val (cMinY, cMaxY) = ySpan(c.q)
                        kotlin.math.abs(cMaxY - bMaxY) <= yTol &&
                            kotlin.math.abs(cMinY - bMinY) <= yTol
                    }
            }
            if (solid != null) best = solid
        }
        val bestScore0 = best.score // the sliver test keeps using the original winner's score
        // v20: challengers from the new sources (ilist/amax) must refine to BETTER
        // boundary evidence than the incumbent before they may take over — a
        // papery dilated-contour challenger can look brighter yet refine worse
        // (a near-perfect read lost its election that way). Both quads are
        // refined with their own pass edges and judged on the first-pass map so
        // the comparison is like-for-like. Proven challenger sources (canny/
        // clahe/paper-mask) keep the unguarded switch.
        val incMean = sideSupports(
            refineQuad(best.q, rawEdges[best.edgesIdx]!!), rawEdges[0]!!,
        ).average()
        // Inner switch: a well-supported candidate nested inside the winner
        // that is much smaller and brighter is the document; the winner merely
        // covers its surroundings (card on a desk/keyboard).
        for (c in cands.drop(1)) {
            // v21: a solid, very papery inner (fill >= 0.95, pap >= 0.85) is
            // accepted down to sup 0.30 — a page held in hand has its boundary
            // evidence fragmented by the fingers, but its interior read is
            // unambiguous, while the outer winner covering hand + couch reads
            // clearly less papery.
            if (c.sup < 0.5 && !(c.fill >= 0.95 && c.pap >= 0.85 && c.sup >= 0.30)) continue
            if (c.af < 0.06 || c.af >= 0.85 * best.af) continue
            if (c.src.startsWith("ilist") || c.src.startsWith("amax")) {
                val ch = refineQuad(c.q, rawEdges[c.edgesIdx]!!)
                if (sideSupports(ch, rawEdges[0]!!).average() <= incMean) continue
            }
            if (c.pap <= best.pap + 0.02) continue
            if (containment(c.q, best.q) < 0.85) continue
            // A band-like inner (bbox min-dim < 25% of the frame's) is a read of
            // ruled lines or a text block, not a nested document (3-line band on
            // a full receipt).
            var minX = c.q[0]; var maxX = c.q[0]
            var minY = c.q[1]; var maxY = c.q[1]
            for (i in 1..3) {
                val x = c.q[2 * i]; val y = c.q[2 * i + 1]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            if (minOf(maxX - minX, maxY - minY) < 0.25 * minOf(sw.toDouble(), sh.toDouble())) continue
            // A strong winner (papery, well edge-aligned) is not dethroned by a
            // barely edge-aligned inner — that inner is a feature inside the
            // document (lottery box on a full-frame receipt).
            if (best.pap >= 0.85 && best.af >= 0.30 && c.af < 0.10) continue
            // t1245u: a large paperish page/notebook (af>=0.50) must not lose to
            // a mid-size nested text-block latch (e.g. 49e012af ~14% blob on an
            // open notebook). Require the inner to cover at least 40% of the
            // winner area before it may take over.
            if (best.pap >= 0.80 && best.af >= 0.50 && c.af < 0.40 * best.af) continue
            best = c
            break
        }
        // A tiny low-confidence winner on papery borders means the real document
        // is the frame (paper cut off by the photo edge) — e.g. a sliver along a
        // ruler on a full-frame page.
        if (!best.q.contentEquals(frameQ) && best.af < SLIVER_AF && bestScore0 < 1.0 && framePaperish) {
            best = Cand(frameQ, bestScore0, best.pap, 1.0, edgeSupport(frameQ, dilEdges[0]!!), best.fill, 0)
        }
        // A BIG winner with two or more sides cutting through open papery space
        // (no edge line along them) is a partial read of a frame-filling document
        // — e.g. a band across a full-bleed print or a ruler quad on a full page.
        // Texture-rescue winners are exempt: they only exist on scenes with no
        // usable edge evidence at all, where "the doc really fills the frame" is
        // unverifiable — and promoting to frame is the bug this path fixes.
        if (!best.q.contentEquals(frameQ) && best.af > 0.30 && !best.texture && framePaperish) {
            val sups = sideSupports(best.q, rawEdges[best.edgesIdx]!!)
            if (sups.count { it < 0.25 } >= 2) {
                best = Cand(frameQ, best.score, best.pap, 1.0, edgeSupport(frameQ, dilEdges[0]!!), best.fill, 0)
            }
        }
        var quad = best.q
        var extensionVetoed = false
        if (!best.texture) {
            // v21: refinement may not move a side off the paper. Line fitting
            // runs on all edge pixels near the side; when the true edge is
            // faint (bent pages, torn corners) a stronger foreign line near the
            // side (frame border, curled sheet edge) can capture the fit and
            // drag the side onto background — paperness then drops materially.
            // In that case keep the elected quad.
            val refined = refineQuad(quad, rawEdges[best.edgesIdx]!!)
            if (paperishScore(refined, hsv) >= paperishScore(quad, hsv) - 0.04) {
                quad = refined
            }
            // v19 extension veto: a winner elected with well-supported boundary
            // edges is boundary-complete; if growing it inflates the area hugely,
            // the growth walked past the true edge into papery background — keep
            // the pre-extension quad. Support is judged on the elected candidate
            // (best.sup): line-fit refinement can drag sides off the very edges
            // that won the election (crumpled receipt on a papery table).
            val pre = quad.copyOf()
            quad = extendSides(quad, hsv, rawEdges[best.edgesIdx]!!, sw, sh)
            if (best.sup >= EXTEND_SUP_GATE &&
                polyArea(quad) >= EXTEND_AREA_RATIO * max(polyArea(pre), 1e-6)
            ) {
                quad = pre
                extensionVetoed = true
            }
            // Same paperness guard for extension: growth walks only papery
            // pixels, so a material pap drop means the extended sides stopped
            // tracking the document (dragged across a gap onto foreign paper).
            if (!extensionVetoed &&
                paperishScore(quad, hsv) < paperishScore(pre, hsv) - 0.04
            ) {
                quad = pre
                extensionVetoed = true
            }
        }
        // t1245u-hard2: paper-stack / asymmetric frame-contact repair.
        // extendSides walks through papery lower sheets (stack) because the
        // "beyond is papery" internal-rule escape treats the top-sheet edge as
        // skippable. When exactly one bottom corner is pinned to the frame and
        // the other sits clearly inset, snap the frame-pinned corner up onto
        // the inset corner's y (b3fc10ce BL). Same for top / left / right.
        if (!best.texture) {
            quad = repairAsymmetricFrameContact(quad, hsv, sw, sh)
        }
        // t1245u-hard2: sparse large winners with an inset vertical side that
        // still has papery exterior (text-column latch on a full sheet) walk
        // that side outward through papery pixels to the true sheet edge.
        // Does not jump dark gutters (aa466bb3 is handled by the solid-hull
        // promotion above).
        if (!best.texture && best.fill < 0.15 && best.af >= 0.55) {
            quad = recoverPaperyInsetMargins(quad, hsv, sw, sh)
        }
        if (!best.texture) {
            dominantSheetQuad(hsv, gray, sw, sh)?.let { sheet ->
                // A neutral tabletop can share the sheet's color. A large
                // expansion still needs printing beyond the incumbent;
                // otherwise preserve the supported small-document read.
                if (polyArea(sheet) <= 1.4 * polyArea(quad) ||
                    hasFullSheetOutside(quad, hsv, rawEdges[1]!!)
                ) quad = sheet
            }
            if (best.fill < 0.15 && polyArea(quad) > 0.80 * frameArea) {
                frontSheetOfStack(quad, gray, hsv, sw, sh)?.let { sheet -> quad = sheet }
            }
        }
        // A printed table is not the page boundary. Only rescue to the frame
        // when a nearly continuous neutral sheet fills it. Small elected quads
        // also need printing outside them; a blank desk is insufficient.
        if (polyArea(quad) < 0.98 * frameArea && framePaperish &&
            hasFullSheetOutside(quad, hsv, rawEdges[1]!!, textureWinner = best.texture)
        ) {
            quad = frameQ.copyOf()
        }
        // A clipped open spread can fill the frame with paper on both sides
        // of its spine. Preserve the long bright fold instead of merging the
        // neighboring sheet or latching onto a block of printing.
        if (scenePap >= 0.55) {
            clippedSpreadSheet(gray, hsv, sw, sh)?.let { sheet -> quad = sheet }
        }
        // (texture-rescue winners skip refinement and side extension: the mask
        // outline is already the full blob, Canny edges are unreliable on these
        // scenes, and extension grows into the smooth-but-papery table — the
        // exact failure this path rescues.)
        gray.release()
        hsv.release()
        rawEdges.forEach { it?.release() }
        dilEdges.forEach { it?.release() }
        if (dbg != null) {
            dbg.add(
                mapOf(
                    "final" to quad.map { Math.round(it * 10.0) / 10.0 },
                    "texture_winner" to best.texture,
                    "extension_veto" to extensionVetoed,
                )
            )
            ScanPipeline.quadDebugSink?.invoke(dbg)
        }
        val pts = Array(4) { i -> (quad[2 * i] / scale) to (quad[2 * i + 1] / scale) }
        return FloatArray(8) { d -> if (d % 2 == 0) pts[d / 2].first.toFloat() else pts[d / 2].second.toFloat() }
    }

    /** Min-area rectangle around [q] (TL,TR,BR,BL), clamped into the frame; null when it would balloon. */
    private fun boundingRect(q: DoubleArray, sw: Int, sh: Int): DoubleArray? {
        val pts = MatOfPoint2f(*Array(4) { org.opencv.core.Point(q[2 * it], q[2 * it + 1]) })
        val rot = Imgproc.minAreaRect(pts)
        pts.release()
        if (rot.size.width < 1 || rot.size.height < 1) return null
        val boxPts = Array(4) { org.opencv.core.Point() }
        rot.points(boxPts)
        val box = orderCorners(boxPts.map { it.x.coerceIn(0.0, sw - 1.0) to it.y.coerceIn(0.0, sh - 1.0) })
        return if (polyArea(box) <= COMPACT_BOX_MAX_GROWTH * polyArea(q)) box else null
    }

    /** Python-like add(): paperness floors, desk-merge rejection, scoring. */
    private fun add(
        cands: ArrayList<Cand>,
        q: DoubleArray,
        fill: Double,
        sup: Double,
        edgesIdx: Int,
        frameQ: DoubleArray,
        frameArea: Double,
        scenePap: Double,
        hsv: Mat,
        lastResort: Boolean,
        texture: Boolean = false,
        dbg: MutableList<Map<String, Any?>>? = null,
        src: String = "",
    ) {
        val pap = paperishScore(q, hsv)
        var floor = if (sup >= 0.55) PAPER_STRONG else PAPER_WEAK
        if (sup >= 0.55 && scenePap < PAPERLESS_SCENE) floor = max(floor, PAPERLESS_FLOOR)
        if (pap < floor) {
            dbg?.add(mapOf("rejected" to "pap $pap < floor $floor", "src" to src))
            return
        }
        val af = polyArea(q) / frameArea
        if (!lastResort && af > 0.8 && pap < 0.5 && fill >= 0.99) { // mask merged the desk
            dbg?.add(mapOf("rejected" to "desk merge", "src" to src))
            return
        }
        var fillEff = fill
        if (pap >= PAP_FILL_FLOOR && sup >= 0.35) fillEff = max(fillEff, pap)
        var damp = if (q contentEquals frameQ) FRAME_AF_DAMP else 1.0
        if (af >= BIG_AF && !(sup >= 0.50 && pap >= 0.50)) damp *= BIG_AF_DAMP
        val score = af * damp * Math.pow(fillEff, 4.0) * (SUPPORT_TAU + sup) * (1.0 + 4.0 * pap)
        cands.add(Cand(q, score, pap, af, sup, fill, edgesIdx, texture, src))
        if (dbg != null) {
            var minX = q[0]; var maxX = q[0]; var minY = q[1]; var maxY = q[1]
            for (i in 1..3) {
                if (q[2 * i] < minX) minX = q[2 * i]
                if (q[2 * i] > maxX) maxX = q[2 * i]
                if (q[2 * i + 1] < minY) minY = q[2 * i + 1]
                if (q[2 * i + 1] > maxY) maxY = q[2 * i + 1]
            }
            dbg.add(
                mapOf(
                    "score" to Math.round(score * 10000.0) / 10000.0,
                    "af" to Math.round(af * 1000.0) / 1000.0,
                    "sup" to Math.round(sup * 100.0) / 100.0,
                    "pap" to Math.round(pap * 100.0) / 100.0,
                    "fill" to Math.round(fill * 100.0) / 100.0,
                    "bbox_pct" to listOf(
                        Math.round(minX / hsv.cols() * 100), Math.round(minY / hsv.rows() * 100),
                        Math.round(maxX / hsv.cols() * 100), Math.round(maxY / hsv.rows() * 100),
                    ),
                    "texture" to texture,
                    "src" to src,
                )
            )
        }
    }

    /** (quad, contour area) for every convex-quad contour plus minAreaRect boxes of big contours. */
    private fun gatherCandidates(
        contours: List<MatOfPoint>,
        frameArea: Double,
    ): List<Pair<DoubleArray, Double>> {
        val out = ArrayList<Pair<DoubleArray, Double>>()
        val big = contours.sortedByDescending { Imgproc.contourArea(it) }
        for (c in big) {
            val ca = Imgproc.contourArea(c)
            if (ca < MIN_AREA_FRAC * frameArea) break
            quadFromContour(c)?.let { out.add(it to ca) }
        }
        val seen = HashSet<String>()
        for (c in big) {
            val ca = Imgproc.contourArea(c)
            if (ca < MIN_AREA_FRAC * frameArea) break
            val rot = Imgproc.minAreaRect(MatOfPoint2f(*c.toArray()))
            if (rot.size.width < 1 || rot.size.height < 1) continue
            val pts = Array(4) { org.opencv.core.Point() }
            rot.points(pts)
            val box = orderCorners(pts.map { it.x to it.y })
            val key = box.joinToString(",") { "%.1f".format(it) }
            if (seen.add(key)) out.add(box to ca)
        }
        return out
    }

    /** First convex quad across approximation coarseness, else null. */
    private fun quadFromContour(contour: MatOfPoint): DoubleArray? {
        val pts = MatOfPoint2f(*contour.toArray())
        val peri = Imgproc.arcLength(pts, true)
        if (peri <= 0.0) return null
        for (eps in intArrayOf(1, 2, 3, 5, 8, 12)) {
            val approx = MatOfPoint2f()
            Imgproc.approxPolyDP(pts, approx, eps * 0.01 * peri, true)
            if (approx.total() == 4L && Imgproc.isContourConvex(MatOfPoint(*approx.toArray()))) {
                val q = orderCorners(approx.toArray().map { it.x to it.y })
                if (polyArea(q) > 0.0) return q
            }
        }
        return null
    }

    /** v20: convexHull -> 4-corner approx (else minAreaRect of the hull) of one
     *  contour. Used by the adaptive-mask source: hull, not raw contour, because
     *  the mask outline of a document can carry thin bright protrusions a 4-corner
     *  approx should ignore. */
    private fun hullQuad(contour: MatOfPoint): DoubleArray? {
        val hullIdx = MatOfInt()
        Imgproc.convexHull(contour, hullIdx)
        if (hullIdx.empty()) return null
        val contourPts = contour.toArray()
        val hullPts = hullIdx.toArray().map { contourPts[it] }.toTypedArray()
        if (hullPts.isEmpty()) return null
        val pts = MatOfPoint2f(*hullPts)
        val peri = Imgproc.arcLength(pts, true)
        if (peri <= 0.0) return null
        for (eps in intArrayOf(1, 2, 3, 5, 8)) {
            val approx = MatOfPoint2f()
            Imgproc.approxPolyDP(pts, approx, eps * 0.01 * peri, true)
            if (approx.total() <= 6L) {
                if (approx.total() == 4L) {
                    val q = orderCorners(approx.toArray().map { it.x to it.y })
                    if (polyArea(q) > 0.0) return q
                }
                break
            }
        }
        val rot = Imgproc.minAreaRect(pts)
        if (rot.size.width < 1 || rot.size.height < 1) return null
        val rp = Array(4) { org.opencv.core.Point() }
        rot.points(rp)
        val q = orderCorners(rp.map { it.x to it.y })
        return if (polyArea(q) > 0.0) q else null
    }

    /** v20: (quad, fill) for every RETR_LIST contour of a dilated copy of the
     *  edge map. A document border merged with touching clutter collapses into
     *  one giant RETR_EXTERNAL blob; the document's own closed boundary survives
     *  here as an internal contour of the fatter map. */
    private fun innerListQuads(
        edges: Mat,
        frameArea: Double,
        minAreaFrac: Double,
    ): List<Pair<DoubleArray, Double>> {
        val dil = Mat()
        Imgproc.dilate(edges, dil, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(dil, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        dil.release()
        val out = ArrayList<Pair<DoubleArray, Double>>()
        for (c in contours.sortedByDescending { Imgproc.contourArea(it) }) {
            val ca = Imgproc.contourArea(c)
            if (ca < minAreaFrac * frameArea) break
            val q = quadFromContour(c) ?: run {
                val rot = Imgproc.minAreaRect(MatOfPoint2f(*c.toArray()))
                if (rot.size.width < 1 || rot.size.height < 1) return@run null
                val pts = Array(4) { org.opencv.core.Point() }
                rot.points(pts)
                orderCorners(pts.map { it.x to it.y })
            }
            if (q != null && polyArea(q) > 0.0) {
                out.add(q to min(1.0, ca / polyArea(q)))
            }
        }
        return out
    }

    /** Fraction of sampled points along the quad's sides that sit on an edge pixel. */
    private fun edgeSupport(q: DoubleArray, dilEdges: Mat): Double {
        val samples = DoubleArray(12) { 0.08 + it * (0.92 - 0.08) / 11 }
        var hit = 0
        var total = 0
        val eh = dilEdges.rows()
        val ew = dilEdges.cols()
        val buf = ByteArray(1)
        for (side in 0 until 4) {
            val ax = q[2 * side]
            val ay = q[2 * side + 1]
            val j = (side + 1) % 4
            val bx = q[2 * j]
            val by = q[2 * j + 1]
            for (t in samples) {
                val xi = (ax + t * (bx - ax)).roundToInt()
                val yi = (ay + t * (by - ay)).roundToInt()
                if (xi in 0 until ew && yi in 0 until eh) {
                    total++
                    dilEdges.get(yi, xi, buf)
                    if (buf[0].toInt() != 0) hit++
                }
            }
        }
        return if (total == 0) 0.0 else hit.toDouble() / total
    }

    /**
     * Recover a dominant neutral sheet from its silhouette, before desk edges
     * or printed rules can capture the final corners. Require a single nearly
     * quadrilateral component covering most of the image. Concave unions need
     * a long foreground boundary; small documents retain the ordinary election.
     */
    private fun dominantSheetQuad(hsv: Mat, gray: Mat, sw: Int, sh: Int): DoubleArray? {
        val mask = Mat()
        Core.inRange(hsv, Scalar(0.0, 0.0, 120.0), Scalar(179.0, 35.0, 255.0), mask)
        val close = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        val open = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, close)
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, open)
        close.release(); open.release()
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_NONE)
        hierarchy.release(); mask.release()
        try {
            val contour = contours.maxByOrNull { Imgproc.contourArea(it) } ?: return null
            val area = Imgproc.contourArea(contour)
            if (area < 0.55 * sw * sh) return null
            val points = contour.toArray()
            val tips = arrayOf(
                points.minBy { it.x + it.y }, points.maxBy { it.x - it.y },
                points.maxBy { it.x + it.y }, points.minBy { it.x - it.y },
            )
            val coarse = DoubleArray(8) { i -> if (i % 2 == 0) tips[i / 2].x else tips[i / 2].y }
            if (polyArea(coarse) < 0.94 * area) {
                return clippedForegroundSheet(coarse, gray, hsv, sw, sh)
            }
            val lines = Array(4) { i ->
                val a = tips[i]; val b = tips[(i + 1) % 4]
                val dx = b.x - a.x; val dy = b.y - a.y
                val length = hypot(dx, dy)
                if (length < 1.0) return null
                val near = points.filter { p ->
                    val t = ((p.x - a.x) * dx + (p.y - a.y) * dy) / (length * length)
                    val distance = abs(dx * (p.y - a.y) - dy * (p.x - a.x)) / length
                    t in 0.12..0.88 && distance < 0.035 * max(sw, sh)
                }
                if (near.size < 10) return null
                val samples = MatOfPoint2f(*near.toTypedArray())
                val line = Mat()
                Imgproc.fitLine(samples, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
                val values = FloatArray(4)
                line.get(0, 0, values)
                samples.release(); line.release()
                values.map { it.toDouble() }.toDoubleArray()
            }
            val fitted = DoubleArray(8)
            for (i in 0..3) {
                val a = lines[(i + 3) % 4]; val b = lines[i]
                val cross = a[0] * b[1] - a[1] * b[0]
                if (abs(cross) < 0.1) return null
                val t = ((b[2] - a[2]) * b[1] - (b[3] - a[3]) * b[0]) / cross
                var x = (a[2] + t * a[0]).coerceIn(0.0, sw - 1.0)
                var y = (a[3] + t * a[1]).coerceIn(0.0, sh - 1.0)
                val tip = tips[i]
                // Limit extrapolation around rounded or curled paper tips.
                val displacement = hypot(x - tip.x, y - tip.y)
                // Bottom fits may move inward farther than outward: the latter
                // can annex the dark cover or the desk under a curled tip.
                val limit = if (i >= 2 && y < tip.y) 12.0 else 8.0
                if (displacement > limit) {
                    x = tip.x + (x - tip.x) * limit / displacement
                    y = tip.y + (y - tip.y) * limit / displacement
                }
                val frameCorner = (tip.x <= 1 || tip.x >= sw - 2) &&
                    (tip.y <= 1 || tip.y >= sh - 2)
                if (frameCorner) {
                    x = tip.x; y = tip.y
                }
                fitted[2 * i] = x; fitted[2 * i + 1] = y
            }
            if (polyArea(fitted) !in 0.94 * area..1.06 * area) return null
            return fitted
        } finally {
            contours.forEach { it.release() }
        }
    }

    private fun sheetLines(gray: Mat, sw: Int, sh: Int): List<DoubleArray> {
        val edges = Mat()
        val lines = Mat()
        Imgproc.Canny(gray, edges, 10.0, 40.0)
        Imgproc.HoughLinesP(edges, lines, 1.0, Math.PI / 720.0, 50, 0.25 * min(sw, sh), 20.0)
        val result = (0 until lines.rows()).map { lines.get(it, 0) }
        edges.release(); lines.release()
        return result
    }

    private fun lineX(line: DoubleArray, y: Double): Double =
        line[0] + (y - line[1]) * (line[2] - line[0]) / (line[3] - line[1])

    private fun lineY(line: DoubleArray, x: Double): Double =
        line[1] + (x - line[0]) * (line[3] - line[1]) / (line[2] - line[0])

    /** An overlapping background page makes the union concave. A long internal
     * edge plus the exposed right silhouette identifies the foreground sheet. */
    private fun clippedForegroundSheet(
        outline: DoubleArray, gray: Mat, hsv: Mat, sw: Int, sh: Int,
    ): DoubleArray? {
        if (outline[2] < 0.75 * sw || outline[3] > 0.40 * sh || outline[5] < 0.95 * sh) return null
        val left = sheetLines(gray, sw, sh).filter { l ->
            abs(l[3] - l[1]) > 0.60 * sh && abs(l[2] - l[0]) < 0.15 * abs(l[3] - l[1]) &&
                lineX(l, 0.5 * sh) in 0.15 * sw..0.65 * sw
        }.maxByOrNull { abs(it[3] - it[1]) } ?: return null
        val top = outline[3]; val bottom = outline[5]
        val quad = doubleArrayOf(
            lineX(left, top), top, outline[2], top,
            outline[4], bottom, lineX(left, bottom), bottom,
        )
        return quad.takeIf { polyArea(it) > 0.35 * sw * sh && paperishScore(it, hsv) > 0.85 }
    }

    /** Several separated parallel left edges and a long lower paper seam
     * describe stacked sheets. Use the foremost left edge and first lower seam
     * instead of extending through the other sheets to the photograph border. */
    private fun frontSheetOfStack(
        q: DoubleArray, gray: Mat, hsv: Mat, sw: Int, sh: Int,
    ): DoubleArray? {
        if (q[1] > 0.06 * sh || q[3] > 0.08 * sh || q[2] < 0.97 * sw ||
            min(q[5], q[7]) < 0.92 * sh
        ) return null
        val lines = sheetLines(gray, sw, sh)
        val vertical = lines.filter { l ->
            abs(l[3] - l[1]) > 0.25 * sh && abs(l[2] - l[0]) < 0.12 * abs(l[3] - l[1]) &&
                lineX(l, 0.5 * sh) in 0.02 * sw..0.15 * sw
        }
        val left = vertical.maxByOrNull { lineX(it, 0.5 * sh) } ?: return null
        if (vertical.none { lineX(left, 0.5 * sh) - lineX(it, 0.5 * sh) > 10.0 }) return null
        val bottom = lines.filter { l ->
            abs(l[2] - l[0]) > 0.40 * sw && abs(l[3] - l[1]) < 0.10 * abs(l[2] - l[0]) &&
                min(l[1], l[3]) > 0.85 * sh
        }.minByOrNull { lineY(it, 0.5 * sw) } ?: return null
        val right = sw - 1.0
        val bottomLeftY = lineY(bottom, lineX(left, sh - 1.0))
        val quad = doubleArrayOf(
            lineX(left, 0.0), 0.0, right, q[3],
            right, lineY(bottom, right), lineX(left, bottomLeftY), bottomLeftY,
        )
        if (quad[0] !in 0.0..0.25 * sw || quad[6] !in 0.0..0.25 * sw) return null
        return quad.takeIf { paperishScore(it, hsv) >= 0.85 }
    }

    /**
     * A full-height/width highlight at a clipped spine separates two sheets
     * even when both share the same paper color. Require a bright ridge on
     * bright paper along most of the line; ordinary dark printed rules,
     * fragmented text edges and desk boundaries do not qualify.
     */
    private fun clippedSpreadSheet(gray: Mat, hsv: Mat, sw: Int, sh: Int): DoubleArray? {
        val edges = Mat()
        val lines = Mat()
        Imgproc.Canny(gray, edges, 5.0, 20.0)
        Imgproc.HoughLinesP(edges, lines, 1.0, Math.PI / 720.0, 50,
            0.70 * min(sw, sh), 0.04 * max(sw, sh))
        edges.release()
        val pixels = ByteArray(sw * sh)
        gray.get(0, 0, pixels)
        val colors = ByteArray(sw * sh * 3)
        hsv.get(0, 0, colors)
        var winner: DoubleArray? = null
        var bestContrast = 0.0
        try {
            for (row in 0 until lines.rows()) {
                val line = lines.get(row, 0)
                for (horizontal in listOf(false, true)) {
                    val across = if (horizontal) sh else sw
                    val along = if (horizontal) sw else sh
                    val a0 = line[if (horizontal) 1 else 0]
                    val b0 = line[if (horizontal) 0 else 1]
                    val da = line[if (horizontal) 3 else 2] - a0
                    val db = line[if (horizontal) 2 else 3] - b0
                    if (abs(db) < 0.75 * along || abs(da / db) !in 0.15..0.60 ||
                        min(b0, b0 + db) > 0.06 * along || max(b0, b0 + db) < 0.94 * along) continue
                    val start = a0 - b0 * da / db
                    val end = a0 + (along - 1 - b0) * da / db
                    val leftSheet =
                        (start in 0.45 * across..0.85 * across && end in 0.94 * across..1.06 * across) ||
                        (end in 0.45 * across..0.85 * across && start in 0.94 * across..1.06 * across)
                    val rightSheet =
                        (start in 0.15 * across..0.55 * across && end in -0.06 * across..0.06 * across) ||
                        (end in 0.15 * across..0.55 * across && start in -0.06 * across..0.06 * across)
                    if (!leftSheet && !rightSheet) continue
                    fun pixel(a: Int, b: Int): Int = if (horizontal) a * sw + b else b * sw + a
                    val contrasts = ArrayList<Double>()
                    for (i in 0 until 80) {
                        val b = ((0.08 + 0.84 * i / 79.0) * (along - 1)).roundToInt()
                        val a = (a0 + (b - b0) * da / db).roundToInt()
                        if (a !in 7 until across - 7) continue
                        val before = pixel(a - 6, b)
                        val after = pixel(a + 6, b)
                        val paper = listOf(before, after).all { index ->
                            (colors[index * 3 + 1].toInt() and 255) < 100 &&
                                (colors[index * 3 + 2].toInt() and 255) > 120
                        }
                        val ridge = (-1..1).maxOf { d -> pixels[pixel(a + d, b)].toInt() and 255 }
                        val background = max(pixels[before].toInt() and 255, pixels[after].toInt() and 255).toDouble()
                        contrasts.add(if (paper) ridge - background else 0.0)
                    }
                    if (contrasts.size < 60 || contrasts.count { it > 3.0 } < 0.75 * contrasts.size) continue
                    val contrast = contrasts.sorted()[contrasts.size / 2]
                    if (contrast < 18.0 || contrast <= bestContrast) continue
                    val first = start.coerceIn(0.0, across - 1.0)
                    val last = end.coerceIn(0.0, across - 1.0)
                    val points = if (leftSheet) listOf(
                        0.0 to 0.0, first to 0.0, last to along - 1.0, 0.0 to along - 1.0,
                    ) else listOf(
                        first to 0.0, across - 1.0 to 0.0, across - 1.0 to along - 1.0, last to along - 1.0,
                    )
                    val q = orderCorners(if (horizontal) points.map { it.second to it.first } else points)
                    if (polyArea(q) < 0.65 * sw * sh) continue
                    winner = q
                    bestContrast = contrast
                }
            }
        } finally {
            lines.release()
        }
        return winner
    }

    /** A frame-filling neutral sheet with printing beyond an interior latch. */
    private fun hasFullSheetOutside(
        q: DoubleArray,
        hsv: Mat,
        edges: Mat,
        textureWinner: Boolean = false,
    ): Boolean {
        val sheet = Mat()
        Core.inRange(hsv, Scalar(0.0, 0.0, 120.0), Scalar(179.0, 55.0, 255.0), sheet)
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(15.0, 15.0))
        Imgproc.morphologyEx(sheet, sheet, Imgproc.MORPH_CLOSE, kernel)
        val sheetFraction = Core.countNonZero(sheet).toDouble() / (hsv.rows() * hsv.cols())
        val coversFrame = sheetFraction >= 0.98
        Core.inRange(hsv, Scalar(0.0, 0.0, 120.0), Scalar(179.0, 35.0, 255.0), sheet)
        Imgproc.morphologyEx(sheet, sheet, Imgproc.MORPH_CLOSE, kernel)
        kernel.release()
        val neutral = Core.countNonZero(sheet) >= 0.94 * hsv.rows() * hsv.cols()
        sheet.release()
        if (!coversFrame || !neutral) return false
        // A texture-only winner owns no paper boundary — on an unbroken
        // edge-to-edge neutral sheet (an already-cropped page or full-bleed
        // page with wide blank margins) it is only the text block.
        if (textureWinner || polyArea(q) > 0.70 * hsv.rows() * hsv.cols()) return sheetFraction >= 0.999
        val inside = Mat.zeros(hsv.rows(), hsv.cols(), org.opencv.core.CvType.CV_8UC1)
        val polygon = MatOfPoint(*Array(4) { i -> org.opencv.core.Point(q[2 * i], q[2 * i + 1]) })
        Imgproc.fillPoly(inside, listOf(polygon), Scalar(255.0))
        polygon.release()
        val margin = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(21.0, 21.0))
        Imgproc.dilate(inside, inside, margin)
        margin.release()
        Core.bitwise_not(inside, inside)
        val outsideArea = Core.countNonZero(inside)
        Core.bitwise_and(edges, inside, inside)
        val ink = Core.countNonZero(inside)
        inside.release()
        return outsideArea > 0 && ink > 0.01 * outsideArea
    }

    /** How paper-like the quad interior is: bright and unsaturated, 0..1. */
    private fun paperishScore(q: DoubleArray, hsv: Mat): Double {
        val mask = Mat.zeros(hsv.rows(), hsv.cols(), org.opencv.core.CvType.CV_8UC1)
        val pts = MatOfPoint(
            org.opencv.core.Point(q[0], q[1]),
            org.opencv.core.Point(q[2], q[3]),
            org.opencv.core.Point(q[4], q[5]),
            org.opencv.core.Point(q[6], q[7]),
        )
        Imgproc.fillPoly(mask, listOf(pts), org.opencv.core.Scalar(255.0))
        val area = Core.countNonZero(mask)
        if (area == 0) return 0.0
        val mean = Core.mean(hsv, mask)
        mask.release()
        val vTerm = ((mean.`val`[2] - 90.0) / 90.0).coerceIn(0.0, 1.0)
        val sTerm = (1.0 - mean.`val`[1] / 110.0).coerceIn(0.0, 1.0)
        return 0.5 * vTerm + 0.5 * sTerm
    }

    /** Bright low-saturation mask -> largest component -> convex quad, or null. */
    private fun paperMaskQuad(hsv: Mat, sw: Int, sh: Int): DoubleArray? {
        val mask = Mat()
        Core.inRange(hsv, org.opencv.core.Scalar(0.0, 0.0, 120.0), org.opencv.core.Scalar(179.0, 90.0, 255.0), mask)
        val k9 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        val k5 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, k9)
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, k5)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        mask.release()
        if (contours.isEmpty()) return null
        val comp = contours.maxByOrNull { Imgproc.contourArea(it) } ?: return null
        if (Imgproc.contourArea(comp) < 0.04 * sw * sh) return null
        // convexHull yields indices into comp; map them back to points
        val hullIdx = org.opencv.core.MatOfInt()
        Imgproc.convexHull(comp, hullIdx)
        val compPts = comp.toArray()
        val hullPts = hullIdx.toArray().map { compPts[it.toInt()] }
        hullIdx.release()
        val hull = MatOfPoint(*hullPts.toTypedArray())
        val hull2f = MatOfPoint2f(*hull.toArray())
        val pts = hull.toArray().map { it.x to it.y }
        var approx = hull2f
        for (eps in intArrayOf(1, 2, 3, 5, 8)) {
            val a = MatOfPoint2f()
            Imgproc.approxPolyDP(hull2f, a, eps * 0.01 * Imgproc.arcLength(hull2f, true), true)
            approx = a
            if (a.total() <= 6L) break
        }
        if (approx.total() == 4L) return orderCorners(approx.toArray().map { it.x to it.y })
        val rot = Imgproc.minAreaRect(hull2f)
        if (rot.size.width < 1 || rot.size.height < 1) return null
        val boxPts = Array(4) { org.opencv.core.Point() }
        rot.points(boxPts)
        return orderCorners(boxPts.map { it.x to it.y })
    }

    /**
     * v21: neutral-bright mask -> largest component -> convex quad, or null.
     * Same shape as [paperMaskQuad] but with a stricter color test (V >= 155,
     * S <= 55): paper under this corpus's lighting reads S 7-35 while the warm
     * couch background reads S 55-107, so this mask cuts the page out of the
     * background where the loose paper mask merges the two. Bright neutral
     * couch patches do occur, so callers must gate the resulting hull on edge
     * support — see the nmask call site.
     */
    private fun neutralMaskQuad(hsv: Mat, sw: Int, sh: Int): DoubleArray? {
        val mask = Mat()
        Core.inRange(hsv, org.opencv.core.Scalar(0.0, 0.0, 155.0), org.opencv.core.Scalar(179.0, 55.0, 255.0), mask)
        val k9 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        val k5 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, k9)
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, k5)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        mask.release()
        if (contours.isEmpty()) return null
        val comp = contours.maxByOrNull { Imgproc.contourArea(it) } ?: return null
        if (Imgproc.contourArea(comp) < 0.04 * sw * sh) return null
        val hullIdx = org.opencv.core.MatOfInt()
        Imgproc.convexHull(comp, hullIdx)
        val compPts = comp.toArray()
        val hullPts = hullIdx.toArray().map { compPts[it.toInt()] }
        hullIdx.release()
        val hull = MatOfPoint(*hullPts.toTypedArray())
        val hull2f = MatOfPoint2f(*hull.toArray())
        var approx = hull2f
        for (eps in intArrayOf(1, 2, 3, 5, 8)) {
            val a = MatOfPoint2f()
            Imgproc.approxPolyDP(hull2f, a, eps * 0.01 * Imgproc.arcLength(hull2f, true), true)
            approx = a
            if (a.total() <= 6L) break
        }
        if (approx.total() == 4L) return orderCorners(approx.toArray().map { it.x to it.y })
        val rot = Imgproc.minAreaRect(hull2f)
        if (rot.size.width < 1 || rot.size.height < 1) return null
        val boxPts = Array(4) { org.opencv.core.Point() }
        rot.points(boxPts)
        return orderCorners(boxPts.map { it.x to it.y })
    }

    /**
     * Local-standard-deviation texture mask ANDed with the papery HSV test ->
     * solid textured-component quads. Documents sitting on smooth surfaces
     * (white notebook on white desk, crumpled receipt on a plain table) are the
     * only papery-textured regions in the frame even when their boundaries carry
     * almost no photometric contrast. std = sqrt(blur(g²) − blur(g)²) over a
     * window; threshold at TEXTURE_STD_THRESH, drop fabric/foliage/dark keys via
     * the papery test, close to bridge text/line gaps, then convex-quad (or
     * minAreaRect) each big component. Mirrors improved_v18.texture_mask_quads 1:1.
     */
    private fun textureMaskQuads(small: Mat, hsv: Mat, frameArea: Double): List<Pair<DoubleArray, Double>> {
        val gray = Mat()
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGBA2GRAY)
        val g = Mat()
        gray.convertTo(g, org.opencv.core.CvType.CV_32F)
        gray.release()
        val mean = Mat()
        Imgproc.GaussianBlur(g, mean, Size(TEXTURE_WIN.toDouble(), TEXTURE_WIN.toDouble()), 0.0)
        val sq = Mat()
        Core.multiply(g, g, sq) // blur(g²) next; g no longer needed
        Imgproc.GaussianBlur(sq, sq, Size(TEXTURE_WIN.toDouble(), TEXTURE_WIN.toDouble()), 0.0)
        g.release()
        val meanSq = Mat()
        Core.multiply(mean, mean, meanSq)
        mean.release()
        Core.subtract(sq, meanSq, sq)
        meanSq.release()
        Core.max(sq, Scalar.all(0.0), sq)
        Core.sqrt(sq, sq)
        val texMask = Mat()
        Core.compare(sq, Scalar(TEXTURE_STD_THRESH), texMask, Core.CMP_GE)
        sq.release()

        // Papery HSV test, same thresholds as extendSides: drops fabric, foliage,
        // dark keyboard texture — keeps paper-ish texture only.
        val vMat = Mat()
        val sMat = Mat()
        Core.extractChannel(hsv, vMat, 2)
        Core.extractChannel(hsv, sMat, 1)
        val vBlur = Mat()
        val sBlur = Mat()
        Imgproc.blur(vMat, vBlur, Size(9.0, 9.0))
        Imgproc.blur(sMat, sBlur, Size(9.0, 9.0))
        vMat.release(); sMat.release()
        val papery = Mat()
        val tmp = Mat()
        Core.compare(vBlur, Scalar(120.0), papery, Core.CMP_GT)
        Core.compare(sBlur, Scalar(80.0), tmp, Core.CMP_LT)
        Core.bitwise_and(papery, tmp, papery)
        Core.compare(vBlur, Scalar(85.0), tmp, Core.CMP_GT)
        val tmp2 = Mat()
        Core.compare(sBlur, Scalar(60.0), tmp2, Core.CMP_LT)
        Core.bitwise_and(tmp, tmp2, tmp)
        Core.bitwise_or(papery, tmp, papery)
        vBlur.release(); sBlur.release(); tmp.release(); tmp2.release()
        Core.bitwise_and(texMask, papery, texMask)
        papery.release()

        val k25 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(25.0, 25.0))
        val k9 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        Imgproc.morphologyEx(texMask, texMask, Imgproc.MORPH_CLOSE, k25)
        Imgproc.morphologyEx(texMask, texMask, Imgproc.MORPH_OPEN, k9)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(texMask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        texMask.release()

        val out = ArrayList<Pair<DoubleArray, Double>>()
        val sorted = contours.sortedByDescending { Imgproc.contourArea(it) }
        for (c in sorted.take(TEXTURE_MAX_COMPS)) {
            val ca = Imgproc.contourArea(c)
            if (ca < TEXTURE_MIN_FRAC * frameArea) break
            val hullIdx = org.opencv.core.MatOfInt()
            Imgproc.convexHull(c, hullIdx)
            val cPts = c.toArray()
            val hullPts = hullIdx.toArray().map { cPts[it.toInt()] }
            hullIdx.release()
            val hull2f = MatOfPoint2f(*hullPts.toTypedArray())
            var approx = hull2f
            for (eps in intArrayOf(2, 3, 5, 8)) {
                val a = MatOfPoint2f()
                Imgproc.approxPolyDP(hull2f, a, eps * 0.01 * Imgproc.arcLength(hull2f, true), true)
                approx = a
                if (a.total() <= 6L) break
            }
            var q: DoubleArray? = null
            if (approx.total() == 4L) {
                q = orderCorners(approx.toArray().map { it.x to it.y })
            } else {
                val rot = Imgproc.minAreaRect(hull2f)
                if (rot.size.width >= 1 && rot.size.height >= 1) {
                    val boxPts = Array(4) { org.opencv.core.Point() }
                    rot.points(boxPts)
                    q = orderCorners(boxPts.map { it.x to it.y })
                }
            }
            if (q != null) {
                val qa = polyArea(q)
                if (qa > 0.0) {
                    val fill = min(1.0, ca / qa)
                    if (fill >= TEXTURE_MIN_FILL) out.add(q to fill)
                }
            }
        }
        return out
    }

    /** Borders of the photo are bright and unsaturated -> the document fills the frame. */
    private fun frameIsPaperish(hsv: Mat, sw: Int, sh: Int): Boolean {
        val t = max(1, sh / 40)
        val s = max(1, sw / 40)
        val strips = ArrayList<Mat>(4)
        strips.add(hsv.submat(0, t, 0, sw))
        strips.add(hsv.submat(sh - t, sh, 0, sw))
        strips.add(hsv.submat(0, sh, 0, s))
        strips.add(hsv.submat(0, sh, sw - s, sw))
        var sumV = 0.0
        var sumS = 0.0
        var count = 0
        var bright = 0
        for (strip in strips) {
            val mean = Core.mean(strip)
            val n = strip.rows().toDouble() * strip.cols()
            sumV += mean.`val`[2] * n
            sumS += mean.`val`[1] * n
            count += strip.rows() * strip.cols()
            // fraction of pixels with V > 110
            val vCh = Mat()
            Core.extractChannel(strip, vCh, 2)
            val brightMask = Mat()
            Core.compare(vCh, Scalar(110.0), brightMask, Core.CMP_GT)
            bright += Core.countNonZero(brightMask)
            brightMask.release()
            vCh.release()
            strip.release()
        }
        val meanV = sumV / count
        val meanS = sumS / count
        return meanV > 120.0 && meanS < 80.0 && bright.toDouble() / count > 0.55
    }

    /** Fit a line to edge pixels near each side; new corners are consecutive line intersections. */
    private fun refineQuad(q: DoubleArray, edges: Mat): DoubleArray {
        val eh = edges.rows()
        val ew = edges.cols()
        val all = ByteArray((eh * ew))
        edges.get(0, 0, all)
        val px = ArrayList<Float>()
        val py = ArrayList<Float>()
        for (y in 0 until eh) {
            for (x in 0 until ew) {
                if (all[y * ew + x].toInt() != 0) {
                    px.add(x.toFloat())
                    py.add(y.toFloat())
                }
            }
        }
        val n = px.size
        if (n < 40) return q
        val diag = kotlin.math.sqrt(ew.toDouble() * ew + eh.toDouble() * eh)

        val lines = arrayOfNulls<DoubleArray>(4)
        for (side in 0 until 4) {
            val ax = q[2 * side]
            val ay = q[2 * side + 1]
            val j = (side + 1) % 4
            val bx = q[2 * j]
            val by = q[2 * j + 1]
            val abx = bx - ax
            val aby = by - ay
            val len = kotlin.math.sqrt(abx * abx + aby * aby)
            if (len < 1e-3) continue
            val nx = -aby / len
            val ny = abx / len
            val sel = ArrayList<Float>()
            val minCount = max(12.0, 0.04 * len).toInt()
            val fx = FloatArray(n)
            val fy = FloatArray(n)
            var m = 0
            for (i in 0 until n) {
                val dx = px[i] - ax.toFloat()
                val dy = py[i] - ay.toFloat()
                val d = dx * nx + dy * ny
                val t = (dx * abx + dy * aby) / len
                if (kotlin.math.abs(d) < 7.0 && t > -0.05 * len && t < 1.05 * len) {
                    fx[m] = px[i]
                    fy[m] = py[i]
                    m++
                }
            }
            if (m < minCount) continue
            val mat = MatOfPoint2f(*Array(m) { org.opencv.core.Point(fx[it].toDouble(), fy[it].toDouble()) })
            val line = Mat()
            Imgproc.fitLine(mat, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            // fitLine emits CV_32F: (vx, vy, x0, y0)
            val lf = FloatArray(4)
            line.get(0, 0, lf)
            val l = DoubleArray(4) { lf[it].toDouble() }
            lines[side] = l
            line.release()
        }

        val corners = ArrayList<Pair<Double, Double>>(4)
        for (i in 0 until 4) {
            val l1 = lines[(i + 3) % 4]
            val l2 = lines[i]
            val ox = q[2 * i]
            val oy = q[2 * i + 1]
            if (l1 == null || l2 == null) {
                corners.add(ox to oy)
                continue
            }
            val p = lineIsect(l1, l2)
            if (p == null || hypot(p.first - ox, p.second - oy) > 0.06 * diag) {
                corners.add(ox to oy)
            } else {
                corners.add(p.first to p.second)
            }
        }
        val refined = orderCorners(corners)
        if (polyArea(refined) < 0.3 * polyArea(q)) return q // refinement collapsed
        // Fitted lines can intersect outside the photo; a scan crop never
        // extends beyond the picture, so clamp corners into the frame.
        return DoubleArray(8) { i ->
            if (i % 2 == 0) refined[i].coerceIn(0.0, (ew - 1).toDouble())
            else refined[i].coerceIn(0.0, (eh - 1).toDouble())
        }
    }

    private fun lineIsect(l1: DoubleArray, l2: DoubleArray): Pair<Double, Double>? {
        // fitLine order: (dir x, dir y, point x, point y)
        val den = l1[0] * l2[1] - l1[1] * l2[0]
        if (kotlin.math.abs(den) < 1e-6) return null
        val t = ((l2[2] - l1[2]) * l2[1] - (l2[3] - l1[3]) * l2[0]) / den
        return (l1[2] + t * l1[0]) to (l1[3] + t * l1[1])
    }

    /** Fraction of the inner quad's area covered by the outer quad. */
    private fun containment(inner: DoubleArray, outer: DoubleArray): Double {
        val a = MatOfPoint2f(
            org.opencv.core.Point(inner[0], inner[1]),
            org.opencv.core.Point(inner[2], inner[3]),
            org.opencv.core.Point(inner[4], inner[5]),
            org.opencv.core.Point(inner[6], inner[7]),
        )
        val b = MatOfPoint2f(
            org.opencv.core.Point(outer[0], outer[1]),
            org.opencv.core.Point(outer[2], outer[3]),
            org.opencv.core.Point(outer[4], outer[5]),
            org.opencv.core.Point(outer[6], outer[7]),
        )
        val inter = Mat()
        val area = Imgproc.intersectConvexConvex(a, b, inter, true)
        inter.release()
        val ai = polyArea(inner)
        return if (ai <= 0.0) 0.0 else area / ai
    }

    /**
     * Grow each side outward through papery pixels (document continues past
     * the proposed boundary), stopping at a continuous boundary line or
     * non-paper. Repairs partial quads that cut content: shadowed paper
     * (low V, low S) still counts as papery, scattered text edges don't stop
     * growth but a line running along the whole side does (spine, plate rim).
     * Growth never leaves the frame. Mirrors improved.extend_sides() 1:1.
     */
    private fun extendSides(q: DoubleArray, hsv: Mat, edges: Mat, sw: Int, sh: Int): DoubleArray {
        val w = sw
        val h = sh
        val vMat = Mat()
        val sMat = Mat()
        Core.extractChannel(hsv, vMat, 2)
        Core.extractChannel(hsv, sMat, 1)
        val vBlur = Mat()
        val sBlur = Mat()
        Imgproc.blur(vMat, vBlur, Size(9.0, 9.0))
        Imgproc.blur(sMat, sBlur, Size(9.0, 9.0))
        vMat.release(); sMat.release()
        val nPx = w * h
        val vBuf = ByteArray(nPx)
        val sBuf = ByteArray(nPx)
        val eBuf = ByteArray(nPx)
        vBlur.get(0, 0, vBuf)
        sBlur.get(0, 0, sBuf)
        edges.get(0, 0, eBuf)
        vBlur.release(); sBlur.release()

        val pts = Array(4) { q[2 * it] to q[2 * it + 1] }
        val cx = (pts[0].first + pts[1].first + pts[2].first + pts[3].first) / 4.0
        val cy = (pts[0].second + pts[1].second + pts[2].second + pts[3].second) / 4.0
        val diag = kotlin.math.sqrt(h.toDouble() * h + w.toDouble() * w)
        val maxExt = 0.30 * diag
        val k = 24
        val ts = DoubleArray(k) { 0.1 + it * (0.9 - 0.1) / (k - 1) }
        // per side: (direction x,y, anchor point x,y) of the extended side, or null
        val extLines = arrayOfNulls<Pair<DoubleArray, DoubleArray>>(4)

        fun paperyAt(x: Int, y: Int): Boolean {
            val xi = x.coerceIn(0, w - 1)
            val yi = y.coerceIn(0, h - 1)
            val s = sBuf[yi * w + xi].toInt() and 0xFF
            val v = vBuf[yi * w + xi].toInt() and 0xFF
            return (v > 120 && s < 80) || (v > 85 && s < 60)
        }

        fun onLineAt(x: Int, y: Int): Boolean {
            val xi = x.coerceIn(0, w - 1)
            val yi = y.coerceIn(0, h - 1)
            return (eBuf[yi * w + xi].toInt() and 0xFF) > 0
        }

        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val abx = b.first - a.first
            val aby = b.second - a.second
            var len = kotlin.math.sqrt(abx * abx + aby * aby)
            if (len == 0.0) len = 1.0
            var nx = -aby / len
            var ny = abx / len
            val midx = (a.first + b.first) / 2.0
            val midy = (a.second + b.second) / 2.0
            if (nx * (cx - midx) + ny * (cy - midy) > 0) { // point outward
                nx = -nx; ny = -ny
            }
            val xi = IntArray(k)
            val yi = IntArray(k)
            var ext = 0.0
            var d = 2.0
            while (d <= maxExt) {
                var inside = 0
                for (s in 0 until k) {
                    val px = a.first + ts[s] * abx + d * nx
                    val py = a.second + ts[s] * aby + d * ny
                    xi[s] = Math.round(px).toInt()
                    yi[s] = Math.round(py).toInt()
                    if (xi[s] in 0 until w && yi[s] in 0 until h) inside++
                }
                if (inside < 0.9 * k) break // keep the quad inside the frame
                var papery = 0
                for (s in 0 until k) if (paperyAt(xi[s], yi[s])) papery++
                if (papery < 0.65 * k) break
                // a line continuous along the whole side is a boundary unless
                // the region beyond it is papery too (internal rule -> skip)
                var run = 0
                var best = 0
                for (s in 0 until k) {
                    run = if (onLineAt(xi[s], yi[s])) run + 1 else 0
                    if (run > best) best = run
                }
                if (best >= 0.75 * k) {
                    val d2 = d + 8.0
                    var inside2 = 0
                    for (s in 0 until k) {
                        val px = a.first + ts[s] * abx + d2 * nx
                        val py = a.second + ts[s] * aby + d2 * ny
                        if (px >= 0 && px < w && py >= 0 && py < h) inside2++
                    }
                    if (inside2 < 0.9 * k) break
                    var papery2 = 0
                    for (s in 0 until k) {
                        val px = a.first + ts[s] * abx + d2 * nx
                        val py = a.second + ts[s] * aby + d2 * ny
                        if (paperyAt(Math.round(px).toInt(), Math.round(py).toInt())) papery2++
                    }
                    if (papery2 < 0.65 * k) break
                }
                ext = d
                d += 2.0
            }
            if (ext >= 6.0) {
                extLines[i] = doubleArrayOf(abx / len, aby / len) to
                    doubleArrayOf(midx + ext * nx, midy + ext * ny)
            }
        }
        // New corner i = intersection of extended side i-1 and side i.
        val corners = ArrayList<Pair<Double, Double>>(4)
        for (i in 0 until 4) {
            val l1 = extLines[(i + 3) % 4]
            val l2 = extLines[i]
            if (l1 == null || l2 == null) {
                corners.add(pts[i])
                continue
            }
            // lineIsect expects fitLine order (dir x,y, point x,y)
            val p = lineIsect(
                doubleArrayOf(l1.first[0], l1.first[1], l1.second[0], l1.second[1]),
                doubleArrayOf(l2.first[0], l2.first[1], l2.second[0], l2.second[1]),
            )
            corners.add(p ?: pts[i])
        }
        val q2 = orderCorners(corners)
        // Same frame clamp: extended side lines may intersect off-canvas.
        val q2c = DoubleArray(8) { i ->
            if (i % 2 == 0) q2[i].coerceIn(0.0, (w - 1).toDouble())
            else q2[i].coerceIn(0.0, (h - 1).toDouble())
        }
        val a0 = polyArea(q)
        val a1 = polyArea(q2c)
        return if (0.5 * a0 <= a1 && a1 <= 3.0 * a0) q2c else q
    }

    /** Per-side fraction of sampled points sitting on/near an edge pixel
     *  (14 samples per side, band = 3 px). A true document boundary has an
     *  edge line running along every side; a winner whose sides cut through
     *  open paper shows weak sides. Mirrors improved.side_supports() 1:1. */
    private fun sideSupports(q: DoubleArray, edges: Mat): DoubleArray {
        val band = 3
        val dil = Mat()
        Imgproc.dilate(
            edges, dil,
            Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size((2 * band + 1).toDouble(), (2 * band + 1).toDouble()))
        )
        val ew = dil.cols()
        val eh = dil.rows()
        val buf = ByteArray(ew * eh)
        dil.get(0, 0, buf)
        dil.release()
        val k = 14
        val out = DoubleArray(4)
        for (i in 0 until 4) {
            val ax = q[2 * i]
            val ay = q[2 * i + 1]
            val j = (i + 1) % 4
            val bx = q[2 * j]
            val by = q[2 * j + 1]
            var hit = 0
            var total = 0
            for (s in 0 until k) {
                val t = 0.08 + s * (0.92 - 0.08) / (k - 1)
                val xi = Math.round(ax + t * (bx - ax)).toInt()
                val yi = Math.round(ay + t * (by - ay)).toInt()
                if (xi in 0 until ew && yi in 0 until eh) {
                    total++
                    if ((buf[yi * ew + xi].toInt() and 0xFF) > 0) hit++
                }
            }
            out[i] = if (total == 0) 0.0 else hit.toDouble() / total
        }
        return out
    }

    /** Support of one segment against a pre-dilated edge buffer (band = 3 px,
     *  14 samples). Inner loop of [sideSupports], factored out so [snapMaskQuad]'s
     *  offset search can reuse one dilated buffer instead of re-dilating per
     *  candidate offset. */
    private fun segSupport(
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double,
        buf: ByteArray,
        ew: Int,
        eh: Int,
    ): Double {
        val k = 14
        var hit = 0
        for (s in 0 until k) {
            val t = 0.08 + s * (0.92 - 0.08) / (k - 1)
            val xi = Math.round(ax + t * (bx - ax)).toInt()
            val yi = Math.round(ay + t * (by - ay)).toInt()
            if (xi in 0 until ew && yi in 0 until eh && (buf[yi * ew + xi].toInt() and 0xFF) > 0) hit++
        }
        return hit.toDouble() / k
    }

    /**
     * t1245u-hard2: if exactly one corner of an opposite pair sits on the frame
     * and the other is clearly inset, snap the on-frame corner onto the inset
     * corner's coordinate along that axis. Repairs stack-bleed where one bottom
     * corner rode lower sheets to the frame while the other stayed on the top
     * sheet edge.
     */
    private fun repairAsymmetricFrameContact(
        q: DoubleArray,
        hsv: Mat,
        sw: Int,
        sh: Int,
    ): DoubleArray {
        val out = q.copyOf()
        val edge = 0.02
        val inset = 0.04
        val brY = out[5]; val blY = out[7]
        val brOn = brY >= (1.0 - edge) * sh
        val blOn = blY >= (1.0 - edge) * sh
        // Only extend the inset bottom corner DOWN to the frame-pinned one when
        // the vertical strip under the inset corner stays papery (same sheet).
        // Skips perspective notebooks where the high corner sits above wood
        // (bd3b1c4e BL@1152 over desk while BR meets the frame).
        if (blOn && !brOn && brY < (1.0 - inset) * sh) {
            if (verticalStripPapery(hsv, out[4], brY, blY, sw, sh)) out[5] = blY
        }
        if (brOn && !blOn && blY < (1.0 - inset) * sh) {
            if (verticalStripPapery(hsv, out[6], blY, brY, sw, sh)) out[7] = brY
        }
        return out
    }

    /** True when >=70% of samples along x from y0→y1 read as papery. */
    private fun verticalStripPapery(
        hsv: Mat,
        x: Double,
        y0: Double,
        y1: Double,
        sw: Int,
        sh: Int,
    ): Boolean {
        val vMat = Mat(); val sMat = Mat()
        Core.extractChannel(hsv, vMat, 2)
        Core.extractChannel(hsv, sMat, 1)
        val lo = minOf(y0, y1); val hi = maxOf(y0, y1)
        if (hi - lo < 4.0) { vMat.release(); sMat.release(); return false }
        // Sample slightly toward frame center: a corner sitting on the sheet's
        // right/left ink edge (b3fc10ce BR@x≈frame) otherwise reads as non-paper.
        val cx = sw / 2.0
        val xSample = (x + 0.12 * (cx - x)).coerceIn(0.0, (sw - 1).toDouble())
        val xi = Math.round(xSample).toInt()
        var pap = 0; var tot = 0
        var y = lo
        while (y <= hi) {
            val yi = Math.round(y).toInt().coerceIn(0, sh - 1)
            val sBuf = ByteArray(1); val vBuf = ByteArray(1)
            sMat.get(yi, xi, sBuf); vMat.get(yi, xi, vBuf)
            val s = sBuf[0].toInt() and 0xFF
            val v = vBuf[0].toInt() and 0xFF
            if ((v > 120 && s < 80) || (v > 85 && s < 60)) pap++
            tot++
            y += 4.0
        }
        vMat.release(); sMat.release()
        return tot > 0 && pap.toDouble() / tot >= 0.55
    }

    /**
     * t1245u-hard2: walk inset vertical sides of a sparse large quad outward
     * through papery pixels until the sheet edge. Stops on non-papery (wood,
     * dark gutter) so it cannot jump a notebook spine — that case is covered
     * by solid-hull promotion.
     */
    private fun recoverPaperyInsetMargins(q: DoubleArray, hsv: Mat, sw: Int, sh: Int): DoubleArray {
        val vMat = Mat(); val sMat = Mat()
        Core.extractChannel(hsv, vMat, 2)
        Core.extractChannel(hsv, sMat, 1)
        val vBlur = Mat(); val sBlur = Mat()
        Imgproc.blur(vMat, vBlur, Size(9.0, 9.0))
        Imgproc.blur(sMat, sBlur, Size(9.0, 9.0))
        vMat.release(); sMat.release()
        val nPx = sw * sh
        val vBuf = ByteArray(nPx); val sBuf = ByteArray(nPx)
        vBlur.get(0, 0, vBuf); sBlur.get(0, 0, sBuf)
        vBlur.release(); sBlur.release()
        fun paperyAt(x: Int, y: Int): Boolean {
            val xi = x.coerceIn(0, sw - 1); val yi = y.coerceIn(0, sh - 1)
            val s = sBuf[yi * sw + xi].toInt() and 0xFF
            val v = vBuf[yi * sw + xi].toInt() and 0xFF
            return (v > 120 && s < 80) || (v > 85 && s < 60)
        }
        val out = q.copyOf()
        val leftX = (out[0] + out[6]) / 2.0
        val rightX = (out[2] + out[4]) / 2.0
        val topY = (out[1] + out[3]) / 2.0
        val botY = (out[5] + out[7]) / 2.0
        // Walk each corner's vertical side independently so perspective taper
        // (b3fc10ce left edge ~x=60 at top → ~x=10 at bottom) is preserved.
        fun walkLeft(fromX: Double, atY: Double): Double {
            var x = fromX
            val minX = 0.005 * sw
            while (x > minX) {
                if (!paperyAt(Math.round(x - 2.0).toInt(), Math.round(atY).toInt())) break
                x -= 2.0
            }
            return x
        }
        fun walkRight(fromX: Double, atY: Double): Double {
            var x = fromX
            val maxX = 0.995 * sw
            while (x < maxX) {
                if (!paperyAt(Math.round(x + 2.0).toInt(), Math.round(atY).toInt())) break
                x += 2.0
            }
            return x
        }
        // left inset?
        if (leftX >= 0.08 * sw && leftX <= 0.40 * sw) {
            val tlY = out[1]; val blY = out[7]
            val newTl = walkLeft(out[0], tlY + 0.08 * (blY - tlY))
            val newBl = walkLeft(out[6], blY - 0.08 * (blY - tlY))
            if (out[0] - newTl >= 4.0) out[0] = newTl
            if (out[6] - newBl >= 4.0) out[6] = newBl
        }
        // right inset?
        if (rightX <= 0.92 * sw && rightX >= 0.60 * sw) {
            val trY = out[3]; val brY = out[5]
            val newTr = walkRight(out[2], trY + 0.08 * (brY - trY))
            val newBr = walkRight(out[4], brY - 0.08 * (brY - trY))
            if (newTr - out[2] >= 4.0) out[2] = newTr
            if (newBr - out[4] >= 4.0) out[4] = newBr
        }
        // top on wood: BOTH top corners near frame but a wood strip sits above
        // the sheet (b3fc10ce). Skip when only one corner is low (perspective
        // skew like bd3b1c4e TR@0 / TL@50). Walk down until mid-x is papery.
        val topY0 = (out[1] + out[3]) / 2.0
        if (out[1] <= 0.04 * sh && out[3] <= 0.04 * sh && topY0 <= 0.04 * sh) {
            val midXSamples = DoubleArray(5) { i ->
                out[0] + (out[2] - out[0]) * (0.2 + i * 0.15)
            }
            var y = topY0
            val maxY = 0.12 * sh
            while (y < maxY) {
                var pap = 0
                for (x in midXSamples) if (paperyAt(Math.round(x).toInt(), Math.round(y + 2.0).toInt())) pap++
                if (pap >= 4) break
                y += 2.0
            }
            if (y - topY0 >= 6.0 && y <= 0.10 * sh) {
                out[1] = y; out[3] = y
            }
        }
        return orderCorners(
            listOf(
                out[0] to out[1], out[2] to out[3], out[4] to out[5], out[6] to out[7],
            )
        )
    }

    /**
     * v22: pull mask-hull sides that cut through background inward onto the
     * nearest strong edge line. A mask component that leaked into bright
     * background inflates its hull by tens of pixels — far beyond refineQuad's
     * 7 px fit band — while the true page edge sits on a clear Canny line. Each
     * side with support < 0.5 is slid inward (up to 12% of the short frame side)
     * to the offset where edge coverage is clearly best (>= +0.15 and >= 0.60);
     * sides with no line anywhere keep their position. Corners come from the
     * moved lines (projected where the neighbor side stayed), and a result that
     * collapses below 40% of the original area is rejected.
     */
    private fun snapMaskQuad(q0: DoubleArray, edges: Mat, sw: Int, sh: Int): DoubleArray {
        val sups = sideSupports(q0, edges)
        if (sups.all { it >= 0.5 }) return q0
        val dil = Mat()
        Imgproc.dilate(edges, dil, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0)))
        val ew = dil.cols()
        val eh = dil.rows()
        val buf = ByteArray(ew * eh)
        dil.get(0, 0, buf)
        dil.release()

        val pts = Array(4) { q0[2 * it] to q0[2 * it + 1] }
        val cx = (pts[0].first + pts[1].first + pts[2].first + pts[3].first) / 4.0
        val cy = (pts[0].second + pts[1].second + pts[2].second + pts[3].second) / 4.0
        val maxSnap = 0.12 * minOf(sw, sh)
        val newLines = arrayOfNulls<Pair<DoubleArray, DoubleArray>>(4)
        for (i in 0 until 4) {
            if (sups[i] >= 0.5) continue
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val abx = b.first - a.first
            val aby = b.second - a.second
            val len = kotlin.math.sqrt(abx * abx + aby * aby)
            if (len < 1e-3) continue
            var nx = -aby / len
            var ny = abx / len
            val midx = (a.first + b.first) / 2.0
            val midy = (a.second + b.second) / 2.0
            if (nx * (cx - midx) + ny * (cy - midy) > 0) { // point inward
                nx = -nx
                ny = -ny
            }
            var bestD = 0.0
            var bestSup = sups[i]
            var d = 4.0
            while (d <= maxSnap) {
                val s = segSupport(a.first + d * nx, a.second + d * ny, b.first + d * nx, b.second + d * ny, buf, ew, eh)
                if (s > bestSup + 0.15) {
                    bestSup = s
                    bestD = d
                }
                d += 2.0
            }
            if (bestD > 0.0 && bestSup >= 0.6) {
                newLines[i] = doubleArrayOf(abx / len, aby / len) to
                    doubleArrayOf(midx + bestD * nx, midy + bestD * ny)
            }
        }
        if (newLines.all { it == null }) return q0

        fun projectOnLine(p: Pair<Double, Double>, line: Pair<DoubleArray, DoubleArray>): Pair<Double, Double> {
            val (u, c) = line
            val t = (p.first - c[0]) * u[0] + (p.second - c[1]) * u[1]
            return (c[0] + t * u[0]) to (c[1] + t * u[1])
        }

        val corners = ArrayList<Pair<Double, Double>>(4)
        for (i in 0 until 4) {
            val l1 = newLines[(i + 3) % 4]
            val l2 = newLines[i]
            corners.add(
                when {
                    l1 != null && l2 != null ->
                        lineIsect(
                            doubleArrayOf(l1.first[0], l1.first[1], l1.second[0], l1.second[1]),
                            doubleArrayOf(l2.first[0], l2.first[1], l2.second[0], l2.second[1]),
                        ) ?: pts[i]
                    l2 != null -> projectOnLine(pts[i], l2)
                    l1 != null -> projectOnLine(pts[i], l1)
                    else -> pts[i]
                }
            )
        }
        val q1 = orderCorners(corners)
        val q1c = DoubleArray(8) { i ->
            if (i % 2 == 0) q1[i].coerceIn(0.0, (sw - 1).toDouble())
            else q1[i].coerceIn(0.0, (sh - 1).toDouble())
        }
        val a0 = polyArea(q0)
        val a1 = polyArea(q1c)
        return if (a1 >= 0.4 * a0) q1c else q0
    }

    private fun halfEven(v: Double): Double {
        val f = kotlin.math.floor(v)
        val diff = v - f
        return when {
            diff > 0.5 -> f + 1
            diff < 0.5 -> f
            f % 2 == 0.0 -> f
            else -> f + 1
        }
    }

    private fun polyArea(q: DoubleArray): Double {
        var s = 0.0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            s += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1]
        }
        return kotlin.math.abs(s) / 2
    }

    /** Rotates the quad so it starts at the TL corner (min x+y), keeping cyclic order. */
    private fun orderCorners(pts: List<Pair<Double, Double>>): DoubleArray {
        val cx = pts.map { it.first }.average()
        val cy = pts.map { it.second }.average()
        val sorted = pts.sortedBy { atan2(it.second - cy, it.first - cx) }
        val startIdx = sorted.indices.minBy { sorted[it].first + sorted[it].second }
        val ordered = List(4) { k -> sorted[(startIdx + k) % 4] }
        return DoubleArray(8) { i -> if (i % 2 == 0) ordered[i / 2].first else ordered[i / 2].second }
    }
}

/** Four-point perspective correction: rect destination ← quad source, bilinear sampling. */
private object Perspective {

    /**
     * Warps [src] through [quad] into a rect bitmap sized by the quad's own
     * edge lengths (item 10: capped at 3200 px so A4 pages embed at
     * ~300 DPI instead of the old 1600 px / ~140 DPI ceiling).
     */
    fun warpToRect(src: Bitmap, quad: FloatArray, maxEdge: Int = 3200): Bitmap {
        val top = dist(quad[0], quad[1], quad[2], quad[3])
        val bottom = dist(quad[6], quad[7], quad[4], quad[5])
        val left = dist(quad[0], quad[1], quad[6], quad[7])
        val right = dist(quad[2], quad[3], quad[4], quad[5])
        val outW = max(32, min(maxEdge, max(top, bottom).roundToInt()))
        val outH = max(32, min(maxEdge, max(left, right).roundToInt()))

        // Solve the homography mapping destination rect corners → source quad.
        val dst = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        val hgt = homography(dst, quad) ?: return fallbackStretch(src, quad, outW, outH)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(outW * outH)
        val srcPixels = IntArray(src.width * src.height)
        src.getPixels(srcPixels, 0, src.width, 0, 0, src.width, src.height)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val denom = hgt[6] * x + hgt[7] * y + 1f
                val sx = (hgt[0] * x + hgt[1] * y + hgt[2]) / denom
                val sy = (hgt[3] * x + hgt[4] * y + hgt[5]) / denom
                pixels[y * outW + x] = sampleBilinear(srcPixels, src.width, src.height, sx, sy)
            }
        }
        out.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return out
    }

    private fun dist(ax: Float, ay: Float, bx: Float, by: Float) = hypot((bx - ax).toDouble(), (by - ay).toDouble()).toFloat()

    private fun fallbackStretch(src: Bitmap, quad: FloatArray, outW: Int, outH: Int): Bitmap {
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val path = android.graphics.Path().apply {
            moveTo(quad[0], quad[1]); lineTo(quad[2], quad[3]); lineTo(quad[4], quad[5]); lineTo(quad[6], quad[7]); close()
        }
        canvas.clipPath(path)
        canvas.drawBitmap(src, 0f, 0f, null)
        return out
    }

    /** Exact 8-parameter solve for 4 correspondences (Gauss with partial pivot). */
    private fun homography(src: FloatArray, dst: FloatArray): FloatArray? {
        val a = FloatArray(8 * 9)
        for (i in 0 until 4) {
            val xs = src[2 * i]; val ys = src[2 * i + 1]
            val xd = dst[2 * i]; val yd = dst[2 * i + 1]
            val r1 = i * 18
            // Two rows per correspondence.
            val rows = listOf(
                floatArrayOf(xs, ys, 1f, 0f, 0f, 0f, -xd * xs, -xd * ys, xd),
                floatArrayOf(0f, 0f, 0f, xs, ys, 1f, -yd * xs, -yd * ys, yd),
            )
            rows.forEachIndexed { k, row -> System.arraycopy(row, 0, a, r1 + k * 9, 9) }
        }
        // Gaussian elimination.
        for (col in 0 until 8) {
            var pivot = col
            for (r in col + 1 until 8) if (abs(a[r * 9 + col]) > abs(a[pivot * 9 + col])) pivot = r
            if (abs(a[pivot * 9 + col]) < 1e-6f) return null
            if (pivot != col) for (c in 0 until 9) { val t = a[col * 9 + c]; a[col * 9 + c] = a[pivot * 9 + c]; a[pivot * 9 + c] = t }
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r * 9 + col] / a[col * 9 + col]
                if (f == 0f) continue
                for (c in col until 9) a[r * 9 + c] -= f * a[col * 9 + c]
            }
        }
        return FloatArray(8) { i -> a[i * 9 + 8] / a[i * 9 + i] }
    }

    private fun sampleBilinear(pixels: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val xf = x.coerceIn(0f, (w - 1).toFloat())
        val yf = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = xf.toInt(); val y0 = yf.toInt()
        val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val fx = xf - x0; val fy = yf - y0
        val c00 = pixels[y0 * w + x0]; val c10 = pixels[y0 * w + x1]
        val c01 = pixels[y1 * w + x0]; val c11 = pixels[y1 * w + x1]
        var out = 0
        for (shift in intArrayOf(16, 8, 0)) { // R, G, B — alpha assumed opaque
            val v = (c00 shr shift and 0xFF) * (1 - fx) * (1 - fy) +
                (c10 shr shift and 0xFF) * fx * (1 - fy) +
                (c01 shr shift and 0xFF) * (1 - fx) * fy +
                (c11 shr shift and 0xFF) * fx * fy
            out = out or (v.roundToInt().coerceIn(0, 255) shl shift)
        }
        return out or 0xFF000000.toInt()
    }
}
