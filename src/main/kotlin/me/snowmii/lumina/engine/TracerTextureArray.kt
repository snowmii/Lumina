package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.PbrMaterialAtlases.FeatureMaterialImages
import me.snowmii.lumina.vk.device.GpuCompletionToken
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.pipeline.TextureTable
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.commands.createSampledRgba8Texture
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import net.minecraft.client.resources.model.sprite.AtlasManager
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class TracerTextureArray(
    private val context: VulkanContext,
    pushedDescriptors: Int,
) : AutoCloseable {
    private class RetiredIndices(val token: GpuCompletionToken, val indices: IntArray)
    private class CachedComposite(val index: Int, val texture: GpuImage, var lastCapture: Long)
    private class MaterialTextures(val normalAo: GpuImage, val material: GpuImage)

    private val device = context.requireVkDevice()
    private val table = TextureTable(
        context, pushedDescriptors, TriangleRecord.FEATURE_TEXTURE_CAPACITY, RESERVED_TEXTURE_COUNT,
    )
    val layout: Long get() = table.layout
    val set: Long get() = table.set
    val capacity: Int get() = table.capacity
    val usedCount: Int get() = (nextIndex - freeIndices.size).coerceAtLeast(0)
    private var whiteTexture: GpuImage? = null
    private var blockAtlasView = VK10.VK_NULL_HANDLE
    private val indices = IdentityHashMap<GpuTextureView, Int>()
    private val sizes = it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap()
    private val composites = HashMap<Any, CachedComposite>()
    private val materialTextures = HashMap<Int, MaterialTextures>()
    private var capture = 0L
    private val viewClosed = AtomicBoolean()
    private val retiredIndices = ArrayDeque<RetiredIndices>()
    private val freeIndices = IntArrayList()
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

    /**
     * Registers [view]; when [materials] gives LabPBR images, they occupy the two indices after the
     * returned one (normal/AO, then material) and [hasMaterialTextures] reports it.
     */
    fun register(view: GpuTextureView, materials: () -> FeatureMaterialImages? = { null }): Int =
        registerView(view, materials) { requireBinding(view) }

    fun register(view: GpuTextureView, image: ImageBinding): Int = registerView(view, { null }) { image }

    fun hasMaterialTextures(index: Int): Boolean = index in materialTextures

    fun registerComposite(key: Any, build: () -> Pair<Pair<Int, Int>, ByteArray>?): Int? {
        composites[key]?.let { cached ->
            cached.lastCapture = capture
            return cached.index
        }
        val built = build() ?: return null
        val (dimensions, rgba) = built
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

    private fun allocateRun(count: Int): Int {
        while (nextIndex + count > capacity) growDescriptors()
        return nextIndex.also { nextIndex += count }
    }

    private inline fun registerView(
        view: GpuTextureView, materials: () -> FeatureMaterialImages?, imageBinding: () -> ImageBinding,
    ): Int {
        check(!view.isClosed) { "Cannot register a closed tracer texture view" }
        indices[view]?.let { return it }
        val image = imageBinding()
        if (image.view == blockAtlasView) return TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        ensureDescriptors()
        reclaimIndices()
        val images = materials()
        val ownedMaterials = if (images != null) createMaterialTextures(images) else null
        val index = try {
            if (ownedMaterials == null) allocateIndex() else allocateRun(MATERIAL_TEXTURE_RUN)
        } catch (failure: Throwable) {
            ownedMaterials?.let(::destroy)
            throw failure
        }
        table.writeImage(index, image.view)
        if (ownedMaterials != null) {
            table.writeImage(index + 1, ownedMaterials.normalAo.view)
            table.writeImage(index + 2, ownedMaterials.material.view)
            materialTextures[index] = ownedMaterials
        }
        indices[view] = index
        sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        return index
    }

    private fun createMaterialTextures(images: FeatureMaterialImages): MaterialTextures {
        val normalAo = context.createSampledRgba8Texture(images.width, images.height, rgba(images.normalAo))
        val material = try {
            context.createSampledRgba8Texture(images.width, images.height, rgba(images.material))
        } catch (failure: Throwable) {
            normalAo.destroy(device)
            throw failure
        }
        return MaterialTextures(normalAo, material)
    }

    private fun rgba(argb: IntArray): ByteArray = ByteBuffer.allocate(argb.size * Int.SIZE_BYTES).also { bytes ->
        val words = bytes.asIntBuffer()
        for (pixel in argb) words.put(Integer.rotateLeft(pixel, Byte.SIZE_BITS))
    }.array()

    private fun destroy(textures: MaterialTextures) {
        textures.normalAo.destroy(device)
        textures.material.destroy(device)
    }

    fun noteViewClosed() {
        viewClosed.set(true)
    }

    fun retireClosedViews(retireToken: GpuCompletionToken? = null): IntArray {
        if (!viewClosed.get()) return NO_CLOSED_INDICES
        viewClosed.getAndSet(false)
        val lastSubmission = context.lastSubmittedToken()
        val lastUse = if (retireToken != null) maxOf(retireToken, lastSubmission) else lastSubmission
        val iterator = indices.entries.iterator()
        val retired = IntArrayList()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.isClosed) continue
            val index = entry.value
            retired.add(index)
            val textures = materialTextures.remove(index)
            if (textures != null) {
                retired.add(index + 1)
                retired.add(index + 2)
                context.retire(lastUse) { destroy(textures) }
            }
            iterator.remove()
        }
        if (retired.size == 0) return NO_CLOSED_INDICES
        val closedIndices = retired.toIntArray()
        invalidationEpoch++
        retiredIndices.addLast(RetiredIndices(lastUse, closedIndices))
        return closedIndices
    }

    /** Frees the composites the capture that just finished did not use; returns their indices. */
    fun retireUnusedComposites(): IntArray {
        val finished = capture++
        val retired = IntArrayList()
        val lastUse = context.lastSubmittedToken()
        val iterator = composites.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.lastCapture == finished) continue
            iterator.remove()
            retired.add(entry.index)
            context.retire(lastUse) { entry.texture.destroy(device) }
        }
        if (retired.size == 0) return NO_CLOSED_INDICES
        val indices = retired.toIntArray()
        retiredIndices.addLast(RetiredIndices(lastUse, indices))
        return indices
    }

    private fun reclaimIndices() {
        if (retiredIndices.isEmpty()) return
        val completed = context.completedToken()
        while (retiredIndices.firstOrNull()?.let { it.token <= completed } == true) {
            for (index in retiredIndices.removeFirst().indices) freeIndices.add(index)
        }
    }

    fun clearAfterCompletion() {
        check(context.isComplete(context.lastSubmittedToken())) { "Tracer work is in flight during atlas reload" }
        indices.clear()
        for (entry in composites.values) entry.texture.destroy(device)
        composites.clear()
        materialTextures.values.forEach(::destroy)
        materialTextures.clear()
        retiredIndices.clear()
        freeIndices.clear()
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
            context.retire(context.lastSubmittedToken()) { white.destroy(device) }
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
        val white = whiteTexture
        val ownedComposites = composites.values.map { it.texture }
        composites.clear()
        val ownedMaterials = materialTextures.values.toList()
        materialTextures.clear()
        context.retire(context.lastSubmittedToken()) {
            table.destroy()
            if (white != null) white.destroy(device)
            for (texture in ownedComposites) texture.destroy(device)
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
