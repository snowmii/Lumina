package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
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
import me.snowmii.lumina.vk.commands.createPatchedRgba8Texture
import me.snowmii.lumina.vk.commands.createSampledRgba8Texture
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.pipeline.TextureTable
import net.minecraft.client.resources.model.sprite.AtlasManager
import net.minecraft.util.Util
import org.lwjgl.vulkan.VK10
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.collections.ArrayDeque
import kotlin.collections.HashMap
import kotlin.collections.any
import kotlin.collections.contains
import kotlin.collections.forEach
import kotlin.collections.map
import kotlin.collections.set
import kotlin.collections.toList

internal class TracerTextureArray(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    private val backgroundExecutor: Executor = Util.backgroundExecutor(),
) : AutoCloseable {
    private class RetiredIndices(val token: CompletionToken, val indices: IntArray)
    private class CachedComposite(val index: Int, val texture: GpuImage, var lastCapture: Long)
    private class MaterialTextures(val normalAo: GpuImage, val material: GpuImage)
    private class ReadyMaterial(
        val view: GpuTextureView,
        val index: Int,
        val clearEpoch: Long,
        val images: FeatureMaterialImages?,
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
    private val pendingComposites = HashMap<Any, CompletableFuture<PatternImage>>()
    private val materialTextures = HashMap<Int, MaterialTextures>()
    private val loadingMaterialIndices = IntOpenHashSet()
    private val readyMaterials = ConcurrentLinkedQueue<ReadyMaterial>()
    private var capture = 0L
    private var clearEpoch = 0L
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

    fun setBlockAtlas(view: GpuTextureView, atlases: AtlasManager? = null) =
        setBlockAtlas(requireBinding(view), view.getWidth(0), view.getHeight(0), atlases)

    fun setBlockAtlas(atlas: ImageBinding, width: Int, height: Int, atlases: AtlasManager? = null) {
        sizes.put(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, packSize(width, height))
        if (blockAtlasView == atlas.view) return
        check(blockAtlasView == VK10.VK_NULL_HANDLE || context.isComplete(context.lastSubmittedToken())) {
            "Cannot replace the block atlas while tracer work is in flight"
        }
        ensureDescriptors(atlases)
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

    fun hasMaterialTextures(index: Int): Boolean = index in materialTextures

    /** Composites blended since the last capture asked for them; a capture that missed one should run again. */
    val hasReadyComposite: Boolean get() = pendingComposites.values.any { it.isDone }

    /** Composites asked for while still blending; each such caller got null and drew a fallback. */
    var compositeMisses = 0L
        private set

    /** The composite's index, or null while [snapshot]'s blend still runs on the background executor. */
    fun registerComposite(key: Any, snapshot: () -> (() -> PatternImage)?): Int? {
        composites[key]?.let { cached ->
            cached.lastCapture = capture
            return cached.index
        }
        val pending = pendingComposites[key]
        if (pending == null) {
            val blend = snapshot() ?: return null
            pendingComposites[key] = CompletableFuture.supplyAsync({ blend() }, backgroundExecutor)
        }
        if (pending == null || !pending.isDone) {
            compositeMisses++
            return null
        }
        pendingComposites.remove(key)
        val (dimensions, rgba) = pending.join()
        val (width, height) = dimensions
        if (width <= 0 || height <= 0) return null
        ensureDescriptors()
        reclaimIndices()
        val texture = context.createSampledRgba8Texture(width, height, rgba)
        val index = allocateIndex()
        sizes.put(index, packSize(width, height))
        table.writeImage(index, texture.view)
        composites[key] = CachedComposite(index, texture, capture)
        return index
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
            backgroundExecutor.execute {
                val images = runCatching(materialTask).getOrNull()
                readyMaterials.add(ReadyMaterial(view, index, epoch, images))
            }
        }
        indices[view] = index
        sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        return index
    }

    private fun createMaterialTextures(images: FeatureMaterialImages): MaterialTextures {
        val normalAo = context.createPatchedRgba8Texture(
            images.width, images.height, images.normalAoClearArgb, images.normalAoPatches,
        )
        val material = try {
            context.createPatchedRgba8Texture(
                images.width, images.height, images.materialClearArgb, images.materialPatches,
            )
        } catch (failure: Throwable) {
            normalAo.close()
            throw failure
        }
        return MaterialTextures(normalAo, material)
    }

    fun pollPendingMaterials(): IntArray {
        if (readyMaterials.isEmpty()) return NO_CLOSED_INDICES
        val updated = IntArrayList()
        val retiredSlots = IntArrayList()
        while (true) {
            val ready = readyMaterials.poll() ?: break
            if (ready.clearEpoch != clearEpoch) continue
            if (!loadingMaterialIndices.remove(ready.index)) continue
            if (ready.view.isClosed || indices[ready.view] != ready.index) continue
            val images = ready.images
            if (images == null) {
                retiredSlots.add(ready.index + 1)
                retiredSlots.add(ready.index + 2)
                continue
            }
            val owned = createMaterialTextures(images)
            table.writeImage(ready.index + 1, owned.normalAo.view)
            table.writeImage(ready.index + 2, owned.material.view)
            materialTextures[ready.index] = owned
            updated.add(ready.index)
        }
        if (retiredSlots.size > 0) {
            retiredIndices.addLast(RetiredIndices(context.lastSubmittedToken(), retiredSlots.toIntArray()))
        }
        if (updated.size == 0) return NO_CLOSED_INDICES
        invalidationEpoch++
        return updated.toIntArray()
    }

    private fun destroy(textures: MaterialTextures) {
        textures.normalAo.close()
        textures.material.close()
    }

    fun noteViewClosed() {
        viewClosed.set(true)
    }

    fun retireClosedViews(retireToken: CompletionToken? = null): IntArray {
        if (!viewClosed.get()) return NO_CLOSED_INDICES
        viewClosed.getAndSet(false)
        val lastSubmission = context.lastSubmittedToken()
        val lastUse = if (retireToken != null) maxOf(retireToken, lastSubmission) else lastSubmission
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
    fun retireUnusedComposites(pinnedIndices: IntOpenHashSet? = null): IntArray {
        val finished = capture++
        val retired = IntArrayList()
        val lastUse = context.lastSubmittedToken()
        val iterator = composites.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.lastCapture == finished || (pinnedIndices != null && pinnedIndices.contains(entry.index))) continue
            iterator.remove()
            retired.add(entry.index)
            context.retire(lastUse) { entry.texture.close() }
        }
        if (retired.size == 0) return NO_CLOSED_INDICES
        val indices = retired.toIntArray()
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
        clearEpoch++
        indices.clear()
        for (entry in composites.values) entry.texture.close()
        composites.clear()
        pendingComposites.clear()
        materialTextures.values.forEach(::destroy)
        materialTextures.clear()
        loadingMaterialIndices.clear()
        readyMaterials.clear()
        retiredIndices.clear()
        retiredRuns.clear()
        freeIndices.clear()
        freeMaterialRuns.clear()
        nextIndex = RESERVED_TEXTURE_COUNT
        blockAtlasView = VK10.VK_NULL_HANDLE
        invalidationEpoch++
    }

    private fun ensureDescriptors(atlases: AtlasManager? = null) {
        if (capacity != 0) return
        var atlasCount = 0
        atlases?.forEach { _, _ -> atlasCount++ }
        val required = maxOf(MIN_INITIAL_CAPACITY, atlasCount + RESERVED_TEXTURE_COUNT)
        val initialCapacity = Integer.highestOneBit(required - 1) * 2L
        val white = context.createWhiteSampledTexture()
        try {
            table.resize(minOf(initialCapacity, table.maxCapacity.toLong()).toInt(), 0)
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

    override fun close() {
        clearEpoch++
        val white = whiteTexture
        val ownedComposites = composites.values.map { it.texture }
        composites.clear()
        pendingComposites.clear()
        val ownedMaterials = materialTextures.values.toList()
        materialTextures.clear()
        loadingMaterialIndices.clear()
        readyMaterials.clear()
        context.retire(context.lastSubmittedToken()) {
            table.close()
            if (white != null) white.close()
            for (texture in ownedComposites) texture.close()
            ownedMaterials.forEach(::destroy)
        }
    }

    companion object {
        fun packSize(width: Int, height: Int): Int = width shl 16 or height
        const val WHITE_TEXTURE_INDEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX + 1
        private const val RESERVED_TEXTURE_COUNT = WHITE_TEXTURE_INDEX + 1
        private const val MIN_INITIAL_CAPACITY = 64
        private const val MATERIAL_TEXTURE_RUN = 3
        private val NO_CLOSED_INDICES = IntArray(0)
    }
}
