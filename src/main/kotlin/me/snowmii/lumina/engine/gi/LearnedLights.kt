package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import me.snowmii.lumina.engine.material.SurfaceEmissionAtlas
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier

/**
 * Storage for learned light sampling (binding 25): screen-tile lists, world-cell lists and the emitter catalog
 * in one buffer, layout in `learned_lights_data.glsl`. Lists live only on the GPU; the catalog is re-uploaded
 * when the scene's emissive cells change. Resizing (resolution, catalog growth) starts the lists from scratch.
 */
internal class LearnedLights(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val physicalDevice = context.requireVkPhysicalDevice()
    private val catalog = LightCatalog()
    private var buffer: DeviceBuffer? = null
    private var bufferTiles = -1
    private var bufferProxies = false
    private var bufferSurfaces = false
    private var surfaceRevision = Long.MIN_VALUE
    private var surfaceAtlas: SurfaceEmissionAtlas? = null
    private var surfaceAlpha: AtlasAlphaMask? = null
    private var catalogCapacityWords = 0
    private var uploadedVersion = -1
    private val staging = arrayOfNulls<DeviceBuffer>(HardwareRayPipeline.SETTINGS_RING)
    private var scratch = IntArray(0)
    private var catalogRevision = Long.MIN_VALUE
    private var lastRebuildFrame = -REBUILD_FRAMES

    /** Light tiles per row; also the shader's `lightParams.y`. */
    fun tilesX(width: Int) = (width + TILE_SIZE - 1) / TILE_SIZE
    fun tilesY(height: Int) = (height + TILE_SIZE - 1) / TILE_SIZE

    /** Brings the catalog and buffer up to date and records any upload; returns the buffer handle. */
    fun prepare(command: VkCommandBuffer, slot: Int, frame: GiverTakerFrame, scene: HardwareRayScene): Long {
        // ponytail: full catalog rebuild on scene change, at most every REBUILD_FRAMES; incremental per-section diff if streaming makes it show up in CPU profiles.
        if (scene.sceneRevision != catalogRevision && frame.frameIndex - lastRebuildFrame >= REBUILD_FRAMES) {
            catalog.rebuild(scene::forEachSectionEmitters)
            catalogRevision = scene.sceneRevision
            lastRebuildFrame = frame.frameIndex
        }
        val tiles = tilesX(frame.width) * tilesY(frame.height)
        val needsSurfaces = LuminaConfig.surfaceNee
        if (!needsSurfaces) {
            surfaceAtlas = null
            surfaceAlpha = null
        }
        if (needsSurfaces && (surfaceRevision != catalogRevision || !bufferSurfaces ||
                surfaceAtlas !== PbrMaterialAtlases.surfaceEmissionAtlas || surfaceAlpha !== AtlasAlphaMask.current)) {
            catalog.rebuildSurfaces(scene::forEachSectionEmitterSurfaces)
            surfaceRevision = catalogRevision
            surfaceAtlas = PbrMaterialAtlases.surfaceEmissionAtlas
            surfaceAlpha = AtlasAlphaMask.current
        }
        val needsProxies = LuminaConfig.surfaceNee || LuminaConfig.neeCandidates.coerceIn(1, 8) > 1
        val catalogWords = catalog.wordCount(needsProxies, needsSurfaces)
        var target = buffer
        if (target == null || tiles != bufferTiles || catalogWords > catalogCapacityWords || needsProxies != bufferProxies || needsSurfaces != bufferSurfaces) {
            catalogCapacityWords = maxOf(catalogWords * 3 / 2, 4096)
            val words = catalogOffset(tiles).toLong() + catalogCapacityWords
            val replacement = DeviceBuffer.createDeviceLocal(
                device, physicalDevice, words * Int.SIZE_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
            )
            buffer?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            buffer = replacement
            target = replacement
            bufferTiles = tiles
            bufferProxies = needsProxies
            bufferSurfaces = needsSurfaces
            uploadedVersion = -1
            barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
            VK10.vkCmdFillBuffer(command, replacement.handle(), 0, VK10.VK_WHOLE_SIZE, 0)
        }
        if (uploadedVersion != catalog.version) {
            upload(command, slot, target, tiles)
            uploadedVersion = catalog.version
        }
        return target.handle()
    }

    private fun upload(command: VkCommandBuffer, slot: Int, target: DeviceBuffer, tiles: Int) {
        val catalogWords = catalog.wordCount(bufferProxies, bufferSurfaces)
        val words = HEADER_WORDS + catalogWords
        if (scratch.size < words) scratch = IntArray(words * 3 / 2)
        val catalogOffset = catalogOffset(tiles)
        scratch[0] = HEADER_WORDS
        scratch[1] = tiles
        scratch[2] = HEADER_WORDS + 2 * tiles * ENTRY_STRIDE
        scratch[3] = CELL_CAPACITY - 1
        scratch[4] = catalogOffset
        scratch[5] = catalog.count
        scratch[6] = catalogOffset + catalog.count * 4
        scratch[7] = catalogOffset + catalog.count * 6
        scratch[8] = catalog.hashSize() - 1
        scratch[9] = catalog.totalPower.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        scratch[10] = if (bufferProxies) catalogOffset + catalog.count * 6 + catalog.hashSize() else 0
        scratch[11] = if (bufferSurfaces) catalogOffset + catalog.wordCount(bufferProxies) else 0
        scratch.fill(0, 12, HEADER_WORDS)
        catalog.write(scratch, HEADER_WORDS, bufferProxies, bufferSurfaces)
        val bytes = words.toLong() * Int.SIZE_BYTES
        var upload = staging[slot]
        if (upload == null || upload.size() < bytes) {
            // The ring slot's previous submission has completed, so its staging buffer is free.
            upload?.destroy(device)
            upload = DeviceBuffer.createStaging(device, physicalDevice, maxOf(bytes * 3 / 2, 4096L))
            staging[slot] = upload
        }
        val data = MemoryUtil.memAlloc(bytes.toInt())
        try {
            data.asIntBuffer().put(scratch, 0, words)
            upload.write(device, data)
        } finally {
            MemoryUtil.memFree(data)
        }
        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
        MemoryStack.stackPush().use { stack ->
            val copies = VkBufferCopy.calloc(2, stack)
            copies[0].srcOffset(0).dstOffset(0).size(HEADER_WORDS.toLong() * Int.SIZE_BYTES)
            copies[1].srcOffset(HEADER_WORDS.toLong() * Int.SIZE_BYTES)
                .dstOffset(catalogOffset.toLong() * Int.SIZE_BYTES).size(catalogWords.toLong() * Int.SIZE_BYTES)
            VK10.vkCmdCopyBuffer(command, upload.handle(), target.handle(), copies)
        }
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
    }

    private fun barrier(command: VkCommandBuffer, srcAccess: Int, srcStage: Int, dstAccess: Int, dstStage: Int) {
        MemoryStack.stackPush().use { stack ->
            val barrier = VkMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, barrier, null, null)
        }
    }

    override fun close() {
        buffer?.destroy(device)
        buffer = null
        staging.forEach { it?.destroy(device) }
        staging.fill(null)
    }

    companion object {
        const val TILE_SIZE = 8
        const val HEADER_WORDS = 16
        const val ENTRY_STRIDE = 48
        /** World (block, face) cells; 2^17 x 192 B = 24 MiB. */
        const val CELL_CAPACITY = 1 shl 17
        /** Cell lists fold their training in every this many frames. */
        const val CELL_RESOLVE_INTERVAL = 4
        const val REBUILD_FRAMES = 8

        /** Two tile sets (double-buffered by frame parity), the cell table, then the catalog. */
        fun catalogOffset(tiles: Int): Int = HEADER_WORDS + (2 * tiles + CELL_CAPACITY) * ENTRY_STRIDE
    }
}
