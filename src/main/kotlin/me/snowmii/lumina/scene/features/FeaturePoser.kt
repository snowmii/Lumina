package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.barrierAfterComputeWrites
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.pushComputeConstants
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

class FeatureShape internal constructor(val id: Int, val words: IntArray) {
    val faceCount: Int get() = words.size / FACE_WORDS
    val triangleCount: Int get() = faceCount * 2

    companion object {
        const val FACE_WORDS = 16
        fun fromQuads(id: Int, verts: FloatArray, uvs: FloatArray, quadCount: Int): FeatureShape {
            val words = IntArray(quadCount * FACE_WORDS)
            for (q in 0..<quadCount) {
                val base = q * FACE_WORDS
                for (i in 0..<12) words[base + i] = java.lang.Float.floatToRawIntBits(verts[q * 12 + i])
                val uv0 = TriangleRecord.packUv(uvs[q * 8], uvs[q * 8 + 1])
                val uv1 = TriangleRecord.packUv(uvs[q * 8 + 2], uvs[q * 8 + 3])
                val uv2 = TriangleRecord.packUv(uvs[q * 8 + 4], uvs[q * 8 + 5])
                val uv3 = TriangleRecord.packUv(uvs[q * 8 + 6], uvs[q * 8 + 7])
                check(uv3 == (uv0 xor uv1 xor uv2)) { "Quad UV3 does not satisfy XOR invariant" }
                words[base + 12] = uv0; words[base + 13] = uv1; words[base + 14] = uv2; words[base + 15] = uv3
            }
            return FeatureShape(id, words)
        }
    }
}

object FeatureShapes {
    private var nextId = 1
    var generation = 0L; private set
    @Synchronized
    fun register(verts: FloatArray, uvs: FloatArray, quadCount: Int): FeatureShape =
        FeatureShape.fromQuads(nextId++, verts, uvs, quadCount)

    @Synchronized
    fun clear() {
        nextId = 1; generation++
    }
}

internal class FeatureStream {
    val builder = MeshBucketBuilder()
    var posedWords = IntArray(0)
    var posedShapes = arrayOfNulls<FeatureShape>(0)
    var posedCount = 0
    var posedTriangles = 0
    var posedFaces = 0
    var particleWords = IntArray(0)
    var particleCount = 0

    fun clear() {
        builder.clear(); posedCount = 0; posedTriangles = 0; posedFaces = 0; particleCount = 0
    }

    fun addPlacement(matrix: FloatArray, shape: FeatureShape, flags: Int, tint: Int, emission: Int) {
        val base = posedCount * PLACEMENT_WORDS
        if (posedWords.size < base + PLACEMENT_WORDS) posedWords =
            posedWords.copyOf(maxOf(base + PLACEMENT_WORDS, posedWords.size * 2, PLACEMENT_WORDS * 32))
        if (posedShapes.size <= posedCount) posedShapes = posedShapes.copyOf(maxOf(posedCount + 1, posedShapes.size * 2, 32))
        for (i in 0..<12) posedWords[base + i] = java.lang.Float.floatToRawIntBits(matrix[i])
        posedWords[base + 12] = flags; posedWords[base + 13] = tint; posedWords[base + 14] = emission
        posedShapes[posedCount++] = shape
        posedFaces += shape.faceCount; posedTriangles += shape.triangleCount
    }

    fun addParticle(
        px: Float, py: Float, pz: Float, scale: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        u0: Float, u1: Float, v0: Float, v1: Float,
        material: Int, tint: Int, emission: Int,
    ) {
        val base = particleCount * PARTICLE_WORDS
        if (particleWords.size < base + PARTICLE_WORDS) particleWords =
            particleWords.copyOf(maxOf(base + PARTICLE_WORDS, particleWords.size * 2, PARTICLE_WORDS * 64))
        particleWords[base] = java.lang.Float.floatToRawIntBits(px)
        particleWords[base + 1] = java.lang.Float.floatToRawIntBits(py)
        particleWords[base + 2] = java.lang.Float.floatToRawIntBits(pz)
        particleWords[base + 3] = java.lang.Float.floatToRawIntBits(scale)
        particleWords[base + 4] = java.lang.Float.floatToRawIntBits(qx)
        particleWords[base + 5] = java.lang.Float.floatToRawIntBits(qy)
        particleWords[base + 6] = java.lang.Float.floatToRawIntBits(qz)
        particleWords[base + 7] = java.lang.Float.floatToRawIntBits(qw)
        particleWords[base + 8] = java.lang.Float.floatToRawIntBits(u0)
        particleWords[base + 9] = java.lang.Float.floatToRawIntBits(u1)
        particleWords[base + 10] = java.lang.Float.floatToRawIntBits(v0)
        particleWords[base + 11] = java.lang.Float.floatToRawIntBits(v1)
        particleWords[base + 12] = material; particleWords[base + 13] = tint; particleWords[base + 14] =
            emission; particleWords[base + 15] = 0
        particleCount++
    }

    fun buildMesh(): MeshBucket = builder.build()

    companion object {
        const val PLACEMENT_WORDS = 15
        const val PARTICLE_WORDS = 16
    }
}

internal class FeaturePoser(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    private val pipeline = ComputePipeline.withPushConstants(context, "assets/lumina/shaders/gpu_pose.spv", PUSH_BYTES)
    private var shapes: DeviceBuffer? = null
    private var shapeCapacity = 0
    private var shapeFaces = 0
    private var shapeGeneration = FeatureShapes.generation
    private val firstFace = Int2IntOpenHashMap().apply { defaultReturnValue(-1) }
    private val newShapes = ArrayList<FeatureShape>()
    private val retired = ArrayList<DeviceBuffer>()
    private val dispatches = ArrayList<Dispatch>()
    private val particleBatches = ArrayList<ParticleBatch>()

    private class Dispatch(val placements: Long, val chunks: Long, val chunkCount: Int)
    private class ParticleBatch(val particles: Long, val count: Int, val positions: Long, val records: Long)

    fun queue(stream: FeatureStream, positions: Long, records: Long, arenas: UploadArenas, cmd: VkCommandBuffer) {
        if (shapeGeneration != FeatureShapes.generation) forgetShapes()
        if (stream.posedCount > 0) {
            var chunks = 0
            for (i in 0..<stream.posedCount) chunks += (stream.posedShapes[i]!!.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK
            val plBytes = stream.posedCount.toLong() * PLACEMENT_BYTES
            val chBytes = chunks.toLong() * CHUNK_BYTES
            val stage = arenas.staging.allocate(plBytes + chBytes, 16L)
            val dst = arenas.scratch.allocate(plBytes + chBytes, 16L)
            val ints = stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            var vAddr = positions
            var rAddr = records
            for (i in 0..<stream.posedCount) {
                val shape = stream.posedShapes[i]!!
                val src = i * FeatureStream.PLACEMENT_WORDS
                ints.put(stream.posedWords, src, 12).put(firstFaceOf(shape)).put(shape.faceCount)
                    .put(stream.posedWords[src + 12]).put(stream.posedWords[src + 13])
                    .put(vAddr.toInt()).put((vAddr ushr 32).toInt()).put(rAddr.toInt()).put((rAddr ushr 32).toInt())
                    .put(stream.posedWords[src + 14]).put(0)
                vAddr += shape.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
                rAddr += shape.faceCount.toLong() * TriangleRecord.BYTES
            }
            for (i in 0..<stream.posedCount) {
                val count = (stream.posedShapes[i]!!.faceCount + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK
                for (c in 0..<count) ints.put(i).put(c * FACES_PER_CHUNK)
            }
            cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), plBytes + chBytes, stage.offset, dst.offset)
            dispatches += Dispatch(dst.address, dst.address + plBytes, chunks)
        }
        if (stream.particleCount > 0) {
            val bytes = stream.particleCount.toLong() * PARTICLE_BYTES
            val stage = arenas.staging.allocate(bytes, 16L)
            val dst = arenas.scratch.allocate(bytes, 16L)
            stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                .put(stream.particleWords, 0, stream.particleCount * FeatureStream.PARTICLE_WORDS)
            cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), bytes, stage.offset, dst.offset)
            particleBatches += ParticleBatch(dst.address, stream.particleCount, positions, records)
        }
    }

    fun flush(cmd: VkCommandBuffer, arenas: UploadArenas) {
        if (newShapes.isNotEmpty()) uploadNewShapes(cmd, arenas)
        if (dispatches.isEmpty() && particleBatches.isEmpty()) return
        cmd.barrierAfterTransfer()
        pipeline.bind(cmd)
        val shapeAddr = shapes?.deviceAddress(device) ?: 0L
        org.lwjgl.system.MemoryStack.stackPush().use { stack ->
            val push = stack.malloc(PUSH_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (d in dispatches) {
                push.clear().putLong(d.placements).putLong(shapeAddr).putLong(d.chunks).putInt(d.chunkCount).putInt(0).putInt(0)
                    .flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, d.chunkCount, 1, 1)
            }
            for (b in particleBatches) {
                push.clear().putLong(b.particles).putLong(b.positions).putLong(b.records).putInt(b.count).putInt(0).putInt(1)
                    .flip()
                cmd.pushComputeConstants(pipeline.layout, push)
                VK10.vkCmdDispatch(cmd, (b.count + FACES_PER_CHUNK - 1) / FACES_PER_CHUNK, 1, 1)
            }
        }
        cmd.barrierAfterComputeWrites()
        dispatches.clear(); particleBatches.clear()
    }

    private fun firstFaceOf(shape: FeatureShape): Int = firstFace.get(shape.id).let { existing ->
        if (existing >= 0) existing else shapeFaces.also { start ->
            firstFace.put(shape.id, start); newShapes += shape; shapeFaces += shape.faceCount
        }
    }

    private fun uploadNewShapes(cmd: VkCommandBuffer, arenas: UploadArenas) {
        if (shapeFaces > shapeCapacity) {
            val newCap = maxOf(shapeFaces, shapeCapacity * 2, 1024)
            val newBuf = DeviceBuffer.createDeviceLocal(
                device,
                newCap.toLong() * FACE_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                true,
                context.sharedComputeQueueFamilies,
            )
            shapes?.let { old -> cmd.copyBuffer(old.handle(), newBuf.handle(), old.size()); retired += old }
            shapes = newBuf; shapeCapacity = newCap
        }
        val startFace = shapeFaces - newShapes.sumOf { it.faceCount }
        val bytes = newShapes.sumOf { it.faceCount.toLong() * FACE_BYTES }
        val stage = arenas.staging.allocate(bytes, 16L)
        val ints = stage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        newShapes.forEach { ints.put(it.words) }
        cmd.copyBuffer(stage.buffer.handle(), shapes!!.handle(), bytes, stage.offset, startFace.toLong() * FACE_BYTES)
        newShapes.clear()
    }

    private fun forgetShapes() {
        shapeGeneration = FeatureShapes.generation; firstFace.clear(); newShapes.clear()
        shapeFaces = 0; shapeCapacity = 0; shapes?.let { retired += it }; shapes = null
    }

    override fun close() {
        retired.forEach(DeviceBuffer::close); retired.clear()
        shapes?.close(); shapes = null; pipeline.close()
    }

    companion object {
        const val FACES_PER_CHUNK = 32
        const val PLACEMENT_BYTES = 88L
        const val PARTICLE_BYTES = 64L
        const val CHUNK_BYTES = 8L
        const val FACE_BYTES = 64L
        const val PUSH_BYTES = 36
    }
}
