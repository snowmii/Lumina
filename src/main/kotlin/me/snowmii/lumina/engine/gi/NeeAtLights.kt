package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.commands.updateBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val NEE_AT_PREPARE_LANES = 64
internal fun neeAtGroups(threads: Int): Int = (threads + NEE_AT_PREPARE_LANES - 1) / NEE_AT_PREPARE_LANES

internal class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private enum class Region(val words: Int, val persistent: Boolean = false) {
        STATIC(GPU_LIGHT_WORDS, true), DYNAMIC(GPU_LIGHT_WORDS, true), QUADS(GPU_QUAD_WORDS, true),
        PIXELS(GPU_PIXEL_WORDS, true), BAKES(GPU_BAKE_WORDS), ACTIVE(1, true), DIRTY(1),
        PREFIX(1), GROUPS(1), SKY(1, true), SECTION_MAP(1, true),
        SECTION_HASH(GPU_SECTION_HASH_WORDS, true), SECTIONS(GPU_SECTION_WORDS, true),
        SECTION_LIGHTS(1, true), SECTION_PREFIX(1, true), DIRTY_SECTIONS(1),
    }

    private class Write(val region: Region, val index: Int, val words: IntArray)
    private class Allocation(
        val quads: BlockAllocator.Block,
        val tables: List<SpritePixelTablePool.Table>,
        val lightIds: IntArray = IntArray(0),
        val lightSecKeys: LongArray = LongArray(0),
        val animatedIds: IntArray = IntArray(0),
        val animatedSecKeys: LongArray = LongArray(0),
        val dynamicSecKey: Long = 0L,
    )

    private class SectionEntry(
        val key: Long,
        val index: Int,
        val lights: IntOpenHashSet = IntOpenHashSet(4),
        var block: BlockAllocator.Block? = null,
        var listDirty: Boolean = true,
    )

    private val device = context.requireVkDevice()
    private val terrainSections = Long2ObjectOpenHashMap<Allocation>()
    private val featureSections = Long2ObjectOpenHashMap<Allocation>()
    private val animatedTerrain = LongOpenHashSet()
    private val animatedFeatures = LongOpenHashSet()
    private var animatedTerrainIds = IntArray(0)
    private var animatedTerrainSecKeys = LongArray(0)
    private var animatedTerrainIdsDirty = false
    private var animatedFeatureIds = IntArray(0)
    private var animatedFeatureSecKeys = LongArray(0)
    private var animatedFeatureIdsDirty = false
    private val dynamicAllocations = Int2ObjectOpenHashMap<Allocation>()
    private val animatedDynamic = IntOpenHashSet()
    private val sectionEntries = Long2ObjectOpenHashMap<SectionEntry>()
    private val freeSectionIndices = IntArrayList()
    private val clearedSectionIndices = IntOpenHashSet()
    private var sectionEnd = 0
    private var sectionLightBlocks = BlockAllocator()
    private val halo = Long2LongOpenHashMap()
    private val dirtySections = LongOpenHashSet()
    private val frameDirtySections = IntArrayList()
    private var haloDirty = false
    private var quadBlocks = BlockAllocator()
    private var pool = SpritePixelTablePool()
    private var atlasSize = 0
    private var atlasRevision = -1L
    private var activeStaticCount = -1
    private var animationTick = -1L
    private var previousSunOn: Boolean? = null
    private var previousMoonOn: Boolean? = null
    private var needsFullSync = true
    private var environmentReady = false
    private var buffer: DeviceBuffer? = null
    private var capacity = IntArray(Region.entries.size)
    private var offsets = IntArray(Region.entries.size)
    private var scratch: ByteBuffer? = null
    private val lastFrameWords = IntArray(FRAME_HEADER_WORDS)
    private val frameWrites = ArrayList<Write>()
    private val frameDirty = IntArrayList()
    private val frameNeeded = IntArray(Region.entries.size)
    private val frameWords = IntArray(FRAME_HEADER_WORDS)
    private val frameHeader = IntArray(HEADER_WORDS)
    private var hasUploadedHeader = false
    private val retired = ArrayList<DeviceBuffer>()

    var environmentUpdateRequired = true
        private set
    var surfaceUpdateRequired = true
        private set
    var lightRemovalOrResetRequired = true
        private set
    var lightCount = 0
        private set
    var tableCount = 0
        private set
    var dirtyLightCount = 0
        private set
    var sectionCount = 0
        private set
    var dirtySectionCount = 0
        private set
    private var sectionHashSize = 0
    private var sectionHashMask = 0

    fun invalidate() {
        needsFullSync = true
        environmentReady = false
        hasUploadedHeader = false
        previousSunOn = null
        previousMoonOn = null
    }

    fun submitted(token: CompletionToken) {
        environmentReady = true
        retired.forEach { context.retire(token, it::close) }
        retired.clear()
    }

    fun prepare(command: VkCommandBuffer, frame: PathTraceFrame, skyChanged: Boolean): Long {
        val terrainArena = frame.neeAtScene.lightArena
        val featureArena = frame.featureLightArena
        val emitters = frame.dynamicEmitters
        val ids = terrainArena.ids
        val slots = ids.slots
        check(featureArena.ids === ids) { "Static arenas must share one StaticLightIds" }
        val size = TracerTextureArray.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0))
        val reloadRevision = PbrMaterialAtlases.reloadRevision
        val writes = frameWrites.also { it.clear() }
        val dirty = frameDirty.also { it.clear() }
        val fullSync = needsFullSync || size != atlasSize || reloadRevision != atlasRevision
        val terrainChanged = fullSync || !terrainArena.changed.isEmpty()
        val featureChanged = fullSync || !featureArena.changed.isEmpty()
        val staticChanged = terrainChanged || featureChanged
        val tick = PbrMaterialAtlases.animationTick
        val tickChanged = tick != animationTick

        if (fullSync) {
            terrainSections.clear(); featureSections.clear()
            animatedTerrain.clear(); animatedFeatures.clear()
            animatedTerrainIds = IntArray(0); animatedTerrainSecKeys = LongArray(0); animatedTerrainIdsDirty = false
            animatedFeatureIds = IntArray(0); animatedFeatureSecKeys = LongArray(0); animatedFeatureIdsDirty = false
            dynamicAllocations.clear(); animatedDynamic.clear()
            sectionEntries.clear(); freeSectionIndices.clear(); clearedSectionIndices.clear(); sectionEnd = 0
            sectionLightBlocks = BlockAllocator()
            halo.clear(); dirtySections.clear(); haloDirty = false
            sectionHashSize = 0; sectionHashMask = 0
            quadBlocks = BlockAllocator()
            pool = SpritePixelTablePool()
            atlasSize = size
            atlasRevision = reloadRevision
        }

        val featureSize = frame.featureTextureSize
        val textureSize = { texture: Int ->
            val index = texture and TEX_INDEX_MASK
            if (index == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX) atlasSize else featureSize(index)
        }
        val updatedTerrain = if (terrainChanged && !fullSync && tickChanged && !animatedTerrain.isEmpty()) LongOpenHashSet(terrainArena.changed) else null
        val updatedFeatures = if (featureChanged && !fullSync && tickChanged && !animatedFeatures.isEmpty()) LongOpenHashSet(featureArena.changed) else null
        if (terrainChanged) {
            syncStatic(terrainArena, terrainSections, animatedTerrain, fullSync, textureSize, writes, dirty)
            animatedTerrainIdsDirty = true
        }
        if (featureChanged) {
            syncStatic(featureArena, featureSections, animatedFeatures, fullSync, textureSize, writes, dirty)
            animatedFeatureIdsDirty = true
        }

        if (!fullSync && tickChanged) {
            if (animatedTerrainIdsDirty) {
                val collected = collectAnimatedIds(terrainSections, animatedTerrain)
                animatedTerrainIds = collected.first
                animatedTerrainSecKeys = collected.second
                animatedTerrainIdsDirty = false
            }
            if (animatedFeatureIdsDirty) {
                val collected = collectAnimatedIds(featureSections, animatedFeatures)
                animatedFeatureIds = collected.first
                animatedFeatureSecKeys = collected.second
                animatedFeatureIdsDirty = false
            }
            addAnimatedDirty(animatedTerrainIds, animatedTerrainSecKeys, terrainSections, updatedTerrain, dirty)
            addAnimatedDirty(animatedFeatureIds, animatedFeatureSecKeys, featureSections, updatedFeatures, dirty)
        }

        val releasedStatic = slots.drainReleased()
        for (id in releasedStatic) {
            writes += Write(Region.STATIC, id - FIRST_STATIC_LIGHT, ZERO_LIGHT)
        }

        val releasedDynamic = emitters.drainReleased()
        for (id in releasedDynamic) {
            animatedDynamic.remove(id)
            dynamicAllocations.remove(id)?.let { old ->
                removeLightFromSection(old.dynamicSecKey, id)
                free(old)
            }
            writes += Write(Region.DYNAMIC, id - FIRST_DYNAMIC_LIGHT, ZERO_LIGHT)
        }

        val dynamicDirty = fullSync || !emitters.dirtyIds.isEmpty()
        val updatedDynamic = if (dynamicDirty && !fullSync && tickChanged && !animatedDynamic.isEmpty()) IntOpenHashSet(emitters.dirtyIds) else null
        if (fullSync) {
            val iter = emitters.byId.values.iterator()
            while (iter.hasNext()) writeDynamicEntry(iter.next(), emitters, textureSize, writes, dirty)
            emitters.dirtyIds.clear()
        } else if (dynamicDirty) {
            val iter = emitters.dirtyIds.intIterator()
            while (iter.hasNext()) {
                val id = iter.nextInt()
                val entry = emitters.byId.get(id) ?: continue
                writeDynamicEntry(entry, emitters, textureSize, writes, dirty)
            }
            emitters.dirtyIds.clear()
        }
        if (!fullSync && tickChanged && !animatedDynamic.isEmpty()) {
            val iter = animatedDynamic.intIterator()
            while (iter.hasNext()) {
                val id = iter.nextInt()
                if (updatedDynamic == null || !updatedDynamic.contains(id)) {
                    dirty.add(id)
                    dynamicAllocations.get(id)?.let { dirtySections.add(it.dynamicSecKey) }
                }
            }
        }

        if (!fullSync && frame.closedFeatureTextures.isNotEmpty()) {
            pool.rebakeTextures(frame.closedFeatureTextures)
        }

        val bakes = pool.drainBakes(tickChanged)
        animationTick = tick

        val staticCount = slots.active.size
        val dynamicIds = emitters.activeIds
        lightCount = staticCount + dynamicIds.size
        tableCount = bakes.size
        dirtyLightCount = dirty.size
        environmentUpdateRequired = skyChanged || !environmentReady
        if (staticChanged && staticCount > 0) {
            writes += Write(Region.ACTIVE, 0, slots.active.toIntArray())
        }
        if (dynamicIds.isNotEmpty() && (fullSync || emitters.activeChanged || staticCount != activeStaticCount)) {
            writes += Write(Region.ACTIVE, staticCount, dynamicIds.toIntArray())
        }
        val activeListChanged = staticChanged || emitters.activeChanged
        emitters.activeChanged = false
        activeStaticCount = staticCount
        flushSections(writes)
        if (dirtyLightCount > 0) {
            writes += Write(Region.DIRTY, 0, dirty.toIntArray())
        }
        if (bakes.isNotEmpty()) {
            val words = IntArray(bakes.size * GPU_BAKE_WORDS)
            bakes.forEachIndexed { i, table -> table.pixels.bakeAt(words, i * GPU_BAKE_WORDS, table.block.first) }
            writes += Write(Region.BAKES, 0, words)
        }
        val sunOn = frame.skylight.sunIntensity > 0f
        val moonOn = frame.skylight.moonIntensity > 0f
        val skyPowerChanged = previousSunOn != sunOn || previousMoonOn != moonOn
        previousSunOn = sunOn
        previousMoonOn = moonOn
        surfaceUpdateRequired = activeListChanged || writes.isNotEmpty()
        lightRemovalOrResetRequired = fullSync || skyPowerChanged ||
            releasedStatic.isNotEmpty() || releasedDynamic.isNotEmpty()

        val staticEnd = slots.end - FIRST_STATIC_LIGHT
        val dynamicEnd = emitters.end - FIRST_DYNAMIC_LIGHT
        val idEnd = if (staticEnd == 0) emitters.end else FIRST_STATIC_LIGHT + staticEnd
        val needed = frameNeeded
        needed[0] = staticEnd; needed[1] = dynamicEnd; needed[2] = quadBlocks.end
        needed[3] = pool.allocator.end; needed[4] = tableCount; needed[5] = lightCount
        needed[6] = dirtyLightCount; needed[7] = lightCount; needed[8] = neeAtGroups(lightCount)
        needed[9] = SKY_WORDS; needed[10] = ids.sectionMap.end
        needed[11] = sectionHashSize; needed[12] = sectionCount
        needed[13] = sectionLightBlocks.end; needed[14] = sectionLightBlocks.end
        needed[15] = dirtySectionCount
        val previous = buffer
        val target = grow(command, needed)
        if (target !== previous) {
            surfaceUpdateRequired = true
        }
        frameWords[0] = lightCount; frameWords[1] = tableCount; frameWords[2] = dirtyLightCount
        frameWords[3] = idEnd; frameWords[4] = sectionCount; frameWords[5] = sectionHashMask
        if (surfaceUpdateRequired) {
            offsets.copyInto(frameHeader, 0, 0, BASE_REGIONS)
            frameWords.copyInto(frameHeader, BASE_REGIONS)
            frameHeader[WEIGHT_TOTAL_WORD] = 0
            frameHeader[DIRTY_SECTIONS_OFFSET_WORD] = offsets[Region.DIRTY_SECTIONS.ordinal]
            frameHeader[DIRTY_SECTION_COUNT_WORD] = dirtySectionCount
            upload(command, target, frameHeader, writes)
            frameWords.copyInto(lastFrameWords)
            hasUploadedHeader = true
        } else if (!hasUploadedHeader || !frameWords.contentEquals(lastFrameWords)) {
            MemoryStack.stackPush().use { stack ->
                val buf = stack.mallocInt(FRAME_HEADER_WORDS)
                buf.put(frameWords).flip()
                command.transferBetweenShaders(context.shaderStages) {
                    command.updateBuffer(target.handle(), FRAME_HEADER_START.toLong() * Int.SIZE_BYTES, buf)
                }
            }
            frameWords.copyInto(lastFrameWords)
            hasUploadedHeader = true
        }
        needsFullSync = false
        return target.handle()
    }

    private fun addLightToSection(secKey: Long, id: Int) {
        var entry = sectionEntries[secKey]
        if (entry == null) {
            val index = if (freeSectionIndices.isEmpty) sectionEnd++ else freeSectionIndices.popInt()
            clearedSectionIndices.remove(index)
            entry = SectionEntry(secKey, index)
            sectionEntries.put(secKey, entry)
            updateHalo(secKey, index, adding = true)
            haloDirty = true
        }
        if (entry.lights.add(id)) {
            entry.listDirty = true
            dirtySections.add(secKey)
        }
    }

    private fun removeLightFromSection(secKey: Long, id: Int) {
        val entry = sectionEntries[secKey] ?: return
        if (!entry.lights.remove(id)) return
        if (entry.lights.isEmpty()) {
            sectionEntries.remove(secKey)
            entry.block?.let(sectionLightBlocks::free)
            freeSectionIndices.add(entry.index)
            clearedSectionIndices.add(entry.index)
            dirtySections.remove(secKey)
            updateHalo(secKey, entry.index, adding = false)
            haloDirty = true
        } else {
            entry.listDirty = true
            dirtySections.add(secKey)
        }
    }

    private fun updateHalo(secKey: Long, index: Int, adding: Boolean) {
        val sx = SectionPos.x(secKey)
        val sy = SectionPos.y(secKey)
        val sz = SectionPos.z(secKey)
        if (adding) {
            val selfPrev = halo.get(secKey)
            halo.put(secKey, (selfPrev and 0xFFFF_FFFFL) or ((index + 1).toLong() shl 32))
            for (oy in -1..1) {
                val dyBit = (1 - oy) * 9
                for (oz in -1..1) {
                    val dzBit = dyBit + (1 - oz) * 3
                    for (ox in -1..1) {
                        val bit = 1L shl (dzBit + (1 - ox))
                        val obsKey = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                        halo.put(obsKey, halo.get(obsKey) or bit)
                    }
                }
            }
        } else {
            val selfNext = halo.get(secKey) and 0xFFFF_FFFFL
            if (selfNext == 0L) halo.remove(secKey) else halo.put(secKey, selfNext)
            for (oy in -1..1) {
                val dyBit = (1 - oy) * 9
                for (oz in -1..1) {
                    val dzBit = dyBit + (1 - oz) * 3
                    for (ox in -1..1) {
                        val bit = 1L shl (dzBit + (1 - ox))
                        val obsKey = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                        val next = halo.get(obsKey) and bit.inv()
                        if (next == 0L) halo.remove(obsKey) else halo.put(obsKey, next)
                    }
                }
            }
        }
    }

    private fun flushSections(writes: MutableList<Write>) {
        if (sectionEntries.isEmpty()) {
            sectionCount = 0
            dirtySectionCount = 0
            sectionHashSize = 0
            sectionHashMask = 0
            dirtySections.clear()
            clearedSectionIndices.clear()
            haloDirty = false
            return
        }
        sectionCount = sectionEnd
        val clearedIter = clearedSectionIndices.intIterator()
        while (clearedIter.hasNext()) {
            writes += Write(Region.SECTIONS, clearedIter.nextInt(), ZERO_SECTION)
        }
        clearedSectionIndices.clear()
        val dirtyIds = frameDirtySections.also { it.clear() }
        val iter = dirtySections.longIterator()
        while (iter.hasNext()) {
            val entry = sectionEntries[iter.nextLong()] ?: continue
            dirtyIds.add(entry.index)
            if (entry.listDirty) {
                val count = entry.lights.size
                var block = entry.block
                if (block == null || count > block.size || count * 2 < block.size) {
                    block?.let(sectionLightBlocks::free)
                    block = sectionLightBlocks.allocate(count)
                    entry.block = block
                }
                writes += Write(Region.SECTION_LIGHTS, block.first, entry.lights.toIntArray())
                writes += Write(Region.SECTIONS, entry.index, intArrayOf(block.first, count, 0, 0))
                entry.listDirty = false
            }
        }
        dirtySections.clear()
        dirtySectionCount = dirtyIds.size
        if (dirtySectionCount > 0) {
            writes += Write(Region.DIRTY_SECTIONS, 0, dirtyIds.toIntArray())
        }
        if (haloDirty) {
            val tableSize = VulkanMemory.nextPowerOfTwo(maxOf(64L, halo.size.toLong() * 2L)).toInt()
            val mask = tableSize - 1
            val hashWords = IntArray(tableSize * GPU_SECTION_HASH_WORDS)
            val haloIter = halo.long2LongEntrySet().fastIterator()
            while (haloIter.hasNext()) {
                val entry = haloIter.next()
                val key = entry.longKey
                val packed = entry.longValue
                val sx = SectionPos.x(key)
                val sy = SectionPos.y(key)
                val sz = SectionPos.z(key)
                val keyLo = ((sx and 0x3FFFFF) shl 10) or ((sy and 0x1FF) shl 1) or 1
                val keyHi = ((sz and 0x3FFFFF) shl 3) or ((sy ushr 9) and 0x7)
                var slot = pcgHash(keyLo xor pcgHash(keyHi)) and mask
                while (hashWords[slot * GPU_SECTION_HASH_WORDS] != 0) {
                    slot = (slot + 1) and mask
                }
                val dst = slot * GPU_SECTION_HASH_WORDS
                hashWords[dst] = keyLo
                hashWords[dst + 1] = keyHi
                hashWords[dst + 2] = packed.toInt()
                hashWords[dst + 3] = (packed ushr 32).toInt()
            }
            sectionHashSize = tableSize
            sectionHashMask = mask
            writes += Write(Region.SECTION_HASH, 0, hashWords)
            haloDirty = false
        }
    }

    private fun pcgHash(seed: Int): Int {
        val state = seed.toUInt() * 747796405u + 2891336453u
        val word = ((state shr ((state shr 28).toInt() + 4)) xor state) * 277803737u
        return ((word shr 22) xor word).toInt()
    }

    private fun writeDynamicEntry(
        entry: DynamicEmitters.Entry, emitters: DynamicEmitters, textureSize: (Int) -> Int,
        writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val old = dynamicAllocations.get(entry.id)
        val surface = entry.surface
        val o = surface.origin
        val secKey = SectionPos.asLong(o.x shr 4, o.y shr 4, o.z shr 4)
        if (old != null && old.dynamicSecKey == secKey) {
            dirtySections.add(secKey)
        } else {
            if (old != null) removeLightFromSection(old.dynamicSecKey, entry.id)
            addLightToSection(secKey, entry.id)
        }
        val quadBlock = quadBlocks.allocate(surface.quadCount)
        val quadData = IntArray(surface.quadCount * GPU_QUAD_WORDS)
        val tables = ArrayList<SpritePixelTablePool.Table>(surface.quadCount)
        var animated = false
        dirty.add(entry.id)
        val lightData = IntArray(GPU_LIGHT_WORDS)
        surface.write(lightData, 0, quadBlock.first, emitters.generation(entry.id))
        writes += Write(Region.DYNAMIC, entry.id - FIRST_DYNAMIC_LIGHT, lightData)
        for (quadIndex in surface.quads.indices) {
            val face = surface.quads[quadIndex]
            val texSize = textureSize(face.texture)
            val sprite = QuadPixels.spriteOf(face, texSize)
            val table = sprite?.let(pool::retain)
            if (table != null) {
                tables += table
                if (table.animated) animated = true
            }
            QuadPixels.write(face, sprite, texSize, quadData, quadIndex * GPU_QUAD_WORDS, table?.block?.first ?: 0)
        }
        writes += Write(Region.QUADS, quadBlock.first, quadData)
        dynamicAllocations.put(entry.id, Allocation(quadBlock, tables, dynamicSecKey = secKey))
        if (animated) animatedDynamic.add(entry.id) else animatedDynamic.remove(entry.id)
        old?.let(::free)
    }

    private fun free(allocation: Allocation) {
        quadBlocks.free(allocation.quads)
        allocation.tables.forEach(pool::release)
    }

    private fun collectAnimatedIds(
        sections: Long2ObjectOpenHashMap<Allocation>, animated: LongOpenHashSet,
    ): Pair<IntArray, LongArray> {
        if (animated.isEmpty()) return IntArray(0) to LongArray(0)
        val ids = IntArrayList()
        val secs = ArrayList<Long>()
        val iter = animated.longIterator()
        while (iter.hasNext()) {
            val allocation = sections[iter.nextLong()] ?: continue
            for (i in allocation.animatedIds.indices) {
                ids.add(allocation.animatedIds[i])
                secs.add(allocation.animatedSecKeys[i])
            }
        }
        return ids.toIntArray() to LongArray(secs.size) { secs[it] }
    }

    private fun addAnimatedDirty(
        cachedIds: IntArray, cachedSecKeys: LongArray, sections: Long2ObjectOpenHashMap<Allocation>,
        skip: LongOpenHashSet?, dirty: IntArrayList,
    ) {
        if (cachedIds.isEmpty()) return
        if (skip == null) {
            dirty.addAll(IntArrayList.wrap(cachedIds))
            for (secKey in cachedSecKeys) dirtySections.add(secKey)
            return
        }
        val iter = sections.long2ObjectEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (skip.contains(entry.longKey)) continue
            val alloc = entry.value
            for (i in alloc.animatedIds.indices) {
                dirty.add(alloc.animatedIds[i])
                dirtySections.add(alloc.animatedSecKeys[i])
            }
        }
    }

    private fun syncStatic(
        arena: StaticLightArena, sections: Long2ObjectOpenHashMap<Allocation>, animated: LongOpenHashSet,
        fullSync: Boolean, textureSize: (Int) -> Int, writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val keys = if (fullSync) arena.sections.keys.toLongArray() else arena.changed.toLongArray()
        for (key in keys) {
            animated.remove(key)
            sections.remove(key)?.let { old ->
                for (i in old.lightIds.indices) removeLightFromSection(old.lightSecKeys[i], old.lightIds[i])
                free(old)
            }
        }
        for (key in keys) {
            val section = arena.sections[key] ?: continue
            val lights = section.source.lights
            val totalQuads = lights.sumOf { it.quadCount }
            val block = quadBlocks.allocate(totalQuads)
            val quadData = IntArray(totalQuads * GPU_QUAD_WORDS)
            val tables = ArrayList<SpritePixelTablePool.Table>()
            val lightIds = section.lightIds.copyOf()
            val lightSecKeys = LongArray(lights.size)
            val animatedIds = IntArrayList()
            val animatedSecs = ArrayList<Long>()
            var quadIndex = 0
            for (i in lights.indices) {
                val light = lights[i]
                val id = lightIds[i]
                val o = light.origin
                val secKey = SectionPos.asLong(o.x shr 4, o.y shr 4, o.z shr 4)
                lightSecKeys[i] = secKey
                addLightToSection(secKey, id)
                dirty.add(id)
                val lightData = IntArray(GPU_LIGHT_WORDS)
                light.write(lightData, 0, block.first + quadIndex, arena.ids.slots.generation(id))
                writes += Write(Region.STATIC, id - FIRST_STATIC_LIGHT, lightData)
                var lightAnimated = false
                for (face in light.quads) {
                    val texSize = textureSize(face.texture)
                    val sprite = QuadPixels.spriteOf(face, texSize)
                    val table = sprite?.let(pool::retain)
                    if (table != null) {
                        tables += table
                        if (table.animated) lightAnimated = true
                    }
                    QuadPixels.write(face, sprite, texSize, quadData, quadIndex++ * GPU_QUAD_WORDS, table?.block?.first ?: 0)
                }
                if (lightAnimated) {
                    animatedIds.add(id)
                    animatedSecs.add(secKey)
                }
            }
            sections.put(
                key,
                Allocation(
                    block, tables, lightIds, lightSecKeys,
                    animatedIds.toIntArray(), LongArray(animatedSecs.size) { animatedSecs[it] },
                ),
            )
            if (!animatedIds.isEmpty) animated.add(key)
            writes += Write(Region.SECTION_MAP, section.mapBlock.first, section.lightIds)
            writes += Write(Region.QUADS, block.first, quadData)
        }
        arena.changed.clear()
    }

    private fun SurfaceLight.write(
        target: IntArray, offset: Int, quadFirst: Int, generation: Int,
    ) {
        require(quadCount in 1..UShort.MAX_VALUE.toInt())
        require(generation in 0..GENERATION_MASK)
        target[offset] = origin.x
        target[offset + 1] = origin.y
        target[offset + 2] = origin.z
        target[offset + 3] = quadFirst
        target[offset + 4] = generation or (quadCount shl Short.SIZE_BITS)
    }

    private fun grow(command: VkCommandBuffer, needed: IntArray): DeviceBuffer {
        val previous = buffer
        if (previous != null && needed.indices.all { needed[it] <= capacity[it] }) return previous
        val nextCapacity = IntArray(needed.size) { i ->
            val minCap = maxOf(needed[i], INITIAL_CAPACITIES[i])
            if (minCap <= capacity[i]) capacity[i] else VulkanMemory.nextPowerOfTwo(minCap.toLong()).toInt()
        }
        var end = HEADER_WORDS.toLong()
        val nextOffsets = IntArray(needed.size)
        for (region in Region.entries) {
            val i = region.ordinal
            end = (end + RECORD_ALIGN_WORDS - 1) / RECORD_ALIGN_WORDS * RECORD_ALIGN_WORDS
            nextOffsets[i] = Math.toIntExact(end)
            end += nextCapacity[i].toLong() * region.words
        }
        val bytes = end * Int.SIZE_BYTES
        require(bytes <= context.maxStorageBufferRange) {
            "NEE light storage needs $bytes bytes, maxStorageBufferRange is ${context.maxStorageBufferRange}"
        }
        val target = DeviceBuffer.createDeviceLocal(
            device, bytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            false,
        )
        command.fillBuffer(target.handle(), 0L, bytes, 0)
        command.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        if (previous != null) {
            val persistent = Region.entries.filter { it.persistent && capacity[it.ordinal] > 0 }
            if (persistent.isNotEmpty()) {
                command.memoryBarrier(
                    context.shaderStages, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
                )
                VkBufferCopy.calloc(persistent.size).use { copies ->
                    persistent.forEachIndexed { copy, region ->
                        val i = region.ordinal
                        copies[copy].srcOffset(offsets[i].toLong() * Int.SIZE_BYTES)
                            .dstOffset(nextOffsets[i].toLong() * Int.SIZE_BYTES)
                            .size(capacity[i].toLong() * region.words * Int.SIZE_BYTES)
                    }
                    command.copyBuffer(previous.handle(), target.handle(), copies)
                }
                command.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
            }
            retired += previous
        }
        buffer = target
        offsets = nextOffsets
        capacity = nextCapacity
        return target
    }

    private fun upload(command: VkCommandBuffer, target: DeviceBuffer, header: IntArray, writes: List<Write>) {
        val totalWords = header.size.toLong() + writes.sumOf { it.words.size.toLong() }
        val bytes = Math.toIntExact(totalWords * Int.SIZE_BYTES)
        val data = ensureScratch(bytes)
        data.clear().limit(bytes)
        val ints = data.asIntBuffer()
        ints.put(header)
        writes.forEach { ints.put(it.words) }
        val upload = context.uploadTransient(data, Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)
        VkBufferCopy.calloc(writes.size + 1).use { copies ->
            var source = upload.offset
            fun copy(index: Int, destination: Int, words: Int) {
                val size = words.toLong() * Int.SIZE_BYTES
                copies[index].srcOffset(source).dstOffset(destination.toLong() * Int.SIZE_BYTES).size(size)
                source += size
            }
            copy(0, 0, header.size)
            writes.forEachIndexed { index, write ->
                copy(index + 1, offsets[write.region.ordinal] + write.index * write.region.words, write.words.size)
            }
            LuminaFrameProfiler.captureGpu(command, "g-nee-light-upload") {
                command.transferBetweenShaders(context.shaderStages) {
                    command.copyBuffer(upload.buffer, target.handle(), copies)
                }
            }
        }
    }

    private fun ensureScratch(bytes: Int): ByteBuffer {
        scratch?.takeIf { it.capacity() >= bytes }?.let { return it }
        return ByteBuffer.allocateDirect(VulkanMemory.nextPowerOfTwo(bytes.toLong()).toInt())
            .order(ByteOrder.nativeOrder()).also { scratch = it }
    }

    override fun close() {
        buffer?.close()
        retired.forEach(DeviceBuffer::close)
    }

    private companion object {
        const val BASE_REGIONS = 15
        const val FRAME_HEADER_START = BASE_REGIONS
        const val FRAME_HEADER_WORDS = 6
        const val WEIGHT_TOTAL_WORD = FRAME_HEADER_START + FRAME_HEADER_WORDS
        const val DIRTY_SECTIONS_OFFSET_WORD = WEIGHT_TOTAL_WORD + 1
        const val DIRTY_SECTION_COUNT_WORD = DIRTY_SECTIONS_OFFSET_WORD + 1
        const val HEADER_WORDS = DIRTY_SECTION_COUNT_WORD + 1
        const val GPU_SECTION_HASH_WORDS = 4
        const val GPU_SECTION_WORDS = 4
        const val SKY_PATCH_WORDS = 2
        const val SKY_TOTAL_WORDS = 1
        const val SKY_WORDS = FIRST_DYNAMIC_LIGHT + SKY_OCTANTS * SKY_PATCHES_PER_OCTANT * SKY_PATCH_WORDS + SKY_TOTAL_WORDS
        const val RECORD_ALIGN_WORDS = 4
        val INITIAL_CAPACITIES = intArrayOf(64, 32, 256, 4096, 32, 64, 64, 64, 4, SKY_WORDS, 64, 64, 16, 64, 64, 16)
        val ZERO_LIGHT = IntArray(GPU_LIGHT_WORDS)
        val ZERO_SECTION = IntArray(GPU_SECTION_WORDS)
    }
}
