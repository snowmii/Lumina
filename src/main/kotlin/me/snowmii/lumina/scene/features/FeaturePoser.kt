package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import me.snowmii.lumina.scene.AccelResources
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.UploadArenas
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.barrierAfterComputeWrites
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10 as VK
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer

/** Writes the triangles of every shape placed this frame straight into its object's BLAS input and records. */
internal class FeaturePoser(private val resources: AccelResources) : AutoCloseable {
    private val device = resources.device
    private val pipeline = ComputePipeline.withPushConstants(resources.context, SHADER, PUSH_BYTES)
    private var shapes: DeviceBuffer? = null
    private var shapeCapacity = 0
    private var shapeFaces = 0
    private var pendingShapeFaces = 0
    private var shapeGeneration = FeatureShapes.generation
    private val firstFace = Int2IntOpenHashMap().apply { defaultReturnValue(-1) }
    private val newShapes = ArrayList<FeatureShape>()
    private val retired = ArrayList<DeviceBuffer>()
    private val posedDispatches = ArrayList<PosedDispatch>()
    private val particleBatches = ArrayList<ParticleBatch>()

    private class PosedDispatch(val placements: Long, val chunks: Long, val chunkCount: Int)
    private class ParticleBatch(val particles: Long, val count: Int, val positions: Long, val records: Long)

    /** Streams [bucket]'s placements and particles directly into [arenas] for consecutive slots from [positions] and [records]. */
    fun add(
        bucket: DirectMaterialBucket,
        positions: Long,
        records: Long,
        cb: VkCommandBuffer,
        arenas: UploadArenas,
    ) {
        if (shapeGeneration != FeatureShapes.generation) forgetShapes()
        var vertexAddress = positions
        var recordAddress = records
        if (bucket.posedCount > 0) {
            val placementBytes = bucket.posedCount.toLong() * PLACEMENT_BYTES
            var totalChunks = 0
            for (i in 0..<bucket.posedCount) {
                val shape = checkNotNull(bucket.posedShapes[i])
                totalChunks += (shape.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK
            }
            val chunkBytes = totalChunks.toLong() * CHUNK_BYTES
            val poseBase = arenas.uploadTransient(cb, placementBytes + chunkBytes, INPUT_ALIGNMENT) { buffer ->
                val ints = buffer.asIntBuffer()
                var vAddr = vertexAddress
                var rAddr = recordAddress
                for (i in 0..<bucket.posedCount) {
                    val shape = checkNotNull(bucket.posedShapes[i])
                    val src = i * PLACEMENT_WORDS
                    ints.put(bucket.posedWords, src, FIRST_FACE)
                    ints.put(firstFaceOf(shape))
                    ints.put(shape.faceCount)
                    ints.put(bucket.posedWords[src + FLAGS])
                    ints.put(bucket.posedWords[src + TINT])
                    ints.put(vAddr.toInt())
                    ints.put((vAddr ushr Int.SIZE_BITS).toInt())
                    ints.put(rAddr.toInt())
                    ints.put((rAddr ushr Int.SIZE_BITS).toInt())
                    ints.put(bucket.posedWords[src + EMISSION])
                    ints.put(0)
                    vAddr += shape.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
                    rAddr += shape.faceCount.toLong() * TriangleRecord.BYTES
                }
                for (i in 0..<bucket.posedCount) {
                    val shape = checkNotNull(bucket.posedShapes[i])
                    val shapeChunks = (shape.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK
                    for (c in 0..<shapeChunks) {
                        ints.put(i)
                        ints.put(c * FACES_PER_CHUNK)
                    }
                }
                vertexAddress = vAddr
                recordAddress = rAddr
            }
            posedDispatches += PosedDispatch(poseBase, poseBase + placementBytes, totalChunks)
        }
        val addedParticles = bucket.particleCount
        if (addedParticles > 0) {
            val particleBase = arenas.uploadTransient(cb, addedParticles.toLong() * PARTICLE_BYTES, INPUT_ALIGNMENT) {
                it.asIntBuffer().put(bucket.particleWords, 0, addedParticles * PARTICLE_WORDS)
            }
            particleBatches += ParticleBatch(particleBase, addedParticles, vertexAddress, recordAddress)
        }
    }

    /** Records pending shape uploads and posing/particle dispatches; BLAS builds recorded afterwards read its output. */
    fun record(
        cb: VkCommandBuffer,
        arenas: UploadArenas,
    ) {
        if (posedDispatches.isEmpty() && particleBatches.isEmpty()) return
        if (newShapes.isNotEmpty()) uploadShapes(cb, arenas)
        cb.barrierAfterTransfer()
        MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES)
            pipeline.bind(cb)
            val maxGroups = resources.context.maxComputeWorkGroupCountX
            push.putLong(PUSH_SHAPES, shapesAddress).putInt(PUSH_MODE, MODE_POSES)
            for (batch in posedDispatches) {
                push.putLong(PUSH_PLACEMENTS, batch.placements)
                    .putLong(PUSH_CHUNKS, batch.chunks)
                    .putInt(PUSH_CHUNK_COUNT, batch.chunkCount)
                var first = 0
                while (first < batch.chunkCount) {
                    val groups = minOf(maxGroups, (batch.chunkCount - first).toLong()).toInt()
                    push.putInt(PUSH_FIRST_CHUNK, first)
                    cb.pushComputeConstants(pipeline.layout, push)
                    VK.vkCmdDispatch(cb, groups, 1, 1)
                    first += groups
                }
            }
            push.putInt(PUSH_MODE, MODE_PARTICLES)
            val maxPerDispatch = minOf(maxGroups * FACES_PER_CHUNK, Int.MAX_VALUE.toLong()).toInt()
            for (batch in particleBatches) {
                push.putLong(PUSH_PLACEMENTS, batch.particles)
                    .putLong(PUSH_SHAPES, batch.positions)
                    .putLong(PUSH_CHUNKS, batch.records)
                    .putInt(PUSH_CHUNK_COUNT, batch.count)
                var first = 0
                while (first < batch.count) {
                    val count = minOf(maxPerDispatch, batch.count - first)
                    push.putInt(PUSH_FIRST_CHUNK, first)
                    cb.pushComputeConstants(pipeline.layout, push)
                    VK.vkCmdDispatch(cb, (count + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK, 1, 1)
                    first += count
                }
            }
        }
        cb.barrierAfterComputeWrites()
        reset()
    }

    fun reset() {
        posedDispatches.clear()
        particleBatches.clear()
    }

    fun retirePending(schedule: (() -> Unit) -> Unit) {
        for (old in retired) schedule(old::close)
        retired.clear()
    }

    private var shapesAddress = 0L

    private fun firstFaceOf(shape: FeatureShape): Int {
        val known = firstFace.get(shape.id)
        if (known >= 0) return known
        val first = shapeFaces + pendingShapeFaces
        firstFace.put(shape.id, first)
        newShapes += shape
        pendingShapeFaces += shape.faceCount
        return first
    }

    private fun uploadShapes(
        cb: VkCommandBuffer,
        arenas: UploadArenas,
    ) {
        val added = pendingShapeFaces
        val needed = shapeFaces + added
        if (needed > shapeCapacity) {
            val capacity = maxOf(needed, shapeCapacity * 2)
            val grown = DeviceBuffer.createDeviceLocal(
                device, capacity.toLong() * FACE_BYTES,
                VK.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
                    VK.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                deviceAddress = true,
                sharedQueueFamilies = resources.sharedQueueFamilies,
            )
            shapes?.let { old ->
                if (shapeFaces > 0) cb.copyBuffer(old.handle(), grown.handle(), shapeFaces.toLong() * FACE_BYTES)
                retired += old
            }
            shapes = grown; shapeCapacity = capacity; shapesAddress = grown.deviceAddress(device)
        }
        val target = checkNotNull(shapes).handle()
        arenas.upload(cb, target, shapeFaces.toLong() * FACE_BYTES, added.toLong() * FACE_BYTES) {
            val ints = it.asIntBuffer()
            for (shape in newShapes) ints.put(shape.faces)
        }
        shapeFaces = needed
        pendingShapeFaces = 0
        newShapes.clear()
    }

    private fun forgetShapes() {
        shapes?.let(retired::add)
        shapes = null; shapeCapacity = 0; shapeFaces = 0; pendingShapeFaces = 0; shapesAddress = 0L
        firstFace.clear(); newShapes.clear()
        shapeGeneration = FeatureShapes.generation
    }

    override fun close() {
        retired.forEach(DeviceBuffer::close); retired.clear()
        shapes?.close(); shapes = null
        pipeline.close()
    }

    private companion object {
        const val SHADER = "assets/lumina/shaders/gpu_pose.spv"
        const val FACES_PER_CHUNK = 32
        const val FIRST_FACE = DirectMaterialBucket.POSED_FIRST_FACE
        const val FLAGS = DirectMaterialBucket.POSED_FLAGS
        const val TINT = DirectMaterialBucket.POSED_TINT
        const val EMISSION = DirectMaterialBucket.POSED_EMISSION
        const val PLACEMENT_WORDS = DirectMaterialBucket.POSED_WORDS
        const val PLACEMENT_BYTES = PLACEMENT_WORDS.toLong() * Int.SIZE_BYTES
        const val PARTICLE_WORDS = DirectMaterialBucket.PARTICLE_WORDS
        const val PARTICLE_BYTES = PARTICLE_WORDS.toLong() * Int.SIZE_BYTES
        const val CHUNK_WORDS = 2
        const val CHUNK_BYTES = CHUNK_WORDS.toLong() * Int.SIZE_BYTES
        const val FACE_BYTES = FeatureShape.FACE_WORDS.toLong() * Int.SIZE_BYTES
        const val INPUT_ALIGNMENT = 16L
        const val MODE_POSES = 0
        const val MODE_PARTICLES = 1
        const val PUSH_PLACEMENTS = 0
        const val PUSH_SHAPES = PUSH_PLACEMENTS + Long.SIZE_BYTES
        const val PUSH_CHUNKS = PUSH_SHAPES + Long.SIZE_BYTES
        const val PUSH_CHUNK_COUNT = PUSH_CHUNKS + Long.SIZE_BYTES
        const val PUSH_FIRST_CHUNK = PUSH_CHUNK_COUNT + Int.SIZE_BYTES
        const val PUSH_MODE = PUSH_FIRST_CHUNK + Int.SIZE_BYTES
        const val PUSH_BYTES = PUSH_MODE + Int.SIZE_BYTES
    }
}
