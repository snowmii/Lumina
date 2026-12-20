package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.DirectFeatureStream
import me.snowmii.lumina.engine.accel.features.DirectMaterialBucket
import me.snowmii.lumina.engine.accel.terrain.SectionAccelArrays
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal class EmissiveQuads {
    val faces = ArrayList<EmitterFace>()
    private val p = FloatArray(18)
    private val t = FloatArray(12)

    fun clear() = faces.clear()

    fun recordCorner(index: Int, vertices: FloatArray, base: Int, packedUv: Int, dx: Float = 0f, dy: Float = 0f, dz: Float = 0f) {
        p[index * 3] = vertices[base] + dx; p[index * 3 + 1] = vertices[base + 1] + dy; p[index * 3 + 2] = vertices[base + 2] + dz
        t[index * 2] = TriangleRecord.u(packedUv); t[index * 2 + 1] = TriangleRecord.v(packedUv)
    }

    /** Corners 0..2 form one triangle. */
    fun lone(level: Float, tint: Int, texInfo: Int, cutout: Boolean) = emit(0, 1, 2, true, level, tint, texInfo, cutout)

    /** Corners 0..2 and 3..5 are two triangles; merged into one parallelogram when they form one exactly. */
    fun pair(level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        var own = -1
        for (a in 0..2) {
            if (!same(a, 3) && !same(a, 4) && !same(a, 5)) { own = a; break }
        }
        var other = -1
        if (own >= 0) {
            for (b in 3..5) {
                if (!same(0, b) && !same(1, b) && !same(2, b)) { other = b; break }
            }
        }
        if (own >= 0 && other >= 0) {
            val s1 = (own + 1) % 3
            val s2 = (own + 2) % 3
            val o3 = own * 3; val s13 = s1 * 3; val s23 = s2 * 3; val ot3 = other * 3
            val o2 = own * 2; val s12 = s1 * 2; val s22 = s2 * 2; val ot2 = other * 2
            if (p[ot3] == p[s13] + p[s23] - p[o3] &&
                p[ot3 + 1] == p[s13 + 1] + p[s23 + 1] - p[o3 + 1] &&
                p[ot3 + 2] == p[s13 + 2] + p[s23 + 2] - p[o3 + 2] &&
                t[ot2] == t[s12] + t[s22] - t[o2] &&
                t[ot2 + 1] == t[s12 + 1] + t[s22 + 1] - t[o2 + 1]
            ) {
                emit(own, s1, s2, false, level, tint, texInfo, cutout)
                return
            }
        }
        emit(0, 1, 2, true, level, tint, texInfo, cutout)
        emit(3, 4, 5, true, level, tint, texInfo, cutout)
    }

    private fun same(a: Int, b: Int): Boolean {
        val a3 = a * 3; val b3 = b * 3
        return p[a3] == p[b3] && p[a3 + 1] == p[b3 + 1] && p[a3 + 2] == p[b3 + 2]
    }

    private fun emit(o: Int, s1: Int, s2: Int, lone: Boolean, level: Float, tint: Int, texInfo: Int, cutout: Boolean) {
        val o3 = o * 3; val s13 = s1 * 3; val s23 = s2 * 3
        val e1x = p[s13] - p[o3]; val e1y = p[s13 + 1] - p[o3 + 1]; val e1z = p[s13 + 2] - p[o3 + 2]
        val e2x = p[s23] - p[o3]; val e2y = p[s23 + 1] - p[o3 + 1]; val e2z = p[s23 + 2] - p[o3 + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val area = sqrt(nx * nx + ny * ny + nz * nz)
        val o2 = o * 2; val s12 = s1 * 2; val s22 = s2 * 2
        val du1 = t[s12] - t[o2]; val dv1 = t[s12 + 1] - t[o2 + 1]
        val du2 = t[s22] - t[o2]; val dv2 = t[s22 + 1] - t[o2 + 1]
        val det = du1 * dv2 - dv1 * du2
        if (!(area > 0f) || !area.isFinite() || det == 0f || !det.isFinite()) return
        faces += EmitterFace(
            Vector3f(p[o3], p[o3 + 1], p[o3 + 2]), Vector3f(e1x, e1y, e1z), Vector3f(e2x, e2y, e2z),
            Vector2f(t[o2], t[o2 + 1]), Vector2f(du1, dv1), Vector2f(du2, dv2),
            level, tint, texInfo, (if (cutout) CUTOUT else 0) or (if (lone) LONE else 0),
        )
    }

    companion object {
        const val LONE = 1 shl 4
        const val CUTOUT = 1 shl 5
        const val HAS_PIXELS = 1 shl 6
        const val GRAYSCALE_TEX = 1 shl 24
        const val PARTICLE_TEX = 1 shl 25
        const val MATERIAL_TEXTURES_TEX = 1 shl 26
        const val BLOCK_ATLAS_MATERIAL_TEX = 1 shl 27
        const val CUTOUT_TEX = 1 shl 28
        const val TERRAIN_TEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX or BLOCK_ATLAS_MATERIAL_TEX
    }
}

internal fun emitterCutout(records: IntArray, base: Int) =
    TriangleRecord.flags(records, base) and TriangleRecord.LAYER_MASK == TriangleRecord.LAYER_CUTOUT

/** Block models are authored on a 1/16 grid, so half a model pixel pushes a face's centroid into its own block. */
private const val HALF_MODEL_PIXEL = 1f / 32f

internal data class EmitterFace(
    val origin: Vector3f,
    val e1: Vector3f,
    val e2: Vector3f,
    val uv: Vector2f,
    val uvE1: Vector2f,
    val uvE2: Vector2f,
    val emission: Float,
    val tint: Int,
    val texture: Int,
    val flags: Int,
) {
    val lone: Boolean get() = flags and EmissiveQuads.LONE != 0

    fun block(anchor: BlockPos): BlockPos {
        val normal = e1.cross(e2, Vector3f()).normalize()
        val centroid = Vector3f(e1).add(e2).mul(if (lone) 1f / 3f else 0.5f).add(origin)
            .fma(-HALF_MODEL_PIXEL, normal)
        return anchor.offset(floor(centroid.x).toInt(), floor(centroid.y).toInt(), floor(centroid.z).toInt())
    }

    /** The same face with its origin re-expressed relative to [block] instead of [anchor]. */
    fun relativeTo(anchor: BlockPos, block: BlockPos) = copy(
        origin = Vector3f(origin).add(
            (anchor.x - block.x).toFloat(), (anchor.y - block.y).toFloat(), (anchor.z - block.z).toFloat(),
        ),
    )
}

/** The glowing faces of one block, positioned relative to [origin]. */
internal data class SurfaceLight(val origin: BlockPos, val quads: List<EmitterFace>) {
    val quadCount: Int get() = quads.size
}

/** Collects glowing faces by the block they belong to, with a way to stamp each face's triangles with its light. */
private class BlockFaces(private val anchor: BlockPos) {
    class Group {
        val faces = ArrayList<EmitterFace>()
        val stamps = ArrayList<(Int) -> Unit>()
    }

    val groups = LinkedHashMap<BlockPos, Group>()

    fun add(faces: List<EmitterFace>, stamp: (Int) -> Unit) {
        val block = faces.firstOrNull()?.block(anchor) ?: return
        val group = groups.getOrPut(block) { Group() }
        group.faces += faces
        group.stamps += stamp
    }

    /** One light per block; triangles get their 1-based ordinal within the section. */
    fun lights(): SectionLights {
        if (groups.isEmpty()) return SectionLights.EMPTY
        return SectionLights(groups.entries.mapIndexed { index, (block, group) ->
            group.stamps.forEach { it(index + 1) }
            SurfaceLight(block, group.faces.map { it.relativeTo(anchor, block) })
        })
    }
}

internal class SectionLights(val lights: List<SurfaceLight>) {
    companion object {
        val EMPTY = SectionLights(emptyList())

        /** Terrain emitters of a meshed section; stamps each glowing triangle in [accel] with its light. */
        fun collect(key: Long, accel: SectionAccelArrays): SectionLights {
            val blocks = BlockFaces(SectionPos.of(key).origin())
            val quads = EmissiveQuads()
            var triangle = 0
            while (triangle < accel.triangleCount) {
                val first = triangle++
                val record = accel.recordOffset(first)
                val emission = TriangleRecord.emission(accel.attrs, record)
                if (!glows(emission)) continue

                val tint = TriangleRecord.tint(accel.attrs, record)
                val cutout = emitterCutout(accel.attrs, record)
                val paired = isEmitterPair(accel, triangle, emission, tint, cutout)
                val secondRecord = if (paired) accel.recordOffset(triangle++) else record
                val shared = paired && accel.sharedSecond(first + 1)
                val corners = if (paired) 6 else 3
                for (corner in 0 until corners) {
                    val second = corner >= 3
                    val uv = TriangleRecord.packedUv(accel.attrs, if (second) secondRecord else record,
                        corner % 3, second && shared)
                    quads.recordCorner(corner, accel.vertices, (first * 3 + corner) * 3, uv)
                }
                quads.clear()
                if (paired) quads.pair(emission, tint, EmissiveQuads.TERRAIN_TEX, cutout)
                else quads.lone(emission, tint, EmissiveQuads.TERRAIN_TEX, cutout)
                blocks.add(quads.faces) { ordinal ->
                    TriangleRecord.setEmitterOrdinal(accel.attrs, record, ordinal)
                    if (secondRecord != record) TriangleRecord.setEmitterOrdinal(accel.attrs, secondRecord, ordinal)
                }
            }
            return blocks.lights()
        }

        fun collect(key: Long, stream: DirectFeatureStream): SectionLights {
            if (!stream.hasEmission) return EMPTY
            val blocks = BlockFaces(SectionPos.of(key).origin())
            val quads = EmissiveQuads()
            fun visitBucket(bucket: DirectMaterialBucket) = forEachEmitter(bucket, 0f, 0f, 0f, quads) { stamp ->
                if (quads.faces.isNotEmpty()) blocks.add(quads.faces, stamp)
            }
            visitBucket(stream.opaque)
            visitBucket(stream.nonOpaque)
            return blocks.lights()
        }

        private fun isEmitterPair(
            accel: SectionAccelArrays, second: Int, emission: Float, tint: Int, cutout: Boolean,
        ): Boolean {
            if (second >= accel.triangleCount || second == accel.opaqueTriCount) return false
            if (accel.flags(second) and TriangleRecord.FLAG_QUAD_SECOND_TRI == 0) return false
            val record = accel.recordOffset(second)
            return TriangleRecord.emission(accel.attrs, record) == emission &&
                TriangleRecord.tint(accel.attrs, record) == tint && emitterCutout(accel.attrs, record) == cutout
        }
    }
}

private fun glows(level: Float) = level > 0f && level.isFinite()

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

/**
 * Calls [visit] for every glowing quad or lone triangle of [bucket], with [quads] holding its faces offset by
 * ([dx], [dy], [dz]). [visit] gets the quad or tail index, whether it is a tail, and a way to stamp its light.
 */
private fun forEachEmitter(
    bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float, quads: EmissiveQuads,
    quadStart: Int = 0, tailStart: Int = 0,
    visit: (stamp: (Int) -> Unit) -> Unit,
) {
    if (bucket.isEmpty) return
    val records = bucket.quadRecords
    val vertices = bucket.quadVertices
    for (q in quadStart until bucket.quadCount) {
        val rb = q * TriangleRecord.UINTS
        val level = TriangleRecord.emission(records, rb)
        val material = records[rb + TriangleRecord.FLAGS_WORD]
        if (!glows(level) || directRadiance(material)) continue
        val vb = q * DirectMaterialBucket.FLOATS_PER_QUAD
        for (corner in 0..5) {
            quads.recordCorner(corner, vertices, vb + corner * 3,
                TriangleRecord.packedUv(records, rb, corner % 3, corner >= 3), dx, dy, dz)
        }
        quads.clear()
        quads.pair(level, TriangleRecord.tint(records, rb), texInfo(material), emitterCutout(records, rb))
        visit { TriangleRecord.setEmitterOrdinal(records, rb, it) }
    }
    val tailRecords = bucket.tailRecords
    val tailVertices = bucket.tailVertices
    for (t in tailStart until bucket.tailCount) {
        val rb = t * TriangleRecord.UINTS
        val level = TriangleRecord.emission(tailRecords, rb)
        val material = tailRecords[rb + TriangleRecord.FLAGS_WORD]
        if (!glows(level) || directRadiance(material)) continue
        val vb = t * DirectMaterialBucket.FLOATS_PER_TRIANGLE
        for (corner in 0..2) {
            quads.recordCorner(corner, tailVertices, vb + corner * 3,
                TriangleRecord.packedUv(tailRecords, rb, corner, false), dx, dy, dz)
        }
        quads.clear()
        quads.lone(level, TriangleRecord.tint(tailRecords, rb), texInfo(material), emitterCutout(tailRecords, rb))
        visit { TriangleRecord.setEmitterOrdinal(tailRecords, rb, it) }
    }
}

private const val SUN_AND_MOON = 2
internal const val SKY_OCTANTS = 1 shl 3
internal const val SKY_PATCHES_PER_OCTANT = 4 * 8
internal const val FIRST_DYNAMIC_LIGHT = SUN_AND_MOON + SKY_OCTANTS
internal const val FIRST_STATIC_LIGHT = 1 shl Short.SIZE_BITS
internal const val LIGHT_ID_LIMIT = (1 shl 20) - 1
internal const val GENERATION_BITS = 12
internal const val GENERATION_MASK = (1 shl GENERATION_BITS) - 1
internal const val GPU_LIGHT_WORDS = 8

internal class BlockAllocator {
    data class Block(val first: Int, val size: Int)

    private val free = Array(Int.SIZE_BITS - 1) { IntArrayList() }
    var end = 0
        private set

    fun allocate(count: Int): Block {
        require(count > 0)
        val exponent = Int.SIZE_BITS - Integer.numberOfLeadingZeros(count - 1)
        check(exponent < free.size)
        val size = 1 shl exponent
        val list = free[exponent]
        if (list.isNotEmpty()) return Block(list.removeInt(list.size - 1), size)
        return Block(end, size).also { end += size }
    }

    fun free(block: Block) {
        free[Integer.numberOfTrailingZeros(block.size)].add(block.first)
    }
}

internal class LightSlots(private val firstId: Int, private val limit: Int) {
    val active = IntArrayList()
    private var positions = IntArray(0)
    private var generations = ShortArray(0)
    private val freeSlots = IntArrayList()
    private val released = IntOpenHashSet()
    private var used = 0
    val end: Int get() = firstId + used

    fun allocate(): Int {
        val slot = if (freeSlots.isEmpty) newSlot() else freeSlots.removeInt(freeSlots.size - 1)
        positions[slot] = active.size
        active.add(firstId + slot)
        released.remove(firstId + slot)
        return firstId + slot
    }

    private fun newSlot(): Int {
        check(used < limit - firstId) { "Light storage exhausted: capacity is ${limit - firstId} lights" }
        if (used == positions.size) {
            val size = maxOf(INITIAL_SLOTS, used * 2)
            positions = positions.copyOf(size)
            generations = generations.copyOf(size)
        }
        return used++
    }

    fun free(id: Int) {
        val slot = id - firstId
        val position = positions[slot]
        check(position >= 0) { "Light $id is not allocated" }
        val last = active.removeInt(active.size - 1)
        if (position < active.size) {
            active.set(position, last)
            positions[last - firstId] = position
        }
        positions[slot] = -1
        generations[slot] = ((generations[slot] + 1) and GENERATION_MASK).toShort()
        released.add(id)
        freeSlots.add(slot)
    }

    /** Ids freed since the last call and not handed out again. */
    fun drainReleased(): IntArray = if (released.isEmpty()) EMPTY_INTS else released.toIntArray().also { released.clear() }
    fun generation(id: Int): Int = generations[id - firstId].toInt()

    private companion object {
        const val INITIAL_SLOTS = 64
        val EMPTY_INTS = IntArray(0)
    }
}

/** What every static arena shares: one light id space, and the `SECTION_MAP` blocks that turn ordinals into ids. */
internal class StaticLightIds {
    val slots = LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT)
    val sectionMap = BlockAllocator()
}

/**
 * Static lights of one kind of section owner. A block keeps its light id for as long as it glows, however its
 * section's other lights come and go; the section's `SECTION_MAP` block lists its ids by triangle ordinal.
 */
class StaticLightArena internal constructor(internal val ids: StaticLightIds) {
    internal class Section(val mapBlock: BlockAllocator.Block, val lightIds: IntArray, val source: SectionLights) {
        val lightBase: Int get() = mapBlock.first + 1
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val changed = LongOpenHashSet()

    internal fun replace(key: Long, lights: SectionLights): Int {
        val previous = sections[key]
        val list = lights.lights
        if (previous != null && previous.source.lights == list) return previous.lightBase
        if (previous == null && list.isEmpty()) return 0
        val unclaimed = Long2IntOpenHashMap().apply { defaultReturnValue(NO_LIGHT) }
        if (previous != null) {
            for (i in previous.lightIds.indices) unclaimed.put(previous.source.lights[i].origin.asLong(), previous.lightIds[i])
        }
        val lightIds = IntArray(list.size) { i ->
            unclaimed.remove(list[i].origin.asLong()).takeIf { it != NO_LIGHT } ?: ids.slots.allocate()
        }
        unclaimed.values.forEach(ids.slots::free)
        changed.add(key)
        val kept = previous?.mapBlock?.takeIf { list.size in 1..it.size }
        if (previous != null && kept == null) ids.sectionMap.free(previous.mapBlock)
        if (list.isEmpty()) {
            sections.remove(key)
            return 0
        }
        return Section(kept ?: ids.sectionMap.allocate(list.size), lightIds, lights)
            .also { sections.put(key, it) }.lightBase
    }

    internal fun clear() {
        val iterator = sections.long2ObjectEntrySet().fastIterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            for (id in entry.value.lightIds) ids.slots.free(id)
            ids.sectionMap.free(entry.value.mapBlock)
            changed.add(entry.longKey)
        }
        sections.clear()
    }

    private companion object {
        const val NO_LIGHT = -1
    }
}

internal const val TEX_INDEX_MASK = EmissiveQuads.GRAYSCALE_TEX - 1
internal const val GPU_QUAD_WORDS = 16
internal const val GPU_PIXEL_WORDS = 3
internal const val GPU_BAKE_WORDS = 9
private const val HALF_MASK = 0xffff

internal data class SpritePixels(
    val texture: Int, val size: Int, val x: Int, val y: Int, val width: Int, val height: Int,
    val tint: Int, val emission: Float, val cutout: Boolean,
) {
    val count: Int = Math.multiplyExact(width, height)
    val entries: Int get() = count + 1

    fun bakeAt(target: IntArray, offset: Int, pool: Int) {
        target[offset] = if (cutout) texture or EmissiveQuads.CUTOUT_TEX else texture
        target[offset + 1] = size
        target[offset + 2] = x
        target[offset + 3] = y
        target[offset + 4] = width
        target[offset + 5] = tint
        target[offset + 6] = emission.toRawBits()
        target[offset + 7] = count
        target[offset + 8] = pool
    }
}

internal object QuadPixels {
    fun spriteOf(face: EmitterFace, size: Int): SpritePixels? {
        val width = size ushr Short.SIZE_BITS
        val height = size and HALF_MASK
        if (width <= 0 || height <= 0) return null
        val far = if (face.lone) 0f else 1f
        val ax = face.uvE1.x; val bx = face.uvE2.x
        val leftX = (face.uv.x + minOf(0f, ax, bx, far * (ax + bx))) * width
        val rightX = (face.uv.x + maxOf(0f, ax, bx, far * (ax + bx))) * width
        val x0 = floor(leftX).toInt().coerceIn(0, width - 1)
        val x1 = (ceil(rightX).toInt() - 1).coerceIn(x0, width - 1)
        val ay = face.uvE1.y; val by = face.uvE2.y
        val leftY = (face.uv.y + minOf(0f, ay, by, far * (ay + by))) * height
        val rightY = (face.uv.y + maxOf(0f, ay, by, far * (ay + by))) * height
        val y0 = floor(leftY).toInt().coerceIn(0, height - 1)
        val y1 = (ceil(rightY).toInt() - 1).coerceIn(y0, height - 1)
        return SpritePixels(
            face.texture, size, x0, y0, x1 - x0 + 1, y1 - y0 + 1,
            face.tint, face.emission, face.flags and EmissiveQuads.CUTOUT != 0,
        )
    }

    fun write(face: EmitterFace, sprite: SpritePixels?, size: Int, target: IntArray, offset: Int, pool: Int) {
        target[offset] = face.origin.x.toRawBits()
        target[offset + 1] = face.origin.y.toRawBits()
        target[offset + 2] = face.origin.z.toRawBits()
        target[offset + 3] = face.e1.x.toRawBits()
        target[offset + 4] = face.e1.y.toRawBits()
        target[offset + 5] = face.e1.z.toRawBits()
        target[offset + 6] = face.e2.x.toRawBits()
        target[offset + 7] = face.e2.y.toRawBits()
        target[offset + 8] = face.e2.z.toRawBits()
        if (sprite == null) return
        val width = size ushr Short.SIZE_BITS
        val height = size and HALF_MASK
        target[offset + 10] = pool
        target[offset + 11] = face.flags or EmissiveQuads.HAS_PIXELS or
            (minOf(sprite.count, HALF_MASK) shl Short.SIZE_BITS)
        val a = face.uvE1
        val b = face.uvE2
        val det = a.x * b.y - a.y * b.x
        val u = sprite.x.toFloat() / width - face.uv.x
        val v = sprite.y.toFloat() / height - face.uv.y
        target[offset + 12] = ((u * b.y - v * b.x) / det).toRawBits()
        target[offset + 13] = ((v * a.x - u * a.y) / det).toRawBits()
        target[offset + 14] = packHalf(b.y / (det * width), -b.x / (det * height))
        target[offset + 15] = packHalf(-a.y / (det * width), a.x / (det * height))
    }

    private fun packHalf(a: Float, b: Float): Int =
        (java.lang.Float.floatToFloat16(a).toInt() and HALF_MASK) or
            (java.lang.Float.floatToFloat16(b).toInt() shl Short.SIZE_BITS)
}

internal class SpritePixelTablePool {
    class Table(
        val pixels: SpritePixels,
        val block: BlockAllocator.Block,
        val animated: Boolean,
    ) {
        var references = 1
    }

    val allocator = BlockAllocator()
    private val tables = HashMap<SpritePixels, Table>()
    private val animated = LinkedHashSet<Table>()
    private val nonBlockAtlas = LinkedHashSet<Table>()
    private val added = LinkedHashSet<Table>()

    fun retain(pixels: SpritePixels): Table {
        val existing = tables[pixels]
        if (existing != null) {
            existing.references++
            return existing
        }
        val blockAtlas = (pixels.texture and TEX_INDEX_MASK) == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        val isAnimated = !blockAtlas || PbrMaterialAtlases.animatesPixels(pixels.x, pixels.y, pixels.width, pixels.height)
        val table = Table(pixels, allocator.allocate(pixels.entries), isAnimated)
        tables[pixels] = table
        added.add(table)
        if (isAnimated) animated.add(table)
        if (!blockAtlas) nonBlockAtlas.add(table)
        return table
    }

    fun release(table: Table) {
        if (--table.references != 0) return
        tables.remove(table.pixels)
        animated.remove(table)
        nonBlockAtlas.remove(table)
        added.remove(table)
        allocator.free(table.block)
    }

    fun rebakeTextures(indices: IntArray) {
        for (table in nonBlockAtlas) {
            if ((table.pixels.texture and TEX_INDEX_MASK) in indices) added.add(table)
        }
    }

    fun drainBakes(tick: Boolean): List<Table> {
        if (tick && animated.isNotEmpty()) added.addAll(animated)
        if (added.isEmpty()) return emptyList()
        return added.toList().also { added.clear() }
    }
}

class DynamicEmitters {
    internal class Entry(
        val id: Int,
        var surface: SurfaceLight,
        var hash: Long,
    )

    private val quads = EmissiveQuads()
    private val slots = LightSlots(FIRST_DYNAMIC_LIGHT, FIRST_STATIC_LIGHT)
    private val owners = Long2ObjectOpenHashMap<Entry>()
    private val particleOwners = Long2ObjectOpenHashMap<Entry>()
    private val seenParticleBlocks = LongOpenHashSet()
    internal val byId = Int2ObjectOpenHashMap<Entry>()
    internal val dirtyIds = IntOpenHashSet()
    internal var activeChanged = false
    internal val activeIds: IntArrayList get() = slots.active
    internal val end: Int get() = slots.end

    internal fun generation(id: Int): Int = slots.generation(id)
    internal fun drainReleased(): IntArray = slots.drainReleased()

    internal fun updateSlice(
        ownerKey: Long,
        stream: DirectFeatureStream,
        dx: Float,
        dy: Float,
        dz: Float,
        blockX: Int,
        blockY: Int,
        blockZ: Int,
        hash: Long,
    ): Int {
        if (!stream.sliceEmitted) {
            remove(ownerKey)
            return 0
        }
        val existing = owners[ownerKey]
        if (existing != null && existing.hash == hash &&
            existing.surface.origin.x == blockX && existing.surface.origin.y == blockY && existing.surface.origin.z == blockZ
        ) {
            stampSlice(stream.opaque, existing.id)
            stampSlice(stream.nonOpaque, existing.id)
            return existing.id
        }
        val faces = ArrayList<EmitterFace>()
        collectSlice(stream.opaque, dx, dy, dz, faces)
        collectSlice(stream.nonOpaque, dx, dy, dz, faces)
        if (faces.isEmpty()) {
            remove(ownerKey)
            return 0
        }
        val capped = if (faces.size <= UShort.MAX_VALUE.toInt()) faces else faces.subList(0, UShort.MAX_VALUE.toInt())
        val id = upsert(owners, ownerKey, SurfaceLight(BlockPos(blockX, blockY, blockZ), capped), hash)
        stampSlice(stream.opaque, id)
        stampSlice(stream.nonOpaque, id)
        return id
    }

    internal fun remove(ownerKey: Long) {
        owners.remove(ownerKey)?.let(::freeEntry)
    }

    internal fun clear() {
        if (owners.isEmpty() && particleOwners.isEmpty()) return
        owners.values.forEach { slots.free(it.id) }
        particleOwners.values.forEach { slots.free(it.id) }
        owners.clear()
        particleOwners.clear()
        byId.clear()
        dirtyIds.clear()
        activeChanged = true
    }

    internal fun clearParticles() {
        if (particleOwners.isEmpty()) return
        particleOwners.values.forEach(::freeEntry)
        particleOwners.clear()
    }

    internal fun updateParticles(bucket: DirectMaterialBucket, originX: Int, originY: Int, originZ: Int) {
        val count = bucket.particleCount
        if (count == 0) { clearParticles(); return }
        val words = bucket.particleWords
        var blocks: BlockFaces? = null
        val anchor = BlockPos(originX, originY, originZ)
        for (i in 0 until count) {
            val w = i * DirectMaterialBucket.PARTICLE_WORDS
            val emissionWord = words[w + DirectMaterialBucket.PARTICLE_EMISSION]
            val level = java.lang.Float.float16ToFloat(emissionWord.toShort())
            if (!glows(level)) continue
            val px = Float.fromBits(words[w]); val py = Float.fromBits(words[w + 1]); val pz = Float.fromBits(words[w + 2])
            val scale = Float.fromBits(words[w + 3])
            val qx = Float.fromBits(words[w + 4]); val qy = Float.fromBits(words[w + 5])
            val qz = Float.fromBits(words[w + 6]); val qw = Float.fromBits(words[w + 7])
            val u0 = Float.fromBits(words[w + 8]).coerceIn(0f, 1f); val u1 = Float.fromBits(words[w + 9]).coerceIn(0f, 1f)
            val v0 = Float.fromBits(words[w + 10]).coerceIn(0f, 1f); val v1 = Float.fromBits(words[w + 11]).coerceIn(0f, 1f)
            val rx = (1f - 2f * (qy * qy + qz * qz)) * scale
            val ry = (2f * (qx * qy + qw * qz)) * scale
            val rz = (2f * (qx * qz - qw * qy)) * scale
            val ux = (2f * (qx * qy - qw * qz)) * scale
            val uy = (1f - 2f * (qx * qx + qz * qz)) * scale
            val uz = (2f * (qy * qz + qw * qx)) * scale
            val material = words[w + DirectMaterialBucket.PARTICLE_MATERIAL]
            val tint = words[w + DirectMaterialBucket.PARTICLE_TINT]
            val e1x = 2f * ux; val e1y = 2f * uy; val e1z = 2f * uz
            val e2x = -2f * rx; val e2y = -2f * ry; val e2z = -2f * rz
            val nx = e1y * e2z - e1z * e2y
            val ny = e1z * e2x - e1x * e2z
            val nz = e1x * e2y - e1y * e2x
            val area = sqrt(nx * nx + ny * ny + nz * nz)
            val du = u0 - u1; val dv = v0 - v1
            if (!(area > 0f) || !area.isFinite() || du == 0f || dv == 0f) continue
            val face = EmitterFace(
                Vector3f(px + rx - ux, py + ry - uy, pz + rz - uz),
                Vector3f(e1x, e1y, e1z), Vector3f(e2x, e2y, e2z),
                Vector2f(u1, v1), Vector2f(0f, dv), Vector2f(du, 0f),
                level, tint, texInfo(material), EmissiveQuads.CUTOUT,
            )
            val target = blocks ?: BlockFaces(anchor).also { blocks = it }
            target.add(listOf(face)) { id ->
                words[w + DirectMaterialBucket.PARTICLE_EMISSION] = TriangleRecord.withEmitterOrdinal(emissionWord, id)
            }
        }
        val collected = blocks
        if (collected == null) { clearParticles(); return }
        seenParticleBlocks.clear()
        for ((blockPos, group) in collected.groups) {
            val key = blockPos.asLong()
            seenParticleBlocks.add(key)
            val faces = group.faces.map { it.relativeTo(anchor, blockPos) }
            val capped = if (faces.size <= UShort.MAX_VALUE.toInt()) faces else faces.subList(0, UShort.MAX_VALUE.toInt())
            val id = upsert(particleOwners, key, SurfaceLight(blockPos, capped), 0L)
            for (stamp in group.stamps) stamp(id)
        }
        val iter = particleOwners.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (seenParticleBlocks.contains(entry.longKey)) continue
            val removed = entry.value
            iter.remove()
            freeEntry(removed)
        }
    }

    private fun upsert(map: Long2ObjectOpenHashMap<Entry>, key: Long, surface: SurfaceLight, hash: Long): Int {
        val existing = map[key]
        if (existing != null) {
            existing.surface = surface
            existing.hash = hash
            dirtyIds.add(existing.id)
            return existing.id
        }
        val allocated = slots.allocate()
        val entry = Entry(allocated, surface, hash)
        map.put(key, entry)
        byId.put(allocated, entry)
        dirtyIds.add(allocated)
        activeChanged = true
        return allocated
    }

    private fun freeEntry(entry: Entry) {
        byId.remove(entry.id)
        dirtyIds.remove(entry.id)
        slots.free(entry.id)
        activeChanged = true
    }

    private fun collectSlice(
        bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float,
        out: MutableList<EmitterFace>,
    ) = forEachEmitter(bucket, dx, dy, dz, quads, bucket.sliceQuadStart, bucket.sliceTailStart) { _ ->
        if (quads.faces.isNotEmpty()) {
            out += quads.faces
            quads.clear()
        }
    }

    private fun stampSlice(bucket: DirectMaterialBucket, id: Int) {
        val quadStart = bucket.sliceQuadStart
        val tailStart = bucket.sliceTailStart
        val quadRecords = bucket.quadRecords
        for (q in quadStart until bucket.quadCount) {
            val rb = q * TriangleRecord.UINTS
            if (glows(TriangleRecord.emission(quadRecords, rb)) && !directRadiance(quadRecords[rb + TriangleRecord.FLAGS_WORD])) {
                TriangleRecord.setEmitterOrdinal(quadRecords, rb, id)
            }
        }
        val tailRecords = bucket.tailRecords
        for (t in tailStart until bucket.tailCount) {
            val rb = t * TriangleRecord.UINTS
            if (glows(TriangleRecord.emission(tailRecords, rb)) && !directRadiance(tailRecords[rb + TriangleRecord.FLAGS_WORD])) {
                TriangleRecord.setEmitterOrdinal(tailRecords, rb, id)
            }
        }
    }
}
