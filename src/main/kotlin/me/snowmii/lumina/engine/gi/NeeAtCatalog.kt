package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.emitterCell
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.GpuParticleBucket
import me.snowmii.lumina.engine.geometry.GpuPoseBucket
import me.snowmii.lumina.engine.geometry.GpuPoseShape
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

internal fun sectionNeeAtTriangles(accel: SectionAccelArrays): IntArray {
    var candidates = 0
    for (triangle in 0..<accel.triangleCount) {
        val emission = TriangleRecord.emission(accel.attrs, accel.recordOffset(triangle))
        if (emission != 0f && emission.isFinite()) candidates++
    }
    if (candidates == 0) return IntArray(0)
    val out = IntArray(candidates * NeeAtCatalog.TRIANGLE_WORDS)
    var cursor = 0
    for (triangle in 0..<accel.triangleCount) {
        val attr = accel.recordOffset(triangle)
        val emission = TriangleRecord.emission(accel.attrs, attr)
        if (emission == 0f || !emission.isFinite()) continue
        val base = triangle * 9
        val cell = emitterCell(accel.vertices, base)
        if (cell < 0) continue
        val v = accel.vertices
        val e1x = v[base + 3] - v[base]; val e1y = v[base + 4] - v[base + 1]; val e1z = v[base + 5] - v[base + 2]
        val e2x = v[base + 6] - v[base]; val e2y = v[base + 7] - v[base + 1]; val e2z = v[base + 8] - v[base + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val area = 0.5f * sqrt(nx * nx + ny * ny + nz * nz)
        if (!area.isFinite() || area <= 1e-10f) continue
        val tint = TriangleRecord.tint(accel.attrs, attr)
        out[cursor + 3] = cell
        for (axis in 0..2) {
            out[cursor + 4 + axis] = v[base + axis].toRawBits()
            out[cursor + 8 + axis] = (v[base + 3 + axis] - v[base + axis]).toRawBits()
            out[cursor + 12 + axis] = (v[base + 6 + axis] - v[base + axis]).toRawBits()
        }
        out[cursor + 7] = emission.toRawBits()
        out[cursor + 11] = tint
        out[cursor + 15] = area.toRawBits()
        val sharedSecond = accel.sharedSecond(triangle)
        for (corner in 0..2) {
            val uv = TriangleRecord.packedUv(accel.attrs, attr, corner, sharedSecond)
            out[cursor + UV_WORD + corner * 2] = TriangleRecord.u(uv).toRawBits()
            out[cursor + UV_WORD + corner * 2 + 1] = TriangleRecord.v(uv).toRawBits()
        }
        val layer = TriangleRecord.flags(accel.attrs, attr) and TriangleRecord.LAYER_MASK
        out[cursor + NeeAtCatalog.CUTOUT_WORD] = if (layer == TriangleRecord.LAYER_CUTOUT) 1 else 0
        cursor += NeeAtCatalog.TRIANGLE_WORDS
    }
    return if (cursor == out.size) out else out.copyOf(cursor)
}

private const val UV_WORD = 16

internal class NeeAtCatalog(
    val words: IntArray,
    val triangleCount: Int,
    val hashSize: Int,
    val wordCount: Int = words.size,
    private val spans: List<SectionSpan> = emptyList(),
) {
    /** One section's lights at `[first, first + count)`; [source] is the section's capture array, compared by identity. */
    internal class SectionSpan(val x: Int, val y: Int, val z: Int, val source: IntArray, val count: Int, val first: Int) {
        val key: Long get() = SectionPos.asLong(x, y, z)
    }

    internal class Remap(val oldToNew: IntArray, val newToOld: IntArray)

    val lightCount: Int get() = triangleCount + DISTANT_LIGHTS

    fun sameWords(other: NeeAtCatalog): Boolean =
        java.util.Arrays.equals(words, 0, wordCount, other.words, 0, other.wordCount)

    class Workspace {
        private var words = IntArray(0)
        internal val remapIndex = Long2IntOpenHashMap().apply { defaultReturnValue(NO_LIGHT) }
        internal val spanIndex = Long2ObjectOpenHashMap<SectionSpan>()

        fun storage(required: Int): IntArray {
            if (words.size < required) {
                words = IntArray(maxOf(required, minOf(words.size + words.size / 2, capacityWords(MAX_TRIANGLES).toInt())))
            }
            return words
        }
    }

    companion object {
        const val TRIANGLE_WORDS = 28
        const val CUTOUT_WORD = 22
        const val ENVIRONMENT_NODES = 88
        const val DISTANT_LIGHTS = ENVIRONMENT_NODES + 1
        const val MAX_TRIANGLES = 262_144 - DISTANT_LIGHTS

        fun build(
            workspace: Workspace? = null,
            forEachSection: ((Int, Int, Int, IntArray) -> Unit) -> Unit,
        ): NeeAtCatalog {
            val sections = ArrayList<SectionSpan>()
            var count = 0
            forEachSection { x, y, z, triangles ->
                require(triangles.size % TRIANGLE_WORDS == 0)
                val take = minOf(triangles.size / TRIANGLE_WORDS, MAX_TRIANGLES - count)
                if (take > 0) {
                    sections += SectionSpan(x, y, z, triangles, take, count)
                    count += take
                }
            }
            val hashSize = hashSize(count)
            val hashBase = count * TRIANGLE_WORDS
            val capacity = hashBase + hashSize + count * MAX_CELLS * 2
            val words = workspace?.storage(capacity) ?: IntArray(capacity)
            words.fill(0, hashBase, hashBase + hashSize)
            var offset = 0
            for (section in sections) {
                val end = offset + section.count * TRIANGLE_WORDS
                section.source.copyInto(words, offset, endIndex = end - offset)
                while (offset < end) {
                    words[offset] = section.x
                    words[offset + 1] = section.y
                    words[offset + 2] = section.z
                    offset += TRIANGLE_WORDS
                }
            }
            var entries = 0
            val low = IntArray(3)
            val high = IntArray(3)
            for (i in 0..<count) {
                val b = i * TRIANGLE_WORDS
                cellRange(words, b, low, high)
                if ((high[0] - low[0] + 1) * (high[1] - low[1] + 1) * (high[2] - low[2] + 1) > MAX_CELLS) {
                    val cell = words[b + 3]
                    low[0] = words[b] * 16 + (cell and 15); low[1] = words[b + 1] * 16 + ((cell ushr 4) and 15)
                    low[2] = words[b + 2] * 16 + (cell ushr 8)
                    low.copyInto(high)
                }
                for (x in low[0]..high[0]) for (y in low[1]..high[1]) for (z in low[2]..high[2]) {
                    val head = hashBase + (hash(x, y, z) and (hashSize - 1))
                    val e = hashBase + hashSize + entries * 2
                    words[e] = i + 1
                    words[e + 1] = words[head]
                    words[head] = ++entries
                }
            }
            val used = hashBase + hashSize + entries * 2
            val data = if (workspace == null) words.copyOf(used) else words
            return NeeAtCatalog(data, count, hashSize, used, sections)
        }

        const val MAX_CELLS = 8
        const val FEATURE_TEX_FLAG = Int.MIN_VALUE
        const val GRAYSCALE_TEX_FLAG = 1 shl 24
        const val VERTEX_ALPHA_TEX_FLAG = 1 shl 25
        const val MATERIAL_TEXTURES_TEX_FLAG = 1 shl 26
        const val BLOCK_ATLAS_MATERIAL_TEX_FLAG = 1 shl 27
        const val CELL_PUSH = 0.01f

        fun cellRange(words: IntArray, b: Int, low: IntArray, high: IntArray) {
            val e1x = Float.fromBits(words[b + 8]); val e1y = Float.fromBits(words[b + 9]); val e1z = Float.fromBits(words[b + 10])
            val e2x = Float.fromBits(words[b + 12]); val e2y = Float.fromBits(words[b + 13]); val e2z = Float.fromBits(words[b + 14])
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val scale = CELL_PUSH / sqrt(nx * nx + ny * ny + nz * nz)
            for (axis in 0..2) {
                val e1 = Float.fromBits(words[b + 8 + axis])
                val e2 = Float.fromBits(words[b + 12 + axis])
                val push = abs(scale * when (axis) { 0 -> nx; 1 -> ny; else -> nz })
                val v0 = Float.fromBits(words[b + 4 + axis])
                low[axis] = words[b + axis] * 16 + floor(v0 + minOf(0f, e1, e2) - push).toInt()
                high[axis] = words[b + axis] * 16 + floor(v0 + maxOf(0f, e1, e2) + push).toInt()
            }
        }
        fun hashSize(lights: Int): Int = Integer.highestOneBit(maxOf(lights * 2, 16) - 1) shl 1
        fun hashCapacityWords(lights: Int): Long = lights.toLong() * MAX_CELLS * 2 + hashSize(lights)
        fun capacityWords(lights: Int): Long = lights.toLong() * TRIANGLE_WORDS + hashCapacityWords(lights)

        fun hash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)

        /**
         * Maps each previous light index to its index in [next] (`oldToNew`, offset by [DISTANT_LIGHTS]) and each
         * surviving [next] triangle back to its 0-based index in [previous] (`newToOld`) when its radiance inputs are
         * unchanged. Unmatched entries are [NO_LIGHT].
         */
        fun remap(previous: NeeAtCatalog, next: NeeAtCatalog, workspace: Workspace = Workspace()): Remap {
            val oldToNew = IntArray(previous.triangleCount) { NO_LIGHT }
            val newToOld = IntArray(next.triangleCount) { NO_LIGHT }
            if (previous.triangleCount == 0 || next.triangleCount == 0) return Remap(oldToNew, newToOld)
            val spans = workspace.spanIndex
            spans.clear()
            for (span in next.spans) spans.put(span.key, span)
            val index = workspace.remapIndex
            for (old in previous.spans) {
                val fresh = spans.get(old.key) ?: continue
                if (fresh.source === old.source) {
                    for (i in 0..<minOf(old.count, fresh.count)) {
                        oldToNew[old.first + i] = fresh.first + i + DISTANT_LIGHTS
                        newToOld[fresh.first + i] = old.first + i
                    }
                    continue
                }
                index.clear()
                for (i in fresh.first + fresh.count - 1 downTo fresh.first) {
                    index.put(key(next.words, i * TRIANGLE_WORDS), i)
                }
                for (i in old.first..<old.first + old.count) {
                    val matched = index.get(key(previous.words, i * TRIANGLE_WORDS))
                    if (matched != NO_LIGHT) {
                        oldToNew[i] = matched + DISTANT_LIGHTS
                        if (newToOld[matched] == NO_LIGHT &&
                            sameRadianceInputs(previous.words, i * TRIANGLE_WORDS, next.words, matched * TRIANGLE_WORDS)) {
                            newToOld[matched] = i
                        }
                    }
                }
            }
            spans.clear()
            return Remap(oldToNew, newToOld)
        }

        private fun sameRadianceInputs(prev: IntArray, a: Int, next: IntArray, b: Int): Boolean {
            if (prev[a + 7] != next[b + 7] || prev[a + 11] != next[b + 11]) return false
            for (w in 15..CUTOUT_WORD) if (prev[a + w] != next[b + w]) return false
            return true
        }

        private fun key(words: IntArray, b: Int): Long {
            var h = -0x340d631b7bdddcdbL
            for (offset in KEY_WORDS) h = (h xor (words[b + offset].toLong() and 0xffffffffL)) * 0x100000001b3L
            return h
        }

        private val KEY_WORDS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 14)
        const val NO_LIGHT = 0x7fffffff
    }
}

class DynamicNeeAtCatalog {
    var triangleWords = IntArray(0)
        private set
    var triangleCount = 0
        private set
    var hashWords = IntArray(0)
        private set
    var hashSize = 0
        private set
    var hashWordCount = 0
        private set

    val isEmpty: Boolean get() = triangleCount == 0

    fun clear() {
        triangleCount = 0
        hashSize = 0
        hashWordCount = 0
    }

    internal fun capture(stream: DirectFeatureStream, poses: GpuPoseStream, origin: Long, maxTriangles: Int = NeeAtCatalog.MAX_TRIANGLES) {
        clear()
        val secX = SectionPos.x(origin)
        val secY = SectionPos.y(origin)
        val secZ = SectionPos.z(origin)
        val dx = (stream.originX - SectionPos.sectionToBlockCoord(secX)).toFloat()
        val dy = (stream.originY - SectionPos.sectionToBlockCoord(secY)).toFloat()
        val dz = (stream.originZ - SectionPos.sectionToBlockCoord(secZ)).toFloat()
        appendBucket(stream.opaque, dx, dy, dz, secX, secY, secZ, maxTriangles)
        appendBucket(stream.nonOpaque, dx, dy, dz, secX, secY, secZ, maxTriangles)
        appendPoseBucket(poses.opaque, secX, secY, secZ, maxTriangles)
        appendPoseBucket(poses.nonOpaque, secX, secY, secZ, maxTriangles)
        appendParticles(poses.particles, secX, secY, secZ, maxTriangles)
        if (triangleCount > 0) buildHash()
    }

    private fun ensureTriangleCapacity(count: Int) {
        val needed = count * NeeAtCatalog.TRIANGLE_WORDS
        if (triangleWords.size < needed) {
            triangleWords = triangleWords.copyOf(maxOf(needed, maxOf(triangleWords.size * 2, 64 * NeeAtCatalog.TRIANGLE_WORDS)))
        }
    }

    private fun isDirectRadiance(packedMaterial: Int): Boolean =
        TriangleRecord.featureMaterialFlags(packedMaterial) and TerrainLayout.DIRECT_RADIANCE_FLAG != 0

    private fun featureTexInfo(packedMaterial: Int): Int {
        val texIndex = TriangleRecord.featureTextureIndex(packedMaterial)
        val matFlags = TriangleRecord.featureMaterialFlags(packedMaterial)
        var info = NeeAtCatalog.FEATURE_TEX_FLAG or texIndex
        if (matFlags and TerrainLayout.GRAYSCALE_TEXTURE_FLAG != 0) info = info or NeeAtCatalog.GRAYSCALE_TEX_FLAG
        if (matFlags and TerrainLayout.VERTEX_ALPHA_FLAG != 0) info = info or NeeAtCatalog.VERTEX_ALPHA_TEX_FLAG
        if (matFlags and TerrainLayout.MATERIAL_TEXTURES_FLAG != 0) {
            info = info or NeeAtCatalog.MATERIAL_TEXTURES_TEX_FLAG
        } else if (texIndex == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX &&
            matFlags and (TerrainLayout.PARTICLE_FLAG or TerrainLayout.GRAYSCALE_TEXTURE_FLAG) == 0
        ) {
            info = info or NeeAtCatalog.BLOCK_ATLAS_MATERIAL_TEX_FLAG
        }
        return info
    }

    private fun tryEmitTriangle(
        secX: Int, secY: Int, secZ: Int,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        u0: Float, v0: Float, u1: Float, v1: Float, u2: Float, v2: Float,
        emission: Float, tint: Int, cutout: Int, texInfo: Int,
        maxTriangles: Int,
    ) {
        if (triangleCount >= maxTriangles) return
        val e1x = x1 - x0; val e1y = y1 - y0; val e1z = z1 - z0
        val e2x = x2 - x0; val e2y = y2 - y0; val e2z = z2 - z0
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val normLen = sqrt(nx * nx + ny * ny + nz * nz)
        val area = 0.5f * normLen
        if (!area.isFinite() || area <= 1e-10f) return
        val scale = NeeAtCatalog.CELL_PUSH / normLen
        val loX = floor(x0 + minOf(0f, e1x, e2x) - abs(nx * scale)).toInt()
        val hiX = floor(x0 + maxOf(0f, e1x, e2x) + abs(nx * scale)).toInt()
        val loY = floor(y0 + minOf(0f, e1y, e2y) - abs(ny * scale)).toInt()
        val hiY = floor(y0 + maxOf(0f, e1y, e2y) + abs(ny * scale)).toInt()
        val loZ = floor(z0 + minOf(0f, e1z, e2z) - abs(nz * scale)).toInt()
        val hiZ = floor(z0 + maxOf(0f, e1z, e2z) + abs(nz * scale)).toInt()
        val cells = (hiX - loX + 1L) * (hiY - loY + 1L) * (hiZ - loZ + 1L)
        if (cells <= 0L || cells > NeeAtCatalog.MAX_CELLS) return

        val index = triangleCount++
        ensureTriangleCapacity(triangleCount)
        val b = index * NeeAtCatalog.TRIANGLE_WORDS
        val out = triangleWords
        out[b] = secX; out[b + 1] = secY; out[b + 2] = secZ; out[b + 3] = 0
        out[b + 4] = x0.toRawBits(); out[b + 5] = y0.toRawBits(); out[b + 6] = z0.toRawBits()
        out[b + 7] = emission.toRawBits()
        out[b + 8] = e1x.toRawBits(); out[b + 9] = e1y.toRawBits(); out[b + 10] = e1z.toRawBits()
        out[b + 11] = tint
        out[b + 12] = e2x.toRawBits(); out[b + 13] = e2y.toRawBits(); out[b + 14] = e2z.toRawBits()
        out[b + 15] = area.toRawBits()
        out[b + 16] = u0.toRawBits(); out[b + 17] = v0.toRawBits()
        out[b + 18] = u1.toRawBits(); out[b + 19] = v1.toRawBits()
        out[b + 20] = u2.toRawBits(); out[b + 21] = v2.toRawBits()
        out[b + NeeAtCatalog.CUTOUT_WORD] = cutout
        out[b + 23] = 0
        out[b + 24] = texInfo
        out[b + 25] = 0; out[b + 26] = 0; out[b + 27] = 0
    }

    private fun appendBucket(
        bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float,
        secX: Int, secY: Int, secZ: Int, maxTriangles: Int,
    ) {
        if (bucket.isEmpty || triangleCount >= maxTriangles) return
        val qRecs = bucket.quadRecords
        val qVerts = bucket.quadVertices
        for (q in 0 until bucket.quadCount) {
            val rb = q * TriangleRecord.UINTS
            val emission = TriangleRecord.emission(qRecs, rb)
            if (emission <= 0f || !emission.isFinite()) continue
            val packedMat = qRecs[rb + TriangleRecord.FLAGS_WORD]
            if (isDirectRadiance(packedMat)) continue
            val texInfo = featureTexInfo(packedMat)
            val tint = TriangleRecord.tint(qRecs, rb)
            val cutout = if (TriangleRecord.flags(qRecs, rb) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT) 1 else 0
            val vb = q * DirectMaterialBucket.FLOATS_PER_QUAD
            val uv0 = TriangleRecord.packedUv(qRecs, rb, 0, false)
            val uv1 = TriangleRecord.packedUv(qRecs, rb, 1, false)
            val uv2 = TriangleRecord.packedUv(qRecs, rb, 2, false)
            tryEmitTriangle(
                secX, secY, secZ,
                qVerts[vb] + dx, qVerts[vb + 1] + dy, qVerts[vb + 2] + dz,
                qVerts[vb + 3] + dx, qVerts[vb + 4] + dy, qVerts[vb + 5] + dz,
                qVerts[vb + 6] + dx, qVerts[vb + 7] + dy, qVerts[vb + 8] + dz,
                TriangleRecord.u(uv0), TriangleRecord.v(uv0),
                TriangleRecord.u(uv1), TriangleRecord.v(uv1),
                TriangleRecord.u(uv2), TriangleRecord.v(uv2),
                emission, tint, cutout, texInfo, maxTriangles,
            )
            val uv2a = TriangleRecord.packedUv(qRecs, rb, 0, true)
            val uv2b = TriangleRecord.packedUv(qRecs, rb, 1, true)
            val uv2c = TriangleRecord.packedUv(qRecs, rb, 2, true)
            tryEmitTriangle(
                secX, secY, secZ,
                qVerts[vb + 9] + dx, qVerts[vb + 10] + dy, qVerts[vb + 11] + dz,
                qVerts[vb + 12] + dx, qVerts[vb + 13] + dy, qVerts[vb + 14] + dz,
                qVerts[vb + 15] + dx, qVerts[vb + 16] + dy, qVerts[vb + 17] + dz,
                TriangleRecord.u(uv2a), TriangleRecord.v(uv2a),
                TriangleRecord.u(uv2b), TriangleRecord.v(uv2b),
                TriangleRecord.u(uv2c), TriangleRecord.v(uv2c),
                emission, tint, cutout, texInfo, maxTriangles,
            )
        }
        val tRecs = bucket.tailRecords
        val tVerts = bucket.tailVertices
        for (t in 0 until bucket.tailCount) {
            val rb = t * TriangleRecord.UINTS
            val emission = TriangleRecord.emission(tRecs, rb)
            if (emission <= 0f || !emission.isFinite()) continue
            val packedMat = tRecs[rb + TriangleRecord.FLAGS_WORD]
            if (isDirectRadiance(packedMat)) continue
            val texInfo = featureTexInfo(packedMat)
            val tint = TriangleRecord.tint(tRecs, rb)
            val cutout = if (TriangleRecord.flags(tRecs, rb) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT) 1 else 0
            val vb = t * DirectMaterialBucket.FLOATS_PER_TRIANGLE
            val uv0 = TriangleRecord.packedUv(tRecs, rb, 0, false)
            val uv1 = TriangleRecord.packedUv(tRecs, rb, 1, false)
            val uv2 = TriangleRecord.packedUv(tRecs, rb, 2, false)
            tryEmitTriangle(
                secX, secY, secZ,
                tVerts[vb] + dx, tVerts[vb + 1] + dy, tVerts[vb + 2] + dz,
                tVerts[vb + 3] + dx, tVerts[vb + 4] + dy, tVerts[vb + 5] + dz,
                tVerts[vb + 6] + dx, tVerts[vb + 7] + dy, tVerts[vb + 8] + dz,
                TriangleRecord.u(uv0), TriangleRecord.v(uv0),
                TriangleRecord.u(uv1), TriangleRecord.v(uv1),
                TriangleRecord.u(uv2), TriangleRecord.v(uv2),
                emission, tint, cutout, texInfo, maxTriangles,
            )
        }
    }

    private fun appendPoseBucket(
        bucket: GpuPoseBucket, secX: Int, secY: Int, secZ: Int, maxTriangles: Int,
    ) {
        if (bucket.count == 0 || triangleCount >= maxTriangles) return
        val px = FloatArray(4)
        val py = FloatArray(4)
        val pz = FloatArray(4)
        val pu = FloatArray(4)
        val pv = FloatArray(4)
        for (i in 0 until bucket.count) {
            val emission = bucket.emissions[i]
            if (emission <= 0f || !emission.isFinite()) continue
            val packedMat = bucket.packedMaterials[i]
            if (isDirectRadiance(packedMat)) continue
            val shape = bucket.shapes[i] ?: continue
            val texInfo = featureTexInfo(packedMat)
            val tint = bucket.tints[i]
            val cutout = if (bucket.triangleLayers[i] and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT) 1 else 0
            val m = i * GpuPoseBucket.AFFINE_FLOATS
            val m00 = bucket.transforms[m]; val m10 = bucket.transforms[m + 1]; val m20 = bucket.transforms[m + 2]; val m30 = bucket.transforms[m + 3]
            val m01 = bucket.transforms[m + 4]; val m11 = bucket.transforms[m + 5]; val m21 = bucket.transforms[m + 6]; val m31 = bucket.transforms[m + 7]
            val m02 = bucket.transforms[m + 8]; val m12 = bucket.transforms[m + 9]; val m22 = bucket.transforms[m + 10]; val m32 = bucket.transforms[m + 11]
            val faces = shape.faces
            for (face in 0 until shape.faceCount) {
                val fb = face * GpuPoseShape.FACE_WORDS
                for (c in 0 until 4) {
                    val pb = fb + c * 3
                    val lx = Float.fromBits(faces[pb])
                    val ly = Float.fromBits(faces[pb + 1])
                    val lz = Float.fromBits(faces[pb + 2])
                    px[c] = m00 * lx + m10 * ly + m20 * lz + m30
                    py[c] = m01 * lx + m11 * ly + m21 * lz + m31
                    pz[c] = m02 * lx + m12 * ly + m22 * lz + m32
                    val uv = faces[fb + GpuPoseShape.POSITION_WORDS + c]
                    pu[c] = TriangleRecord.u(uv)
                    pv[c] = TriangleRecord.v(uv)
                }
                tryEmitTriangle(
                    secX, secY, secZ,
                    px[0], py[0], pz[0], px[1], py[1], pz[1], px[2], py[2], pz[2],
                    pu[0], pv[0], pu[1], pv[1], pu[2], pv[2],
                    emission, tint, cutout, texInfo, maxTriangles,
                )
                tryEmitTriangle(
                    secX, secY, secZ,
                    px[2], py[2], pz[2], px[3], py[3], pz[3], px[0], py[0], pz[0],
                    pu[2], pv[2], pu[3], pv[3], pu[0], pv[0],
                    emission, tint, cutout, texInfo, maxTriangles,
                )
            }
        }
    }

    private fun appendParticles(
        bucket: GpuParticleBucket, secX: Int, secY: Int, secZ: Int, maxTriangles: Int,
    ) {
        if (bucket.count == 0 || triangleCount >= maxTriangles) return
        val floats = bucket.floats
        for (i in 0 until bucket.count) {
            val emission = bucket.emissions[i]
            if (emission <= 0f || !emission.isFinite()) continue
            val packedMat = bucket.packedMaterials[i]
            val texInfo = featureTexInfo(packedMat)
            val tint = bucket.tints[i]
            val f = i * GpuParticleBucket.PARTICLE_FLOATS
            val px = floats[f]; val py = floats[f + 1]; val pz = floats[f + 2]; val scale = floats[f + 3]
            val qx = floats[f + 4]; val qy = floats[f + 5]; val qz = floats[f + 6]; val qw = floats[f + 7]
            val u0 = floats[f + 8]; val u1 = floats[f + 9]; val v0 = floats[f + 10]; val v1 = floats[f + 11]
            val rx = (1f - 2f * (qy * qy + qz * qz)) * scale
            val ry = (2f * (qx * qy + qw * qz)) * scale
            val rz = (2f * (qx * qz - qw * qy)) * scale
            val ux = (2f * (qx * qy - qw * qz)) * scale
            val uy = (1f - 2f * (qx * qx + qz * qz)) * scale
            val uz = (2f * (qy * qz + qw * qx)) * scale
            val c0x = px + rx - ux; val c0y = py + ry - uy; val c0z = pz + rz - uz
            val c1x = px + rx + ux; val c1y = py + ry + uy; val c1z = pz + rz + uz
            val c2x = px - rx + ux; val c2y = py - ry + uy; val c2z = pz - rz + uz
            val c3x = px - rx - ux; val c3y = py - ry - uy; val c3z = pz - rz - uz
            tryEmitTriangle(
                secX, secY, secZ,
                c0x, c0y, c0z, c1x, c1y, c1z, c2x, c2y, c2z,
                u1, v1, u1, v0, u0, v0,
                emission, tint, 1, texInfo, maxTriangles,
            )
            tryEmitTriangle(
                secX, secY, secZ,
                c2x, c2y, c2z, c3x, c3y, c3z, c0x, c0y, c0z,
                u0, v0, u0, v1, u1, v1,
                emission, tint, 1, texInfo, maxTriangles,
            )
        }
    }

    private fun buildHash() {
        val count = triangleCount
        val size = NeeAtCatalog.hashSize(count)
        val capacity = size + count * NeeAtCatalog.MAX_CELLS * 2
        if (hashWords.size < capacity) hashWords = IntArray(maxOf(capacity, hashWords.size * 2))
        hashWords.fill(0, 0, size)
        var entries = 0
        val low = IntArray(3)
        val high = IntArray(3)
        for (i in 0 until count) {
            NeeAtCatalog.cellRange(triangleWords, i * NeeAtCatalog.TRIANGLE_WORDS, low, high)
            for (x in low[0]..high[0]) for (y in low[1]..high[1]) for (z in low[2]..high[2]) {
                val head = NeeAtCatalog.hash(x, y, z) and (size - 1)
                val e = size + entries * 2
                hashWords[e] = i + 1
                hashWords[e + 1] = hashWords[head]
                hashWords[head] = ++entries
            }
        }
        hashSize = size
        hashWordCount = size + entries * 2
    }
}
