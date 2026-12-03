package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.util.concurrent.Future

internal class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private var buffer: DeviceBuffer? = null
    private val capacity = IntArray(Region.entries.size)
    private var offsets = IntArray(LAYOUT_SLOTS)
    private var staticCatalog = LightCatalog.EMPTY
    private var uploadedStatic: LightCatalog? = null
    private var staticRevision = -1L
    private var staticAtlasSize = 0
    private var job: Future<LightCatalog>? = null
    private var environmentReady = false
    private var scratch: ByteBuffer? = null
    private val retired = ArrayList<DeviceBuffer>()
    private val header = IntArray(HEADER_WORDS)

    var environmentUpdateRequired = true
        private set
    var lightCount = LightCatalog.DISTANT_LIGHTS
        private set
    var tableCount = 0
        private set
    var proxyBudget = 0
        private set

    private enum class Region(val words: Int) {
        LIGHTS(LightCatalog.LIGHT_WORDS), GROUPS(LightCatalog.GROUP_WORDS), QUADS(LightCatalog.QUAD_WORDS),
        TABLES(LightCatalog.TABLE_WORDS), PIXELS(LightCatalog.PIXEL_WORDS), STATIC_HASH(1), MOVING_HASH(1),
    }

    fun invalidate() {
        job?.cancel(false)
        job = null
        staticCatalog = LightCatalog.EMPTY
        uploadedStatic = null
        staticRevision = -1L
        environmentReady = false
    }

    fun submitted(token: GpuCompletionToken) {
        environmentReady = true
        retired.forEach { old -> context.retire(token, old::close) }
        retired.clear()
    }

    private fun refreshStatic(scene: TerrainSections, atlasSize: Int) {
        job?.takeIf { it.isDone && !it.isCancelled }?.let {
            staticCatalog = it.get()
            job = null
        }
        if (job != null || (scene.emissiveRevision == staticRevision && atlasSize == staticAtlasSize)) return
        staticRevision = scene.emissiveRevision
        staticAtlasSize = atlasSize
        val sources = ArrayList<LightCatalog.Source>()
        scene.forEachSectionEmissiveQuads { x, y, z, quads -> sources += LightCatalog.Source(x, y, z, quads) }
        job = WORKER.submit<LightCatalog> {
            LightCatalog.build(sources, { if (it == 0) atlasSize else 0 }, null,
                LightCatalog.MAX_LIGHTS - LightCatalog.DISTANT_LIGHTS)
        }
    }

    fun prepare(command: VkCommandBuffer, frame: PathTraceFrame, scene: TerrainSections, skyChanged: Boolean): Long {
        refreshStatic(scene, TracerTextureArray.packSize(frame.blockAtlas.getWidth(0), frame.blockAtlas.getHeight(0)))
        val static = staticCatalog
        val dynamic = frame.dynamicEmitters?.takeIf { !it.isEmpty }?.let { emitters ->
            LightCatalog.build(
                listOf(LightCatalog.Source(emitters.originX, emitters.originY, emitters.originZ,
                    emitters.quads.words, emitters.quads.count)),
                emitters.textureSize, static,
                LightCatalog.MAX_LIGHTS - LightCatalog.DISTANT_LIGHTS - static.lightCount,
            ).takeIf { it.lightCount > 0 }
        }
        val last = dynamic ?: static
        val needed = intArrayOf(last.lightEnd, last.groupEnd, last.quadEnd, last.tableEnd, last.pixelEnd,
            static.hash.size, dynamic?.hash?.size ?: 0)
        if (buffer == null || needed.indices.any { needed[it] > capacity[it] }) grow(needed)

        lightCount = LightCatalog.DISTANT_LIGHTS + last.lightEnd
        tableCount = last.tableEnd
        proxyBudget = proxyBudget(lightCount)
        environmentUpdateRequired = skyChanged || !environmentReady
        val o = offsets
        header.fill(0)
        header[0] = lightCount
        header[1] = static.lightCount
        header[2] = o[Region.LIGHTS.ordinal]
        header[3] = o[Region.GROUPS.ordinal]
        header[4] = o[Region.QUADS.ordinal]
        header[5] = o[Region.TABLES.ordinal]
        header[6] = tableCount
        header[7] = o[Region.PIXELS.ordinal]
        header[8] = o[Region.STATIC_HASH.ordinal]
        header[9] = static.hashMask
        if (dynamic != null) {
            header[10] = o[Region.MOVING_HASH.ordinal]
            header[11] = dynamic.hashMask
        }
        header[12] = if (environmentUpdateRequired) 1 else 0
        header[13] = o[LIGHT_PDF]
        header[15] = o[PROXIES]
        header[16] = proxyBudget
        header[17] = o[PROXY_START]
        header[21] = o[ENVIRONMENT_PATCHES]

        val copies = ArrayList<Pair<IntArray, Int>>()
        copies += header to 0
        if (uploadedStatic !== static) copies += regionCopies(static, moving = false)
        if (dynamic != null) copies += regionCopies(dynamic, moving = true)
        val totalWords = copies.sumOf { it.first.size }
        val data = ensureScratch(totalWords * Int.SIZE_BYTES)
        data.clear().limit(totalWords * Int.SIZE_BYTES)
        val ints = data.asIntBuffer()
        copies.forEach { ints.put(it.first) }
        val upload = context.uploadTransient(data, Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)

        val target = checkNotNull(buffer)
        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, shaderStages,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
        MemoryStack.stackPush().use { stack ->
            val regions = VkBufferCopy.calloc(copies.size, stack)
            var source = upload.offset
            copies.forEachIndexed { i, (words, destination) ->
                regions[i].srcOffset(source).dstOffset(destination.toLong() * Int.SIZE_BYTES).size(words.size.toLong() * Int.SIZE_BYTES)
                source += words.size.toLong() * Int.SIZE_BYTES
            }
            LuminaFrameProfiler.captureGpu(command, "g-nee-light-upload") {
                VK10.vkCmdCopyBuffer(command, upload.buffer, target.handle(), regions)
            }
        }
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, shaderStages)
        uploadedStatic = static
        return target.handle()
    }

    private fun regionCopies(catalog: LightCatalog, moving: Boolean): List<Pair<IntArray, Int>> = listOf(
        catalog.lights to offsets[Region.LIGHTS.ordinal] + catalog.lightBase * LightCatalog.LIGHT_WORDS,
        catalog.groups to offsets[Region.GROUPS.ordinal] + catalog.groupBase * LightCatalog.GROUP_WORDS,
        catalog.quads to offsets[Region.QUADS.ordinal] + catalog.quadBase * LightCatalog.QUAD_WORDS,
        catalog.tables to offsets[Region.TABLES.ordinal] + catalog.tableBase * LightCatalog.TABLE_WORDS,
        catalog.hash to offsets[(if (moving) Region.MOVING_HASH else Region.STATIC_HASH).ordinal],
    ).filter { it.first.isNotEmpty() }

    private fun grow(needed: IntArray) {
        for (i in needed.indices) {
            if (needed[i] > capacity[i]) capacity[i] = maxOf(VulkanMemory.nextPowerOfTwo(needed[i].toLong()).toInt(), capacity[i] * 2)
        }
        val next = layout(capacity)
        val bytes = next.last().toLong() * Int.SIZE_BYTES
        require(bytes <= context.maxStorageBufferRange) {
            "NEE light list needs $bytes bytes, maxStorageBufferRange is ${context.maxStorageBufferRange}"
        }
        buffer?.let(retired::add)
        buffer = DeviceBuffer.createDeviceLocal(device, bytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
        offsets = next
        uploadedStatic = null
        environmentReady = false
    }

    private fun layout(capacity: IntArray): IntArray {
        var cursor = HEADER_WORDS.toLong()
        fun take(words: Long): Int = Math.toIntExact(cursor).also { cursor = Math.addExact(cursor, words) }
        val out = IntArray(LAYOUT_SLOTS)
        for (region in Region.entries) out[region.ordinal] = take(capacity[region.ordinal].toLong() * region.words)
        val lights = LightCatalog.DISTANT_LIGHTS + capacity[Region.LIGHTS.ordinal].toLong()
        out[ENVIRONMENT_PATCHES] = take(LightCatalog.ENVIRONMENT_PATCHES * LightCatalog.ENVIRONMENT_PATCH_WORDS.toLong())
        out[LIGHT_PDF] = take(lights)
        out[PROXY_START] = take(lights + 1)
        out[PROXIES] = take(proxyBudget(Math.toIntExact(lights)).toLong())
        out[END] = Math.toIntExact(cursor)
        return out
    }

    private fun ensureScratch(bytes: Int): ByteBuffer {
        scratch?.takeIf { it.capacity() >= bytes }?.let { return it }
        scratch?.let(MemoryUtil::memFree)
        return MemoryUtil.memAlloc(maxOf(VulkanMemory.nextPowerOfTwo(bytes.toLong()).toInt(), 4096)).also { scratch = it }
    }

    private val shaderStages: Int
        get() = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private fun barrier(command: VkCommandBuffer, srcAccess: Int, srcStage: Int, dstAccess: Int, dstStage: Int) =
        GpuBarriers.memory(command, srcStage, dstStage, srcAccess, dstAccess)

    override fun close() {
        job?.cancel(false)
        job = null
        buffer?.close()
        buffer = null
        retired.forEach(DeviceBuffer::close)
        retired.clear()
        scratch?.let(MemoryUtil::memFree)
        scratch = null
    }

    companion object {
        const val HEADER_WORDS = 24
        private val ENVIRONMENT_PATCHES = Region.entries.size
        private val LIGHT_PDF = ENVIRONMENT_PATCHES + 1
        private val PROXY_START = ENVIRONMENT_PATCHES + 2
        private val PROXIES = ENVIRONMENT_PATCHES + 3
        private val END = ENVIRONMENT_PATCHES + 4
        private val LAYOUT_SLOTS = END + 1

        /** RTXPT LightingConfig.h: RTXPT_LIGHTING_SAMPLING_PROXY_RATIO x max(lights, MAX_LIGHTS / 10). */
        fun proxyBudget(lights: Int): Int = 12 * maxOf(lights, LightCatalog.MAX_LIGHTS / 10)

        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor {
            Thread(it, "lumina-nee-at-catalog").apply { isDaemon = true }
        }
    }
}
