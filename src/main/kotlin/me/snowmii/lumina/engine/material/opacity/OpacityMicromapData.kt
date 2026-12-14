package me.snowmii.lumina.engine.material.opacity

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.SectionAccelArrays
import me.snowmii.lumina.vk.accel.MICROMAP_TRIANGLE_BYTES
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import org.lwjgl.vulkan.VK10
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2

/** What sizing, building and attaching a micromap need once its input is written: counts and offsets, no arrays. */
internal class OpacityLayout(
    /** Per geometry, how many of its triangles index a micromap triangle of each subdivision level. */
    val geometryUsage: List<IntArray>,
    val geometryEnabled: BooleanArray,
    /** How many micromap triangles have each subdivision level. */
    val levelUsage: IntArray,
    indexCount: Int,
    triangleCount: Int,
    dataBytes: Long,
) {
    val triangleOffset: Long = VulkanMemory.alignUp(indexCount * Int.SIZE_BYTES.toLong(), OpacityMicromapData.ALIGNMENT)
    val dataOffset: Long = triangleOffset +
        VulkanMemory.alignUp(triangleCount * MICROMAP_TRIANGLE_BYTES, OpacityMicromapData.ALIGNMENT)
    val uploadBytes: Long = if (indexCount == 0) 0L else dataOffset + VulkanMemory.alignUp(dataBytes, OpacityMicromapData.ALIGNMENT)
    val isEmpty: Boolean get() = uploadBytes == 0L

    companion object {
        val EMPTY = OpacityLayout(emptyList(), BooleanArray(0), IntArray(0), 0, 0, 0L)
    }
}

internal class OpacityMicromapData(
    val indices: IntArray,
    val triangles: List<ByteArray>,
    geometryUsage: List<IntArray>,
    geometryEnabled: BooleanArray,
) {
    init {
        require(indices.isEmpty() || triangles.isNotEmpty()) { "opacity indices without micromap triangles" }
        require(geometryUsage.size == geometryEnabled.size) { "opacity geometry arrays differ" }
        require(indices.all { it in UNKNOWN..<triangles.size }) { "opacity index outside ${triangles.size} triangles" }
        require(geometryUsage.sumOf { it.sum() } == indices.count { it >= 0 }) { "opacity usage counts differ from indices" }
    }

    val layout = OpacityLayout(
        geometryUsage, geometryEnabled,
        IntArray(geometryUsage.firstOrNull()?.size ?: 0).also { usage -> for (states in triangles) usage[levelOf(states)]++ },
        indices.size, triangles.size, triangles.sumOf { it.size.toLong() },
    )

    /** Writes the micromap build input, laid out as [layout] says, from the start of [host]. */
    fun write(host: ByteBuffer) {
        val start = host.position()
        host.asIntBuffer().put(indices)
        val largestFirst = triangles.indices.sortedByDescending { triangles[it].size }
        val offsets = IntArray(triangles.size)
        host.position(start + layout.dataOffset.toInt())
        for (i in largestFirst) {
            offsets[i] = host.position() - start - layout.dataOffset.toInt()
            host.put(triangles[i])
        }
        host.position(start + layout.triangleOffset.toInt())
        for (i in triangles.indices) {
            host.putInt(offsets[i])
                .putShort(levelOf(triangles[i]).toShort())
                .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
        }
        host.position(start + layout.uploadBytes.toInt())
    }

    companion object {
        const val ALIGNMENT = 256L
        const val TRANSPARENT = -1
        const val OPAQUE = -2
        const val UNKNOWN = -3
        const val CUTOUT_OPACITY = 128
        val EMPTY = OpacityMicromapData(IntArray(0), emptyList(), emptyList(), BooleanArray(0))

        private data class BakedTriangle(val data: ByteArray, val uniform: Int)
        private class TriangleCache(mask: AtlasAlphaMask) {
            val mask = WeakReference(mask)
            val triangles = ConcurrentHashMap<UvTriangle, BakedTriangle>()
        }

        @Volatile
        private var sharedCache: TriangleCache? = null

        private fun cacheFor(mask: AtlasAlphaMask): TriangleCache =
            sharedCache?.takeIf { it.mask.get() === mask } ?: synchronized(this) {
                sharedCache?.takeIf { it.mask.get() === mask }
                    ?: TriangleCache(mask).also { sharedCache = it }
            }

        private fun cachedTriangle(cache: TriangleCache, mask: AtlasAlphaMask, uv: UvTriangle, maxLevel: Int): BakedTriangle =
            cache.triangles.computeIfAbsent(uv) {
                val values = uv.values()
                val data = bakeTriangle(mask, values, levelFor(mask, values, maxLevel))
                BakedTriangle(data, uniformState(data))
            }

        fun bake(accel: SectionAccelArrays, mask: AtlasAlphaMask, maxLevel: Int): OpacityMicromapData {
            val geometries = accel.geometries
            val indices = IntArray(accel.triangleCount) { UNKNOWN }
            val triangles = ArrayList<ByteArray>()
            val cache = HashMap<UvTriangle, Int>()
            val probe = UvTriangle()
            val shared = cacheFor(mask)
            val usage = List(geometries.size) { IntArray(maxLevel + 1) }
            val enabled = BooleanArray(usage.size)
            var primitive = 0
            for ((g, geometry) in geometries.withIndex()) {
                repeat(geometry.triangleCount) {
                    val offset = accel.recordOffset(primitive)
                    val flags = TriangleRecord.flags(accel.attrs, offset)
                    if (flags and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT) {
                        enabled[g] = true
                        probe.read(accel.attrs, offset, accel.sharedSecond(primitive))
                        indices[primitive] = cache[probe] ?: run {
                            val uv = probe.copy()
                            val baked = cachedTriangle(shared, mask, uv, maxLevel)
                            val index = when (baked.uniform) {
                                0 -> TRANSPARENT
                                1 -> OPAQUE
                                2 -> UNKNOWN
                                else -> {
                                    triangles.add(baked.data)
                                    triangles.lastIndex
                                }
                            }
                            cache[uv] = index
                            index
                        }
                        indices[primitive].takeIf { it >= 0 }?.let { usage[g][levelOf(triangles[it])]++ }
                    }
                    primitive++
                }
            }
            // Uniform-only packets skip the micromap: a null-micromap index buffer faulted NVIDIA BLAS builds.
            return if (triangles.isEmpty()) EMPTY else OpacityMicromapData(indices, triangles, usage, enabled)
        }

        private fun uniformState(data: ByteArray): Int = when {
            data.all { it == 0.toByte() } -> 0
            data.all { it == 0x55.toByte() } -> 1
            data.all { it == 0xAA.toByte() } -> 2
            else -> -1
        }

        private fun texelSpan(min: Double, max: Double, size: Int, tolerance: Double): IntRange {
            var first = floor(min + tolerance).toInt()
            var last = floor(max - tolerance).toInt()
            if (last < first) {
                first = floor((min + max) * 0.5).toInt(); last = first
            }
            return first.coerceIn(0, size - 1)..last.coerceIn(0, size - 1)
        }

        // TextureAtlasSprite.getU/getV in 26.3 map sprite edges directly with float multiply and add.
        internal fun texelTolerance(atlasSize: Int): Double = Math.ulp(1f).toDouble() * atlasSize

        /** The level whose microtriangle edges are at most one texel long, so a texel-aligned triangle needs no shader test. */
        internal fun levelFor(mask: AtlasAlphaMask, uv: FloatArray, maxLevel: Int): Int {
            var span = 1.0
            for (i in 0..2) {
                val j = (i + 1) % 3
                span = maxOf(span, abs(uv[2 * j] - uv[2 * i]) * mask.width.toDouble(),
                    abs(uv[2 * j + 1] - uv[2 * i + 1]) * mask.height.toDouble())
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
                val state = classifyTexels(
                    mask, texelSpan(minU, maxU, mask.width, toleranceU),
                    texelSpan(minV, maxV, mask.height, toleranceV),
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

        private fun classifyTexels(mask: AtlasAlphaMask, xs: IntRange, ys: IntRange): Int {
            var state = -1
            for (y in ys) for (x in xs) {
                val alpha = mask.opacity(x, y)
                val next = if (alpha > 255) 2 else if (alpha >= CUTOUT_OPACITY) 1 else 0
                if (next == 2 || state >= 0 && state != next) return 2
                state = next
            }
            return state
        }
    }
}

private data class UvTriangle(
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

/** The build of this micromap from input written by [OpacityMicromapData.write] at [inputAddress]. */
internal fun OpacityMicromap.build(layout: OpacityLayout, inputAddress: Long, scratchAddress: Long): OpacityMicromap.Build {
    check(handle != VK10.VK_NULL_HANDLE && !layout.isEmpty)
    return OpacityMicromap.Build(
        handle, inputAddress, inputAddress + layout.dataOffset, inputAddress + layout.triangleOffset, scratchAddress,
        layout.levelUsage,
    )
}
