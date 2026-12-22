package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.accel.MICROMAP_TRIANGLE_BYTES
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import java.nio.ByteBuffer
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2

data class UvTriangle(val u0: Float, val v0: Float, val u1: Float, val v1: Float, val u2: Float, val v2: Float) {
    fun values() = floatArrayOf(u0, v0, u1, v1, u2, v2)
}

internal class OpacityLayout(val indexBufferOffset: Long, val bytes: Long, val triangleCount: Int) {
    companion object {
        fun of(triangles: Int): OpacityLayout = OpacityLayout(0L, triangles.toLong() * Int.SIZE_BYTES, triangles)
    }
}

internal class AtlasOpacitySnapshot(val triangles: List<ByteArray>, maxLevel: Int) {
    val triangleCount: Int get() = triangles.size
    val levelUsage: IntArray = IntArray(maxLevel + 1).also { u -> triangles.forEach { u[OpacityMicromapData.levelOf(it)]++ } }
    val dataOffset: Long = VulkanMemory.alignUp(triangles.size * MICROMAP_TRIANGLE_BYTES, OpacityMicromapData.ALIGNMENT)
    val uploadBytes: Long = if (triangles.isEmpty()) 0L else dataOffset + VulkanMemory.alignUp(
        triangles.sumOf { it.size.toLong() },
        OpacityMicromapData.ALIGNMENT,
    )

    fun write(host: ByteBuffer) {
        val start = host.position()
        val offsets = IntArray(triangles.size)
        host.position(start + dataOffset.toInt())
        for (lv in levelUsage.lastIndex downTo 1) if (levelUsage[lv] > 0) for (i in triangles.indices) {
            if (OpacityMicromapData.levelOf(triangles[i]) != lv) continue
            offsets[i] = host.position() - start - dataOffset.toInt(); host.put(triangles[i])
        }
        host.position(start)
        for (i in triangles.indices) host.putInt(offsets[i]).putShort(OpacityMicromapData.levelOf(triangles[i]).toShort())
            .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
        host.position(start + uploadBytes.toInt())
    }
}

class AtlasOpacityRegistry internal constructor(private val mask: AtlasAlphaMask, val maxLevel: Int) {
    data class Entry(val index: Int, val level: Int)

    private val byUv = ConcurrentHashMap<UvTriangle, Entry>()
    private val triangles = ArrayList<ByteArray>()

    fun lookup(uv: UvTriangle): Entry {
        byUv[uv]?.let { return it }
        val vals = uv.values()
        val lv = OpacityMicromapData.levelFor(mask, vals, maxLevel)
        val data = OpacityMicromapData.bakeTriangle(mask, vals, lv)
        val uniform = OpacityMicromapData.uniformState(data)
        if (uniform >= 0) {
            val idx = when (uniform) {
                0 -> OpacityMicromapData.TRANSPARENT; 1 -> OpacityMicromapData.OPAQUE; else -> OpacityMicromapData.UNKNOWN
            }
            return Entry(idx, 0).also { byUv.putIfAbsent(uv, it) }
        }
        synchronized(this) {
            byUv[uv]?.let { return it }
            return Entry(triangles.size, lv).also { triangles += data; byUv[uv] = it }
        }
    }

    internal fun snapshot(): AtlasOpacitySnapshot = synchronized(this) { AtlasOpacitySnapshot(ArrayList(triangles), maxLevel) }
    internal fun snapshotCount(): Int = synchronized(this) { triangles.size }
    internal fun buildIndices(mesh: MeshBucket): IntArray? {
        if (mesh.nonOpaqueTriCount == 0) return null
        val out = IntArray(mesh.nonOpaqueTriCount)
        var anyMixed = false
        for (i in 0..<mesh.nonOpaqueTriCount) {
            val tri = mesh.opaqueTriCount + i
            val rec = mesh.recordOffset(tri)
            val layer = TriangleRecord.flags(mesh.records, rec) and TriangleRecord.LAYER_MASK
            if (layer != TriangleRecord.LAYER_CUTOUT) {
                out[i] = OpacityMicromapData.UNKNOWN; continue
            }
            val sh = mesh.sharedSecond(tri)
            val uv0 = TriangleRecord.packedUv(mesh.records, rec, 0, sh)
            val uv1 = TriangleRecord.packedUv(mesh.records, rec, 1, sh)
            val uv2 = TriangleRecord.packedUv(mesh.records, rec, 2, sh)
            val e = lookup(
                UvTriangle(
                    TriangleRecord.u(uv0),
                    TriangleRecord.v(uv0),
                    TriangleRecord.u(uv1),
                    TriangleRecord.v(uv1),
                    TriangleRecord.u(uv2),
                    TriangleRecord.v(uv2),
                ),
            )
            out[i] = e.index; if (e.index >= 0) anyMixed = true
        }
        return if (anyMixed) out else out
    }

    companion object {
        private val cache = WeakHashMap<AtlasAlphaMask, HashMap<Int, AtlasOpacityRegistry>>()
        fun forMask(mask: AtlasAlphaMask, maxLevel: Int): AtlasOpacityRegistry = synchronized(cache) {
            cache.getOrPut(mask) { HashMap() }.getOrPut(maxLevel) { AtlasOpacityRegistry(mask, maxLevel) }
        }
    }
}

object OpacityMicromapData {
    const val ALIGNMENT = 256L
    const val TRANSPARENT = -1
    const val OPAQUE = -2
    const val UNKNOWN = -3
    private const val STATE_TRANSPARENT = 0
    private const val STATE_OPAQUE = 1
    private const val STATE_UNKNOWN = 2
    private const val STATE_MIXED = 3
    private const val ALPHA_CUTOFF = 128

    fun levelFor(mask: AtlasAlphaMask, uvs: FloatArray, maxLevel: Int): Int {
        if (mask.width <= 0 || mask.height <= 0 || maxLevel <= 0) return 0
        val uSpan = (maxOf(uvs[0], uvs[2], uvs[4]) - minOf(uvs[0], uvs[2], uvs[4])) * mask.width
        val vSpan = (maxOf(uvs[1], uvs[3], uvs[5]) - minOf(uvs[1], uvs[3], uvs[5])) * mask.height
        val span = maxOf(uSpan, vSpan)
        return if (span <= 1f) 0 else ceil(log2(span.toDouble())).toInt().coerceIn(0, maxLevel)
    }

    fun levelOf(data: ByteArray): Int {
        val states = data.size * 4
        return if (states <= 1) 0 else Integer.numberOfTrailingZeros(states) / 2
    }

    fun uniformState(data: ByteArray): Int {
        val first = data[0].toInt() and 3
        if (first == STATE_MIXED) return -1
        for (i in 0..<data.size * 4) if (((data[i ushr 2].toInt() ushr ((i and 3) * 2)) and 3) != first) return -1
        return first
    }

    fun bakeTriangle(mask: AtlasAlphaMask, uvs: FloatArray, level: Int): ByteArray {
        val count = 1 shl (level * 2)
        val out = ByteArray(maxOf(1, (count + 3) / 4))
        for (micro in 0..<count) {
            val state = sampleMicro(mask, uvs, level, micro)
            out[micro ushr 2] = (out[micro ushr 2].toInt() or (state shl ((micro and 3) * 2))).toByte()
        }
        return out
    }

    fun attach(levelCounts: IntArray, indicesAddress: Long, micromap: OpacityMicromap): TriangleExtension =
        TriangleExtension { stack, triangles, _, _ ->
            triangles.attachOpacityMicromap(
                stack,
                levelCounts,
                micromap.handle,
                indicesAddress,
            )
        }

    private fun sampleMicro(mask: AtlasAlphaMask, uvs: FloatArray, level: Int, micro: Int): Int {
        var b0u = 0f
        var b0v = 0f
        var b1u = 1f
        var b1v = 0f
        var b2u = 0f
        var b2v = 1f
        for (s in level - 1 downTo 0) {
            val q = (micro ushr (s * 2)) and 3
            val m01u = (b0u + b1u) * 0.5f
            val m01v = (b0v + b1v) * 0.5f
            val m12u = (b1u + b2u) * 0.5f
            val m12v = (b1v + b2v) * 0.5f
            val m20u = (b2u + b0u) * 0.5f
            val m20v = (b2v + b0v) * 0.5f
            when (q) {
                0 -> {
                    b1u = m01u; b1v = m01v; b2u = m20u; b2v = m20v
                }

                1 -> {
                    b0u = m01u; b0v = m01v; b2u = m12u; b2v = m12v
                }

                2 -> {
                    b0u = m20u; b0v = m20v; b1u = m12u; b1v = m12v
                }

                else -> {
                    b0u = m12u; b0v = m12v; b1u = m20u; b1v = m20v; b2u = m01u; b2v = m01v
                }
            }
        }
        val uA = uvs[0] + (uvs[2] - uvs[0]) * b0u + (uvs[4] - uvs[0]) * b0v
        val vA = uvs[1] + (uvs[3] - uvs[1]) * b0u + (uvs[5] - uvs[1]) * b0v
        val uB = uvs[0] + (uvs[2] - uvs[0]) * b1u + (uvs[4] - uvs[0]) * b1v
        val vB = uvs[1] + (uvs[3] - uvs[1]) * b1u + (uvs[5] - uvs[1]) * b1v
        val uC = uvs[0] + (uvs[2] - uvs[0]) * b2u + (uvs[4] - uvs[0]) * b2v
        val vC = uvs[1] + (uvs[3] - uvs[1]) * b2u + (uvs[5] - uvs[1]) * b2v
        val x0 = floor(minOf(uA, uB, uC) * mask.width).toInt().coerceIn(0, maxOf(0, mask.width - 1))
        val x1 = floor(maxOf(uA, uB, uC) * mask.width).toInt().coerceIn(0, maxOf(0, mask.width - 1))
        val y0 = floor(minOf(vA, vB, vC) * mask.height).toInt().coerceIn(0, maxOf(0, mask.height - 1))
        val y1 = floor(maxOf(vA, vB, vC) * mask.height).toInt().coerceIn(0, maxOf(0, mask.height - 1))
        var anyOp = false
        var anyTr = false
        var anyDyn = false
        for (y in y0..y1) for (x in x0..x1) {
            val op = mask.opacity(x, y)
            when {
                op == AtlasAlphaMask.DYNAMIC_ALPHA -> anyDyn = true; op >= ALPHA_CUTOFF -> anyOp = true; else -> anyTr = true
            }
            if (anyDyn) return STATE_UNKNOWN
        }
        return when {
            anyOp && anyTr -> STATE_MIXED; anyOp -> STATE_OPAQUE; anyTr -> STATE_TRANSPARENT; else -> STATE_UNKNOWN
        }
    }
}
