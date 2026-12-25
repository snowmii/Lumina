package me.snowmii.lumina.textures

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.Rgba8Patch
import me.snowmii.lumina.vk.commands.StagedRgba8Texture
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.commands.imageBindingOf
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.recordRgba8Copy
import me.snowmii.lumina.vk.commands.stagePatchedRgba8Texture
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.TextureTable
import net.minecraft.util.Util
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice
import org.slf4j.LoggerFactory
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.collections.ArrayDeque
import kotlin.collections.ArrayList
import kotlin.collections.HashMap
import kotlin.collections.HashSet
import kotlin.collections.List
import kotlin.collections.buildList
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.contains
import kotlin.collections.emptyList
import kotlin.collections.filter
import kotlin.collections.flatMap
import kotlin.collections.forEach
import kotlin.collections.forEachIndexed
import kotlin.collections.indexOfFirst
import kotlin.collections.isNotEmpty
import kotlin.collections.listOf
import kotlin.collections.listOfNotNull
import kotlin.collections.map
import kotlin.collections.mapNotNull
import kotlin.collections.orEmpty
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.single
import kotlin.collections.sumOf
import kotlin.collections.toList

internal class PatchedTextureSpec(val width: Int, val height: Int, val clearArgb: Int, val patches: List<Rgba8Patch>)
internal class CompositeTextureData(val width: Int, val height: Int, val rgba: ByteArray, val sidecars: List<PatchedTextureSpec>)

internal class AsyncTextureUploader<K : Any>(private val context: VulkanContext, private val executor: Executor) :
    AutoCloseable {
    internal class StagedBatch(val textures: List<StagedRgba8Texture>, val width: Int = 0, val height: Int = 0) :
        AutoCloseable {
        override fun close() = textures.forEach(StagedRgba8Texture::close)
    }

    internal class Uploaded<K : Any>(val key: K, val images: List<GpuImage>, val width: Int, val height: Int)
    private class Ready<K : Any>(val key: K, val epoch: Long, val batch: StagedBatch?)
    private class InFlight<K : Any>(
        val token: CompletionToken,
        val key: K,
        val epoch: Long,
        val images: List<GpuImage>,
        val staging: List<DeviceBuffer>,
        val width: Int,
        val height: Int,
    )

    private val lock = Any()
    private val ready = ArrayDeque<Ready<K>>()
    private val inFlight = ArrayDeque<InFlight<K>>()
    @Volatile
    private var hasReady = false
    private var epoch = 0L
    private var closed = false

    fun enqueue(key: K, label: String, stage: (VkDevice, IntArray?) -> StagedBatch?) {
        val current = epoch
        val device = context.vkDevice
        val families = context.sharedComputeQueueFamilies
        executor.execute {
            val batch =
                runCatching { stage(device, families) }.onFailure { logger.warn("Staging {} failed", label, it) }.getOrNull()
            val accepted = synchronized(lock) {
                !closed && epoch == current && run {
                    ready.addLast(Ready(key, current, batch)); hasReady = true; true
                }
            }
            if (!accepted) batch?.close()
        }
    }

    fun hasPending() = inFlight.isNotEmpty() || hasReady

    fun poll(onCompleted: (Uploaded<K>) -> Boolean, onFailed: (K) -> Unit, isStillWanted: (K) -> Boolean): Boolean {
        if (!hasPending()) return false
        val queue = context.asyncCompute()
        var published = false
        if (inFlight.isNotEmpty()) {
            val done = queue.pollCompleted()
            while (inFlight.firstOrNull()?.let { it.token <= done } == true) {
                val e = inFlight.removeFirst()
                e.staging.forEach(DeviceBuffer::close)
                if (e.epoch == epoch && isStillWanted(e.key) && onCompleted(
                        Uploaded(
                            e.key,
                            e.images,
                            e.width,
                            e.height,
                        ),
                    )
                ) published = true
                else e.images.forEach(GpuImage::close)
            }
        }
        val toUpload = synchronized(lock) { drainLocked() }.filter { e ->
            when {
                e.epoch != epoch || !isStillWanted(e.key) -> {
                    e.batch?.close(); false
                }

                e.batch == null -> {
                    onFailed(e.key); false
                }

                else -> true
            }
        }
        if (toUpload.isNotEmpty()) {
            val token = try {
                queue.submit { cmd ->
                    for (e in toUpload) for (s in e.batch!!.textures) cmd.recordRgba8Copy(
                        s,
                        VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                        0,
                    )
                }
            } catch (failure: Throwable) {
                toUpload.forEach { onFailed(it.key); it.batch?.close() }
                throw failure
            }
            for (e in toUpload) e.batch!!.let { b ->
                inFlight.addLast(
                    InFlight(
                        token,
                        e.key,
                        e.epoch,
                        b.textures.map { it.texture },
                        b.textures.mapNotNull { it.staging },
                        b.width,
                        b.height,
                    ),
                )
            }
        }
        return published
    }

    fun drainAndInvalidate(): List<GpuImage> {
        synchronized(lock) { epoch++; drainLocked() }.forEach { it.batch?.close() }
        if (inFlight.isNotEmpty()) context.asyncCompute().waitIdle()
        return buildList {
            while (inFlight.isNotEmpty()) inFlight.removeFirst()
                .let { it.staging.forEach(DeviceBuffer::close); addAll(it.images) }
        }
    }

    private fun drainLocked(): List<Ready<K>> = run {
        hasReady = false; if (ready.isEmpty()) emptyList() else buildList(ready.size) {
        while (ready.isNotEmpty()) add(ready.removeFirst())
    }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        drainAndInvalidate().forEach(GpuImage::close)
    }

    private companion object {
        val logger = LoggerFactory.getLogger("lumina-textures")
    }
}

internal class BindlessTextureRegistry(
    private val context: VulkanContext,
    pushedDescriptors: Int,
    requestedMaxCapacity: Int,
    val blockAtlasIndex: Int,
    executor: Executor = Util.backgroundExecutor(),
) : AutoCloseable {
    private class SidecarSlot(val count: Int, var images: List<GpuImage>? = null)
    private class CachedComposite(val index: Int, val texture: GpuImage, var lastCapture: Long)
    private class SidecarKey(val view: GpuTextureView, val index: Int)
    private class FreeRun(val start: Int, val count: Int)

    val whiteTextureIndex = TerrainLayout.WHITE_TEXTURE_INDEX
    private val reserved = whiteTextureIndex + 1
    private val table = TextureTable(context, pushedDescriptors, requestedMaxCapacity, reserved)
    private val sidecarUploader = AsyncTextureUploader<SidecarKey>(context, executor)
    private val compositeUploader = AsyncTextureUploader<Any>(context, executor)

    val layout: Long get() = table.layout
    val set: Long get() = table.set
    val capacity: Int get() = table.capacity
    val usedCount: Int get() = (nextIndex - freeRuns.sumOf { it.count }).coerceAtLeast(0)
    var invalidationEpoch = 0L; private set

    private var whiteTexture: GpuImage? = null
    private var blockAtlasView = VK10.VK_NULL_HANDLE
    private val indices = IdentityHashMap<GpuTextureView, Int>()
    private val sizes = Int2IntOpenHashMap()
    private val dynamicTextures = IntOpenHashSet()
    private val animatedBounds = Int2ObjectOpenHashMap<List<IntArray>>()
    private val sidecars = Int2ObjectOpenHashMap<SidecarSlot>()
    private val composites = HashMap<Any, CachedComposite>()
    private val pendingComposites = HashSet<Any>()
    private val compositeMisses = HashSet<Any>()
    private val retiredRuns = ArrayDeque<Pair<CompletionToken, FreeRun>>()
    private val freeRuns = ArrayList<FreeRun>()
    private val viewClosed = AtomicBoolean()
    private var capture = 0L
    private var nextIndex = reserved

    fun packedSize(index: Int): Int = sizes.get(index)
    fun animatesPixels(index: Int, x: Int, y: Int, w: Int, h: Int): Boolean {
        if (dynamicTextures.contains(index)) return true
        val bounds = animatedBounds.get(index) ?: return false
        for (b in bounds) if (b[0] < x + w && x < b[2] && b[1] < y + h && y < b[3]) return true
        return false
    }

    fun hasSidecarTextures(index: Int): Boolean = sidecars.get(index)?.images != null
    fun isCompositeReady(key: Any): Boolean = key !in pendingComposites
    fun noteViewClosed() {
        viewClosed.set(true)
    }

    fun takeCompositeMisses(): List<Any> =
        if (compositeMisses.isEmpty()) emptyList() else compositeMisses.toList().also { compositeMisses.clear() }

    fun setBlockAtlas(view: GpuTextureView) = setBlockAtlas(requireBinding(view), view.getWidth(0), view.getHeight(0))
    fun setBlockAtlas(atlas: ImageBinding, width: Int, height: Int) {
        sizes.put(blockAtlasIndex, packSize(width, height))
        if (blockAtlasView == atlas.view) return
        check(blockAtlasView == VK10.VK_NULL_HANDLE || context.isComplete(context.lastSubmittedToken())) { "Cannot replace block atlas while work is in flight" }
        ensureDescriptors(); table.writeImage(blockAtlasIndex, atlas.view); blockAtlasView = atlas.view
    }

    fun register(
        view: GpuTextureView,
        sidecarCount: Int = 0,
        dynamic: Boolean = false,
        animatedSprites: List<IntArray> = emptyList(),
        sidecars: () -> (() -> List<PatchedTextureSpec>?)? = { null },
    ): Int =
        register(view, requireBinding(view), sidecarCount, dynamic, animatedSprites, sidecars)

    fun register(
        view: GpuTextureView,
        image: ImageBinding,
        sidecarCount: Int = 0,
        dynamic: Boolean = false,
        animatedSprites: List<IntArray> = emptyList(),
        sidecars: () -> (() -> List<PatchedTextureSpec>?)? = { null },
    ): Int {
        check(!view.isClosed) { "Cannot register closed texture view" }
        indices[view]?.let { return it }
        if (image.view == blockAtlasView) return blockAtlasIndex
        ensureDescriptors(); reclaimIndices()
        val task = if (sidecarCount > 0) sidecars() else null
        val index = allocateRun(if (task != null) 1 + sidecarCount else 1)
        table.writeImage(index, image.view)
        if (task != null) {
            for (o in 1..sidecarCount) table.writeImage(index + o, whiteTexture!!.view)
            this.sidecars.put(index, SidecarSlot(sidecarCount))
            sidecarUploader.enqueue(SidecarKey(view, index), "sidecar slot $index") { device, families ->
                val specs = task() ?: return@enqueue null
                check(specs.size == sidecarCount) { "Expected $sidecarCount sidecars, got ${specs.size}" }
                AsyncTextureUploader.StagedBatch(stageAll(device, families, specs))
            }
        }
        indices[view] = index; sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        if (dynamic) dynamicTextures.add(index) else dynamicTextures.remove(index)
        if (animatedSprites.isNotEmpty()) animatedBounds.put(index, animatedSprites) else animatedBounds.remove(index)
        return index
    }

    fun registerComposite(key: Any, snapshot: () -> (() -> CompositeTextureData)?): Int? {
        composites[key]?.let { it.lastCapture = capture; return it.index }
        if (pendingComposites.add(key)) {
            val build = snapshot() ?: run { pendingComposites.remove(key); return null }
            compositeUploader.enqueue(key, "composite $key") { device, families ->
                val d = build()
                if (d.width <= 0 || d.height <= 0) return@enqueue null
                val color = PatchedTextureSpec(d.width, d.height, 0, listOf(Rgba8Patch(0, 0, d.width, d.height, d.rgba)))
                AsyncTextureUploader.StagedBatch(stageAll(device, families, listOf(color) + d.sidecars), d.width, d.height)
            }
        }
        compositeMisses += key
        return null
    }

    private fun stageAll(device: VkDevice, families: IntArray?, specs: List<PatchedTextureSpec>): List<StagedRgba8Texture> {
        val staged = ArrayList<StagedRgba8Texture>(specs.size)
        try {
            for (s in specs) staged += stagePatchedRgba8Texture(device, families, s.width, s.height, s.clearArgb, s.patches)
        } catch (failure: Throwable) {
            staged.forEach(StagedRgba8Texture::close); throw failure
        }
        return staged
    }

    fun pollPendingUploads(): IntArray {
        if (!sidecarUploader.hasPending() && !compositeUploader.hasPending()) return EMPTY
        val updated = IntArrayList()
        val lastUse = context.lastSubmittedToken()
        val sidecarsDone = sidecarUploader.poll(
            onCompleted = { b ->
                val k = b.key
                val slot = sidecars.get(k.index) ?: return@poll false
                if (k.view.isClosed || indices[k.view] != k.index) {
                    sidecars.remove(k.index); return@poll false
                }
                b.images.forEachIndexed { o, img -> table.writeImage(k.index + 1 + o, img.view) }
                slot.images = b.images; updated.add(k.index); true
            },
            onFailed = { k ->
                sidecars.remove(k.index)?.let { retiredRuns.addLast(lastUse to FreeRun(k.index + 1, it.count)) }
            },
            isStillWanted = { k ->
                (sidecars.get(k.index)?.images == null && !k.view.isClosed && indices[k.view] == k.index).also {
                    if (!it) sidecars.remove(
                        k.index,
                    )
                }
            },
        )
        val compositesDone = compositeUploader.poll(
            onCompleted = { b ->
                if (!pendingComposites.remove(b.key) || b.key in composites) return@poll false
                ensureDescriptors(); reclaimIndices()
                val idx = allocateRun(b.images.size)
                b.images.forEachIndexed { o, img -> table.writeImage(idx + o, img.view) }
                if (b.images.size > 1) sidecars.put(idx, SidecarSlot(b.images.size - 1, b.images.drop(1)))
                sizes.put(idx, packSize(b.width, b.height))
                composites[b.key] = CachedComposite(idx, b.images.first(), capture); true
            },
            onFailed = { pendingComposites.remove(it) },
            isStillWanted = { k -> (k in pendingComposites && k !in composites).also { if (!it) pendingComposites.remove(k) } },
        )
        if (sidecarsDone || compositesDone) {
            val cmd = context.allocateRecordingCommandBuffer()
            cmd.memoryBarrier(VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, context.shaderStages, 0, VK10.VK_ACCESS_SHADER_READ_BIT)
            context.enqueueOnEngineEncoder(cmd)
        }
        return if (updated.size == 0) EMPTY else updated.toIntArray()
    }

    fun retireClosedViews(): IntArray {
        if (!viewClosed.getAndSet(false)) return EMPTY
        val lastUse = context.lastSubmittedToken()
        val closed = IntArrayList()
        val it = indices.entries.iterator()
        while (it.hasNext()) {
            val (view, idx) = it.next()
            if (!view.isClosed) continue
            val slot = sidecars.remove(idx)
            dynamicTextures.remove(idx)
            animatedBounds.remove(idx)
            val span = 1 + (slot?.count ?: 0)
            for (o in 0..<span) closed.add(idx + o)
            retiredRuns.addLast(lastUse to FreeRun(idx, span))
            slot?.images?.let { imgs -> context.retire(lastUse) { imgs.forEach(GpuImage::close) } }
            it.remove()
        }
        if (closed.size == 0) return EMPTY
        invalidationEpoch++
        return closed.toIntArray()
    }

    fun retireUnusedComposites(pinned: (Int) -> Boolean): IntArray {
        val finished = capture++
        if (composites.isEmpty()) return EMPTY
        val lastUse = context.lastSubmittedToken()
        val retired = IntArrayList()
        val it = composites.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.lastCapture == finished || pinned(e.index)) continue
            it.remove(); retired.add(e.index)
            val materials = sidecars.remove(e.index)?.images.orEmpty()
            retiredRuns.addLast(lastUse to FreeRun(e.index, 1 + materials.size))
            context.retire(lastUse) { e.texture.close(); materials.forEach(GpuImage::close) }
        }
        return if (retired.size == 0) EMPTY else retired.toIntArray()
    }

    /** Starts over with an empty table. Frames in flight keep the old table and its textures until they finish. */
    fun clear() {
        val owned = releaseOwned(includeInFlight = true)
        context.retire(context.lastSubmittedToken()) { owned.forEach(GpuImage::close) }
        whiteTexture?.let {
            table.resize(capacity, 0)
            table.writeImage(whiteTextureIndex, it.view)
        }
        indices.clear(); dynamicTextures.clear(); animatedBounds.clear(); retiredRuns.clear(); freeRuns.clear()
        nextIndex = reserved; blockAtlasView = VK10.VK_NULL_HANDLE; invalidationEpoch++
    }

    private fun allocateRun(count: Int): Int {
        val reuse = freeRuns.indexOfFirst { it.count == count }
        if (reuse >= 0) return freeRuns.removeAt(reuse).start
        while (nextIndex + count > capacity) {
            check(capacity < table.maxCapacity) { "Bindless texture array is full (${table.maxCapacity})" }
            table.resize(minOf(capacity * 2L, table.maxCapacity.toLong()).toInt(), nextIndex)
        }
        return nextIndex.also { nextIndex += count }
    }

    private fun reclaimIndices() {
        if (retiredRuns.isEmpty()) return
        val done = context.completedToken()
        while (retiredRuns.firstOrNull()?.let { it.first <= done } == true) freeRuns.add(retiredRuns.removeFirst().second)
    }

    private fun ensureDescriptors() {
        if (capacity != 0) return
        val white = context.createWhiteSampledTexture()
        try {
            table.resize(minOf(INITIAL_CAPACITY, table.maxCapacity), 0)
        } catch (failure: Throwable) {
            context.retire(context.lastSubmittedToken()) { white.close() }; throw failure
        }
        table.writeImage(whiteTextureIndex, white.view); sizes.put(whiteTextureIndex, packSize(1, 1)); whiteTexture = white
    }

    private fun releaseOwned(includeInFlight: Boolean): List<GpuImage> {
        val extra =
            if (includeInFlight) sidecarUploader.drainAndInvalidate() + compositeUploader.drainAndInvalidate() else listOfNotNull(
                whiteTexture,
            )
        return (composites.values.map { it.texture } + sidecars.values.flatMap { it.images.orEmpty() } + extra)
            .also { composites.clear(); pendingComposites.clear(); sidecars.clear() }
    }

    override fun close() {
        sidecarUploader.close(); compositeUploader.close()
        val owned = releaseOwned(includeInFlight = false)
        context.retire(context.lastSubmittedToken()) { table.close(); owned.forEach(GpuImage::close) }
    }

    companion object {
        fun packSize(width: Int, height: Int): Int = (width shl 16) or height
        private const val INITIAL_CAPACITY = 64
        private val EMPTY = IntArray(0)
        private fun requireBinding(view: GpuTextureView?): ImageBinding =
            imageBindingOf(view) ?: error("Vulkan image binding required")
    }
}
