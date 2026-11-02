package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.accel.HardwareRayScene
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import java.util.concurrent.Future

/** NEE-AT's proxy tables and per-pixel feedback, all device local. No feedback is read back to the CPU. */
internal class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val physical = context.requireVkPhysicalDevice()
    /** Persistently mapped header staging; the descriptor completion ring owns each slot. */
    private val staging = Array(HardwareRayPipeline.SETTINGS_RING) {
        DeviceBuffer.createStaging(device, physical, HEADER_WORDS * 4L)
    }
    private var buffer: DeviceBuffer? = null
    /**
     * Two persistently mapped catalogue slots. The worker only fills the slot no in-flight copy
     * reads ([catalogStagingUse] complete), and a staged catalogue is re-copied without rewriting.
     */
    private val catalogStaging = arrayOfNulls<DeviceBuffer>(2)
    private val catalogStagingUse = arrayOfNulls<GpuCompletionToken>(2)
    private val catalogStaged = arrayOfNulls<NeeAtCatalog>(2)
    private var catalogSlot = 0
    private var catalogCopySlot = -1
    private var width = 0
    private var height = 0
    private var capacity = 0
    /** NEE requests per pixel the path pass may store: both primary-split branches, each NEE vertex. */
    private var requestSlots = 0
    private var catalog = NeeAtCatalog.build { }
    private var uploaded: NeeAtCatalog? = null
    private var revision = Long.MIN_VALUE
    private var emissiveRevision = -1L
    private var requestedEmissiveRevision = -1L
    private var sectionSnapshot: List<Section> = emptyList()
    private var originX = Int.MIN_VALUE
    private var originY = Int.MIN_VALUE
    private var originZ = Int.MIN_VALUE
    private var lastRequest = -8
    private var job: Future<CatalogJob>? = null
    private var pendingRemap: IntArray? = null
    private var historyReady = false
    private var parity = 0
    private val maxStorageRange = MemoryStack.stackPush().use { stack ->
        val properties = VkPhysicalDeviceProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceProperties(physical, properties)
        Integer.toUnsignedLong(properties.limits().maxStorageBufferRange())
    }

    val lightCount: Int get() = catalog.lightCount
    fun tilesX(width: Int) = (width + 14) / 8 // accommodates the positive [0,7] tile jitter
    fun tilesY(height: Int) = (height + 14) / 8

    private fun ensureCatalogStaging(slot: Int, requiredBytes: Long): DeviceBuffer {
        val existing = catalogStaging[slot]
        if (existing != null && existing.size() >= requiredBytes) {
            return existing
        }
        existing?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
        val replacement = DeviceBuffer.createStaging(device, physical, requiredBytes)
        catalogStaging[slot] = replacement
        return replacement
    }

    fun invalidate() {
        historyReady = false
        uploaded = null // a failed recording may not have submitted its catalogue copy
        revision = Long.MIN_VALUE
        emissiveRevision = -1L
        requestedEmissiveRevision = -1L
        sectionSnapshot = emptyList()
        originX = Int.MIN_VALUE; originY = Int.MIN_VALUE; originZ = Int.MIN_VALUE
        job?.cancel(false)
        job = null
        catalogCopySlot = -1
    }

    fun submitted(token: GpuCompletionToken) {
        historyReady = true
        parity = parity xor 1
        if (catalogCopySlot >= 0) catalogStagingUse[catalogCopySlot] = token
        catalogCopySlot = -1
    }
    fun suspendHistory() { historyReady = false }

    private fun poll() {
        job?.takeIf { it.isDone && !it.isCancelled }?.let {
            val ready = it.get()
            sectionSnapshot = ready.snapshot
            if (!ready.unchanged) {
                if (!catalog.words.contentEquals(ready.catalog.words)) {
                    // Feedback follows each light to its new index (atRemap) instead of being discarded:
                    // a whole-screen reset fell back to power-only sampling and flashed the frame dark.
                    pendingRemap = ready.remap
                    catalog = ready.catalog
                    catalogSlot = ready.stagingSlot
                    if (ready.stagedOnWorker) catalogStaged[catalogSlot] = catalog
                }
            }
            revision = ready.requestedRevision
            emissiveRevision = ready.requestedEmissiveRevision
            job = null
        }
    }

    private fun schedule(scene: HardwareRayScene, frameIndex: Int) {
        if (job == null && scene.sceneRevision != revision && frameIndex - lastRequest >= 8) {
            val requestedRevision = scene.sceneRevision // Read before snapshot; racing publication leaves revision mismatched.
            val currentEmissiveRev = scene.emissiveRevision
            if (currentEmissiveRev == emissiveRevision) {
                revision = requestedRevision
                return
            }
            // The other slot may still feed a submitted copy; retry next frame rather than overwrite it.
            val stagingSlot = catalogSlot xor 1
            if (catalogStagingUse[stagingSlot]?.let(context::isComplete) == false) return
            requestedEmissiveRevision = currentEmissiveRev
            val snapshot = ArrayList<Section>()
            scene.forEachSectionNeeAtTriangles { x, y, z, data -> snapshot += Section(x, y, z, data) }
            val previous = catalog
            val prevSnapshot = sectionSnapshot
            val emissiveRev = requestedEmissiveRevision
            catalogStaged[stagingSlot] = null
            val stagingBuf = ensureCatalogStaging(stagingSlot, maxOf(previous.words.size.toLong() * 6L * 4L, 8L * 1024 * 1024))
            job = WORKER.submit<CatalogJob> {
                snapshot.sortWith { a, b ->
                    val cx = a.x.compareTo(b.x)
                    if (cx != 0) cx else {
                        val cy = a.y.compareTo(b.y)
                        if (cy != 0) cy else a.z.compareTo(b.z)
                    }
                }
                if (sameSections(prevSnapshot, snapshot)) {
                    CatalogJob(requestedRevision, emissiveRev, previous, null, snapshot, unchanged = true, stagingSlot, stagedOnWorker = false)
                } else {
                    val next = NeeAtCatalog.build { consume ->
                        for (section in snapshot) consume(section.x, section.y, section.z, section.data)
                    }
                    val remap = NeeAtCatalog.remap(previous, next)
                    val wordsBytes = (next.words.size.toLong() + remap.size.toLong()) * 4L
                    val staged = if (stagingBuf.size() >= wordsBytes) {
                        val buf = MemoryUtil.memIntBuffer(stagingBuf.mappedAddress(), next.words.size + remap.size)
                        buf.put(next.words)
                        buf.put(remap)
                        true
                    } else false
                    CatalogJob(requestedRevision, emissiveRev, next, remap, snapshot, unchanged = false, stagingSlot, stagedOnWorker = staged)
                }
            }
            lastRequest = frameIndex
        }
    }

    fun prepare(command: VkCommandBuffer, slot: Int, frame: GiverTakerFrame, scene: HardwareRayScene): Long {
        catalogCopySlot = -1
        poll()
        schedule(scene, frame.frameIndex)
        // An absent DLSS motion state reports reset=true. It must not reset our independent history.
        if (frame.specularReprojection != null && frame.rrHistoryReset) historyReady = false
        // NEE vertices strictly advance the vertex index, so a sample stores at most one request per index.
        // ponytail: 56 B per slot per pixel (~92 MB at 1707x960, vertex 1); compact to a queue if memory matters.
        val slots = LuminaConfig.neeAtMaxVertex + 1
        val resized = width != frame.width || height != frame.height || capacity < catalog.lightCount || buffer == null ||
            requestSlots != slots
        if (resized) {
            width = frame.width; height = frame.height
            capacity = maxOf(catalog.lightCount * 3 / 2, 256)
            requestSlots = slots
            val bytes = layout(width, height, capacity, slots).last().toLong() * 4
            require(bytes <= maxStorageRange) { "NEE-AT needs $bytes bytes, maxStorageBufferRange is $maxStorageRange" }
            val replacement = DeviceBuffer.createDeviceLocal(device, physical, bytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
            buffer?.let { old -> context.retire(context.lastSubmittedToken()) { old.destroy(device) } }
            buffer = replacement
            uploaded = null
            historyReady = false
            // All reads from newly allocated histories are gated by historyReady; only histograms need clearing.
        }
        val target = checkNotNull(buffer)
        val offsets = layout(width, height, capacity, requestSlots)
        val header = IntArray(HEADER_WORDS)
        header[0] = catalog.lightCount
        header[1] = offsets[0]
        header[2] = offsets[0] + catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
        header[3] = catalog.hashSize - 1
        header[4] = offsets[1]; header[5] = offsets[2]; header[6] = offsets[3]
        header[9] = if (historyReady) 1 else 0
        header[10] = offsets[4 + parity]; header[11] = offsets[5 - parity]
        header[12] = offsets[6]; header[13] = offsets[7]; header[14] = offsets[8]
        header[15] = tilesX(width); header[16] = width; header[17] = height
        header[18] = offsets[9]; header[19] = offsets[10]
        header[20] = (width + 1) / 2
        header[21] = offsets[11]; header[22] = offsets[12]; header[23] = offsets[13]
        val changed = uploaded !== catalog
        header[25] = if (changed) 1 else 0
        val originChanged = originX != frame.currentSectionX || originY != frame.currentSectionY || originZ != frame.currentSectionZ
        header[26] = if (originChanged) 1 else 0
        originX = frame.currentSectionX; originY = frame.currentSectionY; originZ = frame.currentSectionZ
        header[27] = offsets[14]
        // Only an existing history needs remapping; a resized buffer starts without one.
        val remap = pendingRemap?.takeIf { changed && !resized && it.size <= capacity }
        pendingRemap = null
        header[28] = if (remap != null) offsets[15] else 0
        header[29] = remap?.size ?: 0
        header[30] = offsets[16]; header[31] = requestSlots

        val catStaging = if (changed) {
            // A new catalogue's slot was free when its job was scheduled and no copy has read it since.
            if (catalogStaged[catalogSlot] !== catalog) {
                val totalCatWords = catalog.words.size + (remap?.size ?: 0)
                val stagingBuf = ensureCatalogStaging(catalogSlot, totalCatWords.toLong() * 4)
                val buf = MemoryUtil.memIntBuffer(stagingBuf.mappedAddress(), totalCatWords)
                buf.put(catalog.words)
                if (remap != null) buf.put(remap)
                catalogStaged[catalogSlot] = catalog
            }
            catalogCopySlot = catalogSlot
            catalogStaging[catalogSlot]
        } else null

        val upload = staging[slot]
        MemoryUtil.memIntBuffer(upload.mappedAddress(), HEADER_WORDS).put(header)

        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
        MemoryStack.stackPush().use { stack ->
            // Words 7, 8 and 24 are GPU-owned (proxy total, baked block power and environment power).
            val copies = VkBufferCopy.calloc(4, stack)
            copies[0].srcOffset(0).dstOffset(0).size(7L * 4)
            copies[1].srcOffset(9L * 4).dstOffset(9L * 4).size(15L * 4)
            copies[2].srcOffset(25L * 4).dstOffset(25L * 4).size(2L * 4)
            copies[3].srcOffset(27L * 4).dstOffset(27L * 4).size(5L * 4)
            VK10.vkCmdCopyBuffer(command, upload.handle(), target.handle(), copies)
            if (changed && catStaging != null) {
                val catCopies = VkBufferCopy.calloc(1 + (if (remap != null) 1 else 0), stack)
                catCopies[0].srcOffset(0).dstOffset(offsets[0].toLong() * 4).size(catalog.words.size.toLong() * 4)
                if (remap != null) {
                    catCopies[1].srcOffset(catalog.words.size.toLong() * 4).dstOffset(offsets[15].toLong() * 4).size(remap.size.toLong() * 4)
                }
                VK10.vkCmdCopyBuffer(command, catStaging.handle(), target.handle(), catCopies)
            }
        }
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
        uploaded = catalog
        return target.handle()
    }

    private fun layout(width: Int, height: Int, lights: Int, slots: Int): IntArray {
        val pixels = Math.multiplyExact(width, height)
        val lowPixels = Math.multiplyExact((width + 1) / 2, (height + 1) / 2)
        val tiles = Math.multiplyExact(tilesX(width), tilesY(height))
        var cursor = HEADER_WORDS.toLong()
        fun take(words: Long, alignment: Int = 1): Int {
            cursor = (cursor + alignment - 1) / alignment * alignment
            val start = Math.toIntExact(cursor)
            cursor = Math.addExact(cursor, words)
            return start
        }
        return intArrayOf(
            take(NeeAtCatalog.capacityWords(lights)),
            take(lights.toLong()), take(lights.toLong()), take(lights * 24L, 2), // proxy (light, count) pairs
            take(pixels * 3L), take(pixels * 3L), take(pixels * 2L), take(lowPixels * 2L),
            take(tiles * 128L), take(lights + 1L), take(((lights + 64) / 64) * 2L),
            take(NeeAtCatalog.ENVIRONMENT_NODES * 8L), take(64L * 64), take(NeeAtCatalog.ENVIRONMENT_NODES.toLong()),
            take(lights * 12L, 4), take(lights.toLong()),
            take(pixels * (1L + slots * REQUEST_WORDS) + 1L + pixels, 4), // requests, then the glass-shadow queue
            Math.toIntExact(cursor),
        )
    }

    private fun barrier(command: VkCommandBuffer, srcAccess: Int, srcStage: Int, dstAccess: Int, dstStage: Int) {
        MemoryStack.stackPush().use { stack ->
            val b = VkMemoryBarrier.calloc(1, stack)
            b[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
            VK10.vkCmdPipelineBarrier(command, srcStage, dstStage, 0, b, null, null)
        }
    }

    override fun close() {
        job?.cancel(false)
        job = null
        emissiveRevision = -1L
        requestedEmissiveRevision = -1L
        buffer?.destroy(device); buffer = null
        staging.forEach { it.destroy(device) }
        catalogStaging.forEach { it?.destroy(device) }; catalogStaging.fill(null)
        catalogStaged.fill(null)
    }

    private class CatalogJob(
        val requestedRevision: Long,
        val requestedEmissiveRevision: Long,
        val catalog: NeeAtCatalog,
        val remap: IntArray?,
        val snapshot: List<Section>,
        val unchanged: Boolean,
        val stagingSlot: Int,
        val stagedOnWorker: Boolean,
    )

    private class Section(val x: Int, val y: Int, val z: Int, val data: IntArray)

    private fun sameSections(a: List<Section>, b: List<Section>): Boolean =
        a.size == b.size && a.indices.all { i ->
            val left = a[i]; val right = b[i]
            left.x == right.x && left.y == right.y && left.z == right.z && left.data === right.data
        }

    companion object {
        const val HEADER_WORDS = 32
        /** Must match AT_REQUEST_WORDS in taker_gi_hw.comp. */
        const val REQUEST_WORDS = 19L
        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor {
            Thread(it, "lumina-nee-at-catalog").apply { isDaemon = true }
        }
    }
}
