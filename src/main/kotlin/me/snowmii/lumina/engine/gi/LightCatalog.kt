package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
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
        faces += EmitterFace(
            Vector3f(p[o * 3], p[o * 3 + 1], p[o * 3 + 2]), Vector3f(e1), Vector3f(e2),
            Vector2f(t[o * 2], t[o * 2 + 1]), Vector2f(du1, dv1), Vector2f(du2, dv2),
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
                blocks.add(quads.faces.toList()) { ordinal ->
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
            for (bucket in arrayOf(stream.opaque, stream.nonOpaque)) {
                forEachEmitter(bucket, 0f, 0f, 0f, quads) { _, _, stamp ->
                    if (quads.faces.isNotEmpty()) blocks.add(quads.faces.toList(), stamp)
                }
            }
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
    visit: (index: Int, tail: Boolean, stamp: (Int) -> Unit) -> Unit,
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
        visit(q, false) { TriangleRecord.setEmitterOrdinal(records, rb, it) }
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
        visit(t, true) { TriangleRecord.setEmitterOrdinal(tailRecords, rb, it) }
    }
}

internal fun remapFeatureEmitters(stream: DirectFeatureStream, ordinals: IntArray) {
    fun remap(records: IntArray, count: Int) {
        for (i in 0 until count) {
            val base = i * TriangleRecord.UINTS
            val ord = TriangleRecord.emitterOrdinal(records, base)
            if (ord in 1..ordinals.size) TriangleRecord.setEmitterOrdinal(records, base, ordinals[ord - 1])
        }
    }
    for (bucket in arrayOf(stream.opaque, stream.nonOpaque)) {
        remap(bucket.quadRecords, bucket.quadCount)
        remap(bucket.tailRecords, bucket.tailCount)
    }
}

private const val SUN_AND_MOON = 2
internal const val SKY_OCTANTS = 1 shl 3
internal const val SKY_PATCHES_PER_OCTANT = 4 * 8
internal const val FIRST_DYNAMIC_LIGHT = SUN_AND_MOON + SKY_OCTANTS
internal const val FIRST_STATIC_LIGHT = 1 shl 15
internal const val LIGHT_ID_LIMIT = (1 shl 20) - 1
internal const val GENERATION_BITS = 12
internal const val GENERATION_MASK = (1 shl GENERATION_BITS) - 1
internal const val GPU_LIGHT_WORDS = 8

internal class BlockAllocator(private val limit: Int = Int.MAX_VALUE) {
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
        check(size <= limit - end) { "Light storage exhausted: need ${size.toLong() + end} slots, capacity is $limit" }
        return Block(end, size).also { end += size }
    }

    fun free(block: Block) {
        free[Integer.numberOfTrailingZeros(block.size)].add(block.first)
    }
}

internal class LightSlots(private val firstId: Int, limit: Int) {
    private val allocator = BlockAllocator(limit - firstId)
    val active = IntArrayList()
    private var positions = IntArray(0)
    private var generations = ShortArray(0)
    private val released = IntOpenHashSet()
    val end: Int get() = firstId + allocator.end

    fun allocate(count: Int): BlockAllocator.Block {
        val block = allocator.allocate(count)
        if (allocator.end > positions.size) {
            val previousSize = positions.size
            val size = maxOf(allocator.end, previousSize * 2)
            positions = positions.copyOf(size)
            positions.fill(-1, previousSize, size)
            generations = generations.copyOf(size)
        }
        for (slot in block.first until block.first + count) activateSlot(slot)
        return block
    }

    fun activateSlot(slot: Int) {
        if (positions[slot] >= 0) return
        positions[slot] = active.size
        active.add(firstId + slot)
        released.remove(firstId + slot)
    }

    fun deactivateSlot(slot: Int) {
        val position = positions[slot]
        if (position < 0) return
        val last = active.removeInt(active.size - 1)
        if (position < active.size) {
            active.set(position, last)
            positions[last - firstId] = position
        }
        positions[slot] = -1
        generations[slot] = ((generations[slot] + 1) and GENERATION_MASK).toShort()
        released.add(firstId + slot)
    }

    fun free(block: BlockAllocator.Block) {
        for (slot in block.first until block.first + block.size) deactivateSlot(slot)
        allocator.free(block)
    }

    fun id(block: BlockAllocator.Block): Int = firstId + block.first

    /** Ids freed since the last call and not handed out again. */
    fun drainReleased(): IntArray = released.toIntArray().also { released.clear() }
    fun generation(id: Int): Int = generations[id - firstId].toInt()
}

/** Static lights of one kind of section owner; arenas sharing [slots] share one id range. */
class StaticLightArena internal constructor(internal val slots: LightSlots) {
    internal class Section(val block: BlockAllocator.Block, val slotsByIndex: IntArray, val source: SectionLights)

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val changed = LongOpenHashSet()

    internal fun planOrdinals(key: Long, lights: SectionLights): IntArray? {
        val previous = sections[key] ?: return null
        val list = lights.lights
        if (list.isEmpty() || list.size > previous.block.size) return null
        val offsets = assignOffsets(previous, list)
        if (offsets.indices.all { offsets[it] == it }) return null
        return IntArray(offsets.size) { offsets[it] + 1 }
    }

    internal fun replace(key: Long, lights: SectionLights): Int {
        val previous = sections[key]
        if (previous != null && previous.source.lights == lights.lights &&
            previous.slotsByIndex.indices.all { previous.slotsByIndex[it] == it }
        ) {
            return slots.id(previous.block)
        }
        val count = lights.lights.size
        if (count == 0) {
            if (previous != null) {
                sections.remove(key)
                slots.free(previous.block)
                changed.add(key)
            }
            return 0
        }
        if (previous != null && count <= previous.block.size) {
            val survived = BooleanArray(previous.block.size)
            val offsets = assignOffsets(previous, lights.lights, survived)
            for (oldOffset in previous.slotsByIndex) {
                if (!survived[oldOffset]) slots.deactivateSlot(previous.block.first + oldOffset)
            }
            for (offset in offsets) slots.activateSlot(previous.block.first + offset)
            val identical = previous.source.lights == lights.lights && previous.slotsByIndex.contentEquals(offsets)
            if (!identical) {
                sections.put(key, Section(previous.block, offsets, lights))
                changed.add(key)
            }
            return slots.id(previous.block)
        }
        if (previous != null) {
            sections.remove(key)
            slots.free(previous.block)
        }
        val block = slots.allocate(count)
        sections.put(key, Section(block, IntArray(count) { it }, lights))
        changed.add(key)
        return slots.id(block)
    }

    private fun assignOffsets(
        previous: Section,
        lights: List<SurfaceLight>,
        survived: BooleanArray? = null,
    ): IntArray {
        val previousSlots = HashMap<BlockPos, Int>(previous.source.lights.size * 2)
        for (i in previous.source.lights.indices) {
            previousSlots[previous.source.lights[i].origin] = previous.slotsByIndex[i]
        }
        val used = BooleanArray(previous.block.size)
        val offsets = IntArray(lights.size) { -1 }
        for (i in lights.indices) {
            val existing = previousSlots[lights[i].origin] ?: continue
            if (existing < used.size && !used[existing]) {
                offsets[i] = existing
                used[existing] = true
                if (survived != null) survived[existing] = true
            }
        }
        var freeCursor = 0
        for (i in offsets.indices) {
            if (offsets[i] >= 0) continue
            while (used[freeCursor]) freeCursor++
            offsets[i] = freeCursor
            used[freeCursor++] = true
        }
        return offsets
    }

    internal fun clear() {
        val iterator = sections.long2ObjectEntrySet().fastIterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            slots.free(entry.value.block)
            changed.add(entry.longKey)
        }
        sections.clear()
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

internal class QuadPixels(private val face: EmitterFace, size: Int) {
    private val width = size ushr Short.SIZE_BITS
    private val height = size and HALF_MASK
    val sprite: SpritePixels? = if (width > 0 && height > 0) bounds(size) else null

    private fun bounds(size: Int): SpritePixels {
        val far = if (face.lone) 0f else 1f
        fun axis(uv: Float, a: Float, b: Float, size: Int): IntRange {
            val left = (uv + minOf(0f, a, b, far * (a + b))) * size
            val right = (uv + maxOf(0f, a, b, far * (a + b))) * size
            val first = floor(left).toInt().coerceIn(0, size - 1)
            val last = (ceil(right).toInt() - 1).coerceIn(first, size - 1)
            return first..last
        }
        val x = axis(face.uv.x, face.uvE1.x, face.uvE2.x, width)
        val y = axis(face.uv.y, face.uvE1.y, face.uvE2.y, height)
        return SpritePixels(face.texture, size, x.first, y.first, x.last - x.first + 1, y.last - y.first + 1,
            face.tint, face.emission, face.flags and EmissiveQuads.CUTOUT != 0)
    }

    fun write(target: IntArray, offset: Int, pool: Int) {
        for (axis in 0..2) {
            target[offset + axis] = face.origin[axis].toRawBits()
            target[offset + 3 + axis] = face.e1[axis].toRawBits()
            target[offset + 6 + axis] = face.e2[axis].toRawBits()
        }
        val pixels = sprite ?: return
        target[offset + 10] = pool
        target[offset + 11] = face.flags or EmissiveQuads.HAS_PIXELS or
            (minOf(pixels.count, HALF_MASK) shl Short.SIZE_BITS)
        val a = face.uvE1
        val b = face.uvE2
        val det = a.x * b.y - a.y * b.x
        val u = pixels.x.toFloat() / width - face.uv.x
        val v = pixels.y.toFloat() / height - face.uv.y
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
        if (tick) added.addAll(animated)
        return added.toList().also { added.clear() }
    }
}

class DynamicEmitters {
    internal class Entry(
        val block: BlockAllocator.Block,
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
        val stamps = ArrayList<(Int) -> Unit>()
        collectSlice(stream.opaque, dx, dy, dz, faces, stamps)
        collectSlice(stream.nonOpaque, dx, dy, dz, faces, stamps)
        if (faces.isEmpty()) {
            remove(ownerKey)
            return 0
        }
        val capped = if (faces.size <= UShort.MAX_VALUE.toInt()) faces else faces.subList(0, UShort.MAX_VALUE.toInt())
        val id = upsert(owners, ownerKey, SurfaceLight(BlockPos(blockX, blockY, blockZ), capped), hash)
        for (stamp in stamps) stamp(id)
        return id
    }

    internal fun remove(ownerKey: Long) {
        owners.remove(ownerKey)?.let(::freeEntry)
    }

    internal fun clear() {
        if (owners.isEmpty() && particleOwners.isEmpty()) return
        owners.values.forEach { slots.free(it.block) }
        particleOwners.values.forEach { slots.free(it.block) }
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
            val c0 = Vector3f(px + rx - ux, py + ry - uy, pz + rz - uz)
            val e1 = Vector3f(2f * ux, 2f * uy, 2f * uz)
            val e2 = Vector3f(-2f * rx, -2f * ry, -2f * rz)
            val area = e1.cross(e2, Vector3f()).length()
            val du = u0 - u1; val dv = v0 - v1
            if (!(area > 0f) || !area.isFinite() || du == 0f || dv == 0f) continue
            val face = EmitterFace(
                c0, e1, e2,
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
        val block = slots.allocate(1)
        val allocated = slots.id(block)
        val entry = Entry(block, allocated, surface, hash)
        map.put(key, entry)
        byId.put(allocated, entry)
        dirtyIds.add(allocated)
        activeChanged = true
        return allocated
    }

    private fun freeEntry(entry: Entry) {
        byId.remove(entry.id)
        dirtyIds.remove(entry.id)
        slots.free(entry.block)
        activeChanged = true
    }

    private fun collectSlice(
        bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float,
        out: MutableList<EmitterFace>, stamps: MutableList<(Int) -> Unit>,
    ) = forEachEmitter(bucket, dx, dy, dz, quads, bucket.sliceQuadStart, bucket.sliceTailStart) { _, _, stamp ->
        if (quads.faces.isNotEmpty()) {
            out += quads.faces
            stamps += stamp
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
