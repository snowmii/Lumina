package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.SectionAccelArrays
import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.vk.accel.MICROMAP_TRIANGLE_BYTES
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2

internal class AtlasOpacitySnapshot(
    val triangles: List<ByteArray>,
    maxLevel: Int,
) {
    val triangleCount: Int get() = triangles.size
    val levelUsage: IntArray = IntArray(maxLevel + 1).also { usage ->
        for (states in triangles) usage[OpacityMicromapData.levelOf(states)]++
    }
    val dataOffset: Long = VulkanMemory.alignUp(triangles.size * MICROMAP_TRIANGLE_BYTES, OpacityMicromapData.ALIGNMENT)
    val uploadBytes: Long = if (triangles.isEmpty()) 0L
        else dataOffset + VulkanMemory.alignUp(triangles.sumOf { it.size.toLong() }, OpacityMicromapData.ALIGNMENT)

    fun write(host: ByteBuffer) {
        val start = host.position()
        val offsets = IntArray(triangles.size)
        host.position(start + dataOffset.toInt())
        for (level in levelUsage.lastIndex downTo 1) {
            if (levelUsage[level] == 0) continue
            for (i in triangles.indices) {
                val states = triangles[i]
                if (OpacityMicromapData.levelOf(states) != level) continue
                offsets[i] = host.position() - start - dataOffset.toInt()
                host.put(states)
            }
        }
        host.position(start)
        for (i in triangles.indices) {
            host.putInt(offsets[i])
                .putShort(OpacityMicromapData.levelOf(triangles[i]).toShort())
                .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
        }
        host.position(start + uploadBytes.toInt())
    }
}

internal class AtlasOpacityRegistry(
    private val mask: AtlasAlphaMask,
    val maxLevel: Int,
) {
    internal data class Entry(val index: Int, val level: Int)

    private val byUv = ConcurrentHashMap<UvTriangle, Entry>()
    private val triangles = ArrayList<ByteArray>()

    internal fun lookup(probe: UvTriangle): Entry {
        byUv[probe]?.let { return it }
        val uv = probe.copy()
        val values = uv.values()
        val level = OpacityMicromapData.levelFor(mask, values, maxLevel)
        val data = OpacityMicromapData.bakeTriangle(mask, values, level)
        val uniform = OpacityMicromapData.uniformState(data)
        if (uniform >= 0) {
            val index = when (uniform) {
                0 -> OpacityMicromapData.TRANSPARENT
                1 -> OpacityMicromapData.OPAQUE
                else -> OpacityMicromapData.UNKNOWN
            }
            val entry = Entry(index, 0)
            return byUv.putIfAbsent(uv, entry) ?: entry
        }
        synchronized(this) {
            byUv[uv]?.let { return it }
            val index = triangles.size
            triangles.add(data)
            val entry = Entry(index, level)
            byUv[uv] = entry
            return entry
        }
    }

    fun snapshot(): AtlasOpacitySnapshot = synchronized(this) {
        AtlasOpacitySnapshot(triangles.toList(), maxLevel)
    }

    companion object {
        private val byMask = WeakHashMap<AtlasAlphaMask, HashMap<Int, AtlasOpacityRegistry>>()

        fun forMask(mask: AtlasAlphaMask, maxLevel: Int): AtlasOpacityRegistry = synchronized(byMask) {
            byMask.getOrPut(mask) { HashMap() }.getOrPut(maxLevel) { AtlasOpacityRegistry(mask, maxLevel) }
        }
    }
}

internal class OpacityLayout(
    val registry: AtlasOpacityRegistry?,
    val requiredTriangles: Int,
    val geometryUsage: List<IntArray>,
    val geometryEnabled: BooleanArray,
    indexCount: Int,
) {
    val indexBytes: Long = if (requiredTriangles == 0 || indexCount == 0) 0L else indexCount * Int.SIZE_BYTES.toLong()
    val isEmpty: Boolean get() = indexBytes == 0L

    companion object {
        val EMPTY = OpacityLayout(null, 0, emptyList(), BooleanArray(0), 0)
    }
}

internal class OpacityMicromapData(
    val indices: IntArray,
    val layout: OpacityLayout,
) {
    init {
        require(layout.geometryUsage.size == layout.geometryEnabled.size) { "opacity geometry arrays differ" }
        require(layout.geometryUsage.sumOf { it.sum() } == indices.count { it >= 0 }) { "opacity usage counts differ from indices" }
    }

    fun writeIndices(host: ByteBuffer) {
        val start = host.position()
        host.asIntBuffer().put(indices)
        host.position(start + layout.indexBytes.toInt())
    }

    companion object {
        const val ALIGNMENT = 256L
        const val TRANSPARENT = -1
        const val OPAQUE = -2
        const val UNKNOWN = -3
        const val CUTOUT_OPACITY = 128
        val EMPTY = OpacityMicromapData(IntArray(0), OpacityLayout.EMPTY)

        fun bake(accel: SectionAccelArrays, mask: AtlasAlphaMask, maxLevel: Int): OpacityMicromapData {
            if (accel.nonOpaqueTriCount == 0) return EMPTY
            val geometries = accel.geometries
            val indices = IntArray(accel.triangleCount) { UNKNOWN }
            val localCache = HashMap<UvTriangle, AtlasOpacityRegistry.Entry>()
            val probe = UvTriangle()
            val registry = AtlasOpacityRegistry.forMask(mask, maxLevel)
            val usage = List(geometries.size) { IntArray(maxLevel + 1) }
            val enabled = BooleanArray(usage.size)
            var maxIndex = -1
            var primitive = 0
            for (g in geometries.indices) {
                val geometry = geometries[g]
                if (geometry.opaque) {
                    primitive += geometry.triangleCount
                    continue
                }
                repeat(geometry.triangleCount) {
                    val offset = accel.recordOffset(primitive)
                    val flags = TriangleRecord.flags(accel.attrs, offset)
                    if (flags and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT) {
                        enabled[g] = true
                        probe.read(accel.attrs, offset, accel.sharedSecond(primitive))
                        val entry = localCache[probe] ?: registry.lookup(probe).also { localCache[probe.copy()] = it }
                        indices[primitive] = entry.index
                        if (entry.index >= 0) {
                            if (entry.index > maxIndex) maxIndex = entry.index
                            usage[g][entry.level]++
                        }
                    }
                    primitive++
                }
            }
            if (maxIndex < 0) return EMPTY
            return OpacityMicromapData(indices, OpacityLayout(registry, maxIndex + 1, usage, enabled, indices.size))
        }

        internal fun uniformState(data: ByteArray): Int = when {
            data.all { it == 0.toByte() } -> 0
            data.all { it == 0x55.toByte() } -> 1
            data.all { it == 0xAA.toByte() } -> 2
            else -> -1
        }

        // TextureAtlasSprite.getU/getV in 26.3 map sprite edges directly with float multiply and add.
        internal fun texelTolerance(atlasSize: Int): Double = Math.ulp(1f).toDouble() * atlasSize

        internal fun levelFor(mask: AtlasAlphaMask, uv: FloatArray, maxLevel: Int): Int {
            var span = 1.0
            for (i in 0..2) {
                val j = (i + 1) % 3
                span = maxOf(
                    span,
                    abs(uv[2 * j] - uv[2 * i]) * mask.width.toDouble(),
                    abs(uv[2 * j + 1] - uv[2 * i + 1]) * mask.height.toDouble(),
                )
            }
            if (!span.isFinite()) return maxLevel
            return ceil(log2(span)).toInt().coerceIn(1, maxLevel)
        }

        fun levelOf(states: ByteArray): Int = (Integer.numberOfTrailingZeros(states.size) + 2) / 2

        private fun statesBytes(level: Int): Int = 1 shl (2 * level - 2)

        internal fun bakeTriangle(mask: AtlasAlphaMask, uv: FloatArray, level: Int): ByteArray {
            require(uv.size == 6 && level >= 1)
            val data = ByteArray(statesBytes(level))
            if (mask.width == 0 || mask.height == 0 || uv.any { !it.isFinite() }) {
                data.fill(0xAA.toByte())
                return data
            }
            val n = 1 shl level
            val toleranceU = texelTolerance(mask.width)
            val toleranceV = texelTolerance(mask.height)
            fun write(x: Int, y: Int, upper: Boolean) {
                val corner = if (upper) 1 else 0
                var minU = Double.POSITIVE_INFINITY
                var minV = Double.POSITIVE_INFINITY
                var maxU = Double.NEGATIVE_INFINITY
                var maxV = Double.NEGATIVE_INFINITY
                for (i in 0..2) {
                    val bx = when (i) {
                        0 -> x + corner; 1 -> x + 1; else -> x
                    }
                    val cy = when (i) {
                        0 -> y + corner; 1 -> y; else -> y + 1
                    }
                    val b = bx.toDouble() / n
                    val c = cy.toDouble() / n
                    val u = (uv[0] * (1.0 - b - c) + uv[2] * b + uv[4] * c) * mask.width
                    val v = (uv[1] * (1.0 - b - c) + uv[3] * b + uv[5] * c) * mask.height
                    minU = minOf(minU, u); maxU = maxOf(maxU, u)
                    minV = minOf(minV, v); maxV = maxOf(maxV, v)
                }
                var x0 = floor(minU + toleranceU).toInt()
                var x1 = floor(maxU - toleranceU).toInt()
                if (x1 < x0) { x0 = floor((minU + maxU) * 0.5).toInt(); x1 = x0 }
                var y0 = floor(minV + toleranceV).toInt()
                var y1 = floor(maxV - toleranceV).toInt()
                if (y1 < y0) { y0 = floor((minV + maxV) * 0.5).toInt(); y1 = y0 }
                val state = classifyTexels(
                    mask,
                    x0.coerceIn(0, mask.width - 1), x1.coerceIn(0, mask.width - 1),
                    y0.coerceIn(0, mask.height - 1), y1.coerceIn(0, mask.height - 1),
                )
                val index = microtriangleIndex(x, y, upper, level)
                val shift = (index and 3) * 2
                data[index ushr 2] = (data[index ushr 2].toInt() or (state shl shift)).toByte()
            }
            for (y in 0 until n) for (x in 0 until n - y) {
                write(x, y, false)
                if (x + y < n - 1) write(x, y, true)
            }
            return data
        }

        private fun classifyTexels(mask: AtlasAlphaMask, x0: Int, x1: Int, y0: Int, y1: Int): Int {
            var state = -1
            for (y in y0..y1) for (x in x0..x1) {
                val alpha = mask.opacity(x, y)
                val next = if (alpha > 255) 2 else if (alpha >= CUTOUT_OPACITY) 1 else 0
                if (next == 2 || state >= 0 && state != next) return 2
                state = next
            }
            return state
        }
    }
}

internal data class UvTriangle(
    private var uv0: Int = 0,
    private var uv1: Int = 0,
    private var uv2: Int = 0,
) {
    fun values(): FloatArray = floatArrayOf(
        TriangleRecord.u(uv0), TriangleRecord.v(uv0),
        TriangleRecord.u(uv1), TriangleRecord.v(uv1),
        TriangleRecord.u(uv2), TriangleRecord.v(uv2),
    )

    fun read(words: IntArray, offset: Int, sharedSecond: Boolean) {
        uv0 = TriangleRecord.packedUv(words, offset, 0, sharedSecond)
        uv1 = TriangleRecord.packedUv(words, offset, 1, sharedSecond)
        uv2 = TriangleRecord.packedUv(words, offset, 2, sharedSecond)
    }
}

/** Integer-grid form of Khronos's barycentric space-filling curve (CC-BY-4.0).
 * https://github.com/KhronosGroup/Vulkan-Docs/blob/main/appendices/VK_EXT_opacity_micromap.adoc
 */
internal fun microtriangleIndex(x: Int, y: Int, upper: Boolean, level: Int): Int {
    val w = (x + y).inv() - if (upper) 1 else 0
    var b0 = (x xor w).inv() and ((1 shl level) - 1)
    val t = (x xor y) and b0
    var f = t
    f = f xor (f ushr 1)
    f = f xor (f ushr 2)
    f = f xor (f ushr 4)
    f = f xor (f ushr 8)
    var b1 = ((f xor x) and b0.inv()) or t
    fun spread(bits: Int): Int {
        var b = bits
        b = (b or (b shl 8)) and 0x00FF00FF
        b = (b or (b shl 4)) and 0x0F0F0F0F
        b = (b or (b shl 2)) and 0x33333333
        return (b or (b shl 1)) and 0x55555555
    }
    b0 = spread(b0)
    b1 = spread(b1)
    return b0 or (b1 shl 1)
}

internal fun opacityExtension(layout: OpacityLayout, handle: Long, indicesAddress: Long) =
    TriangleExtension { stack, triangles, geometry, firstTriangle ->
        if (layout.geometryEnabled.getOrElse(geometry) { false }) {
            triangles.attachOpacityMicromap(
                stack, layout.geometryUsage[geometry], handle, indicesAddress + firstTriangle * Int.SIZE_BYTES.toLong(),
            )
        }
    }

internal fun OpacityMicromap.build(snapshot: AtlasOpacitySnapshot, inputAddress: Long, scratchAddress: Long): OpacityMicromap.Build {
    check(handle != VK10.VK_NULL_HANDLE && snapshot.uploadBytes > 0L)
    return OpacityMicromap.Build(
        handle, inputAddress + snapshot.dataOffset, inputAddress, scratchAddress,
        snapshot.levelUsage,
    )
}
