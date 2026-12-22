package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.materials.AtlasAlphaMask
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityMicromapDataTest {
    private val size = 32

    /** The lookup the hardware does, from the floating-point listing in VK_EXT_opacity_micromap. */
    private fun hardwareIndex(u: Float, v: Float, level: Int): Int {
        val n = 1 shl level
        var iu = (u * n).toInt()
        var iv = (v * n).toInt()
        val uf = u * n - iu
        val vf = v * n - iv
        iu = minOf(iu, n - 1); iv = minOf(iv, n - 1)
        val iuv = iu + iv
        if (iuv >= n) iu -= iuv - n + 1
        var iw = (iu + iv).inv()
        if (uf + vf >= 1f && iuv < n - 1) iw--
        val b0 = (iu xor iw).inv() and (n - 1)
        val t = (iu xor iv) and b0
        var f = t
        f = f xor (f ushr 1); f = f xor (f ushr 2); f = f xor (f ushr 4); f = f xor (f ushr 8)
        val b1 = ((f xor iu) and b0.inv()) or t
        return (0..<level).sumOf { (((b0 ushr it) and 1) shl (2 * it)) + (((b1 ushr it) and 1) shl (2 * it + 1)) }
    }

    @Test
    fun raysPassAndStopWhereThePictureSaysSo() {
        val random = Random(3)
        val blobs = IntArray(size * size) { if (it % size / 4 * 7 + it / size / 4 * 5 and 3 == 0) 0 else 255 }
        val mask = AtlasAlphaMask(size, size, IntArray(size * size / 2) { blobs[it * 2] or (blobs[it * 2 + 1] shl 16) })
        val triangles = listOf(floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f), floatArrayOf(1f, 1f, 1f, 0f, 0f, 0f), floatArrayOf(.25f, .5f, .75f, .5f, .5f, 1f))
        for (uvs in triangles) for (level in 1..OpacityMicromapData.levelFor(mask, uvs, 12)) {
            val states = OpacityMicromapData.bakeTriangle(mask, uvs, level)
            var decided = 0
            repeat(4000) {
                var b = random.nextFloat()
                var c = random.nextFloat()
                if (b + c > 1f) { b = 1f - b; c = 1f - c }
                val state = OpacityMicromapData.stateAt(states, hardwareIndex(b, c, level))
                if (state > 1) return@repeat
                val u = ((uvs[0] + (uvs[2] - uvs[0]) * b + (uvs[4] - uvs[0]) * c) * size).toInt().coerceIn(0, size - 1)
                val v = ((uvs[1] + (uvs[3] - uvs[1]) * b + (uvs[5] - uvs[1]) * c) * size).toInt().coerceIn(0, size - 1)
                assertEquals(blobs[v * size + u] / 255, state, "level $level at $b $c")
                decided++
            }
            if (1 shl level >= size / 2) assertTrue(decided > 1500, "level $level decided only $decided")
        }
    }
}
