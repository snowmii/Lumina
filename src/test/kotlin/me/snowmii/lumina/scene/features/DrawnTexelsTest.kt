package me.snowmii.lumina.scene.features

import kotlin.test.Test
import kotlin.test.assertContentEquals

class DrawnTexelsTest {
    @Test
    fun aGlowLayerKeepsOnlyTheFacesThatShowSomething() {
        val eye = DrawnTexels(16, 16) { x, y -> x == 8 && y == 3 }
        val faces = listOf(
            face(8f, 0f, 16f, 8f), face(8f, 3f, 9f, 4f), face(9f, 4f, 8f, 3f),
            face(0f, 0f, 8f, 8f), face(8f, 4f, 16f, 8f), face(9f, 0f, 16f, 8f),
        )
        val shape = checkNotNull(FeatureShape.of(faces.size) { face, corner, put ->
            put(0f, 0f, 0f, faces[face][corner * 2], faces[face][corner * 2 + 1])
        })
        assertContentEquals(intArrayOf(0, 1, 2), FeatureShapes().facesDrawnBy(eye, shape))
    }

    private fun face(u0: Float, v0: Float, u1: Float, v1: Float) =
        floatArrayOf(u0, v0, u1, v0, u1, v1, u0, v1).also { for (i in it.indices) it[i] /= 16f }
}
