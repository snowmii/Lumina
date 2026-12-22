package me.snowmii.lumina.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor

private const val SKY_OCTANTS = 8
private const val SKY_PATCHES = 32
private const val FIRST_DYNAMIC = 2 + SKY_OCTANTS
private const val FIRST_STATIC = 1 shl 16
private const val ID_LIMIT = (1 shl 20) - 1
private const val GEN_MASK = 0xFFF
private const val LIGHT_WORDS = 8
private const val QUAD_WORDS = 16
private const val PIXEL_WORDS = 3
private const val BAKE_WORDS = 9
private const val SECTION_HASH_WORDS = 4
private const val SECTION_WORDS = 4
private const val SKY_WORDS = FIRST_DYNAMIC + SKY_OCTANTS * SKY_PATCHES * 2 + 1
private const val TEX_MASK = EmissiveQuads.GRAYSCALE_TEX - 1
private const val HAS_PIXELS = 1 shl 6
private const val CUTOUT_TEX = 1 shl 28
private const val HALF_MASK = 0xFFFF
private const val NEE_AT_PREPARE_LANES = 64
internal fun neeAtGroups(threads: Int): Int = (threads + NEE_AT_PREPARE_LANES - 1) / NEE_AT_PREPARE_LANES

class WorldGrid(private val context: VulkanContext) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.vkDevice,
        BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        false,
    )
    private var needsClear = true
    var frame = 0; private set
    fun handle(): Long = buffer.handle()
    fun invalidate() {
        needsClear = true
    }

    fun prepare(cmd: VkCommandBuffer) {
        frame++
        if (needsClear) {
            cmd.transferBetweenShaders(context.shaderStages) { VK10.vkCmdFillBuffer(cmd, buffer.handle(), 0L, BYTE_SIZE, 0) }
            needsClear = false
        }
    }

    override fun close() = buffer.close()

    companion object {
        const val RESOLVE_GROUP_SIZE = 64
        const val BUCKETS = 4096
        const val CELLS = BUCKETS * 16
        private const val BITSET_BYTES = (CELLS / 32) * 4
        private const val CELL_BYTES = (8 + 4) + (16 * 4 + 8) + (16 * 12 + 8) + ((32 + 24 + 3) * 4) + (8 + 44)
        const val BYTE_SIZE = 3L * BITSET_BYTES + CELLS.toLong() * CELL_BYTES
    }
}

internal class BlockAllocator {
    data class Block(val first: Int, val size: Int)

    private val free = Array(31) { IntArrayList() }
    var end = 0; private set
    fun allocate(count: Int): Block {
        require(count > 0)
        val exp = 32 - Integer.numberOfLeadingZeros(count - 1)
        val size = 1 shl exp
        val list = free[exp]
        return if (list.isNotEmpty()) Block(list.removeInt(list.size - 1), size) else Block(end, size).also { end += size }
    }

    fun free(block: Block) {
        free[Integer.numberOfTrailingZeros(block.size)].add(block.first)
    }
}

internal class LightSlots(private val firstId: Int, private val limit: Int) {
    val active = IntArrayList()
    private var pos = IntArray(0)
    private var gen = ShortArray(0)
    private val free = IntArrayList()
    private val released = IntOpenHashSet()
    private var used = 0
    val end: Int get() = firstId + used

    fun allocate(): Int {
        val slot = if (free.isEmpty) newSlot() else free.removeInt(free.size - 1)
        pos[slot] = active.size; active.add(firstId + slot); released.remove(firstId + slot)
        return firstId + slot
    }

    private fun newSlot(): Int {
        check(used < limit - firstId) { "Light slots exhausted" }
        if (used == pos.size) {
            val n = maxOf(64, used * 2); pos = pos.copyOf(n); gen = gen.copyOf(n)
        }
        return used++
    }

    fun free(id: Int) {
        val slot = id - firstId
        val p = pos[slot]
        check(p >= 0) { "Light $id not allocated" }
        val last = active.removeInt(active.size - 1)
        if (p < active.size) {
            active.set(p, last); pos[last - firstId] = p
        }
        pos[slot] = -1; gen[slot] = ((gen[slot] + 1) and GEN_MASK).toShort()
        released.add(id); free.add(slot)
    }

    fun drainReleased(): IntArray = if (released.isEmpty()) EMPTY_INTS else released.toIntArray().also { released.clear() }
    fun generation(id: Int): Int = gen[id - firstId].toInt()

    private companion object {
        val EMPTY_INTS = IntArray(0)
    }
}

internal class StaticLightIds {
    val slots = LightSlots(FIRST_STATIC, ID_LIMIT)
    val sectionMap = BlockAllocator()
}

class StaticLightArena internal constructor(internal val ids: StaticLightIds) {
    internal class Section(val mapBlock: BlockAllocator.Block, val lightIds: IntArray, val source: SectionEmitters) {
        val lightBase: Int get() = mapBlock.first + 1
    }

    internal val sections = Long2ObjectOpenHashMap<Section>()
    internal val changed = LongOpenHashSet()

    fun replace(key: Long, lights: SectionEmitters): Int {
        val prev = sections[key]
        val list = lights.lights
        if (prev != null && prev.source.lights == list) return prev.lightBase
        if (prev == null && list.isEmpty()) return 0
        val unclaimed = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
        prev?.let { for (i in it.lightIds.indices) unclaimed.put(it.source.lights[i].origin.asLong(), it.lightIds[i]) }
        val lightIds =
            IntArray(list.size) { i -> unclaimed.remove(list[i].origin.asLong()).takeIf { it != -1 } ?: ids.slots.allocate() }
        unclaimed.values.forEach(ids.slots::free)
        changed.add(key)
        val kept = prev?.mapBlock?.takeIf { list.size in 1..it.size }
        if (prev != null && kept == null) ids.sectionMap.free(prev.mapBlock)
        if (list.isEmpty()) {
            sections.remove(key); return 0
        }
        return Section(kept ?: ids.sectionMap.allocate(list.size), lightIds, lights).also { sections.put(key, it) }.lightBase
    }

    fun clear() {
        val it = sections.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e =
                it.next(); e.value.lightIds.forEach(ids.slots::free); ids.sectionMap.free(e.value.mapBlock); changed.add(e.longKey)
        }
        sections.clear()
    }
}

class DynamicEmitters {
    internal class Entry(val id: Int, var surface: SurfaceLight, var hash: Long)

    private val slots = LightSlots(FIRST_DYNAMIC, FIRST_STATIC)
    private val owners = Long2ObjectOpenHashMap<Entry>()
    internal val byId = Int2ObjectOpenHashMap<Entry>()
    internal val dirtyIds = IntOpenHashSet()
    internal var activeChanged = false
    val activeIds: IntArrayList get() = slots.active
    val end: Int get() = slots.end
    fun generation(id: Int): Int = slots.generation(id)
    fun drainReleased(): IntArray = slots.drainReleased()

    fun upsertOwner(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int {
        if (faces.isEmpty()) {
            remove(ownerKey); return 0
        }
        val capped = if (faces.size <= 65535) faces else faces.subList(0, 65535)
        val hash = hashFaces(capped)
        val existing = owners[ownerKey]
        if (existing != null && existing.hash == hash && existing.surface.origin == origin) return existing.id
        val surface = SurfaceLight(origin, capped)
        return if (existing != null) {
            existing.surface = surface; existing.hash = hash; dirtyIds.add(existing.id); existing.id
        } else {
            val id = slots.allocate(); Entry(id, surface, hash).also {
                owners.put(ownerKey, it); byId.put(id, it); dirtyIds.add(
                id,
            ); activeChanged = true
            }.id
        }
    }

    fun remove(ownerKey: Long) {
        val e = owners.remove(ownerKey) ?: return
        byId.remove(e.id); dirtyIds.remove(e.id); slots.free(e.id); activeChanged = true
    }

    fun clear() {
        val it = owners.values.iterator()
        while (it.hasNext()) {
            val e = it.next(); slots.free(e.id); byId.remove(e.id)
        }
        owners.clear(); dirtyIds.clear(); activeChanged = true
    }

    private fun hashFaces(faces: List<EmitterFace>): Long {
        var h = -0x517cc1b727220a95L
        fun mix(v: Long) {
            h = ((h xor v) * -0x61c8864680b583ebL).let { it xor (it ushr 31) }
        }
        mix(faces.size.toLong())
        for (f in faces) {
            mix(f.origin.x.toRawBits().toLong()); mix(f.origin.y.toRawBits().toLong()); mix(f.origin.z.toRawBits().toLong())
            mix(f.e1.x.toRawBits().toLong()); mix(f.e1.y.toRawBits().toLong()); mix(f.e1.z.toRawBits().toLong())
            mix(f.e2.x.toRawBits().toLong()); mix(f.e2.y.toRawBits().toLong()); mix(f.e2.z.toRawBits().toLong())
            mix(f.uv.x.toRawBits().toLong()); mix(f.uv.y.toRawBits().toLong())
            mix(f.uvE1.x.toRawBits().toLong()); mix(f.uvE1.y.toRawBits().toLong())
            mix(f.uvE2.x.toRawBits().toLong()); mix(f.uvE2.y.toRawBits().toLong())
            mix(f.emission.toRawBits().toLong()); mix(f.tint.toLong()); mix(f.texture.toLong()); mix(f.flags.toLong())
        }
        return h
    }
}

class SceneLightSink : LightSink {
    private val ids = StaticLightIds()
    val terrainArena = StaticLightArena(ids)
    val featureArena = StaticLightArena(ids)
    val dynamicEmitters = DynamicEmitters()
    override fun putTerrainSection(key: Long, emitters: SectionEmitters): Int = terrainArena.replace(key, emitters)
    override fun removeTerrainSection(key: Long) {
        terrainArena.replace(key, SectionEmitters.EMPTY)
    }

    override fun clearTerrain() = terrainArena.clear()
    override fun putFeatureSection(key: Long, emitters: SectionEmitters): Int = featureArena.replace(key, emitters)
    override fun removeFeatureSection(key: Long) {
        featureArena.replace(key, SectionEmitters.EMPTY)
    }

    override fun clearFeatures() = featureArena.clear()
    override fun putDynamicEmitter(ownerKey: Long, origin: BlockPos, faces: List<EmitterFace>): Int =
        dynamicEmitters.upsertOwner(ownerKey, origin, faces)

    override fun removeDynamicEmitter(ownerKey: Long) = dynamicEmitters.remove(ownerKey)
    override fun clearDynamic() = dynamicEmitters.clear()
    fun clear() {
        terrainArena.clear(); featureArena.clear(); dynamicEmitters.clear()
    }
}

private data class SpritePixels(
    val texture: Int,
    val size: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val tint: Int,
    val lit: Boolean,
    val cutout: Boolean,
) {
    val count: Int = Math.multiplyExact(width, height)
    val entries: Int get() = count + 1
    fun bakeAt(t: IntArray, o: Int, pool: Int) {
        t[o] = if (cutout) texture or CUTOUT_TEX else texture; t[o + 1] = size; t[o + 2] = x; t[o + 3] = y
        t[o + 4] = width; t[o + 5] = tint; t[o + 6] = (if (lit) 1f else 0f).toRawBits(); t[o + 7] = count; t[o + 8] = pool
    }
}

private fun spriteOf(face: EmitterFace, size: Int): SpritePixels? {
    val w = size ushr 16
    val h = size and HALF_MASK
    if (w <= 0 || h <= 0) return null
    val far = if (face.lone) 0f else 1f
    val x0 = floor((face.uv.x + minOf(0f, face.uvE1.x, face.uvE2.x, far * (face.uvE1.x + face.uvE2.x))) * w).toInt()
        .coerceIn(0, w - 1)
    val x1 = (ceil(
        (face.uv.x + maxOf(
            0f,
            face.uvE1.x,
            face.uvE2.x,
            far * (face.uvE1.x + face.uvE2.x),
        )) * w,
    ).toInt() - 1).coerceIn(x0, w - 1)
    val y0 = floor((face.uv.y + minOf(0f, face.uvE1.y, face.uvE2.y, far * (face.uvE1.y + face.uvE2.y))) * h).toInt()
        .coerceIn(0, h - 1)
    val y1 = (ceil(
        (face.uv.y + maxOf(
            0f,
            face.uvE1.y,
            face.uvE2.y,
            far * (face.uvE1.y + face.uvE2.y),
        )) * h,
    ).toInt() - 1).coerceIn(y0, h - 1)
    return SpritePixels(
        face.texture,
        size,
        x0,
        y0,
        x1 - x0 + 1,
        y1 - y0 + 1,
        face.tint,
        face.emission > 0f,
        face.flags and EmissiveQuads.CUTOUT != 0,
    )
}

private fun writeQuad(f: EmitterFace, sp: SpritePixels?, size: Int, t: IntArray, o: Int, pool: Int) {
    t[o] = f.origin.x.toRawBits(); t[o + 1] = f.origin.y.toRawBits(); t[o + 2] = f.origin.z.toRawBits()
    t[o + 3] = f.e1.x.toRawBits(); t[o + 4] = f.e1.y.toRawBits(); t[o + 5] = f.e1.z.toRawBits()
    t[o + 6] = f.e2.x.toRawBits(); t[o + 7] = f.e2.y.toRawBits(); t[o + 8] = f.e2.z.toRawBits()
    if (sp == null) return
    val w = size ushr 16
    val h = size and HALF_MASK
    t[o + 10] = pool; t[o + 11] = f.flags or HAS_PIXELS or (java.lang.Float.floatToFloat16(if (sp.lit) f.emission else 1f).toInt() shl 16)
    val a = f.uvE1
    val b = f.uvE2
    val det = a.x * b.y - a.y * b.x
    val u = sp.x.toFloat() / w - f.uv.x
    val v = sp.y.toFloat() / h - f.uv.y
    t[o + 12] = ((u * b.y - v * b.x) / det).toRawBits(); t[o + 13] = ((v * a.x - u * a.y) / det).toRawBits()
    t[o + 14] = packHalf(b.y / (det * w), -b.x / (det * h))
    t[o + 15] = packHalf(-a.y / (det * w), a.x / (det * h))
}

private fun packHalf(a: Float, b: Float): Int =
    (java.lang.Float.floatToFloat16(a).toInt() and HALF_MASK) or (java.lang.Float.floatToFloat16(b).toInt() shl 16)

private class SpritePixelTablePool {
    class Table(val pixels: SpritePixels, val block: BlockAllocator.Block, val animated: Boolean, var refs: Int = 1)

    val allocator = BlockAllocator()
    private val tables = HashMap<SpritePixels, Table>()
    private val animated = LinkedHashSet<Table>()
    private val nonBlock = LinkedHashSet<Table>()
    private val added = LinkedHashSet<Table>()

    fun retain(px: SpritePixels): Table = tables[px]?.also { it.refs++ } ?: run {
        val isBlock = (px.texture and TEX_MASK) == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        val anim = !isBlock || BlockAtlasIngest.animatesPixels(px.x, px.y, px.width, px.height)
        Table(px, allocator.allocate(px.entries), anim).also {
            tables[px] = it; added += it; if (anim) animated += it; if (!isBlock) nonBlock += it
        }
    }

    fun release(t: Table) {
        if (--t.refs == 0 && t.animated) {
            tables.remove(t.pixels); animated -= t; nonBlock -= t; added -= t; allocator.free(t.block)
        }
    }

    fun rebakeTextures(indices: IntArray) {
        nonBlock.filterTo(added) { (it.pixels.texture and TEX_MASK) in indices }
    }

    fun drainBakes(tick: Boolean): List<Table> {
        if (tick) added.addAll(animated); return if (added.isEmpty()) emptyList() else added.toList().also { added.clear() }
    }
}

class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private enum class Region(val words: Int, val persistent: Boolean = false) {
        STATIC(LIGHT_WORDS, true), DYNAMIC(LIGHT_WORDS, true), QUADS(QUAD_WORDS, true), PIXELS(PIXEL_WORDS, true),
        BAKES(BAKE_WORDS), ACTIVE(1, true), DIRTY(1), PREFIX(1), GROUPS(1), SKY(1, true), SECTION_MAP(1, true),
        SECTION_HASH(SECTION_HASH_WORDS, true), SECTIONS(SECTION_WORDS, true), SECTION_LIGHTS(1, true),
        SECTION_PREFIX(1, true), DIRTY_SECTIONS(1),
    }

    private class Write(val region: Region, val index: Int, val words: IntArray)
    private class Allocation(
        val quads: BlockAllocator.Block, val tables: List<SpritePixelTablePool.Table>,
        val lightIds: IntArray = IntArray(0), val lightSecKeys: LongArray = LongArray(0),
        val animatedIds: IntArray = IntArray(0), val animatedSecKeys: LongArray = LongArray(0), val dynamicSecKey: Long = 0L,
    )

    private class SectionEntry(
        val key: Long,
        val index: Int,
        val lights: IntOpenHashSet = IntOpenHashSet(4),
        var block: BlockAllocator.Block? = null,
        var listDirty: Boolean = true,
    )

    private val terrainSections = Long2ObjectOpenHashMap<Allocation>()
    private val featureSections = Long2ObjectOpenHashMap<Allocation>()
    private val animatedTerrain = LongOpenHashSet()
    private val animatedFeatures = LongOpenHashSet()
    private val dynamicAllocations = Int2ObjectOpenHashMap<Allocation>()
    private val animatedDynamic = IntOpenHashSet()
    private val sectionEntries = Long2ObjectOpenHashMap<SectionEntry>()
    private val freeSectionIndices = IntArrayList()
    private val clearedSectionIndices = IntOpenHashSet()
    private var sectionEnd = 0
    private var sectionLightBlocks = BlockAllocator()
    private val halo = Long2LongOpenHashMap()
    private val dirtySections = LongOpenHashSet()
    private var haloDirty = false
    private var sectionHashSize = 0
    private var sectionHashMask = 0
    private var quadBlocks = BlockAllocator()
    private var pool = SpritePixelTablePool()
    private var buffer: DeviceBuffer? = null
    private var scratch: ByteBuffer? = null
    private var offsets = IntArray(Region.entries.size)
    private var capacity = IntArray(Region.entries.size)
    private var needsFullSync = true
    private var environmentReady = false
    private var atlasSize = 0
    private var atlasRevision = -1L
    private var animationTick = -1L
    private var activeStaticCount = 0
    private var previousSunOn: Boolean? = null
    private var previousMoonOn: Boolean? = null
    private val frameWrites = ArrayList<Write>()
    private val frameDirty = IntArrayList()
    private val frameDirtySecs = IntArrayList()
    private val frameNeeded = IntArray(Region.entries.size)
    private val frameWords = IntArray(6)
    private val lastFrameWords = IntArray(6)
    private val frameHeader = IntArray(HEADER_WORDS)
    private var hasUploadedHeader = false
    private val retired = ArrayList<DeviceBuffer>()

    var environmentUpdateRequired = true; private set
    var surfaceUpdateRequired = true; private set
    var lightRemovalOrResetRequired = true; private set
    var lightCount = 0; private set
    var tableCount = 0; private set
    var dirtyLightCount = 0; private set
    var sectionCount = 0; private set
    var dirtySectionCount = 0; private set

    fun invalidate() {
        needsFullSync = true; environmentReady = false; hasUploadedHeader = false; previousSunOn = null; previousMoonOn = null
    }

    fun submitted(token: CompletionToken) {
        environmentReady = true; retired.forEach { context.retire(token, it::close) }; retired.clear()
    }

    fun prepare(cmd: VkCommandBuffer, frame: PathTraceFrame, skyChanged: Boolean): Long {
        val tArena = frame.lights.terrainArena
        val fArena = frame.lights.featureArena
        val emitters = frame.lights.dynamicEmitters
        val ids = tArena.ids
        val slots = ids.slots
        check(fArena.ids === ids)
        val size = BindlessTextureRegistry.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0))
        val rev = BlockAtlasIngest.reloadRevision
        val tick = BlockAtlasIngest.animationTick
        val writes = frameWrites.also { it.clear() }
        val dirty = frameDirty.also { it.clear() }
        val fullSync = needsFullSync || size != atlasSize || rev != atlasRevision
        val tickChanged = tick != animationTick
        val tChanged = fullSync || !tArena.changed.isEmpty()
        val fChanged = fullSync || !fArena.changed.isEmpty()

        if (fullSync) {
            terrainSections.clear(); featureSections.clear(); animatedTerrain.clear(); animatedFeatures.clear()
            dynamicAllocations.clear(); animatedDynamic.clear(); sectionEntries.clear(); freeSectionIndices.clear()
            clearedSectionIndices.clear(); sectionEnd = 0; sectionLightBlocks = BlockAllocator(); halo.clear()
            dirtySections.clear(); haloDirty = false; sectionHashSize = 0; sectionHashMask = 0
            quadBlocks = BlockAllocator(); pool = SpritePixelTablePool(); atlasSize = size; atlasRevision = rev
        }
        val texSize = { tex: Int ->
            (tex and TEX_MASK).let {
                if (it == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX) atlasSize else frame.featureTextureSize(it)
            }
        }
        val upT =
            if (tChanged && !fullSync && tickChanged && !animatedTerrain.isEmpty()) LongOpenHashSet(tArena.changed) else null
        val upF =
            if (fChanged && !fullSync && tickChanged && !animatedFeatures.isEmpty()) LongOpenHashSet(fArena.changed) else null
        if (tChanged) syncStatic(tArena, terrainSections, animatedTerrain, fullSync, texSize, writes, dirty)
        if (fChanged) syncStatic(fArena, featureSections, animatedFeatures, fullSync, texSize, writes, dirty)
        if (!fullSync && tickChanged) {
            markAnimated(terrainSections, upT, dirty); markAnimated(featureSections, upF, dirty)
        }
        val relS = slots.drainReleased(); relS.forEach { writes += Write(Region.STATIC, it - FIRST_STATIC, ZERO_LIGHT) }
        val relD = emitters.drainReleased()
        relD.forEach { id ->
            animatedDynamic.remove(id)
            dynamicAllocations.remove(id)?.let { old -> removeFromSection(old.dynamicSecKey, id); freeAlloc(old) }
            writes += Write(Region.DYNAMIC, id - FIRST_DYNAMIC, ZERO_LIGHT)
        }
        val dynDirty = fullSync || !emitters.dirtyIds.isEmpty()
        val upD =
            if (dynDirty && !fullSync && tickChanged && !animatedDynamic.isEmpty()) IntOpenHashSet(emitters.dirtyIds) else null
        if (fullSync) emitters.byId.values.forEach { writeDynamic(it, emitters, texSize, writes, dirty) }
        else if (dynDirty) emitters.dirtyIds.forEach { id ->
            emitters.byId.get(id)?.let { writeDynamic(it, emitters, texSize, writes, dirty) }
        }
        emitters.dirtyIds.clear()
        if (!fullSync && tickChanged) animatedDynamic.forEach { id ->
            if (upD == null || !upD.contains(id)) {
                dirty.add(id); dynamicAllocations.get(id)?.let { dirtySections.add(it.dynamicSecKey) }
            }
        }
        if (!fullSync && frame.closedFeatureTextures.isNotEmpty()) pool.rebakeTextures(frame.closedFeatureTextures)
        val bakes = pool.drainBakes(tickChanged); animationTick = tick

        val staticCount = slots.active.size
        val dynIds = emitters.activeIds
        lightCount = staticCount + dynIds.size; tableCount = bakes.size; dirtyLightCount = dirty.size
        environmentUpdateRequired = skyChanged || !environmentReady
        if ((tChanged || fChanged) && staticCount > 0) writes += Write(Region.ACTIVE, 0, slots.active.toIntArray())
        if (dynIds.isNotEmpty() && (fullSync || emitters.activeChanged || staticCount != activeStaticCount)) writes += Write(
            Region.ACTIVE,
            staticCount,
            dynIds.toIntArray(),
        )
        val activeChanged = tChanged || fChanged || emitters.activeChanged
        emitters.activeChanged = false; activeStaticCount = staticCount
        flushSections(writes)
        if (dirtyLightCount > 0) writes += Write(Region.DIRTY, 0, dirty.toIntArray())
        if (bakes.isNotEmpty()) {
            val words = IntArray(bakes.size * BAKE_WORDS)
            bakes.forEachIndexed { i, t -> t.pixels.bakeAt(words, i * BAKE_WORDS, t.block.first) }
            writes += Write(Region.BAKES, 0, words)
        }
        val sunOn = frame.sky.sunIntensity > 0f
        val moonOn = frame.sky.moonIntensity > 0f
        val skyPowerChanged = previousSunOn != sunOn || previousMoonOn != moonOn
        previousSunOn = sunOn; previousMoonOn = moonOn
        surfaceUpdateRequired = activeChanged || writes.isNotEmpty()
        lightRemovalOrResetRequired = fullSync || skyPowerChanged || relS.isNotEmpty() || relD.isNotEmpty()

        val staticEnd = slots.end - FIRST_STATIC
        val idEnd = if (staticEnd == 0) emitters.end else FIRST_STATIC + staticEnd
        frameNeeded[0] = staticEnd; frameNeeded[1] = emitters.end - FIRST_DYNAMIC; frameNeeded[2] = quadBlocks.end
        frameNeeded[3] = pool.allocator.end; frameNeeded[4] = tableCount; frameNeeded[5] = lightCount
        frameNeeded[6] = dirtyLightCount; frameNeeded[7] = lightCount; frameNeeded[8] = neeAtGroups(lightCount)
        frameNeeded[9] = SKY_WORDS; frameNeeded[10] = ids.sectionMap.end; frameNeeded[11] = sectionHashSize
        frameNeeded[12] = sectionCount; frameNeeded[13] = sectionLightBlocks.end; frameNeeded[14] = sectionLightBlocks.end
        frameNeeded[15] = dirtySectionCount
        val prev = buffer
        val target = grow(cmd, frameNeeded)
        if (target !== prev) surfaceUpdateRequired = true
        frameWords[0] = lightCount; frameWords[1] = tableCount; frameWords[2] = dirtyLightCount
        frameWords[3] = idEnd; frameWords[4] = sectionCount; frameWords[5] = sectionHashMask
        if (surfaceUpdateRequired) {
            offsets.copyInto(frameHeader, 0, 0, 15); frameWords.copyInto(frameHeader, 15)
            frameHeader[21] = 0; frameHeader[22] = offsets[Region.DIRTY_SECTIONS.ordinal]; frameHeader[23] = dirtySectionCount
            upload(cmd, target, frameHeader, writes)
            frameWords.copyInto(lastFrameWords); hasUploadedHeader = true
        } else if (!hasUploadedHeader || !frameWords.contentEquals(lastFrameWords)) {
            MemoryStack.stackPush().use { s ->
                val b = s.mallocInt(6).put(frameWords).flip()
                cmd.transferBetweenShaders(context.shaderStages) { VK10.vkCmdUpdateBuffer(cmd, target.handle(), 15L * 4L, b) }
            }
            frameWords.copyInto(lastFrameWords); hasUploadedHeader = true
        }
        needsFullSync = false
        return target.handle()
    }

    private fun syncStatic(
        arena: StaticLightArena, secs: Long2ObjectOpenHashMap<Allocation>, anim: LongOpenHashSet,
        full: Boolean, texSize: (Int) -> Int, writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val keys = if (full) arena.sections.keys.toLongArray() else arena.changed.toLongArray()
        for (k in keys) {
            anim.remove(k); secs.remove(k)?.let { old ->
                for (i in old.lightIds.indices) removeFromSection(
                    old.lightSecKeys[i],
                    old.lightIds[i],
                ); freeAlloc(old)
            }
        }
        for (k in keys) {
            val sec = arena.sections[k] ?: continue
            val lights = sec.source.lights
            val block = quadBlocks.allocate(lights.sumOf { it.quadCount })
            val quadData = IntArray(block.size * QUAD_WORDS)
            val tables = ArrayList<SpritePixelTablePool.Table>()
            val lightIds = sec.lightIds.copyOf()
            val secKeys = LongArray(lights.size)
            val animIds = IntArrayList()
            val animSecs = LongArrayList()
            var qIdx = 0
            for (i in lights.indices) {
                val l = lights[i]
                val id = lightIds[i]
                val sk = SectionPos.asLong(l.origin.x shr 4, l.origin.y shr 4, l.origin.z shr 4)
                secKeys[i] = sk; addToSection(sk, id); dirty.add(id)
                writes += Write(Region.STATIC, id - FIRST_STATIC, l.toWords(block.first + qIdx, arena.ids.slots.generation(id)))
                var isAnim = false
                for (f in l.quads) {
                    val sz = texSize(f.texture)
                    val sp = spriteOf(f, sz)
                    val tbl = sp?.let(pool::retain)
                    if (tbl != null) {
                        tables += tbl; if (tbl.animated) isAnim = true
                    }
                    writeQuad(f, sp, sz, quadData, qIdx++ * QUAD_WORDS, tbl?.block?.first ?: 0)
                }
                if (isAnim) {
                    animIds.add(id); animSecs.add(sk)
                }
            }
            secs.put(k, Allocation(block, tables, lightIds, secKeys, animIds.toIntArray(), animSecs.toLongArray()))
            if (!animIds.isEmpty) anim.add(k)
            writes += Write(Region.SECTION_MAP, sec.mapBlock.first, sec.lightIds)
            writes += Write(Region.QUADS, block.first, quadData)
        }
        arena.changed.clear()
    }

    private fun writeDynamic(
        e: DynamicEmitters.Entry,
        emitters: DynamicEmitters,
        texSize: (Int) -> Int,
        writes: MutableList<Write>,
        dirty: IntArrayList,
    ) {
        val old = dynamicAllocations.get(e.id)
        val s = e.surface
        val sk = SectionPos.asLong(s.origin.x shr 4, s.origin.y shr 4, s.origin.z shr 4)
        if (old != null && old.dynamicSecKey == sk) dirtySections.add(sk) else {
            old?.let { removeFromSection(it.dynamicSecKey, e.id) }; addToSection(sk, e.id)
        }
        val qb = quadBlocks.allocate(s.quadCount)
        val qd = IntArray(s.quadCount * QUAD_WORDS)
        val tables = ArrayList<SpritePixelTablePool.Table>(s.quadCount)
        var anim = false
        dirty.add(e.id); writes += Write(Region.DYNAMIC, e.id - FIRST_DYNAMIC, s.toWords(qb.first, emitters.generation(e.id)))
        s.quads.forEachIndexed { qi, f ->
            val sz = texSize(f.texture)
            val sp = spriteOf(f, sz)
            val tbl = sp?.let(pool::retain)
            if (tbl != null) {
                tables += tbl; if (tbl.animated) anim = true
            }
            writeQuad(f, sp, sz, qd, qi * QUAD_WORDS, tbl?.block?.first ?: 0)
        }
        writes += Write(Region.QUADS, qb.first, qd)
        dynamicAllocations.put(e.id, Allocation(qb, tables, dynamicSecKey = sk))
        if (anim) animatedDynamic.add(e.id) else animatedDynamic.remove(e.id)
        old?.let(::freeAlloc)
    }

    private fun markAnimated(secs: Long2ObjectOpenHashMap<Allocation>, skip: LongOpenHashSet?, dirty: IntArrayList) {
        val it = secs.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            if (skip?.contains(e.longKey) == true) continue
            for (i in e.value.animatedIds.indices) {
                dirty.add(e.value.animatedIds[i]); dirtySections.add(e.value.animatedSecKeys[i])
            }
        }
    }

    private fun freeAlloc(a: Allocation) {
        quadBlocks.free(a.quads); a.tables.forEach(pool::release)
    }

    private fun SurfaceLight.toWords(quadFirst: Int, gen: Int) =
        intArrayOf(origin.x, origin.y, origin.z, quadFirst, gen or (quadCount shl 16), 0, 0, 0)

    private fun addToSection(sk: Long, id: Int) {
        val e = sectionEntries[sk] ?: SectionEntry(
            sk,
            if (freeSectionIndices.isEmpty) sectionEnd++ else freeSectionIndices.popInt(),
        ).also {
            clearedSectionIndices.remove(it.index); sectionEntries.put(sk, it); updateHalo(sk, it.index, true); haloDirty = true
        }
        if (e.lights.add(id)) {
            e.listDirty = true; dirtySections.add(sk)
        }
    }

    private fun removeFromSection(sk: Long, id: Int) {
        val e = sectionEntries[sk] ?: return
        if (!e.lights.remove(id)) return
        if (e.lights.isEmpty()) {
            sectionEntries.remove(sk); e.block?.let(sectionLightBlocks::free); freeSectionIndices.add(e.index)
            clearedSectionIndices.add(e.index); dirtySections.remove(sk); updateHalo(sk, e.index, false); haloDirty = true
        } else {
            e.listDirty = true; dirtySections.add(sk)
        }
    }

    private fun updateHalo(sk: Long, index: Int, add: Boolean) {
        val sx = SectionPos.x(sk)
        val sy = SectionPos.y(sk)
        val sz = SectionPos.z(sk)
        if (add) {
            halo.put(sk, (halo.get(sk) and 0xFFFF_FFFFL) or ((index + 1).toLong() shl 32))
            for (oy in -1..1) for (oz in -1..1) for (ox in -1..1) {
                val obs = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                halo.put(obs, halo.get(obs) or (1L shl ((1 - oy) * 9 + (1 - oz) * 3 + (1 - ox))))
            }
        } else {
            (halo.get(sk) and 0xFFFF_FFFFL).let { if (it == 0L) halo.remove(sk) else halo.put(sk, it) }
            for (oy in -1..1) for (oz in -1..1) for (ox in -1..1) {
                val obs = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                val next = halo.get(obs) and (1L shl ((1 - oy) * 9 + (1 - oz) * 3 + (1 - ox))).inv()
                if (next == 0L) halo.remove(obs) else halo.put(obs, next)
            }
        }
    }

    private fun flushSections(writes: MutableList<Write>) {
        if (sectionEntries.isEmpty()) {
            sectionCount = 0; dirtySectionCount = 0; sectionHashSize = 0; sectionHashMask = 0
            dirtySections.clear(); clearedSectionIndices.clear(); haloDirty = false
            return
        }
        sectionCount = sectionEnd
        clearedSectionIndices.forEach { writes += Write(Region.SECTIONS, it, ZERO_SECTION) }
        clearedSectionIndices.clear()
        val ids = frameDirtySecs.also { it.clear() }
        dirtySections.forEach { sk ->
            val e = sectionEntries[sk] ?: return@forEach
            ids.add(e.index)
            if (e.listDirty) {
                val c = e.lights.size
                var b = e.block
                if (b == null || c > b.size || c * 2 < b.size) {
                    b?.let(sectionLightBlocks::free); b = sectionLightBlocks.allocate(c); e.block = b
                }
                writes += Write(Region.SECTION_LIGHTS, b.first, e.lights.toIntArray())
                writes += Write(Region.SECTIONS, e.index, intArrayOf(b.first, c, 0, 0))
                e.listDirty = false
            }
        }
        dirtySections.clear(); dirtySectionCount = ids.size
        if (dirtySectionCount > 0) writes += Write(Region.DIRTY_SECTIONS, 0, ids.toIntArray())
        if (haloDirty) {
            val tbl = VulkanMemory.nextPowerOfTwo(maxOf(64L, halo.size * 2L)).toInt()
            val mask = tbl - 1
            val words = IntArray(tbl * SECTION_HASH_WORDS)
            val it = halo.long2LongEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val k = e.longKey
                val p = e.longValue
                val sx = SectionPos.x(k)
                val sy = SectionPos.y(k)
                val sz = SectionPos.z(k)
                val lo = ((sx and 0x3FFFFF) shl 10) or ((sy and 0x1FF) shl 1) or 1
                val hi = ((sz and 0x3FFFFF) shl 3) or ((sy ushr 9) and 0x7)
                var slot = pcgHash(lo xor pcgHash(hi)) and mask
                while (words[slot * SECTION_HASH_WORDS] != 0) slot = (slot + 1) and mask
                val d = slot * SECTION_HASH_WORDS
                words[d] = lo; words[d + 1] = hi; words[d + 2] = p.toInt(); words[d + 3] = (p ushr 32).toInt()
            }
            sectionHashSize = tbl; sectionHashMask = mask
            writes += Write(Region.SECTION_HASH, 0, words); haloDirty = false
        }
    }

    private fun pcgHash(seed: Int): Int {
        val st = seed.toUInt() * 747796405u + 2891336453u
        val w = ((st shr ((st shr 28).toInt() + 4)) xor st) * 277803737u
        return ((w shr 22) xor w).toInt()
    }

    private fun grow(cmd: VkCommandBuffer, needed: IntArray): DeviceBuffer {
        val prev = buffer
        if (prev != null && needed.indices.all { needed[it] <= capacity[it] }) return prev
        val nextCap = IntArray(needed.size) { i ->
            maxOf(
                needed[i],
                INITIAL_CAPS[i],
            ).let { if (it <= capacity[i]) capacity[i] else VulkanMemory.nextPowerOfTwo(it.toLong()).toInt() }
        }
        var end = HEADER_WORDS.toLong()
        val nextOff = IntArray(needed.size)
        for (r in Region.entries) {
            end = (end + 3) / 4 * 4; nextOff[r.ordinal] = Math.toIntExact(end); end += nextCap[r.ordinal].toLong() * r.words
        }
        val bytes = end * 4L
        require(bytes <= context.maxStorageBufferRange) { "NEE storage $bytes exceeds ${context.maxStorageBufferRange}" }
        val target = DeviceBuffer.createDeviceLocal(
            context.vkDevice,
            bytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            false,
        )
        VK10.vkCmdFillBuffer(cmd, target.handle(), 0L, bytes, 0)
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        if (prev != null) {
            val persist = Region.entries.filter { it.persistent && capacity[it.ordinal] > 0 }
            if (persist.isNotEmpty()) {
                cmd.memoryBarrier(
                    context.shaderStages,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT,
                )
                VkBufferCopy.calloc(persist.size).use { copies ->
                    persist.forEachIndexed { idx, r ->
                        val i = r.ordinal; copies[idx].srcOffset(offsets[i] * 4L).dstOffset(nextOff[i] * 4L)
                        .size(capacity[i].toLong() * r.words * 4L)
                    }
                    VK10.vkCmdCopyBuffer(cmd, prev.handle(), target.handle(), copies)
                }
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
            }
            retired += prev
        }
        buffer = target; offsets = nextOff; capacity = nextCap
        return target
    }

    private fun upload(cmd: VkCommandBuffer, target: DeviceBuffer, header: IntArray, writes: List<Write>) {
        val bytes = Math.toIntExact((header.size.toLong() + writes.sumOf { it.words.size.toLong() }) * 4L)
        val data = scratch?.takeIf { it.capacity() >= bytes } ?: ByteBuffer.allocateDirect(
            VulkanMemory.nextPowerOfTwo(bytes.toLong()).toInt(),
        ).order(ByteOrder.nativeOrder()).also { scratch = it }
        data.clear().limit(bytes)
        val ints = data.asIntBuffer().put(header)
        writes.forEach { ints.put(it.words) }
        val up = context.uploadTransient(data, 4L, GpuBuffer.USAGE_COPY_SRC)
        VkBufferCopy.calloc(writes.size + 1).use { copies ->
            var src = up.offset
            copies[0].srcOffset(src).dstOffset(0L).size(header.size * 4L); src += header.size * 4L
            writes.forEachIndexed { idx, w ->
                val sz = w.words.size * 4L
                copies[idx + 1].srcOffset(src).dstOffset((offsets[w.region.ordinal] + w.index * w.region.words) * 4L).size(sz)
                src += sz
            }
            cmd.transferBetweenShaders(context.shaderStages) { VK10.vkCmdCopyBuffer(cmd, up.buffer, target.handle(), copies) }
        }
    }

    override fun close() {
        buffer?.close(); retired.forEach(DeviceBuffer::close)
    }

    private companion object {
        const val HEADER_WORDS = 24
        val INITIAL_CAPS = intArrayOf(64, 32, 256, 4096, 32, 64, 64, 64, 4, SKY_WORDS, 64, 64, 16, 64, 64, 16)
        val ZERO_LIGHT = IntArray(LIGHT_WORDS)
        val ZERO_SECTION = IntArray(SECTION_WORDS)
    }
}
