package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.test.Test
import kotlin.test.assertEquals

class SolidTangentTest {
    @Test
    fun uvRotationAndMirroringPreserveTangentAndHandedness() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val cases = listOf(
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f) to floatArrayOf(1f, 0f, 1f),
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 1f) to floatArrayOf(-1f, 0f, -1f),
            floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f) to floatArrayOf(0f, 1f, 1f),
            floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f) to floatArrayOf(0f, -1f, 1f),
        )
        for ((uv, expected) in cases) {
            val builder = PackedTrianglesBuilder()
            builder.appendTri(vertices, uv, FloatArray(9) { 1f }, 0, 1, 2,
                opaque = true, translucent = false, emissionLevel = 0f, cellIndex = 0)
            val accel = packHwSectionAccel(builder.buildHw())
            val words = accel.attrs
            assertEquals(1, accel.opaqueTriCount)
            assertEquals(TriangleRecord.FLAG_TANGENT, words[6] and TriangleRecord.FLAG_TANGENT)
            assertEquals(expected[0], TriangleRecord.unpackSnorm16(words[9], high = true))
            assertEquals(expected[1], TriangleRecord.unpackSnorm16(words[10], high = false))
            assertEquals(0f, TriangleRecord.unpackSnorm16(words[10], high = true))
            assertEquals(expected[2] < 0f, words[6] and TriangleRecord.FLAG_LEFT_HANDED != 0)
        }
    }

    @Test
    fun cutoutAndTranslucentTrianglesPreserveMirroredTangentLikeSolid() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val mirroredUv = floatArrayOf(1f, 0f, 0f, 0f, 1f, 1f)
        val builder = PackedTrianglesBuilder()
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = true, translucent = false, emissionLevel = 0f, cellIndex = 0)
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = false, translucent = false, emissionLevel = 0f, cellIndex = 0, cutout = true, deduplicate = false)
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = false, translucent = true, emissionLevel = 0f, cellIndex = 0, deduplicate = false)
        val accel = packHwSectionAccel(builder.buildHw())
        for (tri in 0..<3) {
            val base = tri * TriangleRecord.UINTS
            assertEquals(TriangleRecord.FLAG_TANGENT, accel.attrs[base + 6] and TriangleRecord.FLAG_TANGENT)
            assertEquals(TriangleRecord.FLAG_LEFT_HANDED, accel.attrs[base + 6] and TriangleRecord.FLAG_LEFT_HANDED)
            assertEquals(-1f, TriangleRecord.unpackSnorm16(accel.attrs[base + 9], high = true))
            assertEquals(0f, TriangleRecord.unpackSnorm16(accel.attrs[base + 10], high = false))
            assertEquals(0f, TriangleRecord.unpackSnorm16(accel.attrs[base + 10], high = true))
        }
    }
}
