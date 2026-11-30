package io.github.alexeygrigorev.openscan

import io.github.alexeygrigorev.openscan.scan.ManualCorners
import org.junit.Assert.*
import org.junit.Test

class ManualCornersTest {
    @Test fun acceptsFrameAndPerspectiveQuad() {
        assertTrue(ManualCorners.valid(ManualCorners.fullFrame(100, 200), 100, 200))
        assertTrue(ManualCorners.valid(floatArrayOf(10f, 20f, 90f, 5f, 80f, 180f, 5f, 190f), 100, 200))
    }
    @Test fun rejectsCrossedCollapsedAndInvalidCoordinates() {
        assertFalse(ManualCorners.valid(floatArrayOf(0f, 0f, 99f, 199f, 99f, 0f, 0f, 199f), 100, 200))
        assertFalse(ManualCorners.valid(FloatArray(8), 100, 200))
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f, 101f)) {
            val q = ManualCorners.fullFrame(100, 200).also { it[0] = bad }
            assertFalse(ManualCorners.valid(q, 100, 200))
        }
    }
    @Test fun mapsStoredCornersToDecodedSource() {
        assertArrayEquals(floatArrayOf(5f, 10f, 45f, 10f, 45f, 90f, 5f, 90f),
            ManualCorners.scale(floatArrayOf(10f, 20f, 90f, 20f, 90f, 180f, 10f, 180f),
                100, 200, 50, 100), 0.001f)
    }
}
