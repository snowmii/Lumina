package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer

internal const val NEE_AT_PREPARE_LANES = 64
internal fun neeAtGroups(threads: Int): Int = (threads + NEE_AT_PREPARE_LANES - 1) / NEE_AT_PREPARE_LANES

internal class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private enum class Region(val words: Int, val persistent: Boolean = false) {
        STATIC(GPU_LIGHT_WORDS, true), DYNAMIC(GPU_LIGHT_WORDS), QUADS(GPU_QUAD_WORDS, true),
        PIXELS(GPU_PIXEL_WORDS, true), BAKES(GPU_BAKE_WORDS), ACTIVE(1, true), DIRTY(1),
        MULTIPLICITY(1), PREFIX(1), PROXIES(1), GROUPS(1), ALIAS_LINKS(1), SKY(1, true),
    }

    private class Write(val region: Region, val index: Int, val words: IntArray)
    private data class SectionAllocation(
        val quads: BlockAllocator.Block,
        val tables: List<SpritePixelTablePool.Table>,
        val hasAnimated: Boolean,
    )
    private data class DynamicAllocation(
        val quads: BlockAllocator.Block,
        val tables: List<SpritePixelTablePool.Table>,
    )

    private val device = context.requireVkDevice()
    private val sections = Long2ObjectOpenHashMap<SectionAllocation>()
    private var quadBlocks = BlockAllocator()
    private var pool = SpritePixelTablePool()
    private var dynamicAllocation: DynamicAllocation? = null
    private var atlasSize = 0
    private var atlasRevision = -1L
    private var dynamicTextureRevision = -1L
    private var animationTick = -1L
    private var needsFullSync = true
    private var environmentReady = false
    private var buffer: DeviceBuffer? = null
    private var capacity = IntArray(Region.entries.size)
    private var offsets = IntArray(Region.entries.size)
    private var scratch: ByteBuffer? = null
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
    val proxyBudget: Int get() = MAX_PROXIES_PER_LIGHT * lightCount

    fun invalidate() {
        needsFullSync = true
        environmentReady = false
    }

    fun submitted(token: GpuCompletionToken) {
        environmentReady = true
        retired.forEach { context.retire(token, it::close) }
        retired.clear()
    }

    fun prepare(command: VkCommandBuffer, frame: PathTraceFrame, scene: TerrainSections, skyChanged: Boolean): Long {
        val size = TracerTextureArray.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0))
        val reloadRevision = PbrMaterialAtlases.reloadRevision
        val arena = scene.lightArena
        val writes = ArrayList<Write>()
        val dirty = IntArrayList()
        val fullSync = needsFullSync || size != atlasSize || reloadRevision != atlasRevision
        val staticChanged = fullSync || !arena.changed.isEmpty()
        val tick = PbrMaterialAtlases.animationTick
        val tickChanged = tick != animationTick
        val hadDynamic = dynamicAllocation != null
        val previousDynamic = if (fullSync) null else dynamicAllocation

        if (fullSync) {
            sections.clear()
            quadBlocks = BlockAllocator()
            pool = SpritePixelTablePool()
            dynamicAllocation = null
            atlasSize = size
            atlasRevision = reloadRevision
            dynamicTextureRevision = -1L
        } else {
            dynamicAllocation = null
            previousDynamic?.quads?.let(quadBlocks::free)
        }

        val updatedStaticKeys = if (staticChanged && !fullSync) LongOpenHashSet(arena.changed) else null
        if (staticChanged) syncStatic(arena, fullSync, writes, dirty)
        if (!fullSync && tickChanged) {
            val iterator = sections.long2ObjectEntrySet().fastIterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!entry.value.hasAnimated) continue
                if (updatedStaticKeys != null && updatedStaticKeys.contains(entry.longKey)) continue
                val section = arena.sections[entry.longKey] ?: continue
                val first = arena.slots.id(section.block)
                for (i in section.source.lights.indices) dirty.add(first + i)
            }
        }

        val emitters = frame.dynamicEmitters
        val dynamic = emitters?.lights.orEmpty()
        if (dynamic.isNotEmpty()) writeDynamic(dynamic, checkNotNull(emitters).textureSize, writes, dirty)
        previousDynamic?.tables?.forEach(pool::release)

        val featureTexRevision = emitters?.textureRevision ?: dynamicTextureRevision
        if (featureTexRevision != dynamicTextureRevision) {
            if (dynamicTextureRevision >= 0L) pool.rebakeNonBlockAtlas()
            dynamicTextureRevision = featureTexRevision
        }

        val bakes = pool.drainBakes(tickChanged)
        animationTick = tick

        val staticCount = arena.slots.active.size
        lightCount = staticCount + dynamic.size
        tableCount = bakes.size
        dirtyLightCount = dirty.size
        environmentUpdateRequired = skyChanged || !environmentReady
        surfaceUpdateRequired = staticChanged || bakes.isNotEmpty() || hadDynamic || dynamic.isNotEmpty() || dirtyLightCount > 0
        if (staticChanged && staticCount > 0) {
            writes += Write(Region.ACTIVE, 0, arena.slots.active.toIntArray())
        }
        if (dynamic.isNotEmpty()) {
            writes += Write(Region.ACTIVE, staticCount, IntArray(dynamic.size) { dynamic[it].id })
        }
        if (dirtyLightCount > 0) {
            writes += Write(Region.DIRTY, 0, dirty.toIntArray())
        }
        if (bakes.isNotEmpty()) {
            val words = IntArray(bakes.size * GPU_BAKE_WORDS)
            bakes.forEachIndexed { i, table -> table.pixels.bakeAt(words, i * GPU_BAKE_WORDS, table.block.first) }
            writes += Write(Region.BAKES, 0, words)
        }

        val staticEnd = arena.slots.end - FIRST_STATIC_LIGHT
        val dynamicEnd = (dynamic.maxOfOrNull { it.id } ?: (FIRST_DYNAMIC_LIGHT - 1)) + 1
        val idEnd = if (staticEnd == 0) dynamicEnd else FIRST_STATIC_LIGHT + staticEnd
        val groupCount = neeAtGroups(lightCount)
        val needed = intArrayOf(staticEnd, dynamicEnd - FIRST_DYNAMIC_LIGHT, quadBlocks.end,
            pool.allocator.end, tableCount, lightCount, dirtyLightCount, idEnd - FIRST_DYNAMIC_LIGHT, lightCount,
            proxyBudget, groupCount, quadBlocks.end, SKY_WORDS)
        val target = grow(command, needed)
        if (surfaceUpdateRequired) {
            val header = IntArray(HEADER_WORDS)
            offsets.copyInto(header)
            header[Region.entries.size] = lightCount
            header[Region.entries.size + 1] = tableCount
            header[Region.entries.size + 2] = dirtyLightCount
            upload(command, target, header, writes)
        }
        needsFullSync = false
        return target.handle()
    }

    private fun syncStatic(
        arena: StaticLightArena, fullSync: Boolean, writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val keys = if (fullSync) arena.sections.keys.toLongArray() else arena.changed.toLongArray()
        for (key in keys) {
            val old = sections.remove(key) ?: continue
            quadBlocks.free(old.quads)
            old.tables.forEach(pool::release)
        }
        for (key in keys) {
            val section = arena.sections[key] ?: continue
            val lights = section.source.lights
            val block = quadBlocks.allocate(lights.sumOf { it.quadCount })
            val first = arena.slots.id(section.block)
            val lightData = IntArray(lights.size * GPU_LIGHT_WORDS)
            val quadData = IntArray(lights.sumOf { it.quadCount } * GPU_QUAD_WORDS)
            val tables = ArrayList<SpritePixelTablePool.Table>()
            var hasAnimated = false
            var quadIndex = 0
            for ((i, light) in lights.withIndex()) {
                val id = first + i
                dirty.add(id)
                light.write(lightData, i * GPU_LIGHT_WORDS, block.first + quadIndex, arena.slots.generation(id))
                for (faces in light.classes) for (face in faces) {
                    val quad = QuadPixels(face, atlasSize)
                    val table = quad.sprite?.let(pool::retain)
                    if (table != null) {
                        tables += table
                        if (table.animated) hasAnimated = true
                    }
                    quad.write(quadData, quadIndex++ * GPU_QUAD_WORDS, table?.block?.first ?: 0)
                }
            }
            sections.put(key, SectionAllocation(block, tables, hasAnimated))
            writes += Write(Region.STATIC, first - FIRST_STATIC_LIGHT, lightData)
            writes += Write(Region.QUADS, block.first, quadData)
        }
        arena.changed.clear()
    }

    private fun writeDynamic(
        dynamic: List<DynamicEmitters.Light>, textureSize: (Int) -> Int,
        writes: MutableList<Write>, dirty: IntArrayList,
    ) {
        val quads = dynamic.flatMap { light ->
            light.surface.classes[OTHER_CLASS].map { QuadPixels(it, textureSize(it.face.texture and TEX_INDEX_MASK)) }
        }
        val quadBlock = quadBlocks.allocate(quads.size)
        val tables = ArrayList<SpritePixelTablePool.Table>(quads.size)

        var nextQuad = quadBlock.first
        for (light in dynamic) {
            dirty.add(light.id)
            val data = IntArray(GPU_LIGHT_WORDS)
            light.surface.write(data, 0, nextQuad, light.generation, light.flags)
            writes += Write(Region.DYNAMIC, light.id - FIRST_DYNAMIC_LIGHT, data)
            nextQuad += light.surface.quadCount
        }
        val data = IntArray(quads.size * GPU_QUAD_WORDS)
        for ((index, quad) in quads.withIndex()) {
            val table = quad.sprite?.let(pool::retain)
            if (table != null) tables += table
            quad.write(data, index * GPU_QUAD_WORDS, table?.block?.first ?: 0)
        }
        dynamicAllocation = DynamicAllocation(quadBlock, tables)
        writes += Write(Region.QUADS, quadBlock.first, data)
    }

    private fun SurfaceLight.write(
        target: IntArray, offset: Int, quadFirst: Int, generation: Int, flags: Int = 0,
    ) {
        require(quadCount in 1..UShort.MAX_VALUE.toInt())
        require(generation in 0..GENERATION_MASK)
        require(flags and GENERATION_MASK == 0)
        target[offset] = origin.x
        target[offset + 1] = origin.y
        target[offset + 2] = origin.z
        target[offset + 3] = quadFirst
        target[offset + 4] = generation or flags or (quadCount shl Short.SIZE_BITS)
        for (i in 0 until AXIS_CLASSES) {
            target[offset + 12 + i / Int.SIZE_BYTES] = target[offset + 12 + i / Int.SIZE_BYTES] or
                (planes[i] shl ((i % Int.SIZE_BYTES) * Byte.SIZE_BITS))
            val byte = AXIS_CLASSES + i
            target[offset + 12 + byte / Int.SIZE_BYTES] = target[offset + 12 + byte / Int.SIZE_BYTES] or
                (classes[i].size shl ((byte % Int.SIZE_BYTES) * Byte.SIZE_BITS))
        }
    }

    private fun grow(command: VkCommandBuffer, needed: IntArray): DeviceBuffer {
        val previous = buffer
        if (previous != null && needed.indices.all { needed[it] <= capacity[it] }) return previous
        val nextCapacity = IntArray(needed.size) { i ->
            if (needed[i] <= capacity[i]) capacity[i] else VulkanMemory.nextPowerOfTwo(needed[i].toLong()).toInt()
        }
        var end = HEADER_WORDS.toLong()
        val nextOffsets = IntArray(needed.size)
        for (region in Region.entries) {
            val i = region.ordinal
            if (region.words == GPU_LIGHT_WORDS) end = (end + GPU_LIGHT_WORDS - 1) / GPU_LIGHT_WORDS * GPU_LIGHT_WORDS
            nextOffsets[i] = Math.toIntExact(end)
            end += nextCapacity[i].toLong() * region.words
        }
        val bytes = end * Int.SIZE_BYTES
        require(bytes <= context.maxStorageBufferRange) {
            "NEE light storage needs $bytes bytes, maxStorageBufferRange is ${context.maxStorageBufferRange}"
        }
        val target = DeviceBuffer.createDeviceLocal(device, bytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
            VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
        if (previous != null) {
            val persistent = Region.entries.filter { it.persistent && capacity[it.ordinal] > 0 }
            if (persistent.isNotEmpty()) {
                beforeTransfer(command, VK10.VK_ACCESS_TRANSFER_READ_BIT)
                VkBufferCopy.calloc(persistent.size).use { copies ->
                    persistent.forEachIndexed { copy, region ->
                        val i = region.ordinal
                        copies[copy].srcOffset(offsets[i].toLong() * Int.SIZE_BYTES)
                            .dstOffset(nextOffsets[i].toLong() * Int.SIZE_BYTES)
                            .size(capacity[i].toLong() * region.words * Int.SIZE_BYTES)
                    }
                    VK10.vkCmdCopyBuffer(command, previous.handle(), target.handle(), copies)
                }
                GpuBarriers.memory(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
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
        beforeTransfer(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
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
                VK10.vkCmdCopyBuffer(command, upload.buffer, target.handle(), copies)
            }
        }
        GpuBarriers.memory(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
    }

    private fun ensureScratch(bytes: Int): ByteBuffer {
        scratch?.takeIf { it.capacity() >= bytes }?.let { return it }
        scratch?.let(MemoryUtil::memFree)
        return MemoryUtil.memAlloc(VulkanMemory.nextPowerOfTwo(bytes.toLong()).toInt()).also { scratch = it }
    }

    private val shaderStages: Int get() = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
        if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private fun beforeTransfer(command: VkCommandBuffer, access: Int) = GpuBarriers.memory(command, shaderStages,
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, access)

    override fun close() {
        buffer?.close()
        retired.forEach(DeviceBuffer::close)
        scratch?.let(MemoryUtil::memFree)
    }

    private companion object {
        val HEADER_WORDS = Region.entries.size + 4
        const val MAX_PROXIES_PER_LIGHT = 1 + EXTRA_PROXIES_PER_LIGHT
        const val SKY_PATCH_WORDS = 2
        const val SKY_WORDS = FIRST_DYNAMIC_LIGHT + SKY_OCTANTS * SKY_PATCHES_PER_OCTANT * SKY_PATCH_WORDS
    }
}
