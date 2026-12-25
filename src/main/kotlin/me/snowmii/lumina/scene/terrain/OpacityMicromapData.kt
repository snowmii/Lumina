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
import kotlin.math.roundToInt

data class UvTriangle(val u0: Float, val v0: Float, val u1: Float, val v1: Float, val u2: Float, val v2: Float) {
    fun values() = floatArrayOf(u0, v0, u1, v1, u2, v2)
}

/** For each cutout triangle of a mesh, its picture in [registry] or one of the uniform states. */
class OpacityIndices internal constructor(
    internal val registry: AtlasOpacityRegistry, val values: IntArray, internal val levelUsage: IntArray, internal val highest: Int,
)

/** The pictures of a registry on the GPU, alive until the last geometry using them is closed. */
internal class SharedMicromap(val registry: AtlasOpacityRegistry, val triangleCount: Int, private val micromap: OpacityMicromap) {
    val handle: Long get() = micromap.handle
    private var users = 1

    fun retain(): AutoCloseable {
        users++
        return AutoCloseable(::release)
    }

    fun release() {
        if (--users == 0) micromap.close()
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
    /** Null unless some triangle has a picture: the driver faults on geometry that only has uniform states. */
    internal fun buildIndices(mesh: MeshBucket): OpacityIndices? {
        val values = IntArray(mesh.nonOpaqueTriCount)
        val usage = IntArray(maxLevel + 1)
        for (i in values.indices) {
            val tri = mesh.opaqueTriCount + i
            val rec = mesh.recordOffset(tri)
            val flags = TriangleRecord.flags(mesh.records, rec)
            if (flags and TriangleRecord.LAYER_MASK != TriangleRecord.LAYER_CUTOUT || flags and TriangleRecord.FLAG_SUBMERGED != 0) {
                values[i] = OpacityMicromapData.UNKNOWN; continue
            }
            val shared = mesh.sharedSecond(tri)
            val a = TriangleRecord.packedUv(mesh.records, rec, 0, shared)
            val b = TriangleRecord.packedUv(mesh.records, rec, 1, shared)
            val c = TriangleRecord.packedUv(mesh.records, rec, 2, shared)
            val entry = lookup(
                UvTriangle(
                    TriangleRecord.u(a), TriangleRecord.v(a), TriangleRecord.u(b), TriangleRecord.v(b), TriangleRecord.u(c), TriangleRecord.v(c),
                ),
            )
            values[i] = entry.index
            if (entry.index >= 0) usage[entry.level]++
        }
        val highest = values.maxOrNull() ?: OpacityMicromapData.UNKNOWN
        return if (highest >= 0) OpacityIndices(this, values, usage, highest) else null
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
    private const val STATES_PER_BYTE = 4
    internal const val ALPHA_CUTOFF = 128

    /** One small triangle per texel along the longest side. */
    fun levelFor(mask: AtlasAlphaMask, uvs: FloatArray, maxLevel: Int): Int {
        val uSpan = (maxOf(uvs[0], uvs[2], uvs[4]) - minOf(uvs[0], uvs[2], uvs[4])) * mask.width
        val vSpan = (maxOf(uvs[1], uvs[3], uvs[5]) - minOf(uvs[1], uvs[3], uvs[5])) * mask.height
        val texels = maxOf(uSpan, vSpan).roundToInt()
        return ceil(log2(maxOf(texels, 1).toDouble())).toInt().coerceIn(1, maxLevel)
    }

    fun levelOf(data: ByteArray): Int = Integer.numberOfTrailingZeros(data.size * STATES_PER_BYTE) / 2

    fun stateAt(data: ByteArray, index: Int): Int = (data[index / STATES_PER_BYTE].toInt() ushr (index % STATES_PER_BYTE * 2)) and 3

    fun uniformState(data: ByteArray): Int {
        val first = stateAt(data, 0)
        return if ((1..<data.size * STATES_PER_BYTE).all { stateAt(data, it) == first }) first else -1
    }

    /** The state of each small triangle: one of its texels being different, or animated, leaves the choice to the shader. */
    fun bakeTriangle(mask: AtlasAlphaMask, uvs: FloatArray, level: Int): ByteArray {
        val n = 1 shl level
        val data = ByteArray(n * n / STATES_PER_BYTE)
        val w = mask.width
        val h = mask.height
        val maxU = maxOf(0, w - 1)
        val maxV = maxOf(0, h - 1)
        val invN = 1f / n
        val u0 = uvs[0]; val v0 = uvs[1]
        val du1 = uvs[2] - u0; val dv1 = uvs[3] - v0
        val du2 = uvs[4] - u0; val dv2 = uvs[5] - v0
        for (y in 0..<n) for (x in 0..<n - y) {
            val upperEnd = if (x + y == n - 1) 0 else 1
            for (upper in 0..upperEnd) {
                val b0 = x + upper; val c0 = y + upper
                val b1 = x + 1; val c1 = y
                val b2 = x; val c2 = y + 1
                val tu0 = (u0 + (du1 * b0 + du2 * c0) * invN) * w
                val tu1 = (u0 + (du1 * b1 + du2 * c1) * invN) * w
                val tu2 = (u0 + (du1 * b2 + du2 * c2) * invN) * w
                val tv0 = (v0 + (dv1 * b0 + dv2 * c0) * invN) * h
                val tv1 = (v0 + (dv1 * b1 + dv2 * c1) * invN) * h
                val tv2 = (v0 + (dv1 * b2 + dv2 * c2) * invN) * h
                val uLo = minOf(tu0, tu1, tu2); val uHi = maxOf(tu0, tu1, tu2)
                val vLo = minOf(tv0, tv1, tv2); val vHi = maxOf(tv0, tv1, tv2)
                val uEps = Math.ulp(maxOf(1f, uHi)) * 4f
                val vEps = Math.ulp(maxOf(1f, vHi)) * 4f
                val uFirst = floor(uLo + uEps).toInt().coerceIn(0, maxU)
                val uLast = floor(uHi - uEps).toInt().coerceIn(uFirst, maxU)
                val vFirst = floor(vLo + vEps).toInt().coerceIn(0, maxV)
                val vLast = floor(vHi - vEps).toInt().coerceIn(vFirst, maxV)
                val state = stateWithin(mask, uFirst, uLast, vFirst, vLast)
                val index = microtriangleIndex(x, y, upper != 0, level)
                data[index ushr 2] = (data[index ushr 2].toInt() or (state shl ((index and 3) shl 1))).toByte()
            }
        }
        return data
    }

    private fun stateWithin(mask: AtlasAlphaMask, uFirst: Int, uLast: Int, vFirst: Int, vLast: Int): Int {
        var opaque = false
        var transparent = false
        for (v in vFirst..vLast) for (u in uFirst..uLast) {
            val opacity = mask.opacity(u, v)
            if (opacity == AtlasAlphaMask.DYNAMIC_ALPHA) return STATE_UNKNOWN
            if (opacity >= ALPHA_CUTOFF) opaque = true else transparent = true
            if (opaque && transparent) return STATE_UNKNOWN
        }
        return if (opaque) STATE_OPAQUE else STATE_TRANSPARENT
    }

    /** Integer-grid form of the order in VK_EXT_opacity_micromap, "Micromap barycentric to space filling curve". */
    private fun microtriangleIndex(x: Int, y: Int, upper: Boolean, level: Int): Int {
        val w = (x + y).inv() - if (upper) 1 else 0
        val low = (x xor w).inv() and ((1 shl level) - 1)
        val both = (x xor y) and low
        var parity = both
        parity = parity xor (parity ushr 1)
        parity = parity xor (parity ushr 2)
        parity = parity xor (parity ushr 4)
        parity = parity xor (parity ushr 8)
        val high = ((parity xor x) and low.inv()) or both
        return spreadBits(low) or (spreadBits(high) shl 1)
    }

    private fun spreadBits(bits: Int): Int {
        var x = bits and 0xFFFF
        x = (x or (x shl 8)) and 0x00FF00FF
        x = (x or (x shl 4)) and 0x0F0F0F0F
        x = (x or (x shl 2)) and 0x33333333
        return (x or (x shl 1)) and 0x55555555
    }

    /** Cutout triangles are the last geometry of a mesh. */
    fun attach(levelCounts: IntArray, indicesAddress: Long, micromap: Long, cutoutGeometry: Int): TriangleExtension =
        TriangleExtension { stack, triangles, geometry, _ ->
            if (geometry == cutoutGeometry) triangles.attachOpacityMicromap(stack, levelCounts, micromap, indicesAddress)
        }
}
