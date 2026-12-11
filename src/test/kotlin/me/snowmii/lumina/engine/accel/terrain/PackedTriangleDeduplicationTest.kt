package me.snowmii.lumina.engine.accel.terrain

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PackedTriangleDeduplicationTest {
    @Test fun coplanarGrassSideAndOverlaySurviveInEitherOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val sideUv = floatArrayOf(0f, 0f, 0.25f, 0f, 0f, 0.25f)
        val overlayUv = floatArrayOf(0.5f, 0f, 0.75f, 0f, 0.5f, 0.25f)
        val colors = FloatArray(9) { 1f }
        for (order in listOf(listOf(true, false), listOf(false, true))) {
            val builder = PackedTrianglesBuilder(1)
            for (overlay in order) {
                val uv = if (overlay) overlayUv else sideUv
                builder.appendTri(vertices, uv, colors, 0, 1, 2, !overlay, false, 0f, 0, cutout = overlay)
                builder.appendTri(vertices, uv, colors, 1, 2, 0, !overlay, false, 0f, 0, cutout = overlay)
            }
            val packed = builder.borrowHw()
            assertEquals(2, packed.count)
            for ((index, overlay) in order.withIndex()) {
                assertEquals(!overlay, PackedTriangles.opaque(packed.meta[index]))
                assertEquals(overlay, PackedTriangles.cutout(packed.meta[index]))
                val uvOffset = index * PackedTriangles.FLOATS_PER_TRI + 9
                assertContentEquals(if (overlay) overlayUv else sideUv, packed.posUvLight.copyOfRange(uvOffset, uvOffset + 6))
            }
        }
    }

    @Test fun growingPositionTablePreservesDistinctWindingsAndDeduplicatesCyclicPermutations() {
        val builder = PackedTrianglesBuilder(1)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val colors = FloatArray(9) { 1f }
        repeat(3) {
            builder.clear()
            repeat(4096) { index ->
                val x = index.toFloat()
                val vertices = floatArrayOf(x, 0f, 0f, x + 1f, 0f, 0f, x, 1f, 0f)
                builder.appendTri(vertices, uv, colors, 0, 1, 2, true, false, 0f, 0)
                builder.appendTri(vertices, uv, colors, 1, 2, 0, true, false, 0f, 0)
                builder.appendTri(vertices, uv, colors, 2, 1, 0, true, false, 0f, 0)
                builder.appendTri(vertices, uv, colors, 1, 0, 2, true, false, 0f, 0)
            }
            val packed = builder.borrowHw()
            assertEquals(8192, packed.count)
            assertContentEquals(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
                packed.posUvLight.copyOfRange(0, 9))
            assertEquals(4095f, packed.posUvLight[8190 * PackedTriangles.FLOATS_PER_TRI])
        }
    }

    @Test fun offsetCoplanarOverlaysNudgesCutoutAlongNormalInEitherOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val standalone = floatArrayOf(2f, 0f, 0f, 3f, 0f, 0f, 2f, 1f, 0f)
        val sideUv = floatArrayOf(0f, 0f, 0.25f, 0f, 0f, 0.25f)
        val overlayUv = floatArrayOf(0.5f, 0f, 0.75f, 0f, 0.5f, 0.25f)
        val colors = FloatArray(9) { 1f }
        for (overlayFirst in listOf(false, true)) {
            val builder = PackedTrianglesBuilder()
            if (overlayFirst) {
                builder.appendTri(vertices, overlayUv, colors, 0, 1, 2, false, false, 0f, 0, cutout = true)
                builder.appendTri(vertices, sideUv, colors, 0, 1, 2, true, false, 0f, 0)
            } else {
                builder.appendTri(vertices, sideUv, colors, 0, 1, 2, true, false, 0f, 0)
                builder.appendTri(vertices, overlayUv, colors, 0, 1, 2, false, false, 0f, 0, cutout = true)
            }
            builder.appendTri(standalone, overlayUv, colors, 0, 1, 2, false, false, 0f, 0, cutout = true)
            builder.offsetCoplanarOverlays()
            val packed = builder.borrowHw()
            val overlayIndex = if (overlayFirst) 0 else 1
            val solidIndex = if (overlayFirst) 1 else 0
            assertEquals(0f, packed.posUvLight[solidIndex * PackedTriangles.FLOATS_PER_TRI + 2])
            assertEquals(PackedTrianglesBuilder.OVERLAY_NORMAL_OFFSET,
                packed.posUvLight[overlayIndex * PackedTriangles.FLOATS_PER_TRI + 2])
            assertEquals(0f, packed.posUvLight[2 * PackedTriangles.FLOATS_PER_TRI + 2])
        }
    }
}
