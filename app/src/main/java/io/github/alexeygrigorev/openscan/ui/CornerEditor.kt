package io.github.alexeygrigorev.openscan.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.alexeygrigorev.openscan.data.DocumentsRepository
import io.github.alexeygrigorev.openscan.scan.ManualCorners
import kotlin.math.hypot
import kotlin.math.min

/** Shared by Play and FOSS, including pages already in the library. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CornerEditor(
    source: DocumentsRepository.CornerEditSource,
    busy: Boolean,
    error: String?,
    onCancel: () -> Unit,
    onApply: (FloatArray) -> Unit,
) {
    val bitmap = source.bitmap
    var quad by remember(source) { mutableStateOf(source.quad.copyOf()) }
    val valid = ManualCorners.valid(quad, bitmap.width, bitmap.height)
    Dialog(onDismissRequest = { if (!busy) onCancel() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(title = { Text("Edit corners") }, navigationIcon = {
                    TextButton(onClick = onCancel, enabled = !busy) { Text("Cancel") }
                }, actions = {
                    TextButton(onClick = { onApply(quad.copyOf()) }, enabled = valid && !busy) {
                        Text(if (busy) "Saving…" else "Apply")
                    }
                })
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
                Text("Drag the four corner handles. Preview updates as you move.")
                if (source.usedStoredPage) {
                    Text("No camera original was kept. Editing the saved image.", style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!valid) Text("Keep the edges from crossing.", color = MaterialTheme.colorScheme.error)
                CornerCanvas(
                    bitmap = bitmap,
                    quad = quad,
                    onQuadChange = { quad = it },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                Text("Crop preview", style = MaterialTheme.typography.labelMedium)
                Canvas(Modifier.fillMaxWidth().height(160.dp).background(Color.DarkGray)
                    .semantics { contentDescription = "Live crop preview" }) {
                    if (valid) {
                        val width = maxOf(hypot(quad[2] - quad[0], quad[3] - quad[1]), hypot(quad[4] - quad[6], quad[5] - quad[7]))
                        val height = maxOf(hypot(quad[6] - quad[0], quad[7] - quad[1]), hypot(quad[4] - quad[2], quad[5] - quad[3]))
                        val scale = min(size.width / width, size.height / height)
                        val w = width * scale
                        val h = height * scale
                        val x = (size.width - w) / 2
                        val y = (size.height - h) / 2
                        val matrix = Matrix()
                        matrix.setPolyToPoly(quad, 0, floatArrayOf(x, y, x + w, y, x + w, y + h, x, y + h), 0, 4)
                        drawIntoCanvas { canvas ->
                            val native = canvas.nativeCanvas
                            native.save()
                            native.clipRect(x, y, x + w, y + h)
                            native.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                            native.restore()
                        }
                    }
                }
            }
        }
    }
}


/** Photo and handles share one fit transform, in bitmap pixels. */
@Composable
internal fun CornerCanvas(
    bitmap: Bitmap,
    quad: FloatArray,
    onQuadChange: (FloatArray) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val latestQuad by rememberUpdatedState(quad)
    val updateQuad by rememberUpdatedState(onQuadChange)
    var selected by remember(bitmap) { mutableIntStateOf(-1) }
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val guide = Color(0xFF63E8DA)
    val backing = MaterialTheme.colorScheme.onSurface

    Canvas(
        modifier
            .semantics { contentDescription = "Photo with four draggable corners" }
            .pointerInput(bitmap, enabled) {
                if (!enabled) return@pointerInput
                val padding = 24.dp.toPx()
                val hitRadius = 24.dp.toPx()
                var working = latestQuad
                detectDragGestures(
                    onDragStart = { position ->
                        working = latestQuad
                        val transform = photoFit(bitmap, size.width.toFloat(), size.height.toFloat(), padding)
                        selected = (0..3).minBy { (transform.point(working, it) - position).getDistance() }
                            .takeIf { (transform.point(working, it) - position).getDistance() <= hitRadius }
                            ?: -1
                    },
                    onDrag = { change, amount ->
                        if (selected >= 0) {
                            change.consume()
                            val transform = photoFit(bitmap, size.width.toFloat(), size.height.toFloat(), padding)
                            val next = working.copyOf()
                            val i = selected * 2
                            next[i] = (next[i] + amount.x / transform.scale).coerceIn(0f, bitmap.width - 1f)
                            next[i + 1] = (next[i + 1] + amount.y / transform.scale).coerceIn(0f, bitmap.height - 1f)
                            if (ManualCorners.valid(next, bitmap.width, bitmap.height)) {
                                working = next
                                updateQuad(next)
                            }
                        }
                    },
                    onDragEnd = { selected = -1 },
                    onDragCancel = { selected = -1 },
                )
            },
    ) {
        val transform = photoFit(bitmap, size.width, size.height, 24.dp.toPx())
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.save()
            native.translate(transform.offset.x, transform.offset.y)
            native.scale(transform.scale, transform.scale)
            native.drawBitmap(bitmap, 0f, 0f, paint)
            native.restore()
        }
        val points = (0..3).map { transform.point(quad, it) }
        val outline = Path().apply {
            moveTo(points[0].x, points[0].y)
            for (i in 1..3) lineTo(points[i].x, points[i].y)
            close()
        }
        drawPath(outline, Color.Black, style = Stroke(4.dp.toPx()))
        drawPath(outline, guide, style = Stroke(2.dp.toPx()))
        points.forEachIndexed { index, point ->
            drawCircle(Color.Black, 10.dp.toPx(), point)
            drawCircle(guide, 8.dp.toPx(), point)
            if (index == selected) drawCircle(Color.White, 3.dp.toPx(), point)
        }
        if (selected >= 0) {
            val point = points[selected]
            val radius = minOf(56.dp.toPx(), size.width / 4f, size.height / 4f)
            val inset = 12.dp.toPx()
            val center = Offset(
                if (point.x < size.width / 2f) size.width - radius - inset else radius + inset,
                if (point.y < size.height / 2f) size.height - radius - inset else radius + inset,
            )
            val mask = Path().apply { addOval(Rect(center, radius)) }
            val zoom = transform.scale * 3f
            clipPath(mask) {
                drawCircle(Color.Black, radius, center)
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    native.save()
                    native.translate(center.x - quad[selected * 2] * zoom, center.y - quad[selected * 2 + 1] * zoom)
                    native.scale(zoom, zoom)
                    native.drawBitmap(bitmap, 0f, 0f, paint)
                    native.restore()
                }
                val arm = 12.dp.toPx()
                for (delta in listOf(Offset(arm, 0f), Offset(0f, arm))) {
                    drawLine(Color.Black, center - delta, center + delta, 4.dp.toPx())
                    drawLine(guide, center - delta, center + delta, 2.dp.toPx())
                }
            }
            drawCircle(backing, radius, center, style = Stroke(4.dp.toPx()))
            drawCircle(Color.White, radius, center, style = Stroke(2.dp.toPx()))
        }
    }
}

private data class PhotoFit(val scale: Float, val offset: Offset) {
    fun point(quad: FloatArray, index: Int) =
        Offset(quad[index * 2] * scale, quad[index * 2 + 1] * scale) + offset
}

private fun photoFit(bitmap: Bitmap, width: Float, height: Float, padding: Float): PhotoFit {
    val scale = min(
        (width - 2 * padding).coerceAtLeast(1f) / bitmap.width,
        (height - 2 * padding).coerceAtLeast(1f) / bitmap.height,
    )
    return PhotoFit(scale, Offset((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f))
}
