package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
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
    private var dynamicHashCapacity = 0
    private var activeLightCount = NeeAtCatalog.DISTANT_LIGHTS
    private var prevDynamicCount = 0
    private var dynamicUploadScratch: java.nio.ByteBuffer? = null
    private var cachedOffsets = IntArray(0)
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
    private var pendingRemap: NeeAtCatalog.Remap? = null
    private var historyReady = false
    private var parity = 0
    private var bakedReady = false
    private var bakedParity = 0
    private var bakedTriangleCount = 0
    private var bakedUpdatedPending = false
    private var bakedPendingCount = 0
    private var lastBlockAtlas: Any? = null
    private var lastMaterialAtlas: Any? = null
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

    val lightCount: Int get() = activeLightCount
    fun tilesX(width: Int) = (width + 14) / 8
    fun tilesY(height: Int) = (height + 14) / 8

    private fun ensureCatalogStaging(slot: Int, requiredBytes: Long): DeviceBuffer = synchronized(catalogStaging) {
        val existing = catalogStaging[slot]
        if (existing != null && existing.size() >= requiredBytes) {
            return@synchronized existing
        }
        val targetBytes = maxOf(VulkanMemory.nextPowerOfTwo(requiredBytes), (existing?.size() ?: 0L) * 2L)
        val replacement = DeviceBuffer.createDevicePreferredStaging(device, targetBytes)
        catalogStaging[slot] = replacement
        existing?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        replacement
    }

    fun invalidate() {
        historyReady = false
        environmentReady = false
        bakedReady = false
        bakedTriangleCount = 0
        bakedUpdatedPending = false
        prevDynamicCount = 0
        activeLightCount = NeeAtCatalog.DISTANT_LIGHTS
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
        if (bakedUpdatedPending) {
            bakedParity = bakedParity xor 1
            bakedTriangleCount = bakedPendingCount
            bakedReady = true
            bakedUpdatedPending = false
        }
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
            val requiredWords = NeeAtCatalog.capacityWords(triangles) + previous.triangleCount + triangles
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
                        val buf = MemoryUtil.memIntBuffer(
                            stagingBuf.mappedAddress(),
                            next.wordCount + remap.oldToNew.size + remap.newToOld.size,
                        )
                        buf.put(next.words, 0, next.wordCount)
                        buf.put(remap.oldToNew)
                        buf.put(remap.newToOld)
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
        if (frame.blockAtlas !== lastBlockAtlas || frame.materialAtlas !== lastMaterialAtlas) {
            bakedReady = false
            lastBlockAtlas = frame.blockAtlas
            lastMaterialAtlas = frame.materialAtlas
        }
        poll()
        schedule(scene, frame)
        val previousUploaded = uploaded
        val dynamic = frame.dynamicEmitters?.takeIf {
            !it.isEmpty && catalog.triangleCount + it.triangleCount <= NeeAtCatalog.MAX_TRIANGLES
        }
        val dynamicCount = dynamic?.triangleCount ?: 0
        val totalLights = catalog.lightCount + dynamicCount
        val neededDynamicHashWords = dynamic?.hashWordCount ?: 0
        val resized = width != frame.width || height != frame.height || capacity < totalLights ||
            dynamicHashCapacity < neededDynamicHashWords || buffer == null
        if (resized) {
            val nextDynamicHash = if (neededDynamicHashWords == 0) dynamicHashCapacity
            else maxOf(dynamicHashCapacity, VulkanMemory.nextPowerOfTwo(neededDynamicHashWords.toLong()).toInt(), INITIAL_DYNAMIC_HASH_WORDS)
            val minimumBytes = layout(frame.width, frame.height, totalLights, nextDynamicHash).last().toLong() * 4
            require(minimumBytes <= maxStorageRange) { "NEE-AT needs $minimumBytes bytes, maxStorageBufferRange is $maxStorageRange" }
            var lower = totalLights
            val grownCapacity = VulkanMemory.nextPowerOfTwo(maxOf(totalLights.toLong(), capacity.toLong())).toInt()
            var upper = minOf(maxOf(capacity, grownCapacity, INITIAL_LIGHT_CAPACITY),
                NeeAtCatalog.MAX_TRIANGLES + NeeAtCatalog.DISTANT_LIGHTS)
            while (lower < upper) {
                val middle = lower + (upper - lower + 1) / 2
                if (layout(frame.width, frame.height, middle, nextDynamicHash).last().toLong() * 4 <= maxStorageRange) lower = middle
                else upper = middle - 1
            }
            val nextCapacity = lower
            val nextOffsets = layout(frame.width, frame.height, nextCapacity, nextDynamicHash)
            val bytes = nextOffsets.last().toLong() * 4
            val replacement = DeviceBuffer.createDeviceLocal(device, bytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                    VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
            val previous = buffer
            val preserveHistory = previous != null && historyReady && width == frame.width && height == frame.height
            val preserveEnvironment = previous != null && environmentReady
            val preserveBaked = previous != null && bakedReady && bakedTriangleCount in 1..nextCapacity
            val copyCount = (if (preserveHistory) 2 else 0) +
                (if (preserveEnvironment) 2 else 0) +
                (if (preserveBaked) 1 else 0)
            if (copyCount > 0 && previous != null) {
                val oldOffsets = cachedOffsets
                barrier(command, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
                MemoryStack.stackPush().use { stack ->
                    val copies = VkBufferCopy.calloc(copyCount, stack)
                    var copyIndex = 0
                    if (preserveHistory) {
                        copies[copyIndex++].srcOffset(oldOffsets[4 + parity] * 4L).dstOffset(nextOffsets[4 + parity] * 4L)
                            .size(width.toLong() * height * 3L * 4L)
                        copies[copyIndex++].srcOffset(oldOffsets[7] * 4L).dstOffset(nextOffsets[7] * 4L)
                            .size(((width + 1L) / 2) * ((height + 1L) / 2) * 2L * 4L)
                    }
                    if (preserveEnvironment) {
                        copies[copyIndex++].srcOffset(oldOffsets[11] * 4L).dstOffset(nextOffsets[11] * 4L)
                            .size((NeeAtCatalog.ENVIRONMENT_NODES * 9L + 64L * 64) * 4L)
                        copies[copyIndex++].srcOffset(24L * 4L).dstOffset(24L * 4L).size(4L)
                    }
                    if (preserveBaked) {
                        copies[copyIndex++].srcOffset(oldOffsets[16 + bakedParity] * 4L)
                            .dstOffset(nextOffsets[16 + bakedParity] * 4L)
                            .size(bakedTriangleCount.toLong() * BAKED_WORDS * 4L)
                    }
                    LuminaFrameProfiler.captureGpu(command, "g-nee-history-copy") {
                        VK10.vkCmdCopyBuffer(command, previous.handle(), replacement.handle(), copies)
                    }
                }
            }
            previous?.let(copySources::add)
            buffer = replacement
            width = frame.width; height = frame.height
            capacity = nextCapacity
            dynamicHashCapacity = nextDynamicHash
            cachedOffsets = nextOffsets
            uploaded = null
            environmentReady = preserveEnvironment
            historyReady = preserveHistory
            bakedReady = preserveBaked
        }
        environmentUpdateRequired = skyChanged || !environmentReady
        activeLightCount = totalLights
        val target = checkNotNull(buffer)
        val offsets = cachedOffsets
        val changed = uploaded !== catalog
        val sameCatalogOnResize = resized && previousUploaded === catalog
        val remapping = pendingRemap
        pendingRemap = null
        val oldToNew = remapping?.oldToNew?.takeIf { changed && historyReady && it.size <= capacity }
        if (changed && remapping != null && oldToNew == null) historyReady = false
        val newToOld = remapping?.newToOld?.takeIf {
            changed && bakedReady && !sameCatalogOnResize && it.size == catalog.triangleCount && it.size <= capacity
        }
        val identityBakedCopy = changed && bakedReady && sameCatalogOnResize && catalog.triangleCount == bakedTriangleCount
        bakedUpdatedPending = changed
        bakedPendingCount = catalog.triangleCount
        val recomputePower = changed || dynamicCount > 0 || prevDynamicCount > 0
        prevDynamicCount = dynamicCount
        header.fill(0)
        header[0] = totalLights
        header[1] = offsets[0]
        header[2] = offsets[19]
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
        header[28] = if (oldToNew != null) offsets[15] else 0
        header[29] = oldToNew?.size ?: 0
        header[30] = offsets[16 + bakedParity]
        header[31] = offsets[17 - bakedParity]
        header[32] = if (newToOld != null) offsets[18] else 0
        header[33] = if (identityBakedCopy) 1 else 0
        header[34] = if (dynamic != null) offsets[20] else 0
        header[35] = if (dynamic != null) dynamic.hashSize - 1 else 0
        header[36] = catalog.triangleCount
        header[37] = if (recomputePower) 1 else 0

        val oldToNewStagingWords = remapping?.oldToNew?.size ?: 0
        val catStaging = if (changed) {
            if (catalogStaged[catalogSlot] !== catalog) {
                val totalCatWords = catalog.wordCount + oldToNewStagingWords + (remapping?.newToOld?.size ?: 0)
                val stagingBuf = ensureCatalogStaging(catalogSlot, totalCatWords.toLong() * 4)
                val buf = MemoryUtil.memIntBuffer(stagingBuf.mappedAddress(), totalCatWords)
                buf.put(catalog.words, 0, catalog.wordCount)
                remapping?.let {
                    buf.put(it.oldToNew)
                    buf.put(it.newToOld)
                }
                catalogStaged[catalogSlot] = catalog
            }
            catalogCopySlot = catalogSlot
            catalogStaging[catalogSlot]
        } else null

        val dynamicTriWords = dynamicCount * NeeAtCatalog.TRIANGLE_WORDS
        val dynamicHashWords = dynamic?.hashWordCount ?: 0
        val dynamicUpload = if (dynamic != null) {
            val totalDynamicBytes = (dynamicTriWords + dynamicHashWords) * Int.SIZE_BYTES
            val scratch = ensureDynamicScratch(totalDynamicBytes)
            scratch.clear().limit(totalDynamicBytes)
            val ints = scratch.asIntBuffer()
            ints.put(dynamic.triangleWords, 0, dynamicTriWords)
            ints.put(dynamic.hashWords, 0, dynamicHashWords)
            context.uploadTransient(scratch, Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)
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
            copies[3].srcOffset(upload.offset + 27L * 4).dstOffset(27L * 4).size((HEADER_WORDS - 27L) * 4)
            VK10.vkCmdCopyBuffer(command, upload.buffer, target.handle(), copies)
            if (changed && catStaging != null) {
                val staticTriWords = catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
                val staticHashWords = catalog.wordCount - staticTriWords
                val catCopyCount = (if (staticTriWords > 0) 1 else 0) +
                    (if (staticHashWords > 0) 1 else 0) +
                    (if (oldToNew != null) 1 else 0) +
                    (if (newToOld != null) 1 else 0)
                if (catCopyCount > 0) {
                    val catCopies = VkBufferCopy.calloc(catCopyCount, stack)
                    var catIndex = 0
                    if (staticTriWords > 0) {
                        catCopies[catIndex++].srcOffset(0).dstOffset(offsets[0].toLong() * 4)
                            .size(staticTriWords.toLong() * 4)
                    }
                    if (staticHashWords > 0) {
                        catCopies[catIndex++].srcOffset(staticTriWords.toLong() * 4)
                            .dstOffset(offsets[19].toLong() * 4).size(staticHashWords.toLong() * 4)
                    }
                    if (oldToNew != null) {
                        catCopies[catIndex++].srcOffset(catalog.wordCount.toLong() * 4)
                            .dstOffset(offsets[15].toLong() * 4).size(oldToNew.size.toLong() * 4)
                    }
                    if (newToOld != null) {
                        catCopies[catIndex++].srcOffset((catalog.wordCount + oldToNewStagingWords).toLong() * 4)
                            .dstOffset(offsets[18].toLong() * 4).size(newToOld.size.toLong() * 4)
                    }
                    LuminaFrameProfiler.captureGpu(command, "g-nee-light-upload") {
                        VK10.vkCmdCopyBuffer(command, catStaging.handle(), target.handle(), catCopies)
                    }
                }
            }
            if (dynamicUpload != null) {
                val dynCopies = VkBufferCopy.calloc(2, stack)
                val staticTriWords = catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
                dynCopies[0].srcOffset(dynamicUpload.offset)
                    .dstOffset((offsets[0].toLong() + staticTriWords) * 4)
                    .size(dynamicTriWords.toLong() * 4)
                dynCopies[1].srcOffset(dynamicUpload.offset + dynamicTriWords.toLong() * 4)
                    .dstOffset(offsets[20].toLong() * 4)
                    .size(dynamicHashWords.toLong() * 4)
                LuminaFrameProfiler.captureGpu(command, "g-nee-dynamic-upload") {
                    VK10.vkCmdCopyBuffer(command, dynamicUpload.buffer, target.handle(), dynCopies)
                }
            }
        }
        barrier(command, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
        uploaded = catalog
        return target.handle()
    }

    private fun ensureDynamicScratch(requiredBytes: Int): java.nio.ByteBuffer {
        val existing = dynamicUploadScratch
        if (existing != null && existing.capacity() >= requiredBytes) return existing
        existing?.let(MemoryUtil::memFree)
        val capacity = maxOf(VulkanMemory.nextPowerOfTwo(requiredBytes.toLong()).toInt(), 4096)
        return MemoryUtil.memAlloc(capacity).also { dynamicUploadScratch = it }
    }

    private fun layout(width: Int, height: Int, lights: Int, dynamicHashWords: Int): IntArray {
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
            take(lights.toLong() * NeeAtCatalog.TRIANGLE_WORDS),
            take(lights.toLong()), take(lights.toLong()), take(lights * PROXY_SLOTS_PER_LIGHT * 2L, 2),
            take(pixels * 3L), take(pixels * 3L), take(1L), take(lowPixels * 2L),
            take(tiles * 128L), take(lights + 1L), take(((lights + 64) / 64) * 2L),
            take(NeeAtCatalog.ENVIRONMENT_NODES * 8L), take(64L * 64), take(NeeAtCatalog.ENVIRONMENT_NODES.toLong()),
            take(lights * 16L, 16), take(lights.toLong()),
            take(lights.toLong() * BAKED_WORDS, BAKED_WORDS), take(lights.toLong() * BAKED_WORDS, BAKED_WORDS),
            take(lights.toLong()),
            take(NeeAtCatalog.hashCapacityWords(lights)),
            take(dynamicHashWords.toLong()),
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
        dynamicUploadScratch?.let(MemoryUtil::memFree); dynamicUploadScratch = null
        dynamicHashCapacity = 0
        prevDynamicCount = 0
        activeLightCount = NeeAtCatalog.DISTANT_LIGHTS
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
        val remap: NeeAtCatalog.Remap?,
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
        const val HEADER_WORDS = 40
        private const val BAKED_WORDS = 4
        // nee_at_prepare.comp phase 2 gives a light floor(10.5 * count * probability) + 1 proxies, so
        // probabilities summing to one bound the total below 11.5 per light.
        const val PROXY_SLOTS_PER_LIGHT = 12L
        private const val INITIAL_LIGHT_CAPACITY = 16_384
        private val INITIAL_DYNAMIC_HASH_WORDS = NeeAtCatalog.hashCapacityWords(256).toInt()
        private val WORKER = java.util.concurrent.Executors.newSingleThreadExecutor {
            Thread(it, "lumina-nee-at-catalog").apply { isDaemon = true }
        }
    }
}
