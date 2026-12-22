package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.barrierAfterComputeWrites
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

/** Expands placed shapes and particles into triangles on the GPU. Each shape is uploaded once. */
internal class FeaturePoser(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val pipeline = ComputePipeline.withPushConstants(context, "assets/lumina/shaders/gpu_pose.spv", PUSH_BYTES)
    private var shapes: DeviceBuffer? = null
    private var shapeFaces = 0
    private val firstFace = Reference2IntOpenHashMap<FeatureShape>().apply { defaultReturnValue(-1) }
    private val newShapes = ArrayList<FeatureShape>()
    private val outgrown = ArrayList<DeviceBuffer>()
    private val poses = ArrayList<Poses>()
    private val particles = ArrayList<Particles>()

    private class Poses(val placements: Long, val chunks: Long, val chunkCount: Int)
    private class Particles(val source: Long, val count: Int, val positions: Long, val records: Long)

    fun queue(cmd: VkCommandBuffer, arenas: UploadArenas, placed: Placements, positions: Long, records: Long) {
        if (placed.shapes.isEmpty()) return
        val chunks = placed.shapes.sumOf(::chunksOf)
        val placementBytes = placed.shapes.size * PLACEMENT_BYTES
        val bytes = placementBytes + chunks * CHUNK_BYTES
        val stage = arenas.staging.allocate(bytes, 16L)
        val dst = arenas.scratch.allocate(bytes, 16L)
        val ints = stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        var position = positions
        var record = records
        placed.shapes.forEachIndexed { i, shape ->
            val src = i * Placements.WORDS
            ints.put(placed.words, src, 12).put(firstFaceOf(shape)).put(shape.faceCount)
                .put(placed.words[src + 12]).put(placed.words[src + 13])
                .put(position.toInt()).put((position ushr 32).toInt()).put(record.toInt()).put((record ushr 32).toInt())
                .put(placed.words[src + 14]).put(0)
            position += shape.faceCount * 2 * TerrainLayout.TRIANGLE_VERTEX_BYTES
            record += shape.faceCount.toLong() * TriangleRecord.BYTES
        }
        placed.shapes.forEachIndexed { i, shape -> repeat(chunksOf(shape)) { ints.put(i).put(it * FACES_PER_CHUNK) } }
        cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), bytes, stage.offset, dst.offset)
        poses += Poses(dst.address, dst.address + placementBytes, chunks)
    }

    fun queueParticles(cmd: VkCommandBuffer, arenas: UploadArenas, stream: FeatureStream, positions: Long, records: Long) {
        if (stream.particleCount == 0) return
        val ints = stream.particleCount * FeatureStream.PARTICLE_WORDS
        val stage = arenas.staging.allocate(ints * 4L, 16L)
        val dst = arenas.scratch.allocate(ints * 4L, 16L)
        stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(stream.particleWords, 0, ints)
        cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), ints * 4L, stage.offset, dst.offset)
        particles += Particles(dst.address, stream.particleCount, positions, records)
    }

    fun flush(cmd: VkCommandBuffer, arenas: UploadArenas) {
        if (poses.isEmpty() && particles.isEmpty()) return
        uploadNewShapes(cmd, arenas)
        cmd.barrierAfterTransfer()
        pipeline.bind(cmd)
        MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (p in poses) {
                push.clear().putLong(p.placements).putLong(checkNotNull(shapes).deviceAddress(device)).putLong(p.chunks)
                    .putInt(p.chunkCount).putInt(MODE_POSES).flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, p.chunkCount, 1, 1)
            }
            for (p in particles) {
                push.clear().putLong(p.source).putLong(p.positions).putLong(p.records).putInt(p.count).putInt(MODE_PARTICLES).flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, (p.count + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK, 1, 1)
            }
        }
        cmd.barrierAfterComputeWrites()
        poses.clear(); particles.clear()
    }

    private fun chunksOf(shape: FeatureShape) = (shape.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK

    private fun firstFaceOf(shape: FeatureShape): Int {
        val known = firstFace.getInt(shape)
        if (known >= 0) return known
        val start = shapeFaces
        firstFace.put(shape, start); newShapes += shape; shapeFaces += shape.faceCount
        return start
    }

    private fun uploadNewShapes(cmd: VkCommandBuffer, arenas: UploadArenas) {
        if (newShapes.isEmpty()) return
        val needed = shapeFaces * FACE_BYTES
        val old = shapes
        if (old == null || old.size() < needed) {
            shapes = DeviceBuffer.createDeviceLocal(
                device, maxOf(needed, (old?.size() ?: 0L) * 2),
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true, context.sharedComputeQueueFamilies,
            )
            if (old != null) {
                cmd.copyBuffer(old.handle(), checkNotNull(shapes).handle(), old.size())
                cmd.barrierAfterTransfer()
                outgrown += old
            }
        }
        val bytes = newShapes.sumOf { it.faceCount } * FACE_BYTES
        val stage = arenas.staging.allocate(bytes, 16L)
        val ints = stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        newShapes.forEach { ints.put(it.words) }
        cmd.copyBuffer(stage.buffer.handle(), checkNotNull(shapes).handle(), bytes, stage.offset, needed - bytes)
        newShapes.clear()
    }

    fun seal(token: CompletionToken) {
        if (outgrown.isEmpty()) return
        val buffers = outgrown.toList()
        outgrown.clear()
        context.retire(token) { buffers.forEach(DeviceBuffer::close) }
    }

    fun forgetShapes() {
        firstFace.clear(); newShapes.clear(); shapeFaces = 0
        shapes?.let { outgrown += it }
        shapes = null
    }

    override fun close() {
        outgrown.forEach(DeviceBuffer::close); outgrown.clear()
        shapes?.close(); shapes = null
        pipeline.close()
    }

    companion object {
        private const val FACES_PER_CHUNK = 32
        private const val PLACEMENT_BYTES = 88L
        private const val CHUNK_BYTES = 8L
        private const val FACE_BYTES = FeatureShape.FACE_WORDS * 4L
        private const val PUSH_BYTES = 32
        private const val MODE_POSES = 0
        private const val MODE_PARTICLES = 1
    }
}
