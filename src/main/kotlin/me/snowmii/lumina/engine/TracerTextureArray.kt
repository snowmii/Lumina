package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.features.PatternImage
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases.FeatureMaterialImages
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.Rgba8Patch
import me.snowmii.lumina.vk.commands.StagedRgba8Texture
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.preparePatchedRgba8Texture
import me.snowmii.lumina.vk.commands.recordPatchedRgba8Upload
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.TextureTable
import net.minecraft.util.Util
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("lumina-textures")

internal class TracerTextureArray(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    private val backgroundExecutor: Executor = Util.backgroundExecutor(),
) : AutoCloseable {
    private class RetiredIndices(val token: CompletionToken, val indices: IntArray)
    private class CachedComposite(val index: Int, val texture: GpuImage, var lastCapture: Long)
    private class MaterialTextures(val normalAo: GpuImage, val material: GpuImage)
    private class StagedMaterialTextures(val normalAo: StagedRgba8Texture, val material: StagedRgba8Texture) : AutoCloseable {
        override fun close() {
            normalAo.close()
            material.close()
        }
    }
    private class ReadyMaterial(
        val view: GpuTextureView,
        val index: Int,
        val clearEpoch: Long,
        val staged: StagedMaterialTextures?,
    )
    private class InFlightMaterial(
        val token: CompletionToken,
        val view: GpuTextureView,
        val index: Int,
        val clearEpoch: Long,
        val textures: MaterialTextures,
        val normalStaging: DeviceBuffer?,
        val materialStaging: DeviceBuffer?,
    )
    private class ReadyComposite(
        val key: Any,
        val clearEpoch: Long,
        val width: Int,
        val height: Int,
        val staged: StagedRgba8Texture?,
    )
    private class InFlightComposite(
        val token: CompletionToken,
        val key: Any,
        val clearEpoch: Long,
        val width: Int,
        val height: Int,
        val texture: GpuImage,
        val staging: DeviceBuffer?,
    )

    private val table = TextureTable(
        context, pushedDescriptors, TriangleRecord.FEATURE_TEXTURE_CAPACITY, RESERVED_TEXTURE_COUNT,
    )
    val layout: Long get() = table.layout
    val set: Long get() = table.set
    val capacity: Int get() = table.capacity
    val usedCount: Int
        get() = (nextIndex - freeIndices.size - freeMaterialRuns.size * MATERIAL_TEXTURE_RUN).coerceAtLeast(0)
    private var whiteTexture: GpuImage? = null
    private var blockAtlasView = VK10.VK_NULL_HANDLE
    private val indices = IdentityHashMap<GpuTextureView, Int>()
    private val sizes = Int2IntOpenHashMap()
    private val composites = HashMap<Any, CachedComposite>()
    private val pendingComposites = HashSet<Any>()
    private val readyComposites = ArrayDeque<ReadyComposite>()
    private val inFlightComposites = ArrayDeque<InFlightComposite>()
    private val materialTextures = Int2ObjectOpenHashMap<MaterialTextures>()
    private val loadingMaterialIndices = IntOpenHashSet()
    private val materialLock = Any()
    private val readyMaterials = ArrayDeque<ReadyMaterial>()
    private val inFlightMaterials = ArrayDeque<InFlightMaterial>()
    @Volatile private var hasReady = false
    private var capture = 0L
    private var clearEpoch = 0L
    private var closed = false
    private val viewClosed = AtomicBoolean()
    private val retiredIndices = ArrayDeque<RetiredIndices>()
    private val retiredRuns = ArrayDeque<RetiredIndices>()
    private val freeIndices = IntArrayList()
    private val freeMaterialRuns = IntArrayList()
    private var nextIndex = RESERVED_TEXTURE_COUNT
    var invalidationEpoch = 0L
        private set

    /** Mip-0 size of the texture at [index] as `width shl 16 or height`, or 0 when unknown. */
    fun packedSize(index: Int): Int = sizes.get(index)

    fun setBlockAtlas(view: GpuTextureView) =
        setBlockAtlas(requireBinding(view), view.getWidth(0), view.getHeight(0))

    fun setBlockAtlas(atlas: ImageBinding, width: Int, height: Int) {
        sizes.put(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, packSize(width, height))
        if (blockAtlasView == atlas.view) return
        check(blockAtlasView == VK10.VK_NULL_HANDLE || context.isComplete(context.lastSubmittedToken())) {
            "Cannot replace the block atlas while tracer work is in flight"
        }
        ensureDescriptors()
        table.writeImage(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, atlas.view)
        blockAtlasView = atlas.view
    }

    fun register(
        view: GpuTextureView,
        materials: () -> (() -> FeatureMaterialImages?)? = { null },
    ): Int = registerView(view, materials) { requireBinding(view) }

    fun register(
        view: GpuTextureView,
        image: ImageBinding,
        materials: () -> (() -> FeatureMaterialImages?)? = { null },
    ): Int = registerView(view, materials) { image }

    fun hasMaterialTextures(index: Int): Boolean = materialTextures.containsKey(index)

    /** Keys of the composites asked for while still blending since the last call; each caller drew a fallback. */
    fun takeCompositeMisses(): List<Any> =
        if (compositeMisses.isEmpty()) emptyList() else compositeMisses.toList().also { compositeMisses.clear() }

    /** Whether a capture asking for composite [key] now would get it, so one that missed it should run again. */
    fun isCompositeReady(key: Any): Boolean = key !in pendingComposites

    private val compositeMisses = HashSet<Any>()

    /** The composite's index, or null while [snapshot]'s blend and GPU upload run asynchronously. */
    fun registerComposite(key: Any, snapshot: () -> (() -> PatternImage)?): Int? {
        composites[key]?.let { cached ->
            cached.lastCapture = capture
            return cached.index
        }
        if (key !in pendingComposites) {
            val blend = snapshot() ?: return null
            pendingComposites.add(key)
            val epoch = clearEpoch
            val device = context.requireVkDevice()
            val sharedFamilies = context.sharedComputeQueueFamilies
            backgroundExecutor.execute {
                var width = 0
                var height = 0
                val staged = runCatching {
                    val (dimensions, rgba) = blend()
                    width = dimensions.first
                    height = dimensions.second
                    if (width <= 0 || height <= 0) return@runCatching null
                    preparePatchedRgba8Texture(
                        device, sharedFamilies, width, height, 0,
                        listOf(Rgba8Patch(0, 0, width, height, rgba)),
                    )
                }.onFailure { logger.warn("Blending feature texture {} failed; it stays untextured", key, it) }.getOrNull()
                val accepted = synchronized(materialLock) {
                    if (closed || clearEpoch != epoch) false
                    else {
                        readyComposites.addLast(ReadyComposite(key, epoch, width, height, staged))
                        hasReady = true
                        true
                    }
                }
                if (!accepted) staged?.close()
            }
        }
        compositeMisses += key
        return null
    }

    private fun allocateIndex(): Int =
        if (freeIndices.isEmpty) allocateRun(1) else freeIndices.removeInt(freeIndices.size - 1)

    private fun allocateMaterialRun(): Int =
        if (freeMaterialRuns.isEmpty) allocateRun(MATERIAL_TEXTURE_RUN)
        else freeMaterialRuns.removeInt(freeMaterialRuns.size - 1)

    private fun allocateRun(count: Int): Int {
        while (nextIndex + count > capacity) growDescriptors()
        return nextIndex.also { nextIndex += count }
    }

    private inline fun registerView(
        view: GpuTextureView,
        materials: () -> (() -> FeatureMaterialImages?)?,
        imageBinding: () -> ImageBinding,
    ): Int {
        check(!view.isClosed) { "Cannot register a closed tracer texture view" }
        indices[view]?.let { return it }
        val image = imageBinding()
        if (image.view == blockAtlasView) return TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        ensureDescriptors()
        reclaimIndices()
        val materialTask = materials()
        val index = if (materialTask != null) allocateMaterialRun() else allocateIndex()
        table.writeImage(index, image.view)
        if (materialTask != null) {
            val placeholder = whiteTexture!!.view
            table.writeImage(index + 1, placeholder)
            table.writeImage(index + 2, placeholder)
            loadingMaterialIndices.add(index)
            val epoch = clearEpoch
            val device = context.requireVkDevice()
            val sharedFamilies = context.sharedComputeQueueFamilies
            backgroundExecutor.execute {
                val staged = runCatching {
                    val images = materialTask() ?: return@runCatching null
                    prepareMaterialTextures(device, sharedFamilies, images)
                }.onFailure { logger.warn("Loading PBR textures for feature texture {} failed; it keeps flat defaults", index, it) }
                    .getOrNull()
                val accepted = synchronized(materialLock) {
                    if (closed || clearEpoch != epoch) false
                    else {
                        readyMaterials.addLast(ReadyMaterial(view, index, epoch, staged))
                        hasReady = true
                        true
                    }
                }
                if (!accepted) staged?.close()
            }
        }
        indices[view] = index
        sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        return index
    }

    private fun prepareMaterialTextures(
        device: VkDevice,
        sharedQueueFamilies: IntArray?,
        images: FeatureMaterialImages,
    ): StagedMaterialTextures {
        val normalAo = preparePatchedRgba8Texture(
            device, sharedQueueFamilies, images.width, images.height, images.normalAoClearArgb, images.normalAoPatches,
        )
        val material = try {
            preparePatchedRgba8Texture(
                device, sharedQueueFamilies, images.width, images.height, images.materialClearArgb, images.materialPatches,
            )
        } catch (failure: Throwable) {
            normalAo.close()
            throw failure
        }
        return StagedMaterialTextures(normalAo, material)
    }

    fun pollPendingMaterials(): IntArray {
        if (inFlightMaterials.isEmpty() && inFlightComposites.isEmpty() && !hasReady) return NO_CLOSED_INDICES
        val updated = IntArrayList()
        val retiredSlots = IntArrayList()
        val asyncQueue = context.asyncCompute()
        if (inFlightMaterials.isNotEmpty() || inFlightComposites.isNotEmpty()) {
            val completed = asyncQueue.pollCompleted()
            var publishedAsync = false
            while (inFlightMaterials.firstOrNull()?.let { it.token <= completed } == true) {
                val entry = inFlightMaterials.removeFirst()
                entry.normalStaging?.close()
                entry.materialStaging?.close()
                if (!loadingMaterialIndices.remove(entry.index) || entry.clearEpoch != clearEpoch ||
                    entry.view.isClosed || indices[entry.view] != entry.index
                ) {
                    destroy(entry.textures)
                    continue
                }
                publishMaterial(entry.index, entry.textures)
                updated.add(entry.index)
                publishedAsync = true
            }
            while (inFlightComposites.firstOrNull()?.let { it.token <= completed } == true) {
                val entry = inFlightComposites.removeFirst()
                entry.staging?.close()
                val pending = pendingComposites.remove(entry.key)
                if (!pending || entry.clearEpoch != clearEpoch || entry.key in composites) {
                    entry.texture.close()
                    continue
                }
                publishComposite(entry.key, entry.width, entry.height, entry.texture)
                publishedAsync = true
            }
            if (publishedAsync) {
                val cmd = context.allocateRecordingCommandBuffer()
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, context.shaderStages,
                    0, VK10.VK_ACCESS_SHADER_READ_BIT,
                )
                context.enqueueOnEngineEncoder(cmd)
            }
        }
        val drainedMaterials: List<ReadyMaterial>
        val drainedComposites: List<ReadyComposite>
        synchronized(materialLock) {
            drainedMaterials = readyMaterials.drainToList()
            drainedComposites = readyComposites.drainToList()
            hasReady = false
        }
        val toUpload = ArrayList<ReadyMaterial>()
        for (ready in drainedMaterials) {
            if (ready.clearEpoch != clearEpoch || !loadingMaterialIndices.contains(ready.index) ||
                ready.view.isClosed || indices[ready.view] != ready.index
            ) {
                loadingMaterialIndices.remove(ready.index)
                ready.staged?.close()
                continue
            }
            if (ready.staged == null) {
                loadingMaterialIndices.remove(ready.index)
                retiredSlots.add(ready.index + 1)
                retiredSlots.add(ready.index + 2)
                continue
            }
            toUpload.add(ready)
        }
        val compositesToUpload = ArrayList<ReadyComposite>()
        for (ready in drainedComposites) {
            if (ready.clearEpoch != clearEpoch || ready.key !in pendingComposites || ready.key in composites) {
                pendingComposites.remove(ready.key)
                ready.staged?.close()
                continue
            }
            if (ready.staged == null) {
                pendingComposites.remove(ready.key)
                continue
            }
            compositesToUpload.add(ready)
        }
        if (toUpload.isNotEmpty() || compositesToUpload.isNotEmpty()) {
            val token = try {
                asyncQueue.submit { cmd ->
                    for (ready in toUpload) {
                        val staged = checkNotNull(ready.staged)
                        cmd.recordPatchedRgba8Upload(staged.normalAo, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
                        cmd.recordPatchedRgba8Upload(staged.material, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
                    }
                    for (ready in compositesToUpload) {
                        cmd.recordPatchedRgba8Upload(checkNotNull(ready.staged), VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
                    }
                }
            } catch (failure: Throwable) {
                for (ready in toUpload) {
                    loadingMaterialIndices.remove(ready.index)
                    ready.staged?.close()
                }
                for (ready in compositesToUpload) {
                    pendingComposites.remove(ready.key)
                    ready.staged?.close()
                }
                throw failure
            }
            for (ready in toUpload) {
                val staged = checkNotNull(ready.staged)
                inFlightMaterials.addLast(
                    InFlightMaterial(
                        token, ready.view, ready.index, ready.clearEpoch,
                        MaterialTextures(staged.normalAo.texture, staged.material.texture),
                        staged.normalAo.staging, staged.material.staging,
                    ),
                )
            }
            for (ready in compositesToUpload) {
                val staged = checkNotNull(ready.staged)
                inFlightComposites.addLast(
                    InFlightComposite(
                        token, ready.key, ready.clearEpoch, ready.width, ready.height,
                        staged.texture, staged.staging,
                    ),
                )
            }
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

    private fun publishMaterial(index: Int, owned: MaterialTextures) {
        table.writeImage(index + 1, owned.normalAo.view)
        table.writeImage(index + 2, owned.material.view)
        materialTextures.put(index, owned)
    }

    private fun destroy(textures: MaterialTextures) {
        textures.normalAo.close()
        textures.material.close()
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
        val retiredRunStarts = IntArrayList()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.isClosed) continue
            val index = entry.value
            closed.add(index)
            val textures = materialTextures.remove(index)
            val loading = loadingMaterialIndices.remove(index)
            if (textures != null || loading) {
                closed.add(index + 1)
                closed.add(index + 2)
                retiredRunStarts.add(index)
                if (textures != null) context.retire(lastUse) { destroy(textures) }
            } else {
                retiredSingle.add(index)
            }
            iterator.remove()
        }
        if (closed.size == 0) return NO_CLOSED_INDICES
        invalidationEpoch++
        if (retiredSingle.size > 0) retiredIndices.addLast(RetiredIndices(lastUse, retiredSingle.toIntArray()))
        if (retiredRunStarts.size > 0) retiredRuns.addLast(RetiredIndices(lastUse, retiredRunStarts.toIntArray()))
        return closed.toIntArray()
    }

    /** Frees the composites the capture that just finished did not use; returns their indices. */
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
        val indices = list.toIntArray()
        retiredIndices.addLast(RetiredIndices(lastUse, indices))
        return indices
    }

    private fun reclaimIndices() {
        if (retiredIndices.isEmpty() && retiredRuns.isEmpty()) return
        val completed = context.completedToken()
        while (retiredIndices.firstOrNull()?.let { it.token <= completed } == true) {
            for (index in retiredIndices.removeFirst().indices) freeIndices.add(index)
        }
        while (retiredRuns.firstOrNull()?.let { it.token <= completed } == true) {
            for (index in retiredRuns.removeFirst().indices) freeMaterialRuns.add(index)
        }
    }

    fun clearAfterCompletion() {
        check(context.isComplete(context.lastSubmittedToken())) { "Tracer work is in flight during atlas reload" }
        releaseTextures().forEach(GpuImage::close)
        indices.clear()
        retiredIndices.clear()
        retiredRuns.clear()
        freeIndices.clear()
        freeMaterialRuns.clear()
        nextIndex = RESERVED_TEXTURE_COUNT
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
        table.writeImage(WHITE_TEXTURE_INDEX, white.view)
        sizes.put(WHITE_TEXTURE_INDEX, packSize(1, 1))
        whiteTexture = white
    }

    private fun growDescriptors() {
        val capacity = table.capacity
        val maxCapacity = table.maxCapacity
        check(capacity < maxCapacity) { "Tracer texture array is full ($maxCapacity descriptors)" }
        table.resize(minOf(capacity * 2L, maxCapacity.toLong()).toInt(), nextIndex)
    }

    private fun <T> ArrayDeque<T>.drainToList(): List<T> {
        if (isEmpty()) return emptyList()
        return ArrayList<T>(size).also { while (isNotEmpty()) it.add(removeFirst()) }
    }

    private fun releaseTextures(closing: Boolean = false): List<GpuImage> {
        val queuedMaterials: List<ReadyMaterial>
        val queuedComposites: List<ReadyComposite>
        synchronized(materialLock) {
            if (closing) closed = true
            clearEpoch++
            queuedMaterials = readyMaterials.drainToList()
            queuedComposites = readyComposites.drainToList()
            hasReady = false
        }
        for (ready in queuedMaterials) ready.staged?.close()
        for (ready in queuedComposites) ready.staged?.close()
        if (inFlightMaterials.isNotEmpty() || inFlightComposites.isNotEmpty()) {
            context.asyncCompute().waitIdle()
        }
        val inFlightImages = ArrayList<GpuImage>(inFlightMaterials.size * 2 + inFlightComposites.size)
        while (inFlightMaterials.isNotEmpty()) {
            val entry = inFlightMaterials.removeFirst()
            entry.normalStaging?.close()
            entry.materialStaging?.close()
            inFlightImages.add(entry.textures.normalAo)
            inFlightImages.add(entry.textures.material)
        }
        while (inFlightComposites.isNotEmpty()) {
            val entry = inFlightComposites.removeFirst()
            entry.staging?.close()
            inFlightImages.add(entry.texture)
        }
        val owned = composites.values.map { it.texture } +
            materialTextures.values.flatMap { listOf(it.normalAo, it.material) } +
            inFlightImages
        composites.clear()
        pendingComposites.clear()
        materialTextures.clear()
        loadingMaterialIndices.clear()
        return owned
    }

    override fun close() {
        val owned = releaseTextures(closing = true) + listOfNotNull(whiteTexture)
        context.retire(context.lastSubmittedToken()) {
            table.close()
            owned.forEach(GpuImage::close)
        }
    }

    companion object {
        fun packSize(width: Int, height: Int): Int = width shl 16 or height
        const val WHITE_TEXTURE_INDEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX + 1
        private const val RESERVED_TEXTURE_COUNT = WHITE_TEXTURE_INDEX + 1
        private const val INITIAL_CAPACITY = 64
        private const val MATERIAL_TEXTURE_RUN = 3
        private val NO_CLOSED_INDICES = IntArray(0)
    }
}
