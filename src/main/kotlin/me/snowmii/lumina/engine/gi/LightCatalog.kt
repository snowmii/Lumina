package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.GpuParticleBucket
import me.snowmii.lumina.engine.geometry.GpuPoseBucket
import me.snowmii.lumina.engine.geometry.GpuPoseShape
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** Block models are authored on a 1/16 grid; half a model pixel separates a face from the block behind it. */
private const val HALF_MODEL_PIXEL = 1f / 32f

/**
 * Glowing parallelograms (or lone triangles) in section-local coordinates, [WORDS] ints each:
 * origin, e1, e2, uv0, uvE1, uvE2, raw emission level, tint, texInfo, flags ([CUTOUT], [LONE]).
 */
internal class EmissiveQuads {
    var words = IntArray(0)
        private set
    var count = 0
        private set
    private val p = FloatArray(18)
    private val t = FloatArray(12)

    fun clear() {
        count = 0
    }

    fun toArray(): IntArray = words.copyOf(count * WORDS)

    fun corner(index: Int, x: Float, y: Float, z: Float, u: Float, v: Float) {
        p[index * 3] = x; p[index * 3 + 1] = y; p[index * 3 + 2] = z
        t[index * 2] = u; t[index * 2 + 1] = v
    }

    fun recordCorner(index: Int, vertices: FloatArray, base: Int, packedUv: Int, dx: Float = 0f, dy: Float = 0f, dz: Float = 0f) =
        corner(index, vertices[base] + dx, vertices[base + 1] + dy, vertices[base + 2] + dz,
            TriangleRecord.u(packedUv), TriangleRecord.v(packedUv))

    /** Corners 0..2 form one triangle. */
    fun lone(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(0, 1, 2, true, level, tint, texInfo, cutout)

    /** Corners 0..3 are a parallelogram in cyclic order. */
    fun parallelogram(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(1, 2, 0, false, level, tint, texInfo, cutout)

    /** Corners 0..2 and 3..5 are two triangles; merged into one parallelogram when they form one exactly. */
    fun pair(level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val own = (0..2).firstOrNull { a -> (3..5).none { b -> same(a, b) } }
        val other = (3..5).firstOrNull { b -> (0..2).none { a -> same(a, b) } }
        if (own != null && other != null) {
            val s1 = (own + 1) % 3
            val s2 = (own + 2) % 3
            if ((0..2).all { p[other * 3 + it] == p[s1 * 3 + it] + p[s2 * 3 + it] - p[own * 3 + it] } &&
                (0..1).all { t[other * 2 + it] == t[s1 * 2 + it] + t[s2 * 2 + it] - t[own * 2 + it] }
            ) {
                emit(own, s1, s2, false, level, tint, texInfo, cutout)
                return
            }
        }
        emit(0, 1, 2, true, level, tint, texInfo, cutout)
        emit(3, 4, 5, true, level, tint, texInfo, cutout)
    }

    private fun same(a: Int, b: Int) = (0..2).all { p[a * 3 + it] == p[b * 3 + it] }

    private fun emit(o: Int, s1: Int, s2: Int, lone: Boolean, level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val e1 = FloatArray(3) { p[s1 * 3 + it] - p[o * 3 + it] }
        val e2 = FloatArray(3) { p[s2 * 3 + it] - p[o * 3 + it] }
        val nx = e1[1] * e2[2] - e1[2] * e2[1]
        val ny = e1[2] * e2[0] - e1[0] * e2[2]
        val nz = e1[0] * e2[1] - e1[1] * e2[0]
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        val du1 = t[s1 * 2] - t[o * 2]; val dv1 = t[s1 * 2 + 1] - t[o * 2 + 1]
        val du2 = t[s2 * 2] - t[o * 2]; val dv2 = t[s2 * 2 + 1] - t[o * 2 + 1]
        val det = du1 * dv2 - dv1 * du2
        if (!(area > 0f) || !area.isFinite() || det == 0f || !det.isFinite()) return
        val needed = (count + 1) * WORDS
        if (words.size < needed) words = words.copyOf(maxOf(needed, words.size * 2, 64 * WORDS))
        val b = count++ * WORDS
        for (axis in 0..2) {
            words[b + axis] = p[o * 3 + axis].toRawBits()
            words[b + 3 + axis] = e1[axis].toRawBits()
            words[b + 6 + axis] = e2[axis].toRawBits()
        }
        words[b + 9] = t[o * 2].toRawBits(); words[b + 10] = t[o * 2 + 1].toRawBits()
        words[b + 11] = du1.toRawBits(); words[b + 12] = dv1.toRawBits()
        words[b + 13] = du2.toRawBits(); words[b + 14] = dv2.toRawBits()
        words[b + 15] = level.toRawBits()
        words[b + 16] = tint
        words[b + 17] = texInfo
        words[b + 18] = (if (cutout) CUTOUT else 0) or (if (lone) LONE else 0)
    }

    companion object {
        const val WORDS = 19
        const val CUTOUT = 1
        const val LONE = 2
        const val GRAYSCALE_TEX = 1 shl 24
        const val PARTICLE_TEX = 1 shl 25
        const val MATERIAL_TEXTURES_TEX = 1 shl 26
        const val BLOCK_ATLAS_MATERIAL_TEX = 1 shl 27
        const val TERRAIN_TEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX or BLOCK_ATLAS_MATERIAL_TEX
    }
}

private fun cutout(records: IntArray, base: Int) =
    TriangleRecord.flags(records, base) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT

internal fun sectionEmissiveQuads(accel: SectionAccelArrays): IntArray {
    val out = EmissiveQuads()
    var triangle = 0
    while (triangle < accel.triangleCount) {
        val attr = accel.recordOffset(triangle)
        val paired = triangle + 1 < accel.triangleCount &&
            accel.flags(triangle + 1) and TriangleRecord.FLAG_QUAD_SECOND_TRI != 0
        val level = TriangleRecord.emission(accel.attrs, attr)
        if (level != 0f && level.isFinite()) {
            for (corner in 0..2) {
                out.recordCorner(corner, accel.vertices, triangle * 9 + corner * 3,
                    TriangleRecord.packedUv(accel.attrs, attr, corner, false))
            }
            val tint = TriangleRecord.tint(accel.attrs, attr)
            val cut = cutout(accel.attrs, attr)
            if (paired) {
                for (corner in 0..2) {
                    out.recordCorner(3 + corner, accel.vertices, (triangle + 1) * 9 + corner * 3,
                        TriangleRecord.packedUv(accel.attrs, accel.recordOffset(triangle + 1), corner,
                            accel.sharedSecond(triangle + 1)))
                }
                out.pair(level, tint, EmissiveQuads.TERRAIN_TEX, cut)
            } else {
                out.lone(level, tint, EmissiveQuads.TERRAIN_TEX, cut)
            }
        }
        triangle += if (paired) 2 else 1
    }
    return out.toArray()
}

/** Glowing entity, block-entity and particle faces captured this frame, relative to the origin section. */
class DynamicEmitters {
    internal val quads = EmissiveQuads()
    var originX = 0
        private set
    var originY = 0
        private set
    var originZ = 0
        private set
    internal var textureSize: (Int) -> Int = { 0 }
        private set

    val isEmpty: Boolean get() = quads.count == 0

    fun clear() = quads.clear()

    internal fun capture(stream: DirectFeatureStream, poses: GpuPoseStream, origin: Long, textureSize: (Int) -> Int) {
        clear()
        this.textureSize = textureSize
        originX = SectionPos.x(origin)
        originY = SectionPos.y(origin)
        originZ = SectionPos.z(origin)
        val dx = (stream.originX - SectionPos.sectionToBlockCoord(originX)).toFloat()
        val dy = (stream.originY - SectionPos.sectionToBlockCoord(originY)).toFloat()
        val dz = (stream.originZ - SectionPos.sectionToBlockCoord(originZ)).toFloat()
        appendBucket(stream.opaque, dx, dy, dz)
        appendBucket(stream.nonOpaque, dx, dy, dz)
        appendPoses(poses.opaque)
        appendPoses(poses.nonOpaque)
        appendParticles(poses.particles)
    }

    private fun texInfo(packedMaterial: Int): Int {
        val texIndex = TriangleRecord.featureTextureIndex(packedMaterial)
        val flags = TriangleRecord.featureMaterialFlags(packedMaterial)
        var info = texIndex
        if (flags and TerrainLayout.GRAYSCALE_TEXTURE_FLAG != 0) info = info or EmissiveQuads.GRAYSCALE_TEX
        if (flags and TerrainLayout.VERTEX_ALPHA_FLAG != 0) info = info or EmissiveQuads.PARTICLE_TEX
        if (flags and TerrainLayout.MATERIAL_TEXTURES_FLAG != 0) {
            info = info or EmissiveQuads.MATERIAL_TEXTURES_TEX
        } else if (texIndex == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX &&
            flags and (TerrainLayout.PARTICLE_FLAG or TerrainLayout.GRAYSCALE_TEXTURE_FLAG) == 0
        ) {
            info = info or EmissiveQuads.BLOCK_ATLAS_MATERIAL_TEX
        }
        return info
    }

    private fun directRadiance(packedMaterial: Int): Boolean =
        TriangleRecord.featureMaterialFlags(packedMaterial) and TerrainLayout.DIRECT_RADIANCE_FLAG != 0

    private fun appendBucket(bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float) {
        if (bucket.isEmpty) return
        val records = bucket.quadRecords
        val vertices = bucket.quadVertices
        for (q in 0 until bucket.quadCount) {
            val rb = q * TriangleRecord.UINTS
            val level = TriangleRecord.emission(records, rb)
            val material = records[rb + TriangleRecord.FLAGS_WORD]
            if (!(level > 0f) || !level.isFinite() || directRadiance(material)) continue
            val vb = q * DirectMaterialBucket.FLOATS_PER_QUAD
            for (corner in 0..5) {
                quads.recordCorner(corner, vertices, vb + corner * 3,
                    TriangleRecord.packedUv(records, rb, corner % 3, corner >= 3), dx, dy, dz)
            }
            quads.pair(level, TriangleRecord.tint(records, rb), texInfo(material), cutout(records, rb))
        }
        val tailRecords = bucket.tailRecords
        val tailVertices = bucket.tailVertices
        for (t in 0 until bucket.tailCount) {
            val rb = t * TriangleRecord.UINTS
            val level = TriangleRecord.emission(tailRecords, rb)
            val material = tailRecords[rb + TriangleRecord.FLAGS_WORD]
            if (!(level > 0f) || !level.isFinite() || directRadiance(material)) continue
            val vb = t * DirectMaterialBucket.FLOATS_PER_TRIANGLE
            for (corner in 0..2) {
                quads.recordCorner(corner, tailVertices, vb + corner * 3,
                    TriangleRecord.packedUv(tailRecords, rb, corner, false), dx, dy, dz)
            }
            quads.lone(level, TriangleRecord.tint(tailRecords, rb), texInfo(material), cutout(tailRecords, rb))
        }
    }

    private fun appendPoses(bucket: GpuPoseBucket) {
        val m = bucket.transforms
        for (i in 0 until bucket.count) {
            val level = bucket.emissions[i]
            val material = bucket.packedMaterials[i]
            if (!(level > 0f) || !level.isFinite() || directRadiance(material)) continue
            val shape = bucket.shapes[i] ?: continue
            val tex = texInfo(material)
            val cut = bucket.triangleLayers[i] and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT
            val a = i * GpuPoseBucket.AFFINE_FLOATS
            val faces = shape.faces
            for (face in 0 until shape.faceCount) {
                val fb = face * GpuPoseShape.FACE_WORDS
                for (c in 0 until 4) {
                    val lx = Float.fromBits(faces[fb + c * 3])
                    val ly = Float.fromBits(faces[fb + c * 3 + 1])
                    val lz = Float.fromBits(faces[fb + c * 3 + 2])
                    val uv = faces[fb + GpuPoseShape.POSITION_WORDS + c]
                    quads.corner(c,
                        m[a] * lx + m[a + 1] * ly + m[a + 2] * lz + m[a + 3],
                        m[a + 4] * lx + m[a + 5] * ly + m[a + 6] * lz + m[a + 7],
                        m[a + 8] * lx + m[a + 9] * ly + m[a + 10] * lz + m[a + 11],
                        TriangleRecord.u(uv), TriangleRecord.v(uv))
                }
                quads.parallelogram(level, bucket.tints[i], tex, cut)
            }
        }
    }

    private fun appendParticles(bucket: GpuParticleBucket) {
        val f = bucket.floats
        for (i in 0 until bucket.count) {
            val level = bucket.emissions[i]
            if (!(level > 0f) || !level.isFinite()) continue
            val b = i * GpuParticleBucket.PARTICLE_FLOATS
            val px = f[b]; val py = f[b + 1]; val pz = f[b + 2]; val scale = f[b + 3]
            val qx = f[b + 4]; val qy = f[b + 5]; val qz = f[b + 6]; val qw = f[b + 7]
            val u0 = f[b + 8]; val u1 = f[b + 9]; val v0 = f[b + 10]; val v1 = f[b + 11]
            val rx = (1f - 2f * (qy * qy + qz * qz)) * scale
            val ry = (2f * (qx * qy + qw * qz)) * scale
            val rz = (2f * (qx * qz - qw * qy)) * scale
            val ux = (2f * (qx * qy - qw * qz)) * scale
            val uy = (1f - 2f * (qx * qx + qz * qz)) * scale
            val uz = (2f * (qy * qz + qw * qx)) * scale
            quads.corner(0, px + rx - ux, py + ry - uy, pz + rz - uz, u1, v1)
            quads.corner(1, px + rx + ux, py + ry + uy, pz + rz + uz, u1, v0)
            quads.corner(2, px - rx + ux, py - ry + uy, pz - rz + uz, u0, v0)
            quads.parallelogram(level, bucket.tints[i], texInfo(bucket.packedMaterials[i]), true)
        }
    }
}

/**
 * GPU light records for one batch of glowing quads, laid out as `nee_at_data.glsl` reads them. Indices are global:
 * a dynamic catalog built [after] the static one continues its numbering.
 */
internal class LightCatalog private constructor(
    val lights: IntArray,
    val groups: IntArray,
    val quads: IntArray,
    val tables: IntArray,
    val hash: IntArray,
    val hashMask: Int,
    val lightBase: Int, val groupBase: Int, val quadBase: Int, val tableBase: Int, val pixelBase: Int,
    val pixelCount: Int,
) {
    class Source(val sectionX: Int, val sectionY: Int, val sectionZ: Int, val quads: IntArray, val count: Int = quads.size / EmissiveQuads.WORDS)

    private data class TableKey(val texInfo: Int, val x: Int, val y: Int, val w: Int, val h: Int, val tint: Int, val level: Int, val cutout: Int)

    val lightCount: Int get() = lights.size / LIGHT_WORDS
    val groupCount: Int get() = groups.size / GROUP_WORDS
    val quadCount: Int get() = quads.size / QUAD_WORDS
    val tableCount: Int get() = tables.size / TABLE_WORDS
    val lightEnd: Int get() = lightBase + lightCount
    val groupEnd: Int get() = groupBase + groupCount
    val quadEnd: Int get() = quadBase + quadCount
    val tableEnd: Int get() = tableBase + tableCount
    val pixelEnd: Int get() = pixelBase + pixelCount

    companion object {
        const val LIGHT_WORDS = 4
        const val GROUP_WORDS = 10
        const val QUAD_WORDS = 17
        const val TABLE_WORDS = 11
        const val PIXEL_WORDS = 2
        /** `nee_at_data.glsl`: sun, moon, then a 16x16 grid of equal-area sky patches. */
        const val ENVIRONMENT_PATCHES = 16 * 16
        const val ENVIRONMENT_PATCH_WORDS = 2
        const val DISTANT_LIGHTS = 2 + ENVIRONMENT_PATCHES
        /** RTXPT LightingConfig.h RTXPT_LIGHTING_MAX_LIGHTS. */
        const val MAX_LIGHTS = 512 * 1024
        private const val AXIS_OTHER = 6
        private const val AXIS_CLASSES = 7

        val EMPTY = build(emptyList(), { 0 }, null, 0)

        fun hash(x: Int, y: Int, z: Int): Int = (x * 73856093) xor (y * 19349663) xor (z * 83492791)

        fun hashSize(entries: Int): Int = Integer.highestOneBit(maxOf(entries * 2, 16) - 1) shl 1

        fun build(sources: List<Source>, textureSize: (Int) -> Int, after: LightCatalog?, maxLights: Int): LightCatalog {
            val lightBase = after?.lightEnd ?: 0
            val groupBase = after?.groupEnd ?: 0
            val quadBase = after?.quadEnd ?: 0
            val tableBase = after?.tableEnd ?: 0
            val pixelBase = after?.pixelEnd ?: 0
            val total = sources.sumOf { it.count }
            val keys = LongArray(total)
            val sourceOf = IntArray(total)
            val blocks = IntArrayList()
            val lightOf = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
            var kept = 0
            var global = 0
            for ((s, source) in sources.withIndex()) {
                val w = source.quads
                for (q in 0 until source.count) {
                    val b = q * EmissiveQuads.WORDS
                    val index = global++
                    val size = textureSize(w[b + 17] and 0x00ffffff)
                    if (size ushr 16 == 0 || size and 0xffff == 0) continue
                    val e1 = vec(w, b + 3); val e2 = vec(w, b + 6)
                    val n = cross(e1, e2)
                    val length = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
                    val lone = w[b + 18] and EmissiveQuads.LONE != 0
                    val share = if (lone) 1f / 3f else 0.5f
                    val block = IntArray(3) { axis ->
                        val centroid = Float.fromBits(w[b + axis]) + (e1[axis] + e2[axis]) * share
                        SectionPos.sectionToBlockCoord(source.sectionAxis(axis)) +
                            floor(centroid - n[axis] / length * HALF_MODEL_PIXEL).toInt()
                    }
                    val blockKey = BlockPos.asLong(block[0], block[1], block[2])
                    var light = lightOf.get(blockKey)
                    if (light < 0) {
                        if (lightOf.size >= maxLights) continue
                        light = lightOf.size
                        lightOf.put(blockKey, light)
                        blocks.add(block[0]); blocks.add(block[1]); blocks.add(block[2])
                    }
                    keys[kept] = ((light.toLong() * AXIS_CLASSES + axisClass(n)) shl 32) or index.toLong()
                    sourceOf[index] = s
                    kept++
                }
            }
            java.util.Arrays.sort(keys, 0, kept)

            val lights = IntArray(lightOf.size * LIGHT_WORDS)
            val groups = IntArrayList()
            val quads = IntArray(kept * QUAD_WORDS)
            val tables = IntArrayList()
            val tableOf = Object2IntOpenHashMap<TableKey>().apply { defaultReturnValue(-1) }
            val entries = IntArrayList()
            val touched = LongOpenHashSet()
            var pixels = 0
            var groupStart = -1
            var lightKey = -1
            var groupKey = -1L
            val firstInSource = IntArray(sources.size)
            for (s in 1 until sources.size) firstInSource[s] = firstInSource[s - 1] + sources[s - 1].count

            fun closeGroup() {
                if (groupStart < 0) return
                for (block in touched.iterator()) {
                    entries.add(hash(BlockPos.getX(block), BlockPos.getY(block), BlockPos.getZ(block)))
                    entries.add(groupBase + groupStart / GROUP_WORDS)
                }
                touched.clear()
            }

            for (k in 0 until kept) {
                val key = keys[k]
                val index = key.toInt()
                val classKey = (key ushr 32).toInt()
                val light = classKey / AXIS_CLASSES
                val axis = classKey % AXIS_CLASSES
                val source = sources[sourceOf[index]]
                val w = source.quads
                val b = (index - firstInSource[sourceOf[index]]) * EmissiveQuads.WORDS
                val cx = blocks.getInt(light * 3); val cy = blocks.getInt(light * 3 + 1); val cz = blocks.getInt(light * 3 + 2)
                if (light != lightKey) {
                    lightKey = light
                    val lb = light * LIGHT_WORDS
                    lights[lb] = cx; lights[lb + 1] = cy; lights[lb + 2] = cz
                    lights[lb + 3] = groupBase + groups.size / GROUP_WORDS
                }
                if (key ushr 32 != groupKey) {
                    closeGroup()
                    groupKey = key ushr 32
                    groupStart = groups.size
                    groups.add(lightBase + light); groups.add(quadBase + k); groups.add(axis shl 24); groups.add(0)
                    repeat(3) { groups.add(Float.POSITIVE_INFINITY.toRawBits()) }
                    repeat(3) { groups.add(Float.NEGATIVE_INFINITY.toRawBits()) }
                    lights[light * LIGHT_WORDS + 3] += 1 shl 29
                }
                groups[groupStart + 2] = groups.getInt(groupStart + 2) + 1

                val shift = FloatArray(3) { axisIndex ->
                    (SectionPos.sectionToBlockCoord(source.sectionAxis(axisIndex)) - blocks.getInt(light * 3 + axisIndex)).toFloat()
                }
                val qb = k * QUAD_WORDS
                val origin = FloatArray(3) { Float.fromBits(w[b + it]) + shift[it] }
                val e1 = vec(w, b + 3); val e2 = vec(w, b + 6)
                for (a in 0..2) quads[qb + a] = origin[a].toRawBits()
                w.copyInto(quads, qb + 3, b + 3, b + 15)
                val lone = w[b + 18] and EmissiveQuads.LONE != 0
                val tableCount = tables.size
                val table = table(w, b, lone, textureSize, tables, tableOf, pixelBase + pixels)
                if (tables.size != tableCount) pixels += tables.getInt(tableCount + 3) * tables.getInt(tableCount + 4)
                quads[qb + 15] = (tableBase + table) or (if (lone) Int.MIN_VALUE else 0)

                val n = cross(e1, e2)
                val length = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
                val corner = intArrayOf(cx, cy, cz)
                val low = IntArray(3)
                val high = IntArray(3)
                for (a in 0..2) {
                    val far = if (lone) 0f else e1[a] + e2[a]
                    val lo = origin[a] + minOf(0f, e1[a], e2[a], far)
                    val hi = origin[a] + maxOf(0f, e1[a], e2[a], far)
                    groups[groupStart + 4 + a] = minOf(Float.fromBits(groups.getInt(groupStart + 4 + a)), lo).toRawBits()
                    groups[groupStart + 7 + a] = maxOf(Float.fromBits(groups.getInt(groupStart + 7 + a)), hi).toRawBits()
                    val pad = abs(n[a] / length) * HALF_MODEL_PIXEL
                    low[a] = corner[a] + floor(lo - pad).toInt()
                    high[a] = corner[a] + ceil(hi + pad).toInt() - 1
                }
                for (x in low[0]..high[0]) for (y in low[1]..high[1]) for (z in low[2]..high[2]) {
                    touched.add(BlockPos.asLong(x, y, z))
                }
            }
            closeGroup()

            val entryCount = entries.size / 2
            val size = hashSize(entryCount)
            val hash = IntArray(size + entryCount * 2)
            for (e in 0 until entryCount) {
                val head = entries.getInt(e * 2) and (size - 1)
                hash[size + e * 2] = entries.getInt(e * 2 + 1)
                hash[size + e * 2 + 1] = hash[head]
                hash[head] = e + 1
            }
            return LightCatalog(lights, groups.toIntArray(), quads, tables.toIntArray(), hash, size - 1,
                lightBase, groupBase, quadBase, tableBase, pixelBase, pixels)
        }

        private fun Source.sectionAxis(axis: Int) = when (axis) { 0 -> sectionX; 1 -> sectionY; else -> sectionZ }

        private fun vec(w: IntArray, b: Int) = FloatArray(3) { Float.fromBits(w[b + it]) }

        private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
            a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

        private fun axisClass(n: FloatArray): Int {
            val nonZero = (0..2).filter { n[it] != 0f }
            if (nonZero.size != 1) return AXIS_OTHER
            val a = nonZero[0]
            return (a shl 1) or (if (n[a] < 0f) 1 else 0)
        }

        private fun table(
            w: IntArray, b: Int, lone: Boolean, textureSize: (Int) -> Int,
            tables: IntArrayList, tableOf: Object2IntOpenHashMap<TableKey>, nextPixel: Int,
        ): Int {
            val texInfo = w[b + 17]
            val packed = textureSize(texInfo and 0x00ffffff)
            val width = packed ushr 16
            val height = packed and 0xffff
            val u0 = Float.fromBits(w[b + 9]); val v0 = Float.fromBits(w[b + 10])
            val du1 = Float.fromBits(w[b + 11]); val dv1 = Float.fromBits(w[b + 12])
            val du2 = Float.fromBits(w[b + 13]); val dv2 = Float.fromBits(w[b + 14])
            val far = if (lone) 0f else 1f
            val minU = u0 + minOf(0f, du1, du2, far * (du1 + du2)); val maxU = u0 + maxOf(0f, du1, du2, far * (du1 + du2))
            val minV = v0 + minOf(0f, dv1, dv2, far * (dv1 + dv2)); val maxV = v0 + maxOf(0f, dv1, dv2, far * (dv1 + dv2))
            val x0 = floor(minU * width).toInt().coerceIn(0, width - 1)
            val y0 = floor(minV * height).toInt().coerceIn(0, height - 1)
            val x1 = (ceil(maxU * width).toInt() - 1).coerceIn(x0, width - 1)
            val y1 = (ceil(maxV * height).toInt() - 1).coerceIn(y0, height - 1)
            val cut = w[b + 18] and EmissiveQuads.CUTOUT
            val key = TableKey(texInfo, x0, y0, x1 - x0 + 1, y1 - y0 + 1, w[b + 16], w[b + 15], cut)
            val existing = tableOf.getInt(key)
            if (existing >= 0) return existing
            val index = tables.size / TABLE_WORDS
            tableOf.put(key, index)
            tables.add(texInfo); tables.add(x0); tables.add(y0); tables.add(key.w); tables.add(key.h)
            tables.add(key.tint); tables.add(key.level); tables.add(cut); tables.add(nextPixel); tables.add(0); tables.add(0)
            return index
        }
    }
}
