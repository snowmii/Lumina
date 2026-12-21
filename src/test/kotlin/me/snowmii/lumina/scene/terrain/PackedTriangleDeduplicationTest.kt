package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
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
            val builder = MeshBucketBuilder(1)
            for (overlay in order) {
                val uv = if (overlay) overlayUv else sideUv
                builder.appendTri(vertices, uv, colors, 0, 1, 2, !overlay, false, 0f, cutout = overlay)
                builder.appendTri(vertices, uv, colors, 1, 2, 0, !overlay, false, 0f, cutout = overlay)
            }
            val mesh = builder.build()
            assertEquals(2, mesh.triangleCount)
            assertEquals(1, mesh.opaqueTriCount)
            assertEquals(1, mesh.nonOpaqueTriCount)
            assertEquals(true, mesh.isOpaque(0))
            assertEquals(true, mesh.isCutout(1))
            val solidUv = floatArrayOf(
                TriangleRecord.u(mesh.packedUv(0, 0)), TriangleRecord.v(mesh.packedUv(0, 0)),
                TriangleRecord.u(mesh.packedUv(0, 1)), TriangleRecord.v(mesh.packedUv(0, 1)),
                TriangleRecord.u(mesh.packedUv(0, 2)), TriangleRecord.v(mesh.packedUv(0, 2)),
            )
            val cutUv = floatArrayOf(
                TriangleRecord.u(mesh.packedUv(1, 0)), TriangleRecord.v(mesh.packedUv(1, 0)),
                TriangleRecord.u(mesh.packedUv(1, 1)), TriangleRecord.v(mesh.packedUv(1, 1)),
                TriangleRecord.u(mesh.packedUv(1, 2)), TriangleRecord.v(mesh.packedUv(1, 2)),
            )
            assertContentEquals(sideUv, solidUv)
            assertContentEquals(overlayUv, cutUv)
        }
    }

    @Test fun growingPositionTablePreservesDistinctWindingsAndDeduplicatesCyclicPermutations() {
        val builder = MeshBucketBuilder(1)
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val colors = FloatArray(9) { 1f }
        repeat(3) {
            builder.clear()
            repeat(4096) { index ->
                val x = index.toFloat()
                val vertices = floatArrayOf(x, 0f, 0f, x + 1f, 0f, 0f, x, 1f, 0f)
                builder.appendTri(vertices, uv, colors, 0, 1, 2, true, false, 0f)
                builder.appendTri(vertices, uv, colors, 1, 2, 0, true, false, 0f)
                builder.appendTri(vertices, uv, colors, 2, 1, 0, true, false, 0f)
                builder.appendTri(vertices, uv, colors, 1, 0, 2, true, false, 0f)
            }
            val mesh = builder.build()
            assertEquals(8192, mesh.triangleCount)
            assertContentEquals(
                floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
                mesh.vertices.copyOfRange(0, 9),
            )
            assertEquals(4095f, mesh.vertices[8190 * MeshBucket.FLOATS_PER_TRIANGLE])
        }
    }

    @Test fun offsetCoplanarOverlaysNudgesCutoutAlongNormalInEitherOrder() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val standalone = floatArrayOf(2f, 0f, 0f, 3f, 0f, 0f, 2f, 1f, 0f)
        val sideUv = floatArrayOf(0f, 0f, 0.25f, 0f, 0f, 0.25f)
        val overlayUv = floatArrayOf(0.5f, 0f, 0.75f, 0f, 0.5f, 0.25f)
        val colors = FloatArray(9) { 1f }
        for (overlayFirst in listOf(false, true)) {
            val builder = MeshBucketBuilder()
            if (overlayFirst) {
                builder.appendTri(vertices, overlayUv, colors, 0, 1, 2, false, false, 0f, cutout = true)
                builder.appendTri(vertices, sideUv, colors, 0, 1, 2, true, false, 0f)
            } else {
                builder.appendTri(vertices, sideUv, colors, 0, 1, 2, true, false, 0f)
                builder.appendTri(vertices, overlayUv, colors, 0, 1, 2, false, false, 0f, cutout = true)
            }
            builder.appendTri(standalone, overlayUv, colors, 0, 1, 2, false, false, 0f, cutout = true)
            builder.offsetCoplanarOverlays()
            val mesh = builder.build()
            assertEquals(0f, mesh.vertices[2])
            assertEquals(MeshBucketBuilder.OVERLAY_NORMAL_OFFSET, mesh.vertices[MeshBucket.FLOATS_PER_TRIANGLE + 2])
            assertEquals(0f, mesh.vertices[2 * MeshBucket.FLOATS_PER_TRIANGLE + 2])
        }
    }
}
