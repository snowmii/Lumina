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
import java.util.concurrent.Future

/**
 * Storage for learned light sampling (binding 25): screen-tile lists, world-cell lists and the emitter catalog
 * in one buffer, layout in `learned_lights_data.glsl`. Lists live only on the GPU; the catalog is re-uploaded
 * when the scene's emissive cells change. Resizing (resolution, catalog growth) starts the lists from scratch.
 */
internal class LearnedLights(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val physicalDevice = context.requireVkPhysicalDevice()
    /** Touched only by the build (worker thread, or the render thread when no build is running). */
    private val catalog = LightCatalog()
    private var buffer: DeviceBuffer? = null
    private var bufferTiles = -1
    private var bufferProxies = false
    private var bufferSurfaces = false
    private var catalogCapacityWords = 0
    private val staging = arrayOfNulls<DeviceBuffer>(HardwareRayPipeline.SETTINGS_RING)
    private var lastRebuildFrame = -REBUILD_FRAMES
    /** The newest finished catalog, the one last uploaded, and the build in flight. */
    private var built: Built? = null
    private var uploaded: Built? = null
    private var job: Future<Built>? = null

    /** One catalog payload (words after the header) plus what the header and buffer layout need. */
    private class Built(
        val words: IntArray, val count: Int, val hashSize: Int, val totalPower: Long, val proxyWords: Int,
        val proxies: Boolean, val surfaces: Boolean, val revision: Long,
        val atlas: SurfaceEmissionAtlas?, val alpha: AtlasAlphaMask?,
    )

    private class SectionData(val x: Int, val y: Int, val z: Int, val data: IntArray)

    /** Light tiles per row; also the shader's `lightParams.y`. */
    fun tilesX(width: Int) = (width + TILE_SIZE - 1) / TILE_SIZE
    fun tilesY(height: Int) = (height + TILE_SIZE - 1) / TILE_SIZE

    /** Brings the catalog and buffer up to date and records any upload; returns the buffer handle. */
    fun prepare(command: VkCommandBuffer, slot: Int, frame: GiverTakerFrame, scene: HardwareRayScene): Long {
        val needsSurfaces = LuminaConfig.surfaceNee
        val needsProxies = LuminaConfig.surfaceNee || LuminaConfig.neeCandidates.coerceIn(1, 8) > 1
        val atlas = if (needsSurfaces) PbrMaterialAtlases.surfaceEmissionAtlas else null
        val alpha = if (needsSurfaces) AtlasAlphaMask.current else null
        job?.takeIf { it.isDone }?.let { built = it.get(); job = null }
        val current = built
        val layoutChanged = current == null || current.proxies != needsProxies || current.surfaces != needsSurfaces
            || current.atlas !== atlas || current.alpha !== alpha
        if (job == null && (layoutChanged || current.revision != scene.sceneRevision
                && frame.frameIndex - lastRebuildFrame >= REBUILD_FRAMES)) {
            // Snapshot the section arrays here (they are immutable once published); build off the render thread.
            // A streaming rebuild took ~12 ms of render-thread CPU every 8 frames (8 ms of it the surface catalog).
            val emitters = ArrayList<SectionData>()
            scene.forEachSectionEmitters { x, y, z, data -> emitters += SectionData(x, y, z, data) }
            val surfaces = ArrayList<SectionData>()
            if (needsSurfaces) scene.forEachSectionEmitterSurfaces { x, y, z, data -> surfaces += SectionData(x, y, z, data) }
            val revision = scene.sceneRevision
            val build = { build(emitters, surfaces, needsProxies, needsSurfaces, revision, atlas, alpha) }
            if (layoutChanged) {
                // First frame or an options change: the buffer layout must match the shader flags this frame.
                built = me.snowmii.lumina.LuminaFrameProfiler.cpu(
                    me.snowmii.lumina.LuminaFrameProfiler.Zone.GI_LIGHT_CATALOG).use { build() }
                lastRebuildFrame = frame.frameIndex
            } else {
                job = WORKER.submit(build)
                lastRebuildFrame = frame.frameIndex
            }
        }
        val catalog = checkNotNull(built)
        val tiles = tilesX(frame.width) * tilesY(frame.height)
        var target = buffer
        if (target == null || tiles != bufferTiles || catalog.words.size > catalogCapacityWords
            || catalog.proxies != bufferProxies || catalog.surfaces != bufferSurfaces) {
            catalogCapacityWords = maxOf(catalog.words.size * 3 / 2, 4096)
            val words = catalogOffset(tiles).toLong() + catalogCapacityWords
            val replacement = DeviceBuffer.createDeviceLocal(
                device, physicalDevice, words * Int.SIZE_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
            )
            buffer?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            buffer = replacement
            target = replacement
            bufferTiles = tiles
            bufferProxies = catalog.proxies
            bufferSurfaces = catalog.surfaces
            uploaded = null
            barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
            VK10.vkCmdFillBuffer(command, replacement.handle(), 0, VK10.VK_WHOLE_SIZE, 0)
        }
        if (uploaded !== catalog) {
            me.snowmii.lumina.LuminaFrameProfiler.cpu(me.snowmii.lumina.LuminaFrameProfiler.Zone.GI_LIGHT_UPLOAD).use {
                upload(command, slot, target, tiles, catalog)
            }
            uploaded = catalog
        }
        return target.handle()
    }

    private fun build(
        emitters: List<SectionData>, surfaces: List<SectionData>, proxies: Boolean, withSurfaces: Boolean,
        revision: Long, atlas: SurfaceEmissionAtlas?, alpha: AtlasAlphaMask?,
    ): Built {
        catalog.rebuild { block -> for (s in emitters) block(s.x, s.y, s.z, s.data) }
        if (withSurfaces && atlas != null && alpha != null) {
            catalog.rebuildSurfaces(atlas, alpha) { block -> for (s in surfaces) block(s.x, s.y, s.z, s.data) }
        }
        val words = IntArray(catalog.wordCount(proxies, withSurfaces))
        catalog.write(words, 0, proxies, withSurfaces)
        return Built(words, catalog.count, catalog.hashSize(), catalog.totalPower, catalog.wordCount(proxies),
            proxies, withSurfaces, revision, atlas, alpha)
    }

    private fun upload(command: VkCommandBuffer, slot: Int, target: DeviceBuffer, tiles: Int, catalog: Built) {
        val words = HEADER_WORDS + catalog.words.size
        val catalogOffset = catalogOffset(tiles)
        val header = IntArray(HEADER_WORDS)
        header[0] = HEADER_WORDS
        header[1] = tiles
        header[2] = HEADER_WORDS + 2 * tiles * ENTRY_STRIDE
        header[3] = CELL_CAPACITY - 1
        header[4] = catalogOffset
        header[5] = catalog.count
        header[6] = catalogOffset + catalog.count * 4
        header[7] = catalogOffset + catalog.count * 6
        header[8] = catalog.hashSize - 1
        header[9] = catalog.totalPower.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        header[10] = if (catalog.proxies) catalogOffset + catalog.count * 6 + catalog.hashSize else 0
        header[11] = if (catalog.surfaces) catalogOffset + catalog.proxyWords else 0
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
            data.asIntBuffer().put(header).put(catalog.words)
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
                .dstOffset(catalogOffset.toLong() * Int.SIZE_BYTES).size(catalog.words.size.toLong() * Int.SIZE_BYTES)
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
        job?.cancel(false)
        job = null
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
        /** Catalog builds run here, never on the render thread (except the first one and option changes). */
        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "lumina-light-catalog").apply { isDaemon = true } }

        /** Two tile sets (double-buffered by frame parity), the cell table, then the catalog. */
        fun catalogOffset(tiles: Int): Int = HEADER_WORDS + (2 * tiles + CELL_CAPACITY) * ENTRY_STRIDE
    }
}
