package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.UploadArenas
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.barrierAfterComputeWrites
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.dispatchGroups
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
    private var placements = IntArray(0)
    private var placementCount = 0
    private var chunks = IntArray(0)
    private var chunkCount = 0
    private var particles = IntArray(0)
    private var particleCount = 0
    private val particleBatches = ArrayList<ParticleBatch>()

    private class ParticleBatch(val first: Int, val count: Int, val positions: Long, val records: Long)

    /** Queues [bucket]'s placements and particles, whose triangles go to consecutive slots from [positions] and [records]. */
    fun add(bucket: DirectMaterialBucket, positions: Long, records: Long) {
        if (shapeGeneration != FeatureShapes.generation) forgetShapes()
        var vertexAddress = positions
        var recordAddress = records
        if (bucket.posedCount > 0) {
            placements = placements.grownTo((placementCount + bucket.posedCount) * PLACEMENT_WORDS)
        }
        for (i in 0..<bucket.posedCount) {
            val shape = checkNotNull(bucket.posedShapes[i])
            val p = placementCount * PLACEMENT_WORDS
            bucket.posedWords.copyInto(placements, p, i * PLACEMENT_WORDS, (i + 1) * PLACEMENT_WORDS)
            placements[p + FIRST_FACE] = firstFaceOf(shape)
            placements[p + FACE_COUNT] = shape.faceCount
            putAddress(p + POSITIONS, vertexAddress)
            putAddress(p + RECORDS, recordAddress)
            val shapeChunks = (shape.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK
            chunks = chunks.grownTo((chunkCount + shapeChunks) * CHUNK_WORDS)
            for (c in 0..<shapeChunks) {
                chunks[chunkCount * CHUNK_WORDS] = placementCount
                chunks[chunkCount * CHUNK_WORDS + 1] = c * FACES_PER_CHUNK
                chunkCount++
            }
            placementCount++
            vertexAddress += shape.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            recordAddress += shape.triangleCount.toLong() * TriangleRecord.BYTES
        }
        val addedParticles = bucket.particleCount
        if (addedParticles > 0) {
            val first = particleCount
            particles = particles.grownTo((first + addedParticles) * PARTICLE_WORDS)
            bucket.particleWords.copyInto(particles, first * PARTICLE_WORDS, 0, addedParticles * PARTICLE_WORDS)
            particleCount = first + addedParticles
            particleBatches += ParticleBatch(first, addedParticles, vertexAddress, recordAddress)
        }
    }

    /** Records the uploads and posing/particle dispatches; BLAS builds recorded afterwards read its output. */
    fun record(
        cb: VkCommandBuffer,
        arenas: UploadArenas,
    ) {
        if (placementCount == 0 && particleCount == 0) return
        if (newShapes.isNotEmpty()) uploadShapes(cb, arenas)
        val placementBytes = placementCount.toLong() * PLACEMENT_WORDS * Int.SIZE_BYTES
        val poseInputBytes = placementBytes + chunkCount.toLong() * CHUNK_WORDS * Int.SIZE_BYTES
        val poseBase = if (placementCount > 0) {
            arenas.uploadTransient(cb, poseInputBytes, INPUT_ALIGNMENT) {
                val ints = it.asIntBuffer()
                ints.put(placements, 0, placementCount * PLACEMENT_WORDS)
                ints.put(chunks, 0, chunkCount * CHUNK_WORDS)
            }
        } else 0L
        val particleBase = if (particleCount > 0) {
            arenas.uploadTransient(cb, particleCount.toLong() * PARTICLE_BYTES, INPUT_ALIGNMENT) {
                it.asIntBuffer().put(particles, 0, particleCount * PARTICLE_WORDS)
            }
        } else 0L
        cb.barrierAfterTransfer()
        MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES)
            pipeline.bind(cb)
            val maxGroups = resources.context.maxComputeWorkGroupCountX
            if (placementCount > 0) {
                push.putLong(PUSH_PLACEMENTS, poseBase).putLong(PUSH_SHAPES, shapesAddress)
                    .putLong(PUSH_CHUNKS, poseBase + placementBytes).putInt(PUSH_CHUNK_COUNT, chunkCount)
                    .putInt(PUSH_MODE, MODE_POSES)
                var first = 0
                while (first < chunkCount) {
                    val groups = minOf(maxGroups, (chunkCount - first).toLong()).toInt()
                    push.putInt(PUSH_FIRST_CHUNK, first)
                    cb.pushComputeConstants(pipeline.layout, push)
                    cb.dispatchGroups(groups, 1)
                    first += groups
                }
            }
            for (batch in particleBatches) {
                push.putLong(PUSH_PLACEMENTS, particleBase + batch.first.toLong() * PARTICLE_BYTES)
                    .putLong(PUSH_SHAPES, batch.positions)
                    .putLong(PUSH_CHUNKS, batch.records)
                    .putInt(PUSH_CHUNK_COUNT, batch.count)
                    .putInt(PUSH_MODE, MODE_PARTICLES)
                val maxPerDispatch = minOf(maxGroups * FACES_PER_CHUNK, Int.MAX_VALUE.toLong()).toInt()
                var first = 0
                while (first < batch.count) {
                    val count = minOf(maxPerDispatch, batch.count - first)
                    push.putInt(PUSH_FIRST_CHUNK, first)
                    cb.pushComputeConstants(pipeline.layout, push)
                    cb.dispatchGroups((count + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK, 1)
                    first += count
                }
            }
        }
        cb.barrierAfterComputeWrites()
        reset()
    }

    fun reset() {
        placementCount = 0
        chunkCount = 0
        particleCount = 0
        particleBatches.clear()
    }

    fun markSubmitted(token: CompletionToken) = retirePending { action -> resources.context.retire(token, action) }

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

    private fun IntArray.grownTo(words: Int): IntArray = if (size >= words) this else copyOf(maxOf(words, size * 2))

    private fun putAddress(index: Int, address: Long) {
        placements[index] = address.toInt()
        placements[index + 1] = (address ushr Int.SIZE_BITS).toInt()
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
        const val FACE_COUNT = FIRST_FACE + 1
        const val POSITIONS = DirectMaterialBucket.POSED_POSITIONS
        const val RECORDS = POSITIONS + 2
        const val PLACEMENT_WORDS = DirectMaterialBucket.POSED_WORDS
        const val PARTICLE_WORDS = DirectMaterialBucket.PARTICLE_WORDS
        const val PARTICLE_BYTES = PARTICLE_WORDS.toLong() * Int.SIZE_BYTES
        const val CHUNK_WORDS = 2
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
