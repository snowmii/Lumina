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
    private val queuedPoses = ArrayList<QueuedPose>()
    private val particles = ArrayList<Particles>()

    private class QueuedPose(val placed: Placements, val positions: Long, val records: Long)
    private class Particles(val source: Long, val count: Int, val positions: Long, val records: Long)

    val hasWork: Boolean get() = queuedPoses.isNotEmpty() || particles.isNotEmpty()

    fun queue(cmd: VkCommandBuffer, arenas: UploadArenas, placed: Placements, positions: Long, records: Long) {
        if (placed.shapes.isEmpty()) return
        queuedPoses += QueuedPose(placed, positions, records)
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
        if (queuedPoses.isEmpty() && particles.isEmpty()) return
        var placementsAddr = 0L
        var chunksAddr = 0L
        var totalChunks = 0
        if (queuedPoses.isNotEmpty()) {
            var totalShapes = 0
            for (q in queuedPoses) {
                totalShapes += q.placed.shapes.size
                for (shape in q.placed.shapes) totalChunks += chunksOf(shape)
            }
            val placementBytes = totalShapes * PLACEMENT_BYTES
            val bytes = placementBytes + totalChunks * CHUNK_BYTES
            val stage = arenas.staging.allocate(bytes, 16L)
            val dst = arenas.scratch.allocate(bytes, 16L)
            val ints = stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            for (q in queuedPoses) {
                var position = q.positions
                var record = q.records
                val placed = q.placed
                placed.shapes.forEachIndexed { i, shape ->
                    val src = i * Placements.WORDS
                    ints.put(placed.words, src, 12).put(firstFaceOf(shape)).put(shape.faceCount)
                        .put(placed.words[src + 12]).put(placed.words[src + 13])
                        .put(position.toInt()).put((position ushr 32).toInt()).put(record.toInt()).put((record ushr 32).toInt())
                        .put(placed.words[src + 14]).put(placed.words[src + 15]).put(0).put(0)
                    position += shape.faceCount * 2 * TerrainLayout.TRIANGLE_VERTEX_BYTES
                    record += shape.faceCount.toLong() * TriangleRecord.BYTES
                }
            }
            var placementIdx = 0
            for (q in queuedPoses) {
                for (shape in q.placed.shapes) {
                    repeat(chunksOf(shape)) { ints.put(placementIdx).put(it * FACES_PER_CHUNK) }
                    placementIdx++
                }
            }
            cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), bytes, stage.offset, dst.offset)
            placementsAddr = dst.address
            chunksAddr = dst.address + placementBytes
        }
        uploadNewShapes(cmd, arenas)
        cmd.barrierAfterTransfer()
        pipeline.bind(cmd)
        MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            if (totalChunks > 0) {
                push.clear().putLong(placementsAddr).putLong(checkNotNull(shapes).deviceAddress(device)).putLong(chunksAddr)
                    .putInt(totalChunks).putInt(MODE_POSES).flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, totalChunks, 1, 1)
            }
            for (p in particles) {
                push.clear().putLong(p.source).putLong(p.positions).putLong(p.records).putInt(p.count).putInt(MODE_PARTICLES).flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, (p.count + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK, 1, 1)
            }
        }
        cmd.barrierAfterComputeWrites()
        queuedPoses.clear(); particles.clear()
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
        private const val PLACEMENT_BYTES = 96L
        private const val CHUNK_BYTES = 8L
        private const val FACE_BYTES = FeatureShape.FACE_WORDS * 4L
        private const val PUSH_BYTES = 32
        private const val MODE_POSES = 0
        private const val MODE_PARTICLES = 1
    }
}
