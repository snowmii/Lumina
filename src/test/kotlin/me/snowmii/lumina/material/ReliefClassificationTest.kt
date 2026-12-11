package me.snowmii.lumina.material

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.labpbr.DEFAULT_FALLBACK_RELIEF_DEPTH
import me.snowmii.lumina.engine.material.labpbr.LabPbr13Adapter
import me.snowmii.lumina.engine.material.labpbr.MAX_RELIEF_DEPTH
import me.snowmii.lumina.engine.material.labpbr.ReliefSprite
import me.snowmii.lumina.engine.material.labpbr.ReliefSpriteTable
import me.snowmii.lumina.engine.material.labpbr.analyzeReliefSurface
import me.snowmii.lumina.engine.material.labpbr.calibratePackReliefDepth
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ReliefClassificationTest {
    private fun labNormalPixel(nx: Float, nyUp: Float, height: Int): Int {
        val r = ((nx * 0.5f + 0.5f).coerceIn(0f, 1f) * 255f).roundToInt()
        val g = (((-nyUp) * 0.5f + 0.5f).coerceIn(0f, 1f) * 255f).roundToInt()
        val argb = (height.coerceIn(0, 255) shl 24) or (r shl 16) or (g shl 8) or 255
        return LabPbr13Adapter.packNormalAoArgb(argb)
    }

    @Test
    fun uniformHeightClassifiesAsNone() {
        val pixels = IntArray(16 * 16) { labNormalPixel(0f, 0f, 200) }
        val analysis = analyzeReliefSurface(pixels, 16, 16, 16)
        assertEquals(TriangleRecord.RELIEF_MODE_NONE, analysis.mode)
        assertEquals(0f, analysis.authoredDepth)
    }

    @Test
    fun steppedPlateausAndSingleTexelGroovesClassifyAsSharp() {
        val stepPixels = IntArray(16 * 16) { idx ->
            labNormalPixel(0f, 0f, if (idx % 16 < 8) 255 else 128)
        }
        val step = analyzeReliefSurface(stepPixels, 16, 16, 16)
        assertEquals(TriangleRecord.RELIEF_MODE_SHARP, step.mode)
        assertEquals(0f, step.authoredDepth)

        val mortarPixels = IntArray(16 * 16) { idx ->
            val x = idx % 16
            val y = idx / 16
            val h = if (x % 8 == 0 || y % 4 == 0) 207 else 255
            labNormalPixel(0f, 0f, h)
        }
        assertEquals(TriangleRecord.RELIEF_MODE_SHARP, analyzeReliefSurface(mortarPixels, 16, 16, 16).mode)
    }

    @Test
    fun smoothWaveClassifiesAsSmoothAndRecoversAuthoredDepth() {
        val n = 32
        val authoredD = 0.12f
        val heights = FloatArray(n * n) { idx ->
            val x = idx % n
            val y = idx / n
            0.5f + 0.4f * sin(2.0 * PI * x / n).toFloat() * cos(2.0 * PI * y / n).toFloat()
        }
        val scale = authoredD * n * 0.5f
        val pixels = IntArray(n * n) { idx ->
            val x = idx % n
            val y = idx / n
            val dhdu = (heights[y * n + (x + 1) % n] - heights[y * n + (x + n - 1) % n]) * scale
            val dhdv = (heights[((y + 1) % n) * n + x] - heights[((y + n - 1) % n) * n + x]) * scale
            val gx = -dhdu
            val gy = dhdv
            val inv = 1f / sqrt(gx * gx + gy * gy + 1f)
            labNormalPixel(gx * inv, gy * inv, (heights[idx] * 255f).roundToInt())
        }
        val analysis = analyzeReliefSurface(pixels, n, n, n)
        assertEquals(TriangleRecord.RELIEF_MODE_SMOOTH, analysis.mode)
        assertEquals(authoredD, analysis.authoredDepth, 0.01f)
    }

    @Test
    fun invertedNormalsReportZeroAuthoredDepthAndCalibrationUsesMedian() {
        val n = 32
        val heights = FloatArray(n * n) { idx ->
            0.5f + 0.4f * sin(2.0 * PI * (idx % n) / n).toFloat()
        }
        val pixels = IntArray(n * n) { idx ->
            val x = idx % n
            val dhdu = (heights[(x + 1) % n] - heights[(x + n - 1) % n]) * (0.2f * n * 0.5f)
            val inv = 1f / sqrt(dhdu * dhdu + 1f)
            labNormalPixel(dhdu * inv, 0f, (heights[idx] * 255f).roundToInt())
        }
        assertEquals(0f, analyzeReliefSurface(pixels, n, n, n).authoredDepth)
        assertEquals(DEFAULT_FALLBACK_RELIEF_DEPTH, calibratePackReliefDepth(emptyList()))
        assertEquals(0.11f, calibratePackReliefDepth(listOf(0.05f, 0.11f, 0.80f)), 1e-6f)
        assertEquals(MAX_RELIEF_DEPTH, calibratePackReliefDepth(listOf(0.9f, 1.2f)), 1e-6f)
    }

    @Test
    fun spriteTableMatchesFullSpriteAndRejectsSubRectangles() {
        val table = ReliefSpriteTable.of(
            256, 256,
            listOf(ReliefSprite(32, 64, 16, 16, TriangleRecord.RELIEF_MODE_SMOOTH)),
        )
        val full = table.lookupFullSprite(32f / 256f, 64f / 256f, 48f / 256f, 80f / 256f)
        assertNotNull(full)
        assertEquals(TriangleRecord.RELIEF_MODE_SMOOTH, full.mode)

        assertNull(table.lookupFullSprite(32f / 256f, 64f / 256f, 48f / 256f, 72f / 256f))
        assertNull(table.lookupFullSprite(36f / 256f, 64f / 256f, 48f / 256f, 80f / 256f))
    }
}
