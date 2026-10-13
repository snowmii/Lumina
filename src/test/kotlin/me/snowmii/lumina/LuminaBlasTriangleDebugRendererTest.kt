package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.AccelDebugBlas
import me.snowmii.lumina.engine.accel.computeSectionDebugBounds
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class LuminaBlasTriangleDebugRendererTest {
    @Test
    fun `standing section selects all split groups and a merged group with a different origin`() {
        val standing = SectionPos.asLong(1, 0, 0)
        val first = computeSectionDebugBounds(1, 0, 0, 1, FloatArray(9)).copy(sourceSections = setOf(standing))
        val second = first.copy()
        val merged = computeSectionDebugBounds(0, 0, 0, 1, FloatArray(9))
            .copy(sourceSections = setOf(SectionPos.asLong(0, 0, 0), standing))
        assertEquals(listOf(first, second, merged), findBlasesContaining(listOf(first, second, merged), 20.0, 8.0, 8.0))
    }

    @Test
    fun `camera above a thin floor still selects its owning section`() {
        val blas = computeSectionDebugBounds(
            1, 0, 0, 1,
            floatArrayOf(0f, 1f, 0f, 16f, 1f, 0f, 0f, 1f, 16f),
        )

        assertSame(blas, findBlasContaining(listOf(blas), 20.0, 8.0, 8.0))
    }

    @Test
    fun `findBlasContaining picks aabb that holds camera`() {
        val outside = AccelDebugBlas(0, 0, 0, 16, 16, 16, triangleCount = 1, triangleVertices = FloatArray(9))
        val inside = AccelDebugBlas(16, 0, 0, 32, 16, 16, triangleCount = 1, triangleVertices = FloatArray(9))
        assertSame(inside, findBlasContaining(listOf(outside, inside), 20.0, 8.0, 8.0))
    }

    @Test
    fun `findBlasContaining prefers smaller volume when nested`() {
        val large = AccelDebugBlas(0, 0, 0, 48, 48, 48, triangleCount = 1, triangleVertices = FloatArray(9))
        val small = AccelDebugBlas(16, 16, 16, 32, 32, 32, triangleCount = 1, triangleVertices = FloatArray(9))
        assertSame(small, findBlasContaining(listOf(large, small), 20.0, 20.0, 20.0))
    }

    @Test
    fun `findBlasContaining returns null when camera outside all`() {
        val blas = AccelDebugBlas(0, 0, 0, 16, 16, 16, triangleCount = 1, triangleVertices = FloatArray(9))
        assertNull(findBlasContaining(listOf(blas), 40.0, 8.0, 8.0))
    }
}
