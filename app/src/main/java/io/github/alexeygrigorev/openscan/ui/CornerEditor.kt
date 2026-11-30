package io.github.alexeygrigorev.openscan.ui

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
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
    val latestQuad by rememberUpdatedState(quad)
    var selected by remember(source) { mutableIntStateOf(-1) }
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
                Canvas(
                    Modifier.weight(1f).fillMaxWidth().padding(24.dp)
                        .semantics { contentDescription = "Photo with four draggable corners" }
                        .pointerInput(bitmap, busy) {
                            if (busy) return@pointerInput
                            val scale = min(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
                            val offset = Offset((size.width - bitmap.width * scale) / 2, (size.height - bitmap.height * scale) / 2)
                            detectDragGestures(
                                onDragStart = { position ->
                                    selected = (0..3).minByOrNull { i ->
                                        (Offset(latestQuad[i * 2] * scale, latestQuad[i * 2 + 1] * scale) + offset - position).getDistance()
                                    }?.takeIf { i ->
                                        (Offset(latestQuad[i * 2] * scale, latestQuad[i * 2 + 1] * scale) + offset - position).getDistance() <= 48.dp.toPx()
                                    } ?: -1
                                },
                                onDrag = { change, amount ->
                                    if (selected >= 0) {
                                        change.consume()
                                        quad = latestQuad.copyOf().also { q ->
                                            q[selected * 2] = (q[selected * 2] + amount.x / scale).coerceIn(0f, bitmap.width - 1f)
                                            q[selected * 2 + 1] = (q[selected * 2 + 1] + amount.y / scale).coerceIn(0f, bitmap.height - 1f)
                                        }
                                    }
                                },
                                onDragEnd = { selected = -1 },
                                onDragCancel = { selected = -1 },
                            )
                        },
                ) {
                    val scale = min(size.width / bitmap.width, size.height / bitmap.height)
                    val offset = Offset((size.width - bitmap.width * scale) / 2, (size.height - bitmap.height * scale) / 2)
                    drawIntoCanvas { canvas ->
                        val native = canvas.nativeCanvas
                        native.save()
                        native.translate(offset.x, offset.y)
                        native.scale(scale, scale)
                        native.drawBitmap(bitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                        native.restore()
                    }
                    val points = (0..3).map { Offset(quad[it * 2] * scale, quad[it * 2 + 1] * scale) + offset }
                    val path = Path().apply {
                        moveTo(points[0].x, points[0].y)
                        for (i in 1..3) lineTo(points[i].x, points[i].y)
                        close()
                    }
                    drawPath(path, Color.Cyan, style = Stroke(2.dp.toPx()))
                    points.forEachIndexed { i, point ->
                        drawCircle(if (i == selected) Color.Yellow else Color.Cyan, 12.dp.toPx(), point)
                        drawCircle(Color.Black, 3.dp.toPx(), point)
                    }
                }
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
