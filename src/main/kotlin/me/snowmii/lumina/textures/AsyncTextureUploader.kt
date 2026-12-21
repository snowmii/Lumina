package me.snowmii.lumina.textures

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.StagedRgba8Texture
import me.snowmii.lumina.vk.commands.recordPatchedRgba8Upload
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice
import org.slf4j.LoggerFactory
import java.util.concurrent.Executor

private val uploaderLogger = LoggerFactory.getLogger("lumina-textures")

internal class StagedUploadBatch(
    val textures: List<StagedRgba8Texture>,
    val width: Int = 0,
    val height: Int = 0,
) : AutoCloseable {
    override fun close() {
        textures.forEach(StagedRgba8Texture::close)
    }
}

internal class UploadedTextureBatch<K : Any>(
    val key: K,
    val images: List<GpuImage>,
    val width: Int,
    val height: Int,
)

internal class AsyncTextureUploader<K : Any>(
    private val context: VulkanContext,
    private val backgroundExecutor: Executor,
) : AutoCloseable {
    private class Ready<K : Any>(
        val key: K,
        val epoch: Long,
        val batch: StagedUploadBatch?,
    )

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
    @Volatile private var hasReady = false
    private var epoch = 0L
    private var closed = false

    fun enqueue(key: K, label: String, stage: (VkDevice, IntArray?) -> StagedUploadBatch?) {
        val currentEpoch = epoch
        val device = context.vkDevice
        val sharedFamilies = context.sharedComputeQueueFamilies
        backgroundExecutor.execute {
            val batch = runCatching { stage(device, sharedFamilies) }
                .onFailure { uploaderLogger.warn("Staging {} failed", label, it) }
                .getOrNull()
            val accepted = synchronized(lock) {
                if (closed || epoch != currentEpoch) false
                else {
                    ready.addLast(Ready(key, currentEpoch, batch))
                    hasReady = true
                    true
                }
            }
            if (!accepted) batch?.close()
        }
    }

    fun hasPending(): Boolean = inFlight.isNotEmpty() || hasReady

    fun poll(
        onCompleted: (UploadedTextureBatch<K>) -> Boolean,
        onFailed: (K) -> Unit,
        isStillWanted: (K) -> Boolean,
    ): Boolean {
        if (inFlight.isEmpty() && !hasReady) return false
        val asyncQueue = context.asyncCompute()
        var published = false
        if (inFlight.isNotEmpty()) {
            val completed = asyncQueue.pollCompleted()
            while (inFlight.firstOrNull()?.let { it.token <= completed } == true) {
                val entry = inFlight.removeFirst()
                entry.staging.forEach(DeviceBuffer::close)
                if (entry.epoch != epoch || !isStillWanted(entry.key) ||
                    !onCompleted(UploadedTextureBatch(entry.key, entry.images, entry.width, entry.height))
                ) {
                    entry.images.forEach(GpuImage::close)
                    continue
                }
                published = true
            }
        }
        val drained = drainReady()
        val toUpload = ArrayList<Ready<K>>()
        for (entry in drained) {
            if (entry.epoch != epoch || !isStillWanted(entry.key)) {
                entry.batch?.close()
                continue
            }
            if (entry.batch == null) {
                onFailed(entry.key)
                continue
            }
            toUpload.add(entry)
        }
        if (toUpload.isNotEmpty()) {
            val token = try {
                asyncQueue.submit { cmd ->
                    for (entry in toUpload) {
                        for (staged in checkNotNull(entry.batch).textures) {
                            cmd.recordPatchedRgba8Upload(staged, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0)
                        }
                    }
                }
            } catch (failure: Throwable) {
                for (entry in toUpload) {
                    onFailed(entry.key)
                    entry.batch?.close()
                }
                throw failure
            }
            for (entry in toUpload) {
                val batch = checkNotNull(entry.batch)
                inFlight.addLast(
                    InFlight(
                        token = token,
                        key = entry.key,
                        epoch = entry.epoch,
                        images = batch.textures.map { it.texture },
                        staging = batch.textures.mapNotNull { it.staging },
                        width = batch.width,
                        height = batch.height,
                    ),
                )
            }
        }
        return published
    }

    fun drainAndInvalidate(): List<GpuImage> {
        val queued = synchronized(lock) {
            epoch++
            drainReadyLocked()
        }
        queued.forEach { it.batch?.close() }
        if (inFlight.isNotEmpty()) context.asyncCompute().waitIdle()
        val images = ArrayList<GpuImage>()
        while (inFlight.isNotEmpty()) {
            val entry = inFlight.removeFirst()
            entry.staging.forEach(DeviceBuffer::close)
            images.addAll(entry.images)
        }
        return images
    }

    private fun drainReady(): List<Ready<K>> = synchronized(lock) { drainReadyLocked() }

    private fun drainReadyLocked(): List<Ready<K>> {
        hasReady = false
        if (ready.isEmpty()) return emptyList()
        return ArrayList<Ready<K>>(ready.size).also {
            while (ready.isNotEmpty()) it.add(ready.removeFirst())
        }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        drainAndInvalidate().forEach(GpuImage::close)
    }
}
