package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import java.util.concurrent.Future

internal class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val physical = context.requireVkPhysicalDevice()
    private var buffer: DeviceBuffer? = null
    private val catalogStaging = arrayOfNulls<DeviceBuffer>(2)
    private val catalogStagingUse = arrayOfNulls<GpuCompletionToken>(2)
    private val catalogStaged = arrayOfNulls<NeeAtCatalog>(2)
    private val catalogWorkspaces = Array(2) { NeeAtCatalog.Workspace() }
    private var catalogSlot = 0
    private var catalogCopySlot = -1
    private var width = 0
    private var height = 0
    private var capacity = 0
    private var catalog = NeeAtCatalog.build { }
    private var uploaded: NeeAtCatalog? = null
    private var revision = Long.MIN_VALUE
    private var emissiveRevision = -1L
    private var requestedEmissiveRevision = -1L
    private var sectionSnapshot: List<Section> = emptyList()
    private var originX = Int.MIN_VALUE
    private var originY = Int.MIN_VALUE
    private var originZ = Int.MIN_VALUE
    private var job: Future<CatalogJob>? = null
    private var pendingRemap: IntArray? = null
    private var historyReady = false
    private var parity = 0
    private val header = IntArray(HEADER_WORDS)
    private val copySources = ArrayList<DeviceBuffer>()
    private var environmentReady = false
    var environmentUpdateRequired = true
        private set
    private val maxStorageRange = MemoryStack.stackPush().use { stack ->
        val properties = VkPhysicalDeviceProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceProperties(physical, properties)
        Integer.toUnsignedLong(properties.limits().maxStorageBufferRange())
    }

    val lightCount: Int get() = catalog.lightCount
    fun tilesX(width: Int) = (width + 14) / 8
    fun tilesY(height: Int) = (height + 14) / 8

    private fun ensureCatalogStaging(slot: Int, requiredBytes: Long): DeviceBuffer = synchronized(catalogStaging) {
        val existing = catalogStaging[slot]
        if (existing != null && existing.size() >= requiredBytes) {
            return@synchronized existing
        }
        val targetBytes = maxOf(nextPowerOfTwo(requiredBytes), (existing?.size() ?: 0L) * 2L)
        val replacement = DeviceBuffer.createDevicePreferredStaging(device, targetBytes)
        catalogStaging[slot] = replacement
        existing?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        replacement
    }

    private fun nextPowerOfTwo(bytes: Long): Long =
        if (bytes <= 1L) bytes else java.lang.Long.highestOneBit(bytes - 1L) shl 1

    fun invalidate() {
        historyReady = false
        environmentReady = false
        copySources.forEach { old -> context.retire(context.lastSubmittedToken(), old::close) }
        copySources.clear()
        uploaded = null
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
        environmentReady = true
        copySources.forEach { old -> context.retire(token, old::close) }
        copySources.clear()
        parity = parity xor 1
        if (catalogCopySlot >= 0) catalogStagingUse[catalogCopySlot] = token
        catalogCopySlot = -1
    }

    private fun poll() {
        job?.takeIf { it.isDone && !it.isCancelled }?.let {
            val ready = it.get()
            sectionSnapshot = ready.snapshot
            if (!ready.unchanged) {
                pendingRemap = ready.remap
                catalog = ready.catalog
                catalogSlot = ready.stagingSlot
                if (ready.stagedOnWorker) catalogStaged[catalogSlot] = catalog
            }
            revision = ready.requestedRevision
            emissiveRevision = ready.requestedEmissiveRevision
            job = null
        }
    }

    private fun schedule(scene: TerrainSections, frame: PathTraceFrame) {
        if (job == null && scene.sceneRevision != revision) {
            val requestedRevision = scene.sceneRevision
            val currentEmissiveRev = scene.emissiveRevision
            if (currentEmissiveRev == emissiveRevision) {
                revision = requestedRevision
                return
            }
            val stagingSlot = catalogSlot xor 1
            if (catalogStagingUse[stagingSlot]?.let(context::isComplete) == false) return
            requestedEmissiveRevision = currentEmissiveRev
            val snapshot = ArrayList<Section>()
            var triangles = 0
            scene.forEachSectionNeeAtTriangles { x, y, z, data ->
                snapshot += Section(x, y, z, data)
                triangles += minOf(data.size / NeeAtCatalog.TRIANGLE_WORDS, NeeAtCatalog.MAX_TRIANGLES - triangles)
            }
            val previous = catalog
            val prevSnapshot = sectionSnapshot
            val emissiveRev = requestedEmissiveRevision
            catalogStaged[stagingSlot] = null
            val requiredWords = NeeAtCatalog.capacityWords(triangles) + previous.triangleCount
            val stagingBuf = ensureCatalogStaging(stagingSlot, maxOf(requiredWords * Int.SIZE_BYTES, 8L shl 20))
            val cameraX = frame.currentSectionX
            val cameraY = frame.currentSectionY
            val cameraZ = frame.currentSectionZ
            job = WORKER.submit<CatalogJob> {
                snapshot.sortWith(compareBy<Section> { section ->
                    val dx = section.x.toDouble() - cameraX
                    val dy = section.y.toDouble() - cameraY
                    val dz = section.z.toDouble() - cameraZ
                    dx * dx + dy * dy + dz * dz
                }.thenBy { it.x }.thenBy { it.y }.thenBy { it.z })
                fun unchanged() = CatalogJob(requestedRevision, emissiveRev, previous, null, snapshot,
                    unchanged = true, stagingSlot, stagedOnWorker = false)
                if (sameSections(prevSnapshot, snapshot)) return@submit unchanged()

                val workspace = catalogWorkspaces[stagingSlot]
                val next = NeeAtCatalog.build(workspace) { consume ->
                    for (section in snapshot) consume(section.x, section.y, section.z, section.data)
                }
                if (previous.sameWords(next)) return@submit unchanged()
                val remap = NeeAtCatalog.remap(previous, next, workspace)
                val staged = synchronized(catalogStaging) {
                    if (catalogStaging[stagingSlot] !== stagingBuf) false else {
                        val buf = MemoryUtil.memIntBuffer(stagingBuf.mappedAddress(), next.wordCount + remap.size)
                        buf.put(next.words, 0, next.wordCount)
                        buf.put(remap)
                        true
                    }
                }
                CatalogJob(requestedRevision, emissiveRev, next, remap, snapshot, unchanged = false, stagingSlot, stagedOnWorker = staged)
            }
        }
    }

    fun prepare(command: VkCommandBuffer, frame: PathTraceFrame, scene: TerrainSections,
                skyChanged: Boolean): Long {
        catalogCopySlot = -1
        poll()
        schedule(scene, frame)
        val resized = width != frame.width || height != frame.height || capacity < catalog.lightCount || buffer == null
        if (resized) {
            val minimumBytes = layout(frame.width, frame.height, catalog.lightCount).last().toLong() * 4
            require(minimumBytes <= maxStorageRange) { "NEE-AT needs $minimumBytes bytes, maxStorageBufferRange is $maxStorageRange" }
            var lower = catalog.lightCount
            val grownCapacity = nextPowerOfTwo(maxOf(catalog.lightCount.toLong(), capacity.toLong())).toInt()
            var upper = minOf(maxOf(capacity, grownCapacity, INITIAL_LIGHT_CAPACITY),
                NeeAtCatalog.MAX_TRIANGLES + NeeAtCatalog.DISTANT_LIGHTS)
            while (lower < upper) {
                val middle = lower + (upper - lower + 1) / 2
                if (layout(frame.width, frame.height, middle).last().toLong() * 4 <= maxStorageRange) lower = middle
                else upper = middle - 1
            }
            val nextCapacity = lower
            val nextOffsets = layout(frame.width, frame.height, nextCapacity)
            val bytes = nextOffsets.last().toLong() * 4
            val replacement = DeviceBuffer.createDeviceLocal(device, bytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                    VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
            val previous = buffer
            val preserveHistory = previous != null && historyReady && width == frame.width && height == frame.height
            if (preserveHistory) {
                val oldOffsets = layout(width, height, capacity)
                barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
                MemoryStack.stackPush().use { stack ->
                    val copies = VkBufferCopy.calloc(3, stack)
                    copies[0].srcOffset(oldOffsets[4 + parity] * 4L).dstOffset(nextOffsets[4 + parity] * 4L)
                        .size(width.toLong() * height * 3L * 4L)
                    copies[1].srcOffset(oldOffsets[7] * 4L).dstOffset(nextOffsets[7] * 4L)
                        .size(((width + 1L) / 2) * ((height + 1L) / 2) * 2L * 4L)
                    copies[2].srcOffset(oldOffsets[11] * 4L).dstOffset(nextOffsets[11] * 4L)
                        .size((NeeAtCatalog.ENVIRONMENT_NODES * 9L + 64L * 64) * 4L)
                    LuminaFrameProfiler.captureGpu(command, "g-nee-history-copy") {
                        VK10.vkCmdCopyBuffer(command, previous.handle(), replacement.handle(), copies)
                    }
                }
            }
            previous?.let(copySources::add)
            buffer = replacement
            width = frame.width; height = frame.height
            capacity = nextCapacity
            uploaded = null
            environmentReady = false
            historyReady = preserveHistory
        }
        environmentUpdateRequired = skyChanged || !environmentReady
        val target = checkNotNull(buffer)
        val offsets = layout(width, height, capacity)
        val changed = uploaded !== catalog
        val remap = pendingRemap?.takeIf { changed && historyReady && it.size <= capacity }
        if (changed && pendingRemap != null && remap == null) historyReady = false
        pendingRemap = null
        header.fill(0)
        header[0] = catalog.lightCount
        header[1] = offsets[0]
        header[2] = offsets[0] + catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
        header[3] = catalog.hashSize - 1
        header[4] = offsets[1]; header[5] = offsets[2]; header[6] = offsets[3]
        header[9] = if (historyReady) 1 else 0
        header[10] = offsets[4 + parity]; header[11] = offsets[5 - parity]
        header[12] = if (environmentUpdateRequired) 1 else 0
        header[13] = offsets[7]; header[14] = offsets[8]
        header[15] = tilesX(width); header[16] = width; header[17] = height
        header[18] = offsets[9]; header[19] = offsets[10]
        header[20] = (width + 1) / 2
        header[21] = offsets[11]; header[22] = offsets[12]; header[23] = offsets[13]
        header[25] = if (changed) 1 else 0
        val originChanged = originX != frame.currentSectionX || originY != frame.currentSectionY || originZ != frame.currentSectionZ
        header[26] = if (originChanged) 1 else 0
        originX = frame.currentSectionX; originY = frame.currentSectionY; originZ = frame.currentSectionZ
        header[27] = offsets[14]
        header[28] = if (remap != null) offsets[15] else 0
        header[29] = remap?.size ?: 0

        val catStaging = if (changed) {
            if (catalogStaged[catalogSlot] !== catalog) {
                val totalCatWords = catalog.wordCount + (remap?.size ?: 0)
                val stagingBuf = ensureCatalogStaging(catalogSlot, totalCatWords.toLong() * 4)
                val buf = MemoryUtil.memIntBuffer(stagingBuf.mappedAddress(), totalCatWords)
                buf.put(catalog.words, 0, catalog.wordCount)
                if (remap != null) buf.put(remap)
                catalogStaged[catalogSlot] = catalog
            }
            catalogCopySlot = catalogSlot
            catalogStaging[catalogSlot]
        } else null

        val upload = MemoryStack.stackPush().use { stack ->
            context.uploadTransient(stack.malloc(HEADER_WORDS * Int.SIZE_BYTES).also { it.asIntBuffer().put(header) },
                Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)
        }

        barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
        MemoryStack.stackPush().use { stack ->
            val copies = VkBufferCopy.calloc(4, stack)
            copies[0].srcOffset(upload.offset).dstOffset(0).size(7L * 4)
            copies[1].srcOffset(upload.offset + 9L * 4).dstOffset(9L * 4).size(15L * 4)
            copies[2].srcOffset(upload.offset + 25L * 4).dstOffset(25L * 4).size(2L * 4)
            copies[3].srcOffset(upload.offset + 27L * 4).dstOffset(27L * 4).size(5L * 4)
            VK10.vkCmdCopyBuffer(command, upload.buffer, target.handle(), copies)
            if (changed && catStaging != null) {
                val catCopies = VkBufferCopy.calloc(1 + (if (remap != null) 1 else 0), stack)
                catCopies[0].srcOffset(0).dstOffset(offsets[0].toLong() * 4).size(catalog.wordCount.toLong() * 4)
                if (remap != null) {
                    catCopies[1].srcOffset(catalog.wordCount.toLong() * 4).dstOffset(offsets[15].toLong() * 4).size(remap.size.toLong() * 4)
                }
                LuminaFrameProfiler.captureGpu(command, "g-nee-light-upload") {
                    VK10.vkCmdCopyBuffer(command, catStaging.handle(), target.handle(), catCopies)
                }
            }
        }
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
        uploaded = catalog
        return target.handle()
    }

    private fun layout(width: Int, height: Int, lights: Int): IntArray {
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
            take(lights.toLong()), take(lights.toLong()), take(lights * 24L, 2),
            take(pixels * 3L), take(pixels * 3L), take(1L), take(lowPixels * 2L),
            take(tiles * 128L), take(lights + 1L), take(((lights + 64) / 64) * 2L),
            take(NeeAtCatalog.ENVIRONMENT_NODES * 8L), take(64L * 64), take(NeeAtCatalog.ENVIRONMENT_NODES.toLong()),
            take(lights * 16L, 16), take(lights.toLong()),
            Math.toIntExact(cursor),
        )
    }

    private fun barrier(command: VkCommandBuffer, srcAccess: Int, srcStage: Int, dstAccess: Int, dstStage: Int) =
        GpuBarriers.memory(command, srcStage, dstStage, srcAccess, dstAccess)

    override fun close() {
        job?.cancel(false)
        job = null
        emissiveRevision = -1L
        requestedEmissiveRevision = -1L
        buffer?.close(); buffer = null
        copySources.forEach(DeviceBuffer::close)
        copySources.clear()
        synchronized(catalogStaging) {
            catalogStaging.forEach { it?.close() }
            catalogStaging.fill(null)
        }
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

    private fun sameSections(a: List<Section>, b: List<Section>): Boolean {
        var remaining = NeeAtCatalog.MAX_TRIANGLES
        for (i in 0 until minOf(a.size, b.size)) {
            val left = a[i]; val right = b[i]
            if (left.x != right.x || left.y != right.y || left.z != right.z || left.data !== right.data) return false
            remaining -= left.data.size / NeeAtCatalog.TRIANGLE_WORDS
            if (remaining <= 0) return true
        }
        return a.size == b.size
    }

    companion object {
        const val HEADER_WORDS = 32
        private const val INITIAL_LIGHT_CAPACITY = 16_384
        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor {
            Thread(it, "lumina-nee-at-catalog").apply { isDaemon = true }
        }
    }
}
