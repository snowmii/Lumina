package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import me.snowmii.lumina.engine.accel.terrain.packHwSectionAccel
import kotlin.test.Test
import kotlin.test.assertEquals

class SolidTangentTest {
    @Test
    fun uvRotationAndMirroringPreserveTangentAndHandedness() {
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val cases = listOf(
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f) to false,
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 1f) to true,
            floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f) to false,
            floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f) to false,
        )
        val tangents = HashSet<Int>()
        for ((uv, leftHanded) in cases) {
            val builder = PackedTrianglesBuilder()
            builder.appendTri(vertices, uv, FloatArray(9) { 1f }, 0, 1, 2,
                opaque = true, translucent = false, emissionLevel = 0f, cellIndex = 0)
            val accel = packHwSectionAccel(builder.borrowHw())
            val words = accel.attrs
            assertEquals(1, accel.opaqueTriCount)
            val flags = TriangleRecord.flags(words, 0)
            assertEquals(TriangleRecord.FLAG_TANGENT, flags and TriangleRecord.FLAG_TANGENT)
            tangents += words[TriangleRecord.TANGENT_WORD]
            assertEquals(leftHanded, flags and TriangleRecord.FLAG_LEFT_HANDED != 0)
        }
        assertEquals(cases.size, tangents.size)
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
        val accel = packHwSectionAccel(builder.borrowHw())
        val solidTangent = accel.attrs[TriangleRecord.TANGENT_WORD]
        for (tri in 0..<3) {
            val base = tri * TriangleRecord.UINTS
            val flags = TriangleRecord.flags(accel.attrs, base)
            assertEquals(TriangleRecord.FLAG_TANGENT, flags and TriangleRecord.FLAG_TANGENT)
            assertEquals(TriangleRecord.FLAG_LEFT_HANDED, flags and TriangleRecord.FLAG_LEFT_HANDED)
            assertEquals(solidTangent, accel.attrs[base + TriangleRecord.TANGENT_WORD])
        }
    }
}
