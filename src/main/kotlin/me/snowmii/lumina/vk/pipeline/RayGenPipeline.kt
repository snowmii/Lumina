package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR

internal class RayGenPipeline(
    context: VulkanContext,
    bindings: List<Int>,
    bindingTypes: List<Int>,
    textureLayout: Long,
) : AutoCloseable {
    class Program(
        val pipeline: Long,
        val sbt: DeviceBuffer,
        val rayGenAddress: Long,
        val rayGenSize: Long,
    )

    private val device = context.requireVkDevice()
    private val handleSize: Int
    val maxDispatchWidth: Long
    private val handleAlignment: Int
    private val baseAlignment: Int
    private val descriptorSetLayout: Long
    val layout: Long
    private val pipelineCache: Long

    init {
        MemoryStack.stackPush().use { stack ->
            val rtProps = VkPhysicalDeviceRayTracingPipelinePropertiesKHR.calloc(stack)
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR)
            val props = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(rtProps.address())
            VK11.vkGetPhysicalDeviceProperties2(context.requireVkPhysicalDevice(), props)
            handleSize = rtProps.shaderGroupHandleSize()
            handleAlignment = rtProps.shaderGroupHandleAlignment()
            baseAlignment = rtProps.shaderGroupBaseAlignment()
            val limits = props.properties().limits()
            maxDispatchWidth = minOf(
                Integer.toUnsignedLong(rtProps.maxRayDispatchInvocationCount()),
                Integer.toUnsignedLong(limits.maxComputeWorkGroupCount(0)) *
                    Integer.toUnsignedLong(limits.maxComputeWorkGroupSize(0)),
            )
        }
        val cache = createPipelineCache(device)
        var setLayout = VK10.VK_NULL_HANDLE
        try {
            setLayout = createPushDescriptorSetLayout(
                device, KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR,
                bindings, bindingTypes,
            )
            layout = createPipelineLayout(
                device, KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR, Int.SIZE_BYTES,
                setLayout, textureLayout,
            )
        } catch (failure: Throwable) {
            VK10.vkDestroyDescriptorSetLayout(device, setLayout, null)
            VK10.vkDestroyPipelineCache(device, cache, null)
            throw failure
        }
        pipelineCache = cache
        descriptorSetLayout = setLayout
    }

    fun createModule(spirv: ByteArray): Long = createShaderModule(device, spirv)

    fun destroyModule(module: Long) = VK10.vkDestroyShaderModule(device, module, null)

    fun traceIndirect(commandBuffer: VkCommandBuffer, program: Program, indirectDeviceAddress: Long, phase: Int) {
        VK10.vkCmdBindPipeline(
            commandBuffer,
            BIND_POINT,
            program.pipeline,
        )
        MemoryStack.stackPush().use { stack ->
            VK10.vkCmdPushConstants(
                commandBuffer, layout, KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR, 0, stack.ints(phase),
            )
            val rayGen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                .deviceAddress(program.rayGenAddress)
                .stride(program.rayGenSize)
                .size(program.rayGenSize)
            val empty = VkStridedDeviceAddressRegionKHR.calloc(stack)
            KHRRayTracingPipeline.vkCmdTraceRaysIndirectKHR(
                commandBuffer, rayGen, empty, empty, empty, indirectDeviceAddress,
            )
        }
    }

    fun build(module: Long, specValue: Int): Program {
        val pipeline = createPipeline(module, specValue)
        return try {
            withBindingTable(pipeline)
        } catch (failure: Throwable) {
            VK10.vkDestroyPipeline(device, pipeline, null)
            throw failure
        }
    }

    private fun createPipeline(module: Long, specValue: Int): Long =
        MemoryStack.stackPush().use { stack ->
            val specEntry = VkSpecializationMapEntry.calloc(1, stack)
                .constantID(0).offset(0).size(Int.SIZE_BYTES.toLong())
            val specInfo = VkSpecializationInfo.calloc(stack)
                .pMapEntries(specEntry)
                .pData(stack.malloc(Int.SIZE_BYTES).putInt(0, specValue))

            val stages = VkPipelineShaderStageCreateInfo.calloc(1, stack)
            stages[0]
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                .module(module)
                .pName(stack.ASCII("main"))
                .pSpecializationInfo(specInfo)

            val groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(1, stack)
            groups[0]
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                .type(KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                .generalShader(0)
                .closestHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                .anyHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                .intersectionShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)

            val createInfo = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack)
            createInfo[0]
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR)
                .pStages(stages)
                .pGroups(groups)
                .maxPipelineRayRecursionDepth(0)
                .layout(layout)
            if (PIPELINE_STATS) {
                createInfo[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
            }

            val handle = stack.mallocLong(1)
            VulkanMemory.checkVk(
                KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(
                    device, 0L, pipelineCache, createInfo, null, handle,
                ),
                "vkCreateRayTracingPipelinesKHR",
            )
            handle[0]
        }

    private fun withBindingTable(pipeline: Long): Program {
        val rayGenBlock = alignUp(alignUp(handleSize.toLong(), handleAlignment.toLong()), baseAlignment.toLong())
        val table = DeviceBuffer.createHostVisible(
            device,
            rayGenBlock + baseAlignment,
            KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
            deviceAddress = true,
        )
        try {
            MemoryStack.stackPush().use { stack ->
                val handles = stack.malloc(handleSize)
                VulkanMemory.checkVk(
                    KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR(device, pipeline, 0, 1, handles),
                    "vkGetRayTracingShaderGroupHandlesKHR",
                )
                val rawAddress = table.deviceAddress(device)
                val alignedAddress = alignUp(rawAddress, baseAlignment.toLong())
                val dst = table.mappedAddress() + (alignedAddress - rawAddress)
                MemoryUtil.memSet(dst, 0, rayGenBlock)
                MemoryUtil.memCopy(MemoryUtil.memAddress(handles), dst, handleSize.toLong())
                return Program(pipeline, table, alignedAddress, rayGenBlock)
            }
        } catch (failure: Throwable) {
            table.close()
            throw failure
        }
    }

    fun destroy(program: Program) {
        VK10.vkDestroyPipeline(device, program.pipeline, null)
        program.sbt.close()
    }

    override fun close() {
        VK10.vkDestroyPipelineLayout(device, layout, null)
        VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        VK10.vkDestroyPipelineCache(device, pipelineCache, null)
    }

    companion object {
        const val BIND_POINT = KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR

        private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) / alignment * alignment
    }
}
