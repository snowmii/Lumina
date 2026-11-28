package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.GpuPosePlacement
import me.snowmii.lumina.engine.geometry.GpuPoseShape
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10 as VK
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import java.nio.ByteBuffer
import java.util.IdentityHashMap

internal data class GpuPoseDestination(val placement: GpuPosePlacement, val vertexOffset: Long, val recordOffset: Long)

internal data class GpuPoseDispatch(val placements: Long, val shapes: Long, val invocations: Int)

internal class GpuPoseExpander(context: VulkanContext) : AutoCloseable {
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

    fun stage(
        destinations: List<GpuPoseDestination>, origin: Long, positionsAddress: Long, recordsAddress: Long,
        upload: (Long, (ByteBuffer) -> Unit) -> Long,
    ): GpuPoseDispatch {
        require(destinations.isNotEmpty())
        val indices = IdentityHashMap<GpuPoseShape, Int>()
        val shapes = ArrayList<GpuPoseShape>()
        var faceCount = 0
        for (destination in destinations) {
            val shape = destination.placement.shape
            if (!indices.containsKey(shape)) {
                indices[shape] = faceCount
                shapes.add(shape)
                faceCount = Math.addExact(faceCount, shape.faceCount)
            }
        }
        val placementsBytes = destinations.size.toLong() * PLACEMENT_BYTES
        val totalBytes = placementsBytes + faceCount.toLong() * GpuPoseShape.FACE_WORDS * Int.SIZE_BYTES
        val originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        val originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        val originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
        val address = upload(totalBytes) { target ->
            for ((placement, vertexOffset, recordOffset) in destinations) {
                for (value in placement.transform) target.putFloat(value)
                target.putFloat((placement.ownerX - originX).toFloat())
                target.putFloat((placement.ownerY - originY).toFloat())
                target.putFloat((placement.ownerZ - originZ).toFloat())
                target.putInt(placement.tint)
                target.putInt(indices.getValue(placement.shape))
                target.putInt(placement.shape.faceCount or (placement.material.triangleLayer shl Short.SIZE_BITS))
                val material = placement.material
                val flags = material.flags or if (material.grayscale) TerrainLayout.GRAYSCALE_TEXTURE_FLAG else 0
                target.putInt((material.textureIndex and DirectFeatureSink.MATERIAL_INDEX_MASK) or
                    (flags shl DirectFeatureSink.MATERIAL_FLAGS_SHIFT))
                target.putFloat(placement.emission)
                target.putLong(positionsAddress + vertexOffset)
                target.putLong(recordsAddress + recordOffset)
            }
            for (shape in shapes) for (word in shape.faces) target.putInt(word)
        }
        check(address % INPUT_ALIGNMENT == 0L)
        return GpuPoseDispatch(address, address + placementsBytes,
            Math.multiplyExact(destinations.size, GpuPoseShape.MAX_FACES))
    }

    fun record(command: VkCommandBuffer, dispatch: GpuPoseDispatch) = MemoryStack.stackPush().use { stack ->
        val push = stack.malloc(PUSH_BYTES)
            .putLong(0, dispatch.placements)
            .putLong(Long.SIZE_BYTES, dispatch.shapes)
            .putInt(2 * Long.SIZE_BYTES, dispatch.invocations)
        VK.vkCmdBindPipeline(command, VK.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
        var first = 0L
        val total = dispatch.invocations.toLong()
        while (first < total) {
            val groups = minOf(maxGroups.toLong(), (total - first + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE).toInt()
            push.putInt(2 * Long.SIZE_BYTES + Int.SIZE_BYTES, first.toInt())
            VK.vkCmdPushConstants(command, layout, VK.VK_SHADER_STAGE_COMPUTE_BIT, 0, push)
            VK.vkCmdDispatch(command, groups, 1, 1)
            first += groups.toLong() * WORKGROUP_SIZE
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
            val info = VkComputePipelineCreateInfo.calloc(1, stack).sType(VK.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                .layout(layout)
            info.stage().sType(VK.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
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
        VK.vkDestroyPipeline(device, pipeline, null)
        VK.vkDestroyPipelineLayout(device, layout, null)
    }

    companion object {
        const val INPUT_ALIGNMENT = 16L
        private const val PLACEMENT_BYTES = 96L
        private const val PUSH_BYTES = 24
        private const val WORKGROUP_SIZE = 64
        private const val SHADER = "assets/lumina/shaders/gpu_pose.spv"
    }
}
