package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/** Four-state, level-5 opacity: 1024 microtriangles / 256 bytes per distinct UV triangle. */
internal class OpacityMicromapData(
    val indices: IntArray,
    /** Published arrays are immutable and may be shared between section packets. */
    val triangles: List<ByteArray>,
    val geometryUsage: IntArray,
    val geometryEnabled: BooleanArray,
) {
    init {
        // A bad index or usage count makes the driver's BLAS build read outside the micromap (device lost).
        require(indices.isEmpty() || triangles.isNotEmpty()) { "opacity indices without micromap triangles" }
        require(geometryUsage.size == geometryEnabled.size) { "opacity geometry arrays differ" }
        require(indices.all { it in UNKNOWN..<triangles.size }) { "opacity index outside ${triangles.size} triangles" }
        require(geometryUsage.sum() == indices.count { it >= 0 }) { "opacity usage counts differ from indices" }
    }

    val uploadBytes: Long get() = if (indices.isEmpty()) 0L else
        budgetAligned(indices.size * Int.SIZE_BYTES.toLong(), ALIGNMENT) +
            budgetAligned(triangles.size * BYTES_PER_TRIANGLE.toLong(), ALIGNMENT) +
            budgetAligned(triangles.size * DESCRIPTOR_BYTES, ALIGNMENT)

    companion object {
        const val LEVEL = 5
        const val ALIGNMENT = 256L
        const val DESCRIPTOR_BYTES = 8L
        const val BYTES_PER_TRIANGLE = (1 shl (2 * LEVEL)) / 4
        const val TRANSPARENT = -1
        const val OPAQUE = -2
        const val UNKNOWN = -3
        val EMPTY = OpacityMicromapData(IntArray(0), emptyList(), IntArray(0), BooleanArray(0))
        private const val MAX_CACHED_TRIANGLES = 16_384
        private data class BakedTriangle(val data: ByteArray, val uniform: Int)
        private class TriangleCache(mask: AtlasAlphaMask) {
            val mask = WeakReference(mask)
            val triangles = ConcurrentHashMap<UvTriangle, BakedTriangle>()
        }
        @Volatile private var sharedCache: TriangleCache? = null

        private fun cacheFor(mask: AtlasAlphaMask): TriangleCache =
            sharedCache?.takeIf { it.mask.get() === mask } ?: synchronized(this) {
                sharedCache?.takeIf { it.mask.get() === mask }
                    ?: TriangleCache(mask).also { sharedCache = it }
            }

        private fun cachedTriangle(cache: TriangleCache, mask: AtlasAlphaMask, uv: UvTriangle): BakedTriangle {
            cache.triangles[uv]?.let { return it }
            fun bake(): BakedTriangle {
                val data = bakeTriangle(mask, uv.values())
                return BakedTriangle(data, uniformState(data))
            }
            // Bound model-generated UV variation. Common atlas UVs bake once across
            // meshing workers; old atlas words are not retained by this cache.
            return if (cache.triangles.size >= MAX_CACHED_TRIANGLES) bake()
            else cache.triangles.computeIfAbsent(uv) { bake() }
        }

        fun bake(
            prepared: PreparedBlas,
            fallback: SectionAccelArrays,
            mask: AtlasAlphaMask,
        ): OpacityMicromapData {
            val indices = IntArray(prepared.triangleCount) { UNKNOWN }
            val triangles = ArrayList<ByteArray>()
            val cache = HashMap<UvTriangle, Int>()
            val shared = cacheFor(mask)
            val usage = IntArray(prepared.geometryCounts.size)
            val enabled = BooleanArray(usage.size)
            var primitive = 0
            for (g in prepared.geometryCounts.indices) {
                repeat(prepared.geometryCounts[g]) {
                    val offset = primitive * TriangleRecord.UINTS
                    val flags = fallback.attrs[offset + 6]
                    val layerAndTiling = flags and (TriangleRecord.LAYER_MASK or TriangleRecord.FLAG_TILED)
                    val uv = if (layerAndTiling == TriangleRecord.LAYER_CUTOUT)
                        UvTriangle.fromWords(fallback.attrs, offset) else null
                    if (uv != null) {
                        enabled[g] = true
                        indices[primitive] = cache.getOrPut(uv) {
                            val baked = cachedTriangle(shared, mask, uv)
                            when (baked.uniform) {
                                0 -> TRANSPARENT
                                1 -> OPAQUE
                                2 -> UNKNOWN
                                else -> {
                                    triangles.add(baked.data)
                                    triangles.lastIndex
                                }
                            }
                        }
                        if (indices[primitive] >= 0) usage[g]++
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

        /** Texels a microtriangle overlaps by more than [TEXEL_TOLERANCE]. */
        private fun texelSpan(min: Double, max: Double, size: Int): IntRange {
            var first = floor(min + TEXEL_TOLERANCE).toInt()
            var last = floor(max - TEXEL_TOLERANCE).toInt()
            if (last < first) { first = floor((min + max) * 0.5).toInt(); last = first }
            return first.coerceIn(0, size - 1)..last.coerceIn(0, size - 1)
        }

        /**
         * Microtriangles of block faces line up with texel edges; Minecraft's UV shrink and
         * interpolation roundoff only move those edges by a sliver. Counting a neighbour texel
         * for that sliver made every microtriangle along a cutout edge unknown (shader alpha test).
         */
        internal const val TEXEL_TOLERANCE = 1.0 / 32.0

        internal fun bakeTriangle(mask: AtlasAlphaMask, uv: FloatArray): ByteArray {
            require(uv.size == 6)
            val data = ByteArray(BYTES_PER_TRIANGLE)
            if (mask.width == 0 || mask.height == 0 || uv.any { !it.isFinite() }) {
                data.fill(0xAA.toByte())
                return data
            }
            val n = 1 shl LEVEL
            fun write(x: Int, y: Int, upper: Boolean) {
                val corner = if (upper) 1 else 0
                var minU = Double.POSITIVE_INFINITY
                var minV = Double.POSITIVE_INFINITY
                var maxU = Double.NEGATIVE_INFINITY
                var maxV = Double.NEGATIVE_INFINITY
                for (i in 0..2) {
                    val bx = when (i) { 0 -> x + corner; 1 -> x + 1; else -> x }
                    val cy = when (i) { 0 -> y + corner; 1 -> y; else -> y + 1 }
                    val b = bx.toDouble() / n
                    val c = cy.toDouble() / n
                    val u = (uv[0] * (1.0 - b - c) + uv[2] * b + uv[4] * c) * mask.width
                    val v = (uv[1] * (1.0 - b - c) + uv[3] * b + uv[5] * c) * mask.height
                    minU = minOf(minU, u); maxU = maxOf(maxU, u)
                    minV = minOf(minV, v); maxV = maxOf(maxV, v)
                }
                val state = classifyTexels(mask, texelSpan(minU, maxU, mask.width), texelSpan(minV, maxV, mask.height))
                val index = microtriangleIndex(x, y, upper, LEVEL)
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
            // Bound bake work for extreme UV spans. Unknown retains exact shader acceptance.
            if ((xs.last - xs.first + 1).toLong() * (ys.last - ys.first + 1) > 4096L) return 2
            var state = -1
            for (y in ys) for (x in xs) {
                val alpha = mask.opacity(x, y)
                val next = if (alpha > 255) 2 else if (alpha >= 26) 1 else 0
                if (next == 2 || state >= 0 && state != next) return 2
                state = next
            }
            return state
        }
    }
}

private data class UvTriangle(val u0: Int, val v0: Int, val u1: Int, val v1: Int, val u2: Int, val v2: Int) {
    fun values(): FloatArray = floatArrayOf(Float.fromBits(u0), Float.fromBits(v0), Float.fromBits(u1),
        Float.fromBits(v1), Float.fromBits(u2), Float.fromBits(v2))
    companion object {
        fun fromWords(a: IntArray, o: Int) = UvTriangle(a[o], a[o + 1], a[o + 2], a[o + 3], a[o + 4], a[o + 5])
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
