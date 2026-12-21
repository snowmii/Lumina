package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import net.minecraft.core.BlockPos
import kotlin.math.ceil
import kotlin.math.floor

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
    internal class Section(val mapBlock: BlockAllocator.Block, val lightIds: IntArray, val source: SectionEmitters) {
        val lightBase: Int get() = mapBlock.first + 1
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val changed = LongOpenHashSet()

    internal fun replace(key: Long, lights: SectionEmitters): Int {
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
private const val HAS_PIXELS = 1 shl 6
private const val CUTOUT_TEX = 1 shl 28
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
        target[offset] = if (cutout) texture or CUTOUT_TEX else texture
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
        target[offset + 11] = face.flags or HAS_PIXELS or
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
        val isAnimated = !blockAtlas || BlockAtlasIngest.animatesPixels(pixels.x, pixels.y, pixels.width, pixels.height)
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

    private val slots = LightSlots(FIRST_DYNAMIC_LIGHT, FIRST_STATIC_LIGHT)
    private val owners = Long2ObjectOpenHashMap<Entry>()
    internal val byId = Int2ObjectOpenHashMap<Entry>()
    internal val dirtyIds = IntOpenHashSet()
    internal var activeChanged = false
    internal val activeIds: IntArrayList get() = slots.active
    internal val end: Int get() = slots.end

    internal fun generation(id: Int): Int = slots.generation(id)
    internal fun drainReleased(): IntArray = slots.drainReleased()

    internal fun upsertOwner(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int {
        if (faces.isEmpty()) {
            remove(ownerKey)
            return 0
        }
        val capped = if (faces.size <= UShort.MAX_VALUE.toInt()) faces else faces.subList(0, UShort.MAX_VALUE.toInt())
        val hash = hashFaces(capped)
        val existing = owners[ownerKey]
        if (existing != null && existing.hash == hash && existing.surface.origin == origin) {
            return existing.id
        }
        return upsert(ownerKey, SurfaceLight(origin, capped), hash)
    }

    private fun hashFaces(faces: List<EmitterFace>): Long {
        var h = -0x517cc1b727220a95L
        fun mix(v: Long) { h = ((h xor v) * -0x61c8864680b583ebL).let { it xor (it ushr 31) } }
        mix(faces.size.toLong())
        for (face in faces) {
            mix(face.origin.x.toRawBits().toLong())
            mix(face.origin.y.toRawBits().toLong())
            mix(face.origin.z.toRawBits().toLong())
            mix(face.e1.x.toRawBits().toLong())
            mix(face.e1.y.toRawBits().toLong())
            mix(face.e1.z.toRawBits().toLong())
            mix(face.e2.x.toRawBits().toLong())
            mix(face.e2.y.toRawBits().toLong())
            mix(face.e2.z.toRawBits().toLong())
            mix(face.uv.x.toRawBits().toLong())
            mix(face.uv.y.toRawBits().toLong())
            mix(face.uvE1.x.toRawBits().toLong())
            mix(face.uvE1.y.toRawBits().toLong())
            mix(face.uvE2.x.toRawBits().toLong())
            mix(face.uvE2.y.toRawBits().toLong())
            mix(face.emission.toRawBits().toLong())
            mix(face.tint.toLong())
            mix(face.texture.toLong())
            mix(face.flags.toLong())
        }
        return h
    }

    internal fun remove(ownerKey: Long) {
        owners.remove(ownerKey)?.let(::freeEntry)
    }

    internal fun clear() {
        if (owners.isEmpty()) return
        owners.values.forEach { slots.free(it.id) }
        owners.clear()
        byId.clear()
        dirtyIds.clear()
        activeChanged = true
    }

    private fun upsert(key: Long, surface: SurfaceLight, hash: Long): Int {
        val existing = owners[key]
        if (existing != null) {
            existing.surface = surface
            existing.hash = hash
            dirtyIds.add(existing.id)
            return existing.id
        }
        val allocated = slots.allocate()
        val entry = Entry(allocated, surface, hash)
        owners.put(key, entry)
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
}

class SceneLightSink : LightSink {
    private val ids = StaticLightIds()
    internal val terrainArena = StaticLightArena(ids)
    internal val featureArena = StaticLightArena(ids)
    internal val dynamicEmitters = DynamicEmitters()

    override fun putTerrainSection(key: Long, emitters: SectionEmitters): Int =
        terrainArena.replace(key, emitters)

    override fun removeTerrainSection(key: Long) {
        terrainArena.replace(key, SectionEmitters.EMPTY)
    }

    override fun clearTerrain() = terrainArena.clear()

    override fun putFeatureSection(key: Long, emitters: SectionEmitters): Int =
        featureArena.replace(key, emitters)

    override fun removeFeatureSection(key: Long) {
        featureArena.replace(key, SectionEmitters.EMPTY)
    }

    override fun clearFeatures() = featureArena.clear()

    override fun putDynamicEmitter(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int =
        dynamicEmitters.upsertOwner(ownerKey, origin, faces)

    override fun removeDynamicEmitter(ownerKey: Long) = dynamicEmitters.remove(ownerKey)

    override fun clearDynamic() = dynamicEmitters.clear()
}
