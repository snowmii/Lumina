package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import me.snowmii.lumina.engine.geometry.GpuParticleBucket
import me.snowmii.lumina.engine.geometry.GpuPoseBucket
import me.snowmii.lumina.engine.geometry.GpuPoseShape
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10 as VK
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import java.nio.ByteBuffer

internal data class GpuPoseBucketPlan(
    val bucket: GpuPoseBucket,
    val baseVertexOffset: Long,
    val baseRecordOffset: Long,
)

internal data class GpuParticlePlan(
    val bucket: GpuParticleBucket,
    val baseVertexOffset: Long,
    val baseRecordOffset: Long,
)

internal data class GpuPoseDispatch(
    val placements: Long,
    val shapes: Long,
    val cubePlacements: Int,
    val chunks: Long,
    val chunkCount: Int,
    val particles: Long = 0L,
    val particlePositions: Long = 0L,
    val particleRecords: Long = 0L,
    val particleCount: Int = 0,
)

internal class GpuPoseExpander(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val maxGroups = MemoryStack.stackPush().use { stack ->
        val properties = VkPhysicalDeviceProperties.calloc(stack)
        VK.vkGetPhysicalDeviceProperties(context.requireVkPhysicalDevice(), properties)
        properties.limits().maxComputeWorkGroupCount(0)
    }
    private val layout = createLayout()
    private val pipeline = try {
        createPipeline()
    } catch (failure: Throwable) {
        VK.vkDestroyPipelineLayout(device, layout, null)
        throw failure
    }
    private var shapesBuffer: DeviceBuffer? = null
    private var shapesAddress = 0L
    private var shapesFaceCapacity = 0
    private var shapesFaceCount = 0
    private val shapeFirstFace = Reference2IntOpenHashMap<GpuPoseShape>().apply { defaultReturnValue(-1) }
    private val pendingNewShapes = ArrayList<GpuPoseShape>()
    private val retiredBuffers = ArrayList<DeviceBuffer>()
    private var placementFirstFace = IntArray(0)

    fun retireSubmitted(token: me.snowmii.lumina.vk.GpuCompletionToken) {
        if (retiredBuffers.isEmpty()) return
        for (old in retiredBuffers) context.retire(token, old::close)
        retiredBuffers.clear()
    }

    fun forgetShapes() {
        shapesBuffer?.let(retiredBuffers::add)
        shapesBuffer = null
        shapesAddress = 0L
        shapesFaceCapacity = 0
        shapesFaceCount = 0
        shapeFirstFace.clear()
    }

    fun stage(
        command: VkCommandBuffer,
        plans: List<GpuPoseBucketPlan>,
        positionsAddress: Long,
        recordsAddress: Long,
        uploadTransient: (Long, (ByteBuffer) -> Unit) -> Long,
        stageToBuffer: (Long, Long, Long, (ByteBuffer) -> Unit) -> Unit,
        particlePlan: GpuParticlePlan? = null,
    ): GpuPoseDispatch {
        var totalCubes = 0
        var totalChunked = 0
        var totalChunks = 0
        var newFaces = 0
        pendingNewShapes.clear()
        var totalPlacementCount = 0
        for (plan in plans) {
            totalPlacementCount += plan.bucket.count
        }
        if (placementFirstFace.size < totalPlacementCount) {
            placementFirstFace = IntArray(maxOf(totalPlacementCount, placementFirstFace.size * 2))
        }
        var faceCursor = 0
        for (plan in plans) {
            val bucket = plan.bucket
            totalCubes += bucket.cubeCount
            totalChunked += bucket.chunkedCount
            val shapes = bucket.shapes
            for (i in 0 until bucket.count) {
                val shape = checkNotNull(shapes[i])
                if (shape.faceCount > GpuPoseShape.MAX_CUBE_FACES) {
                    totalChunks += (shape.faceCount + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE
                }
                var firstFace = shapeFirstFace.getInt(shape)
                if (firstFace < 0) {
                    firstFace = shapesFaceCount + newFaces
                    shapeFirstFace.put(shape, firstFace)
                    newFaces += shape.faceCount
                    pendingNewShapes.add(shape)
                }
                placementFirstFace[faceCursor++] = firstFace
            }
        }
        val totalPlacements = totalCubes + totalChunked
        val particleCount = particlePlan?.bucket?.count ?: 0
        require(totalPlacements > 0 || particleCount > 0)
        if (newFaces > 0) {
            uploadNewShapes(command, newFaces, stageToBuffer)
        }
        val placementsBytes = totalPlacements.toLong() * PLACEMENT_BYTES
        val chunksBytes = totalChunks.toLong() * CHUNK_BYTES
        val particlesOffset = (placementsBytes + chunksBytes + PARTICLE_ALIGNMENT - 1L) and (PARTICLE_ALIGNMENT - 1L).inv()
        val particlesBytes = particleCount.toLong() * PARTICLE_BYTES
        val totalBytes = if (particleCount > 0) particlesOffset + particlesBytes else placementsBytes + chunksBytes
        val baseAddress = uploadTransient(totalBytes) { target ->
            var chunkCursor = placementsBytes.toInt()
            var cubeIndex = 0
            var chunkedIndex = totalCubes
            var writeFaceCursor = 0
            for (plan in plans) {
                val bucket = plan.bucket
                val shapes = bucket.shapes
                val transforms = bucket.transforms
                val materials = bucket.packedMaterials
                val layers = bucket.triangleLayers
                val tints = bucket.tints
                val emissions = bucket.emissions
                var vertexOffset = plan.baseVertexOffset
                var recordOffset = plan.baseRecordOffset
                for (i in 0 until bucket.count) {
                    val shape = checkNotNull(shapes[i])
                    val isCube = shape.faceCount <= GpuPoseShape.MAX_CUBE_FACES
                    val slot = if (isCube) cubeIndex++ else chunkedIndex++
                    val writePos = slot * PLACEMENT_BYTES.toInt()
                    val t = i * GpuPoseBucket.AFFINE_FLOATS
                    for (k in 0 until GpuPoseBucket.AFFINE_FLOATS) {
                        target.putFloat(writePos + k * Float.SIZE_BYTES, transforms[t + k])
                    }
                    target.putInt(writePos + 48, placementFirstFace[writeFaceCursor++])
                    target.putInt(writePos + 52, shape.faceCount or (layers[i] shl Short.SIZE_BITS))
                    target.putInt(writePos + 56, materials[i])
                    target.putInt(writePos + 60, tints[i])
                    target.putLong(writePos + 64, positionsAddress + vertexOffset)
                    target.putLong(writePos + 72, recordsAddress + recordOffset)
                    target.putFloat(writePos + 80, emissions[i])
                    target.putInt(writePos + 84, 0)
                    if (!isCube) {
                        var face = 0
                        while (face < shape.faceCount) {
                            target.putInt(chunkCursor, slot)
                            target.putInt(chunkCursor + 4, face)
                            chunkCursor += CHUNK_BYTES.toInt()
                            face += WORKGROUP_SIZE
                        }
                    }
                    val triangles = shape.triangleCount
                    vertexOffset += triangles.toLong() * TRIANGLE_VERTEX_BYTES
                    recordOffset += triangles.toLong() * TriangleRecord.BYTES
                }
            }
            if (particlePlan != null && particleCount > 0) {
                val pBucket = particlePlan.bucket
                val pFloats = pBucket.floats
                val pMats = pBucket.packedMaterials
                val pTints = pBucket.tints
                val pEmissions = pBucket.emissions
                var writePos = particlesOffset.toInt()
                for (i in 0 until particleCount) {
                    val f = i * GpuParticleBucket.PARTICLE_FLOATS
                    for (k in 0 until GpuParticleBucket.PARTICLE_FLOATS) {
                        target.putFloat(writePos + k * Float.SIZE_BYTES, pFloats[f + k])
                    }
                    target.putInt(writePos + 48, pMats[i])
                    target.putInt(writePos + 52, pTints[i])
                    target.putFloat(writePos + 56, pEmissions[i])
                    target.putInt(writePos + 60, 0)
                    writePos += PARTICLE_BYTES.toInt()
                }
            }
            target.position(totalBytes.toInt())
        }
        check(baseAddress % INPUT_ALIGNMENT == 0L)
        return GpuPoseDispatch(
            placements = if (totalPlacements > 0) baseAddress else 0L,
            shapes = shapesAddress,
            cubePlacements = totalCubes,
            chunks = if (totalChunks > 0) baseAddress + placementsBytes else 0L,
            chunkCount = totalChunks,
            particles = if (particleCount > 0) baseAddress + particlesOffset else 0L,
            particlePositions = if (particlePlan != null && particleCount > 0) positionsAddress + particlePlan.baseVertexOffset else 0L,
            particleRecords = if (particlePlan != null && particleCount > 0) recordsAddress + particlePlan.baseRecordOffset else 0L,
            particleCount = particleCount,
        )
    }

    private fun uploadNewShapes(
        command: VkCommandBuffer,
        newFaces: Int,
        stageToBuffer: (Long, Long, Long, (ByteBuffer) -> Unit) -> Unit,
    ) {
        val neededFaces = shapesFaceCount + newFaces
        if (neededFaces > shapesFaceCapacity) {
            var nextCap = maxOf(INITIAL_SHAPE_FACES, shapesFaceCapacity * 2)
            while (nextCap < neededFaces) nextCap *= 2
            val replacement = DeviceBuffer.createDeviceLocal(
                device, nextCap.toLong() * FACE_BYTES,
                VK.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
                    VK.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                deviceAddress = true,
            )
            val old = shapesBuffer
            if (old != null) {
                if (shapesFaceCount > 0) {
                    MemoryStack.stackPush().use { stack ->
                        val copy = VkBufferCopy.calloc(1, stack)
                        copy[0].srcOffset(0L).dstOffset(0L).size(shapesFaceCount.toLong() * FACE_BYTES)
                        VK.vkCmdCopyBuffer(command, old.handle(), replacement.handle(), copy)
                    }
                }
                retiredBuffers.add(old)
            }
            shapesBuffer = replacement
            shapesAddress = replacement.deviceAddress(device)
            shapesFaceCapacity = nextCap
        }
        val targetHandle = checkNotNull(shapesBuffer).handle()
        val dstOffset = shapesFaceCount.toLong() * FACE_BYTES
        val uploadBytes = newFaces.toLong() * FACE_BYTES
        stageToBuffer(targetHandle, dstOffset, uploadBytes) { target ->
            val ints = target.asIntBuffer()
            for (shape in pendingNewShapes) ints.put(shape.faces)
        }
        shapesFaceCount = neededFaces
        pendingNewShapes.clear()
    }

    fun record(command: VkCommandBuffer, dispatch: GpuPoseDispatch) = MemoryStack.stackPush().use { stack ->
        val push = stack.malloc(PUSH_BYTES)
            .putLong(0, dispatch.placements)
            .putLong(8, dispatch.shapes)
            .putLong(16, dispatch.chunks)
        VK.vkCmdBindPipeline(command, VK.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
        fun dispatchAll(total: Long, mode: Int, itemsPerGroup: Int) {
            push.putInt(24, total.toInt()).putInt(32, mode)
            var first = 0L
            while (first < total) {
                val groups = minOf(maxGroups.toLong(), (total - first + itemsPerGroup - 1) / itemsPerGroup).toInt()
                push.putInt(28, first.toInt())
                VK.vkCmdPushConstants(command, layout, VK.VK_SHADER_STAGE_COMPUTE_BIT, 0, push)
                VK.vkCmdDispatch(command, groups, 1, 1)
                first += groups.toLong() * itemsPerGroup
            }
        }
        if (dispatch.cubePlacements > 0) {
            val total = Math.multiplyExact(dispatch.cubePlacements, GpuPoseShape.MAX_CUBE_FACES).toLong()
            dispatchAll(total, MODE_FACES, WORKGROUP_SIZE)
        }
        if (dispatch.chunkCount > 0) dispatchAll(dispatch.chunkCount.toLong(), MODE_CHUNKS, 1)
        if (dispatch.particleCount > 0) {
            push.putLong(0, dispatch.particles)
                .putLong(8, dispatch.particlePositions)
                .putLong(16, dispatch.particleRecords)
            dispatchAll(dispatch.particleCount.toLong(), MODE_PARTICLES, WORKGROUP_SIZE)
        }
    }

    fun afterDispatches(command: VkCommandBuffer) = GpuBarriers.memory(command,
        VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK.VK_ACCESS_SHADER_WRITE_BIT, VK.VK_ACCESS_SHADER_READ_BIT)

    private fun createLayout(): Long = MemoryStack.stackPush().use { stack ->
        val range = VkPushConstantRange.calloc(1, stack)
            .stageFlags(VK.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES)
        val info = VkPipelineLayoutCreateInfo.calloc(stack).sType(VK.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
            .pPushConstantRanges(range)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK.vkCreatePipelineLayout(device, info, null, handle), "vkCreatePipelineLayout(gpu pose)")
        handle[0]
    }

    private fun createPipeline(): Long = MemoryStack.stackPush().use { stack ->
        val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(SHADER)) { "Missing $SHADER" }
            .use { it.readAllBytes() }
        val code = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        val shader = try {
            val info = VkShaderModuleCreateInfo.calloc(stack).sType(VK.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                .pCode(code)
            val handle = stack.mallocLong(1)
            VulkanMemory.checkVk(VK.vkCreateShaderModule(device, info, null, handle), "vkCreateShaderModule(gpu pose)")
            handle[0]
        } finally {
            MemoryUtil.memFree(code)
        }
        try {
            val info = VkComputePipelineCreateInfo.calloc(1, stack)
            info[0].sType(VK.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                .layout(layout)
            info[0].stage().sType(VK.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK.VK_SHADER_STAGE_COMPUTE_BIT).module(shader).pName(stack.UTF8("main"))
            val handle = stack.mallocLong(1)
            VulkanMemory.checkVk(VK.vkCreateComputePipelines(device, VK.VK_NULL_HANDLE, info, null, handle),
                "vkCreateComputePipelines(gpu pose)")
            handle[0]
        } finally {
            VK.vkDestroyShaderModule(device, shader, null)
        }
    }

    override fun close() {
        retiredBuffers.forEach(DeviceBuffer::close)
        retiredBuffers.clear()
        shapesBuffer?.close()
        shapesBuffer = null
        shapeFirstFace.clear()
        shapesFaceCapacity = 0
        shapesFaceCount = 0
        VK.vkDestroyPipeline(device, pipeline, null)
        VK.vkDestroyPipelineLayout(device, layout, null)
    }

    companion object {
        const val INPUT_ALIGNMENT = 16L
        private const val PLACEMENT_BYTES = 88L
        private const val CHUNK_BYTES = 8L
        private const val PARTICLE_BYTES = 64L
        private const val PARTICLE_ALIGNMENT = 16L
        private const val FACE_BYTES = GpuPoseShape.FACE_WORDS.toLong() * Int.SIZE_BYTES
        private const val INITIAL_SHAPE_FACES = 4096
        private const val PUSH_BYTES = 36
        private const val WORKGROUP_SIZE = 64
        private const val MODE_FACES = 0
        private const val MODE_CHUNKS = 1
        private const val MODE_PARTICLES = 2
        private const val TRIANGLE_VERTEX_BYTES = TerrainLayout.VERTEX_BYTES * TerrainLayout.VERTICES_PER_TRIANGLE
        private const val SHADER = "assets/lumina/shaders/gpu_pose.spv"
    }
}
