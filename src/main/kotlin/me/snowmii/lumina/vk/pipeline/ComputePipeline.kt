package me.snowmii.lumina.vk.pipeline

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import java.util.concurrent.ConcurrentHashMap

val PIPELINE_STATS = java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")

/**
 * One compute shader and its compiled variants, one per value of specialization constant 0.
 * A layout and cache passed in belong to the caller; [withPushConstants] makes a pipeline that owns its layout.
 */
class ComputePipeline private constructor(
    private val context: VulkanContext,
    private val name: String,
    val layout: Long,
    private val cache: Long,
    private val ownsLayout: Boolean,
) : AutoCloseable {
    constructor(context: VulkanContext, name: String, layout: Long, cache: Long) :
        this(context, name, layout, cache, false)

    private val device = context.requireVkDevice()
    private var module = ShaderModule(context, readShader(name))
    private val variants = ConcurrentHashMap<Int, Long>()

    init {
        try {
            compile(0)
        } catch (failure: Throwable) {
            module.close()
            throw failure
        }
    }

    fun isCompiled(spec: Int): Boolean = variants.containsKey(spec)

    /** Thread-safe: concurrent callers for one spec wait for a single build. */
    fun compile(spec: Int): Long = variants.computeIfAbsent(spec) { build(module, it) }

    fun bind(commandBuffer: VkCommandBuffer, spec: Int = 0) =
        VK10.vkCmdBindPipeline(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, compile(spec))

    fun reload(spirv: ByteArray) {
        val replacement = ShaderModule(context, spirv)
        val rebuilt = HashMap<Int, Long>(variants.size)
        try {
            for (spec in variants.keys) rebuilt[spec] = build(replacement, spec)
        } catch (failure: Throwable) {
            rebuilt.values.forEach { VK10.vkDestroyPipeline(device, it, null) }
            replacement.close()
            throw failure
        }
        val retiredModule = module
        val retiredVariants = variants.values.toList()
        module = replacement
        variants.clear()
        variants.putAll(rebuilt)
        context.retire(context.lastSubmittedToken()) {
            retiredVariants.forEach { VK10.vkDestroyPipeline(device, it, null) }
            retiredModule.close()
        }
    }

    private fun build(shader: ShaderModule, specValue: Int): Long = MemoryStack.stackPush().use { stack ->
        val specEntry = VkSpecializationMapEntry.calloc(1, stack).constantID(0).offset(0).size(4)
        val info = VkComputePipelineCreateInfo.calloc(1, stack)
        info[0].sType(VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
        info[0].stage()
            .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
            .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
            .module(shader.handle)
            .pName(stack.UTF8("main"))
            .pSpecializationInfo(
                VkSpecializationInfo.calloc(stack).pMapEntries(specEntry)
                    .pData(stack.malloc(4).putInt(0, specValue)),
            )
        if (PIPELINE_STATS) info[0].flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(
            VK10.vkCreateComputePipelines(device, cache, info, null, handle),
            "vkCreateComputePipelines($name)",
        )
        if (PIPELINE_STATS) logPipelineStatistics(handle[0], specValue)
        handle[0]
    }

    private fun logPipelineStatistics(pipeline: Long, specValue: Int) = MemoryStack.stackPush().use { stack ->
        val info = VkPipelineInfoKHR.calloc(stack).sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR)
            .pipeline(pipeline)
        val count = stack.mallocInt(1)
        KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(device, info, count, null)
        for (executable in 0..<count.get(0)) {
            val exec = VkPipelineExecutableInfoKHR.calloc(stack)
                .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INFO_KHR)
                .pipeline(pipeline).executableIndex(executable)
            val statCount = stack.mallocInt(1)
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, null)
            val stats = VkPipelineExecutableStatisticKHR.calloc(statCount.get(0), stack)
            stats.forEach { it.sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR) }
            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, stats)
            val text = stats.joinToString(", ") { s ->
                val value = when (s.format()) {
                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR -> s.value().b32()
                        .toString()

                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR -> s.value().i64()
                        .toString()

                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR -> s.value().u64()
                        .toString()

                    else -> s.value().f64().toString()
                }
                "${s.nameString()}=$value"
            }
            org.slf4j.LoggerFactory.getLogger("lumina-pipeline")
                .info("{} spec {} executable {}: {}", name, specValue, executable, text)
        }
    }

    override fun close() {
        variants.values.forEach { VK10.vkDestroyPipeline(device, it, null) }
        variants.clear()
        module.close()
        if (ownsLayout) VK10.vkDestroyPipelineLayout(device, layout, null)
    }

    companion object {
        fun withPushConstants(context: VulkanContext, name: String, pushBytes: Int): ComputePipeline {
            val layout = context.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, pushBytes)
            return try {
                ComputePipeline(context, name, layout, VK10.VK_NULL_HANDLE, true)
            } catch (failure: Throwable) {
                VK10.vkDestroyPipelineLayout(context.requireVkDevice(), layout, null)
                throw failure
            }
        }
    }
}
