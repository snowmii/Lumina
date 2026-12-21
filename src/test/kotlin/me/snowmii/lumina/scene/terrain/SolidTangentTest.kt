package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.MeshBucketBuilder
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
            val builder = MeshBucketBuilder()
            builder.appendTri(vertices, uv, FloatArray(9) { 1f }, 0, 1, 2,
                opaque = true, translucent = false, emissionLevel = 0f)
            val mesh = builder.build()
            val words = mesh.records
            assertEquals(1, mesh.opaqueTriCount)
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
        val builder = MeshBucketBuilder()
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = true, translucent = false, emissionLevel = 0f)
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = false, translucent = false, emissionLevel = 0f, cutout = true, deduplicate = false)
        builder.appendTri(vertices, mirroredUv, FloatArray(9) { 1f }, 0, 1, 2,
            opaque = false, translucent = true, emissionLevel = 0f, deduplicate = false)
        val mesh = builder.build()
        val solidTangent = mesh.records[TriangleRecord.TANGENT_WORD]
        for (tri in 0..<3) {
            val base = tri * TriangleRecord.UINTS
            val flags = TriangleRecord.flags(mesh.records, base)
            assertEquals(TriangleRecord.FLAG_TANGENT, flags and TriangleRecord.FLAG_TANGENT)
            assertEquals(TriangleRecord.FLAG_LEFT_HANDED, flags and TriangleRecord.FLAG_LEFT_HANDED)
            assertEquals(solidTangent, mesh.records[base + TriangleRecord.TANGENT_WORD])
        }
    }
}
