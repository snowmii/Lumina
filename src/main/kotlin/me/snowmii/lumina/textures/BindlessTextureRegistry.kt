package me.snowmii.lumina.textures

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.Rgba8Patch
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.preparePatchedRgba8Texture
import me.snowmii.lumina.vk.imageBindingOf
import me.snowmii.lumina.vk.pipeline.TextureTable
import net.minecraft.util.Util
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal class PatchedTextureSpec(
    val width: Int,
    val height: Int,
    val clearArgb: Int,
    val patches: List<Rgba8Patch>,
)

internal class CompositeTextureData(
    val width: Int,
    val height: Int,
    val rgba: ByteArray,
)

internal class BindlessTextureRegistry(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    requestedMaxCapacity: Int,
    val blockAtlasIndex: Int,
    private val backgroundExecutor: Executor = Util.backgroundExecutor(),
) : AutoCloseable {
    private class RetiredIndices(val token: CompletionToken, val indices: IntArray)
    private class CachedComposite(val index: Int, val texture: GpuImage, var lastCapture: Long)
    private class SidecarKey(val view: GpuTextureView, val index: Int)

    val whiteTextureIndex: Int = blockAtlasIndex + 1
    private val reservedTextureCount: Int = whiteTextureIndex + 1
    private val table = TextureTable(context, pushedDescriptors, requestedMaxCapacity, reservedTextureCount)
    private val sidecarUploader = AsyncTextureUploader<SidecarKey>(context, backgroundExecutor)
    private val compositeUploader = AsyncTextureUploader<Any>(context, backgroundExecutor)

    val layout: Long get() = table.layout
    val set: Long get() = table.set
    val capacity: Int get() = table.capacity
    val usedCount: Int
        get() = (nextIndex - freeIndices.size - freeRuns.sumOf { it.count }).coerceAtLeast(0)

    private class FreeRun(val start: Int, val count: Int)

    private var whiteTexture: GpuImage? = null
    private var blockAtlasView = VK10.VK_NULL_HANDLE
    private val indices = IdentityHashMap<GpuTextureView, Int>()
    private val sizes = Int2IntOpenHashMap()
    private val composites = HashMap<Any, CachedComposite>()
    private val pendingComposites = HashSet<Any>()
    private val compositeMisses = HashSet<Any>()
    private val sidecarTextures = Int2ObjectOpenHashMap<List<GpuImage>>()
    private val sidecarCounts = Int2IntOpenHashMap()
    private val loadingSidecarCounts = Int2IntOpenHashMap()
    private val loadingSidecarIndices = IntOpenHashSet()
    private var capture = 0L
    private val viewClosed = AtomicBoolean()
    private val retiredIndices = ArrayDeque<RetiredIndices>()
    private val retiredRuns = ArrayDeque<Pair<CompletionToken, FreeRun>>()
    private val freeIndices = IntArrayList()
    private val freeRuns = ArrayList<FreeRun>()
    private var nextIndex = reservedTextureCount
    var invalidationEpoch = 0L
        private set

    fun packedSize(index: Int): Int = sizes.get(index)

    fun setBlockAtlas(view: GpuTextureView) =
        setBlockAtlas(requireImageBinding(view), view.getWidth(0), view.getHeight(0))

    fun setBlockAtlas(atlas: ImageBinding, width: Int, height: Int) {
        sizes.put(blockAtlasIndex, packSize(width, height))
        if (blockAtlasView == atlas.view) return
        check(blockAtlasView == VK10.VK_NULL_HANDLE || context.isComplete(context.lastSubmittedToken())) {
            "Cannot replace the block atlas while tracer work is in flight"
        }
        ensureDescriptors()
        table.writeImage(blockAtlasIndex, atlas.view)
        blockAtlasView = atlas.view
    }

    fun register(
        view: GpuTextureView,
        sidecarCount: Int = 0,
        sidecars: () -> (() -> List<PatchedTextureSpec>?)? = { null },
    ): Int = registerView(view, sidecarCount, sidecars) { requireImageBinding(view) }

    fun register(
        view: GpuTextureView,
        image: ImageBinding,
        sidecarCount: Int = 0,
        sidecars: () -> (() -> List<PatchedTextureSpec>?)? = { null },
    ): Int = registerView(view, sidecarCount, sidecars) { image }

    fun hasSidecarTextures(index: Int): Boolean = sidecarTextures.containsKey(index)

    fun takeCompositeMisses(): List<Any> =
        if (compositeMisses.isEmpty()) emptyList() else compositeMisses.toList().also { compositeMisses.clear() }

    fun isCompositeReady(key: Any): Boolean = key !in pendingComposites

    fun registerComposite(key: Any, snapshot: () -> (() -> CompositeTextureData)?): Int? {
        composites[key]?.let { cached ->
            cached.lastCapture = capture
            return cached.index
        }
        if (key !in pendingComposites) {
            val build = snapshot() ?: return null
            pendingComposites.add(key)
            compositeUploader.enqueue(key, "composite texture $key") { device, sharedFamilies ->
                val data = build()
                if (data.width <= 0 || data.height <= 0) return@enqueue null
                val staged = preparePatchedRgba8Texture(
                    device, sharedFamilies, data.width, data.height, 0,
                    listOf(Rgba8Patch(0, 0, data.width, data.height, data.rgba)),
                )
                StagedUploadBatch(listOf(staged), data.width, data.height)
            }
        }
        compositeMisses += key
        return null
    }

    private fun allocateIndex(): Int =
        if (freeIndices.isEmpty) allocateRun(1) else freeIndices.removeInt(freeIndices.size - 1)

    private fun allocateSlotRun(count: Int): Int {
        val reuseIndex = freeRuns.indexOfFirst { it.count == count }
        return if (reuseIndex >= 0) freeRuns.removeAt(reuseIndex).start else allocateRun(count)
    }

    private fun allocateRun(count: Int): Int {
        while (nextIndex + count > capacity) growDescriptors()
        return nextIndex.also { nextIndex += count }
    }

    private inline fun registerView(
        view: GpuTextureView,
        sidecarCount: Int,
        sidecars: () -> (() -> List<PatchedTextureSpec>?)?,
        imageBinding: () -> ImageBinding,
    ): Int {
        check(!view.isClosed) { "Cannot register a closed tracer texture view" }
        indices[view]?.let { return it }
        val image = imageBinding()
        if (image.view == blockAtlasView) return blockAtlasIndex
        ensureDescriptors()
        reclaimIndices()
        val task = if (sidecarCount > 0) sidecars() else null
        val index = if (task != null) allocateSlotRun(1 + sidecarCount) else allocateIndex()
        table.writeImage(index, image.view)
        if (task != null) {
            val placeholder = checkNotNull(whiteTexture).view
            for (offset in 1..sidecarCount) table.writeImage(index + offset, placeholder)
            loadingSidecarIndices.add(index)
            loadingSidecarCounts.put(index, sidecarCount)
            sidecarUploader.enqueue(SidecarKey(view, index), "sidecar textures for slot $index") { device, sharedFamilies ->
                val specs = task() ?: return@enqueue null
                stageSpecs(device, sharedFamilies, specs, sidecarCount)
            }
        }
        indices[view] = index
        sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        return index
    }

    private fun stageSpecs(
        device: VkDevice,
        sharedQueueFamilies: IntArray?,
        specs: List<PatchedTextureSpec>,
        expectedCount: Int,
    ): StagedUploadBatch {
        check(specs.size == expectedCount) { "Expected $expectedCount sidecar textures, got ${specs.size}" }
        val staged = ArrayList<me.snowmii.lumina.vk.commands.StagedRgba8Texture>(specs.size)
        try {
            for (spec in specs) {
                staged += preparePatchedRgba8Texture(
                    device, sharedQueueFamilies, spec.width, spec.height, spec.clearArgb, spec.patches,
                )
            }
        } catch (failure: Throwable) {
            staged.forEach { it.close() }
            throw failure
        }
        return StagedUploadBatch(staged)
    }

    fun pollPendingUploads(): IntArray {
        if (!sidecarUploader.hasPending() && !compositeUploader.hasPending()) return NO_CLOSED_INDICES
        val updated = IntArrayList()
        val retiredSlots = IntArrayList()
        val sidecarsPublished = sidecarUploader.poll(
            onCompleted = { batch ->
                val key = batch.key
                loadingSidecarIndices.remove(key.index)
                val count = loadingSidecarCounts.remove(key.index)
                if (count <= 0 || key.view.isClosed || indices[key.view] != key.index) return@poll false
                for (offset in batch.images.indices) table.writeImage(key.index + 1 + offset, batch.images[offset].view)
                sidecarTextures.put(key.index, batch.images)
                sidecarCounts.put(key.index, count)
                updated.add(key.index)
                true
            },
            onFailed = { key ->
                loadingSidecarIndices.remove(key.index)
                val count = loadingSidecarCounts.remove(key.index)
                for (offset in 1..count) retiredSlots.add(key.index + offset)
            },
            isStillWanted = { key ->
                val wanted = loadingSidecarIndices.contains(key.index) && !key.view.isClosed && indices[key.view] == key.index
                if (!wanted) {
                    loadingSidecarIndices.remove(key.index)
                    loadingSidecarCounts.remove(key.index)
                }
                wanted
            },
        )
        val compositesPublished = compositeUploader.poll(
            onCompleted = { batch ->
                if (!pendingComposites.remove(batch.key) || batch.key in composites) return@poll false
                publishComposite(batch.key, batch.width, batch.height, batch.images.single())
                true
            },
            onFailed = { key -> pendingComposites.remove(key) },
            isStillWanted = { key ->
                val wanted = key in pendingComposites && key !in composites
                if (!wanted) pendingComposites.remove(key)
                wanted
            },
        )
        if (sidecarsPublished || compositesPublished) {
            val cmd = context.allocateRecordingCommandBuffer()
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, context.shaderStages,
                0, VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            context.enqueueOnEngineEncoder(cmd)
        }
        if (retiredSlots.size > 0) {
            retiredIndices.addLast(RetiredIndices(context.lastSubmittedToken(), retiredSlots.toIntArray()))
        }
        if (updated.size == 0) return NO_CLOSED_INDICES
        invalidationEpoch++
        return updated.toIntArray()
    }

    private fun publishComposite(key: Any, width: Int, height: Int, texture: GpuImage) {
        ensureDescriptors()
        reclaimIndices()
        val index = allocateIndex()
        sizes.put(index, packSize(width, height))
        table.writeImage(index, texture.view)
        composites[key] = CachedComposite(index, texture, capture)
    }

    fun noteViewClosed() {
        viewClosed.set(true)
    }

    fun retireClosedViews(): IntArray {
        if (!viewClosed.getAndSet(false)) return NO_CLOSED_INDICES
        val lastUse = context.lastSubmittedToken()
        val iterator = indices.entries.iterator()
        val closed = IntArrayList()
        val retiredSingle = IntArrayList()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.isClosed) continue
            val index = entry.value
            closed.add(index)
            val owned = sidecarTextures.remove(index)
            val ownedCount = sidecarCounts.remove(index)
            val loading = loadingSidecarIndices.remove(index)
            val loadingCount = loadingSidecarCounts.remove(index)
            val extraCount = if (owned != null) ownedCount else if (loading) loadingCount else 0
            if (extraCount > 0) {
                for (offset in 1..extraCount) closed.add(index + offset)
                retiredRuns.addLast(lastUse to FreeRun(index, 1 + extraCount))
                if (owned != null) context.retire(lastUse) { owned.forEach(GpuImage::close) }
            } else {
                retiredSingle.add(index)
            }
            iterator.remove()
        }
        if (closed.size == 0) return NO_CLOSED_INDICES
        invalidationEpoch++
        if (retiredSingle.size > 0) retiredIndices.addLast(RetiredIndices(lastUse, retiredSingle.toIntArray()))
        return closed.toIntArray()
    }

    fun retireUnusedComposites(pinned: (Int) -> Boolean): IntArray {
        val finished = capture++
        if (composites.isEmpty()) return NO_CLOSED_INDICES
        var retired: IntArrayList? = null
        val lastUse = context.lastSubmittedToken()
        val iterator = composites.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.lastCapture == finished || pinned(entry.index)) continue
            iterator.remove()
            (retired ?: IntArrayList().also { retired = it }).add(entry.index)
            context.retire(lastUse) { entry.texture.close() }
        }
        val list = retired ?: return NO_CLOSED_INDICES
        val released = list.toIntArray()
        retiredIndices.addLast(RetiredIndices(lastUse, released))
        return released
    }

    private fun reclaimIndices() {
        if (retiredIndices.isEmpty() && retiredRuns.isEmpty()) return
        val completed = context.completedToken()
        while (retiredIndices.firstOrNull()?.let { it.token <= completed } == true) {
            for (index in retiredIndices.removeFirst().indices) freeIndices.add(index)
        }
        while (retiredRuns.firstOrNull()?.let { it.first <= completed } == true) {
            freeRuns.add(retiredRuns.removeFirst().second)
        }
    }

    fun clearAfterCompletion() {
        check(context.isComplete(context.lastSubmittedToken())) { "Tracer work is in flight during atlas reload" }
        releaseTextures().forEach(GpuImage::close)
        indices.clear()
        retiredIndices.clear()
        retiredRuns.clear()
        freeIndices.clear()
        freeRuns.clear()
        nextIndex = reservedTextureCount
        blockAtlasView = VK10.VK_NULL_HANDLE
        invalidationEpoch++
    }

    private fun ensureDescriptors() {
        if (capacity != 0) return
        val white = context.createWhiteSampledTexture()
        try {
            table.resize(minOf(INITIAL_CAPACITY, table.maxCapacity), 0)
        } catch (failure: Throwable) {
            context.retire(context.lastSubmittedToken()) { white.close() }
            throw failure
        }
        table.writeImage(whiteTextureIndex, white.view)
        sizes.put(whiteTextureIndex, packSize(1, 1))
        whiteTexture = white
    }

    private fun growDescriptors() {
        val current = table.capacity
        val max = table.maxCapacity
        check(current < max) { "Tracer texture array is full ($max descriptors)" }
        table.resize(minOf(current * 2L, max.toLong()).toInt(), nextIndex)
    }

    private fun releaseTextures(): List<GpuImage> {
        val inFlight = sidecarUploader.drainAndInvalidate() + compositeUploader.drainAndInvalidate()
        val owned = composites.values.map { it.texture } +
            sidecarTextures.values.flatten() +
            inFlight
        composites.clear()
        pendingComposites.clear()
        sidecarTextures.clear()
        sidecarCounts.clear()
        loadingSidecarIndices.clear()
        loadingSidecarCounts.clear()
        return owned
    }

    override fun close() {
        sidecarUploader.close()
        compositeUploader.close()
        val owned = composites.values.map { it.texture } +
            sidecarTextures.values.flatten() +
            listOfNotNull(whiteTexture)
        composites.clear()
        pendingComposites.clear()
        sidecarTextures.clear()
        sidecarCounts.clear()
        loadingSidecarIndices.clear()
        loadingSidecarCounts.clear()
        context.retire(context.lastSubmittedToken()) {
            table.close()
            owned.forEach(GpuImage::close)
        }
    }

    companion object {
        fun packSize(width: Int, height: Int): Int = width shl 16 or height
        private const val INITIAL_CAPACITY = 64
        private val NO_CLOSED_INDICES = IntArray(0)
    }
}

private fun requireImageBinding(view: GpuTextureView?): ImageBinding =
    imageBindingOf(view) ?: error("Vulkan image binding required for bindless texture")
