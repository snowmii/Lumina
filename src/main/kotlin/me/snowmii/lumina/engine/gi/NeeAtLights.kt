package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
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
        PREFIX(1), GROUPS(1), SKY(1, true),
    }

    private class Write(val region: Region, val index: Int, val words: IntArray)
    private class Allocation(
        val quads: BlockAllocator.Block,
        val tables: List<SpritePixelTablePool.Table>,
        val animatedIds: IntArray = IntArray(0),
    )

    private val device = context.requireVkDevice()
    private val terrainSections = Long2ObjectOpenHashMap<Allocation>()
    private val featureSections = Long2ObjectOpenHashMap<Allocation>()
    private val animatedTerrain = LongOpenHashSet()
    private val animatedFeatures = LongOpenHashSet()
    private val dynamicAllocations = Int2ObjectOpenHashMap<Allocation>()
    private val animatedDynamic = IntOpenHashSet()
    private var quadBlocks = BlockAllocator()
    private var pool = SpritePixelTablePool()
    private var atlasSize = 0
    private var atlasRevision = -1L
    private var activeStaticCount = -1
    private var animationTick = -1L
    private var needsFullSync = true
    private var environmentReady = false
    private var buffer: DeviceBuffer? = null
    private var capacity = IntArray(Region.entries.size)
    private var offsets = IntArray(Region.entries.size)
    private var scratch: ByteBuffer? = null
    private val lastFrameWords = IntArray(FRAME_HEADER_WORDS)
    private var hasUploadedHeader = false
    private val retired = ArrayList<DeviceBuffer>()

    var environmentUpdateRequired = true
        private set
    var surfaceUpdateRequired = true
        private set
    var lightCount = 0
        private set
    var tableCount = 0
        private set
    var dirtyLightCount = 0
        private set

    fun invalidate() {
        needsFullSync = true
        environmentReady = false
        hasUploadedHeader = false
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
        val slots = terrainArena.slots
        check(featureArena.slots === slots) { "Static arenas must share one LightSlots" }
        val size = TracerTextureArray.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0))
        val reloadRevision = PbrMaterialAtlases.reloadRevision
        val writes = ArrayList<Write>()
        val dirty = IntArrayList()
        val fullSync = needsFullSync || size != atlasSize || reloadRevision != atlasRevision
        val terrainChanged = fullSync || !terrainArena.changed.isEmpty()
        val featureChanged = fullSync || !featureArena.changed.isEmpty()
        val staticChanged = terrainChanged || featureChanged
        val tick = PbrMaterialAtlases.animationTick
        val tickChanged = tick != animationTick

        if (fullSync) {
            terrainSections.clear(); featureSections.clear()
            animatedTerrain.clear(); animatedFeatures.clear()
            dynamicAllocations.clear(); animatedDynamic.clear()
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
        val updatedTerrain = if (terrainChanged && !fullSync) LongOpenHashSet(terrainArena.changed) else null
        val updatedFeatures = if (featureChanged && !fullSync) LongOpenHashSet(featureArena.changed) else null
        if (terrainChanged) syncStatic(terrainArena, terrainSections, animatedTerrain, fullSync, textureSize, writes, dirty)
        if (featureChanged) syncStatic(featureArena, featureSections, animatedFeatures, fullSync, textureSize, writes, dirty)

        if (!fullSync && tickChanged) {
            markAnimatedDirty(terrainSections, animatedTerrain, updatedTerrain, dirty)
            markAnimatedDirty(featureSections, animatedFeatures, updatedFeatures, dirty)
        }

        for (id in slots.drainReleased()) {
            writes += Write(Region.STATIC, id - FIRST_STATIC_LIGHT, IntArray(GPU_LIGHT_WORDS))
        }

        val releasedDynamic = emitters.drainReleased()
        for (id in releasedDynamic) {
            animatedDynamic.remove(id)
            dynamicAllocations.remove(id)?.let(::free)
            writes += Write(Region.DYNAMIC, id - FIRST_DYNAMIC_LIGHT, IntArray(GPU_LIGHT_WORDS))
        }

        val dynamicDirty = fullSync || !emitters.dirtyIds.isEmpty()
        val updatedDynamic = if (dynamicDirty && !fullSync) IntOpenHashSet(emitters.dirtyIds) else null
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
                if (updatedDynamic == null || !updatedDynamic.contains(id)) dirty.add(id)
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
        if (dirtyLightCount > 0) {
            writes += Write(Region.DIRTY, 0, dirty.toIntArray())
        }
        if (bakes.isNotEmpty()) {
            val words = IntArray(bakes.size * GPU_BAKE_WORDS)
            bakes.forEachIndexed { i, table -> table.pixels.bakeAt(words, i * GPU_BAKE_WORDS, table.block.first) }
            writes += Write(Region.BAKES, 0, words)
        }
        surfaceUpdateRequired = activeListChanged || writes.isNotEmpty()

        val staticEnd = slots.end - FIRST_STATIC_LIGHT
        val dynamicEnd = emitters.end - FIRST_DYNAMIC_LIGHT
        val idEnd = if (staticEnd == 0) emitters.end else FIRST_STATIC_LIGHT + staticEnd
        val needed = intArrayOf(
            staticEnd, dynamicEnd, quadBlocks.end,
            pool.allocator.end, tableCount, lightCount, dirtyLightCount, lightCount,
            neeAtGroups(lightCount), SKY_WORDS,
        )
        val previous = buffer
        val target = grow(command, needed)
        if (target !== previous) surfaceUpdateRequired = true
        val frameWords = intArrayOf(lightCount, tableCount, dirtyLightCount, idEnd)
        if (surfaceUpdateRequired) {
            upload(command, target, offsets.copyOf(Region.entries.size) + frameWords + 0, writes)
            frameWords.copyInto(lastFrameWords)
            hasUploadedHeader = true
        } else if (!hasUploadedHeader || !frameWords.contentEquals(lastFrameWords)) {
            MemoryStack.stackPush().use { stack ->
                command.transferBetweenShaders(context.shaderStages) {
                    command.updateBuffer(target.handle(), FRAME_HEADER_START.toLong() * Int.SIZE_BYTES, stack.ints(*frameWords))
                }
            }
            frameWords.copyInto(lastFrameWords)
            hasUploadedHeader = true
        }
        needsFullSync = false
        return target.handle()
    }

    private fun writeDynamicEntry(
        entry: DynamicEmitters.Entry, emitters: DynamicEmitters, textureSize: (Int) -> Int,
        writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val old = dynamicAllocations.get(entry.id)
        val surface = entry.surface
        val quadBlock = quadBlocks.allocate(surface.quadCount)
        val quadData = IntArray(surface.quadCount * GPU_QUAD_WORDS)
        val tables = ArrayList<SpritePixelTablePool.Table>(surface.quadCount)
        var animated = false
        dirty.add(entry.id)
        val lightData = IntArray(GPU_LIGHT_WORDS)
        surface.write(lightData, 0, quadBlock.first, emitters.generation(entry.id))
        writes += Write(Region.DYNAMIC, entry.id - FIRST_DYNAMIC_LIGHT, lightData)
        for ((quadIndex, face) in surface.quads.withIndex()) {
            val quad = QuadPixels(face, textureSize(face.texture))
            val table = quad.sprite?.let(pool::retain)
            if (table != null) {
                tables += table
                if (table.animated) animated = true
            }
            quad.write(quadData, quadIndex * GPU_QUAD_WORDS, table?.block?.first ?: 0)
        }
        writes += Write(Region.QUADS, quadBlock.first, quadData)
        dynamicAllocations.put(entry.id, Allocation(quadBlock, tables))
        if (animated) animatedDynamic.add(entry.id) else animatedDynamic.remove(entry.id)
        old?.let(::free)
    }

    private fun free(allocation: Allocation) {
        quadBlocks.free(allocation.quads)
        allocation.tables.forEach(pool::release)
    }

    private fun markAnimatedDirty(
        sections: Long2ObjectOpenHashMap<Allocation>, animated: LongOpenHashSet, skip: LongOpenHashSet?, dirty: IntArrayList,
    ) {
        if (animated.isEmpty()) return
        val iter = animated.longIterator()
        while (iter.hasNext()) {
            val key = iter.nextLong()
            if (skip != null && skip.contains(key)) continue
            val allocation = sections[key] ?: continue
            for (id in allocation.animatedIds) dirty.add(id)
        }
    }

    private fun syncStatic(
        arena: StaticLightArena, sections: Long2ObjectOpenHashMap<Allocation>, animated: LongOpenHashSet,
        fullSync: Boolean, textureSize: (Int) -> Int, writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val keys = if (fullSync) arena.sections.keys.toLongArray() else arena.changed.toLongArray()
        for (key in keys) {
            animated.remove(key)
            sections.remove(key)?.let(::free)
        }
        for (key in keys) {
            val section = arena.sections[key] ?: continue
            val lights = section.source.lights
            val block = quadBlocks.allocate(lights.sumOf { it.quadCount })
            val first = arena.slots.id(section.block)
            val lightData = IntArray(section.block.size * GPU_LIGHT_WORDS)
            val quadData = IntArray(lights.sumOf { it.quadCount } * GPU_QUAD_WORDS)
            val tables = ArrayList<SpritePixelTablePool.Table>()
            val animatedIds = IntArrayList()
            var quadIndex = 0
            for ((i, light) in lights.withIndex()) {
                val slotOffset = section.slotsByIndex[i]
                val id = first + slotOffset
                dirty.add(id)
                light.write(lightData, slotOffset * GPU_LIGHT_WORDS, block.first + quadIndex, arena.slots.generation(id))
                var lightAnimated = false
                for (face in light.quads) {
                    val quad = QuadPixels(face, textureSize(face.texture))
                    val table = quad.sprite?.let(pool::retain)
                    if (table != null) {
                        tables += table
                        if (table.animated) lightAnimated = true
                    }
                    quad.write(quadData, quadIndex++ * GPU_QUAD_WORDS, table?.block?.first ?: 0)
                }
                if (lightAnimated) animatedIds.add(id)
            }
            sections.put(key, Allocation(block, tables, animatedIds.toIntArray()))
            if (!animatedIds.isEmpty) animated.add(key)
            writes += Write(Region.STATIC, first - FIRST_STATIC_LIGHT, lightData)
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
        val FRAME_HEADER_START = Region.entries.size
        const val FRAME_HEADER_WORDS = 4
        val HEADER_WORDS = FRAME_HEADER_START + FRAME_HEADER_WORDS + 1
        const val SKY_PATCH_WORDS = 2
        const val SKY_TOTAL_WORDS = 1
        const val SKY_WORDS = FIRST_DYNAMIC_LIGHT + SKY_OCTANTS * SKY_PATCHES_PER_OCTANT * SKY_PATCH_WORDS + SKY_TOTAL_WORDS
        const val RECORD_ALIGN_WORDS = 4
        val INITIAL_CAPACITIES = intArrayOf(64, 32, 256, 4096, 32, 64, 64, 64, 4, SKY_WORDS)
    }
}
