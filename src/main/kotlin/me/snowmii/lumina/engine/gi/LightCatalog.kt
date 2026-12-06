package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.DirectMaterialBucket
import me.snowmii.lumina.engine.geometry.GpuParticleBucket
import me.snowmii.lumina.engine.geometry.GpuPoseBucket
import me.snowmii.lumina.engine.geometry.GpuPoseShape
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import org.joml.Vector2f
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal class EmissiveQuads {
    val faces = ArrayList<EmitterFace>()
    private val p = FloatArray(18)
    private val t = FloatArray(12)

    fun clear() = faces.clear()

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

internal const val CLUSTER_SIDE = 4
internal const val PLANE_STEPS_PER_BLOCK = 32
internal const val AXIS_CLASSES = 6
internal const val OTHER_CLASS = AXIS_CLASSES
internal const val CLASS_COUNT = AXIS_CLASSES + 1
private const val MAX_PLANE_STEPS = CLUSTER_SIDE * PLANE_STEPS_PER_BLOCK
private const val HALF_MODEL_PIXEL = 1f / PLANE_STEPS_PER_BLOCK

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

    fun faceClass(): Int {
        val normal = e1.cross(e2, Vector3f())
        val axis = (0..2).singleOrNull { normal[it] != 0f } ?: return OTHER_CLASS
        return axis * 2 + if (normal[axis] < 0f) 1 else 0
    }

    fun at(origin: Vector3f) = copy(origin = origin)
}

internal data class EmitterTile(val face: EmitterFace, val width: Int = 1, val height: Int = 1)

internal data class SurfaceLight(
    val origin: BlockPos,
    val classes: List<List<EmitterTile>>,
    val planes: List<Int>,
) {
    val quadCount = classes.sumOf { it.size }
}

internal class SectionLights(val lights: List<SurfaceLight>) {
    val payloadBytes: Long get() = lights.sumOf {
        (GPU_LIGHT_WORDS + it.quadCount.toLong() * GPU_QUAD_WORDS) * Int.SIZE_BYTES
    }

    companion object {
        val EMPTY = SectionLights(emptyList())

        fun collect(key: Long, accel: SectionAccelArrays): SectionLights {
            val anchor = SectionPos.of(key).origin()
            val blocks = collectBlocks(accel, anchor)
            if (blocks.isEmpty()) return EMPTY

            val lights = ArrayList<SurfaceLight>()
            while (blocks.isNotEmpty()) {
                val (origin, faces) = floodCluster(blocks)
                val ordinal = lights.size + 1
                val shift = Vector3f(
                    (anchor.x - origin.x).toFloat(), (anchor.y - origin.y).toFloat(), (anchor.z - origin.z).toFloat(),
                )
                val localFaces = faces.map { (face, record, secondRecord) ->
                    TriangleRecord.setEmitterOrdinal(accel.attrs, record, ordinal)
                    if (secondRecord != record) TriangleRecord.setEmitterOrdinal(accel.attrs, secondRecord, ordinal)
                    face.at(Vector3f(face.origin).add(shift))
                }
                lights += cluster(origin, localFaces)
            }
            return SectionLights(lights)
        }

        private fun collectBlocks(accel: SectionAccelArrays, anchor: BlockPos): MutableMap<BlockPos, MutableList<TaggedFace>> {
            val blocks = LinkedHashMap<BlockPos, MutableList<TaggedFace>>()
            val quads = EmissiveQuads()
            var triangle = 0
            while (triangle < accel.triangleCount) {
                val first = triangle++
                val record = accel.recordOffset(first)
                val emission = TriangleRecord.emission(accel.attrs, record)
                if (emission <= 0f || !emission.isFinite()) continue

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
                val block = quads.faces.firstOrNull()?.block(anchor) ?: continue
                val faces = blocks.getOrPut(block) { ArrayList() }
                for (face in quads.faces) faces += TaggedFace(face, record, secondRecord)
            }
            return blocks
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

        private fun floodCluster(blocks: MutableMap<BlockPos, MutableList<TaggedFace>>): Pair<BlockPos, List<TaggedFace>> {
            val first = blocks.keys.first()
            val queue = ArrayList<BlockPos>()
            val faces = ArrayList<TaggedFace>()
            queue += first
            faces += blocks.remove(first)!!
            var min = first
            var max = first
            var index = 0
            while (index < queue.size) {
                val block = queue[index++]
                for (direction in Direction.entries) {
                    val next = block.relative(direction)
                    val adjacent = blocks[next] ?: continue
                    val lo = BlockPos(minOf(min.x, next.x), minOf(min.y, next.y), minOf(min.z, next.z))
                    val hi = BlockPos(maxOf(max.x, next.x), maxOf(max.y, next.y), maxOf(max.z, next.z))
                    val span = hi.subtract(lo)
                    if (maxOf(span.x, span.y, span.z) < CLUSTER_SIDE) {
                        min = lo
                        max = hi
                        queue += next
                        faces += adjacent
                        blocks.remove(next)
                    }
                }
            }
            return min to faces
        }

        private fun cluster(origin: BlockPos, faces: List<EmitterFace>): SurfaceLight {
            val classes = List(CLASS_COUNT) { ArrayList<EmitterTile>() }
            val planes = IntArray(AXIS_CLASSES)
            for (tile in tileFaces(faces)) {
                val face = tile.face
                var axisClass = face.faceClass()
                if (axisClass != OTHER_CLASS) {
                    val positive = axisClass % 2 == 0
                    val plane = face.origin[axisClass / 2] * PLANE_STEPS_PER_BLOCK
                    val steps = (if (positive) floor(plane) else ceil(plane)).toInt()
                    val assigned = classes[axisClass]
                    if (plane !in 0f..MAX_PLANE_STEPS.toFloat() || assigned.size == UByte.MAX_VALUE.toInt()) {
                        axisClass = OTHER_CLASS
                    } else {
                        planes[axisClass] = when {
                            assigned.isEmpty() -> steps
                            positive -> minOf(planes[axisClass], steps)
                            else -> maxOf(planes[axisClass], steps)
                        }
                    }
                }
                classes[axisClass] += tile
            }
            return SurfaceLight(origin, classes, planes.toList())
        }

        private fun tileFaces(faces: List<EmitterFace>): List<EmitterTile> {
            val remaining = HashMap<EmitterFace, Int>()
            for (face in faces) {
                if (!face.lone && unitAxis(face.e1) && unitAxis(face.e2)) remaining.merge(face, 1, Int::plus)
            }
            val tiles = ArrayList<EmitterTile>()
            for (face in faces) {
                if (remaining[face] == null) {
                    tiles += EmitterTile(face)
                    continue
                }
                while ((remaining[face] ?: 0) > 0) {
                    var start = face
                    while (true) {
                        val prevX = step(start, -1, 0)
                        if ((remaining[prevX] ?: 0) > 0) { start = prevX; continue }
                        val prevY = step(start, 0, -1)
                        if ((remaining[prevY] ?: 0) > 0) { start = prevY; continue }
                        break
                    }
                    var width = 1
                    while (width < CLUSTER_SIDE && (remaining[step(start, width, 0)] ?: 0) > 0) width++
                    var height = 1
                    while (height < CLUSTER_SIDE && (0 until width).all { (remaining[step(start, it, height)] ?: 0) > 0 }) height++
                    for (y in 0 until height) for (x in 0 until width) {
                        val member = step(start, x, y)
                        remaining[member] = remaining.getValue(member) - 1
                    }
                    tiles += EmitterTile(start, width, height)
                }
            }
            return tiles
        }

        private fun step(face: EmitterFace, x: Int, y: Int): EmitterFace {
            if (x == 0 && y == 0) return face
            val origin = Vector3f(face.origin).fma(x.toFloat(), face.e1).fma(y.toFloat(), face.e2)
            origin.set(origin.x + 0f, origin.y + 0f, origin.z + 0f)
            return face.at(origin)
        }

        private fun unitAxis(edge: Vector3f): Boolean =
            (0..2).any { axis -> abs(edge[axis]) == 1f && edge[(axis + 1) % 3] == 0f && edge[(axis + 2) % 3] == 0f }
    }

    private data class TaggedFace(val face: EmitterFace, val record: Int, val secondRecord: Int)
}

private const val SUN_AND_MOON = 2
internal const val SKY_OCTANTS = 1 shl 3
internal const val SKY_PATCHES_PER_OCTANT = 4 * 8
internal const val EXTRA_PROXIES_PER_LIGHT = 8
internal const val FIRST_DYNAMIC_LIGHT = SUN_AND_MOON + SKY_OCTANTS
internal const val FIRST_STATIC_LIGHT = 1 shl 15
internal const val LIGHT_ID_LIMIT = (1 shl 20) - 1
internal const val GENERATION_BITS = 12
internal const val GENERATION_MASK = (1 shl GENERATION_BITS) - 1
internal const val LIGHT_FLAG_DYNAMIC_MOVING = 1 shl GENERATION_BITS
internal const val GPU_LIGHT_WORDS = 16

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
    val end: Int get() = firstId + allocator.end

    fun allocate(count: Int): BlockAllocator.Block {
        val block = allocator.allocate(count)
        if (allocator.end > positions.size) {
            val size = maxOf(allocator.end, positions.size * 2)
            positions = positions.copyOf(size)
            generations = generations.copyOf(size)
        }
        for (slot in block.first until block.first + count) {
            positions[slot] = active.size
            active.add(firstId + slot)
        }
        return block
    }

    fun free(block: BlockAllocator.Block, count: Int) {
        for (slot in block.first until block.first + count) {
            val position = positions[slot]
            val last = active.removeInt(active.size - 1)
            if (position < active.size) {
                active.set(position, last)
                positions[last - firstId] = position
            }
            generations[slot] = ((generations[slot] + 1) and GENERATION_MASK).toShort()
        }
        allocator.free(block)
    }

    fun id(block: BlockAllocator.Block): Int = firstId + block.first
    fun generation(id: Int): Int = generations[id - firstId].toInt()
}

internal class StaticLightArena {
    data class Section(val block: BlockAllocator.Block, val source: SectionLights)

    val slots = LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT)
    val sections = Long2ObjectOpenHashMap<Section>()
    val changed = LongOpenHashSet()

    fun replace(key: Long, lights: SectionLights): Int {
        val previous = sections[key]
        if (previous?.source?.lights == lights.lights) return slots.id(previous.block)
        val count = lights.lights.size
        if (previous != null) {
            sections.remove(key)
            slots.free(previous.block, previous.source.lights.size)
        }
        if (count == 0) {
            if (previous != null) changed.add(key)
            return 0
        }
        val block = slots.allocate(count)
        sections.put(key, Section(block, lights))
        changed.add(key)
        return slots.id(block)
    }

    fun clear() {
        val iterator = sections.long2ObjectEntrySet().fastIterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            slots.free(entry.value.block, entry.value.source.lights.size)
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

internal class QuadPixels(val tile: EmitterTile, size: Int) {
    private val face = tile.face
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
            target[offset + 3 + axis] = (face.e1[axis] * tile.width).toRawBits()
            target[offset + 6 + axis] = (face.e2[axis] * tile.height).toRawBits()
        }
        val pixels = sprite ?: return
        target[offset + 10] = pool
        val tileBits = (tile.width - 1) or ((tile.height - 1) shl 2)
        target[offset + 11] = face.flags or tileBits or EmissiveQuads.HAS_PIXELS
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
        val blockAtlas: Boolean,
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
        val table = Table(pixels, allocator.allocate(pixels.entries), isAnimated, blockAtlas)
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

    fun rebakeNonBlockAtlas() {
        added.addAll(nonBlockAtlas)
    }

    fun drainBakes(tick: Boolean): List<Table> {
        if (tick) added.addAll(animated)
        return added.toList().also { added.clear() }
    }
}

class DynamicEmitters {
    internal data class Light(val id: Int, val generation: Int, val flags: Int, val surface: SurfaceLight)

    internal data class StationaryMark(
        val opaqueQuads: Int,
        val opaqueTails: Int,
        val nonOpaqueQuads: Int,
        val nonOpaqueTails: Int,
        val opaquePoses: Int,
        val nonOpaquePoses: Int,
    ) {
        companion object {
            val ZERO = StationaryMark(0, 0, 0, 0, 0, 0)

            fun of(stream: DirectFeatureStream, poses: GpuPoseStream) = StationaryMark(
                stream.opaque.quadCount, stream.opaque.tailCount,
                stream.nonOpaque.quadCount, stream.nonOpaque.tailCount,
                poses.opaque.count, poses.nonOpaque.count,
            )
        }
    }

    private sealed interface Key {
        data class Block(val pos: BlockPos, val moving: Boolean) : Key
        data object Viewer : Key
    }

    private class Capture(val origin: BlockPos, val moving: Boolean) {
        val faces = ArrayList<EmitterFace>()
        val assignIds = ArrayList<(Int) -> Unit>()
    }

    private val quads = EmissiveQuads()
    private val slots = LightSlots(FIRST_DYNAMIC_LIGHT, FIRST_STATIC_LIGHT)
    private val blocks = HashMap<Key, BlockAllocator.Block>()
    private val captured = LinkedHashMap<Key, Capture>()
    private var anchor = BlockPos.ZERO
    internal var textureRevision = 0L
    internal var textureSize: (Int) -> Int = { 0 }
        private set
    internal var lights: List<Light> = emptyList()
        private set

    internal fun capture(
        worldStream: DirectFeatureStream?,
        viewerStream: DirectFeatureStream?,
        poses: GpuPoseStream?,
        stationary: StationaryMark = StationaryMark.ZERO,
        origin: Long,
        textureSize: (Int) -> Int,
    ) {
        this.textureSize = textureSize
        anchor = SectionPos.of(origin).origin()
        if (worldStream != null) {
            val dx = (worldStream.originX - anchor.x).toFloat()
            val dy = (worldStream.originY - anchor.y).toFloat()
            val dz = (worldStream.originZ - anchor.z).toFloat()
            appendBucket(worldStream.opaque, dx, dy, dz, stationary.opaqueQuads, stationary.opaqueTails, viewer = false)
            appendBucket(worldStream.nonOpaque, dx, dy, dz, stationary.nonOpaqueQuads, stationary.nonOpaqueTails, viewer = false)
        }
        if (viewerStream != null) {
            val dx = (viewerStream.originX - anchor.x).toFloat()
            val dy = (viewerStream.originY - anchor.y).toFloat()
            val dz = (viewerStream.originZ - anchor.z).toFloat()
            appendBucket(viewerStream.opaque, dx, dy, dz, 0, 0, viewer = true)
            appendBucket(viewerStream.nonOpaque, dx, dy, dz, 0, 0, viewer = true)
        }
        if (poses == null) return
        appendPoses(poses.opaque, stationary.opaquePoses)
        appendPoses(poses.nonOpaque, stationary.nonOpaquePoses)
        appendParticles(poses.particles)
    }

    internal fun finish() {
        val iterator = blocks.iterator()
        while (iterator.hasNext()) {
            val (key, slot) = iterator.next()
            if (key in captured) continue
            slots.free(slot, 1)
            iterator.remove()
        }
        lights = captured.map { (key, capture) ->
            val id = slots.id(blocks.getOrPut(key) { slots.allocate(1) })
            for (assign in capture.assignIds) assign(id)
            val origin = capture.origin
            val shift = Vector3f(
                (anchor.x - origin.x).toFloat(), (anchor.y - origin.y).toFloat(), (anchor.z - origin.z).toFloat(),
            )
            val quads = capture.faces.map { EmitterTile(it.at(Vector3f(it.origin).add(shift))) }
            val classes = List(CLASS_COUNT) { if (it == OTHER_CLASS) quads else emptyList() }
            val flags = if (capture.moving) LIGHT_FLAG_DYNAMIC_MOVING else 0
            Light(id, slots.generation(id), flags, SurfaceLight(origin, classes, List(AXIS_CLASSES) { 0 }))
        }
        captured.clear()
    }

    internal fun clear() {
        captured.clear()
        finish()
    }

    private fun append(moving: Boolean, viewer: Boolean = false, block: BlockPos? = null, assign: (Int) -> Unit) {
        if (quads.faces.isEmpty()) return
        val pos = block ?: quads.faces.first().block(anchor)
        val key: Key = if (viewer) Key.Viewer else Key.Block(pos, moving)
        val capture = captured.getOrPut(key) { Capture(pos, moving || viewer) }
        if (capture.faces.size + quads.faces.size <= UShort.MAX_VALUE.toInt()) {
            capture.faces += quads.faces
            capture.assignIds += assign
        }
        quads.clear()
    }

    private fun emission(level: Float): Float = java.lang.Float.float16ToFloat(java.lang.Float.floatToFloat16(level))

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

    private fun appendBucket(
        bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float,
        stationaryQuads: Int, stationaryTails: Int, viewer: Boolean,
    ) {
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
            quads.pair(level, TriangleRecord.tint(records, rb), texInfo(material), emitterCutout(records, rb))
            append(moving = viewer || q >= stationaryQuads, viewer = viewer) {
                TriangleRecord.setEmitterOrdinal(records, rb, it)
            }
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
            quads.lone(level, TriangleRecord.tint(tailRecords, rb), texInfo(material), emitterCutout(tailRecords, rb))
            append(moving = viewer || t >= stationaryTails, viewer = viewer) {
                TriangleRecord.setEmitterOrdinal(tailRecords, rb, it)
            }
        }
    }

    private fun appendPoses(bucket: GpuPoseBucket, stationaryCount: Int) {
        val m = bucket.transforms
        for (i in 0 until bucket.count) {
            val level = emission(bucket.emissions[i])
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
            append(moving = i >= stationaryCount) { bucket.lightIds[i] = it }
        }
    }

    private fun appendParticles(bucket: GpuParticleBucket) {
        val f = bucket.floats
        for (i in 0 until bucket.count) {
            val level = emission(bucket.emissions[i])
            if (!(level > 0f) || !level.isFinite()) continue
            val b = i * GpuParticleBucket.PARTICLE_FLOATS
            val px = f[b]; val py = f[b + 1]; val pz = f[b + 2]; val scale = f[b + 3]
            val qx = f[b + 4]; val qy = f[b + 5]; val qz = f[b + 6]; val qw = f[b + 7]
            val uv0 = TriangleRecord.packUv(f[b + 8].coerceIn(0f, 1f), f[b + 10].coerceIn(0f, 1f))
            val uv1 = TriangleRecord.packUv(f[b + 9].coerceIn(0f, 1f), f[b + 11].coerceIn(0f, 1f))
            val u0 = TriangleRecord.u(uv0); val u1 = TriangleRecord.u(uv1)
            val v0 = TriangleRecord.v(uv0); val v1 = TriangleRecord.v(uv1)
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
            val block = anchor.offset(floor(px).toInt(), floor(py).toInt(), floor(pz).toInt())
            append(moving = true, block = block) { bucket.lightIds[i] = it }
        }
    }
}
