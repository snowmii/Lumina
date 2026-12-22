package me.snowmii.lumina.engine.material

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DielectricMathVulkanTest {
    private data class Case(
        val dx: Float, val dy: Float, val dz: Float, val glassIor: Float = 1.5f,
        val nx: Float = 0f, val ny: Float = 0f, val nz: Float = 1f,
        val r: Float = 1f, val g: Float = 1f, val b: Float = 1f, val alpha: Float = 0f,
        val dist: Float = 1f,
        val flags: Int = 0,
    )

    private data class Result(
        val rx: Float, val ry: Float, val rz: Float, val reflectance: Float,
        val n1: Float, val n2: Float, val radianceScale: Float, val totalInternal: Boolean,
        val br: Float, val bg: Float, val bb: Float, val stepZ: Float,
    )

    @Test
    fun fresnelSnellTirBeerLambertAndCoincidentStepMatchPhysics() {
        val angle30 = Math.toRadians(30.0)
        val glassBelowCritical = Math.toRadians(40.0)
        val glassAboveCritical = Math.toRadians(45.0)
        val waterBelowCritical = Math.toRadians(45.0)
        val waterAboveCritical = Math.toRadians(52.0)

        val sinEnter = sin(angle30).toFloat()
        val cosEnter = cos(angle30).toFloat()
        val sinInside = sinEnter / 1.5f
        val cosInside = sqrt(1f - sinInside * sinInside)

        val cases = listOf(
            Case(0f, 0f, -1f, alpha = 0f),
            Case(0f, 0f, -1f, flags = FLAG_PANE),
            Case(sinEnter, 0f, -cosEnter),
            Case(sinInside, 0f, -cosInside, flags = FLAG_BACK or FLAG_EXITED_TO_AIR),
            Case(sin(glassBelowCritical).toFloat(), 0f, -cos(glassBelowCritical).toFloat(), flags = FLAG_BACK),
            Case(sin(glassAboveCritical).toFloat(), 0f, -cos(glassAboveCritical).toFloat(), flags = FLAG_BACK),
            Case(sin(waterBelowCritical).toFloat(), 0f, -cos(waterBelowCritical).toFloat(), flags = FLAG_WATER or FLAG_BACK),
            Case(sin(waterAboveCritical).toFloat(), 0f, -cos(waterAboveCritical).toFloat(), flags = FLAG_WATER or FLAG_BACK),
            Case(0f, 0f, -1f, flags = FLAG_SUBMERGED),
            Case(0f, 0f, -1f, r = 0.8f, g = 0.2f, b = 0.5f, alpha = 0.5f, dist = 2.0f),
        )

        val results = runOnGpu(cases)

        assertEquals(0.04f, results[0].reflectance, 1e-4f)
        assertEquals(1f / 2.25f, results[0].radianceScale, 1e-4f)
        assertFalse(results[0].totalInternal)
        assertEquals(1f, results[0].br, 1e-5f)
        assertTrue(results[0].stepZ < 0f)

        assertEquals(2f * 0.04f / 1.04f, results[1].reflectance, 1e-4f)
        assertEquals(1f, results[1].radianceScale, 1e-5f)
        assertEquals(-1f, results[1].rz, 1e-5f)

        assertEquals(sinInside, results[2].rx, 1e-4f)
        assertEquals(-cosInside, results[2].rz, 1e-4f)
        assertEquals(sinEnter, results[3].rx, 1e-4f)
        assertEquals(-cosEnter, results[3].rz, 1e-4f)
        assertEquals(1f, results[2].radianceScale * results[3].radianceScale, 1e-4f)
        assertTrue(results[3].stepZ > 0f)

        assertFalse(results[4].totalInternal)
        assertTrue(results[5].totalInternal)
        assertEquals(1f, results[5].reflectance, 1e-5f)

        assertFalse(results[6].totalInternal)
        assertEquals(WATER_IOR * WATER_IOR, results[6].radianceScale, 1e-4f)
        assertTrue(results[7].totalInternal)
        assertEquals(1f, results[7].reflectance, 1e-5f)

        assertEquals(WATER_IOR, results[8].n1, 1e-5f)
        assertEquals(1.5f, results[8].n2, 1e-5f)

        assertEquals(0.8f.pow(1.0f), results[9].br, 1e-4f)
        assertEquals(0.2f.pow(1.0f), results[9].bg, 1e-4f)
        assertEquals(0.5f.pow(1.0f), results[9].bb, 1e-4f)
    }

    @Test
    fun rewriteProductionShadersCreateValidVulkanModules() {
        val resources = listOf(
            "assets/lumina/shaders/path_camera.spv",
            "assets/lumina/shaders/path_primary.spv",
            "assets/lumina/shaders/path_bounce_rgen.spv",
            "assets/lumina/shaders/world_grid_resolve.spv",
            "assets/lumina/shaders/irradiance_cache_update.spv",
        )
        withTestGpu { gpu ->
            val device = gpu.device
            MemoryStack.stackPush().use { stack ->
                val out = stack.mallocLong(1)
                for (path in resources) {
                    val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(path)) {
                        "Missing compiled shader resource: $path"
                    }.use { it.readBytes() }
                    assertTrue(bytes.size >= 20 && bytes.size % 4 == 0, "Invalid SPIR-V size for $path")
                    val nativeBuf = MemoryUtil.memAlloc(bytes.size)
                    try {
                        nativeBuf.put(bytes).flip()
                        val info = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(nativeBuf)
                        assertEquals(VK_SUCCESS, vkCreateShaderModule(device, info, null, out), "Failed module: $path")
                        vkDestroyShaderModule(device, out[0], null)
                    } finally {
                        MemoryUtil.memFree(nativeBuf)
                    }
                }
            }
        }
    }

    private fun runOnGpu(cases: List<Case>): List<Result> {
        val spirv = checkNotNull(javaClass.classLoader.getResourceAsStream("dielectric_math_test.spv")) {
            "Missing compiled dielectric_math_test.spv test resource"
        }.use { it.readBytes() }

        val out = ArrayList<Result>(cases.size)
        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val caseBytes = cases.size * 64L
                val resultBytes = cases.size * 48L
                val caseBuffer = DeviceBuffer.createHostVisible(device, caseBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                val resultBuffer = DeviceBuffer.createHostVisible(device, resultBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                cleanup.addFirst { caseBuffer.close() }
                cleanup.addFirst { resultBuffer.close() }

                val hostCases = MemoryUtil.memAlloc(caseBytes.toInt()).order(ByteOrder.nativeOrder())
                try {
                    for (c in cases) {
                        hostCases.putFloat(c.dx).putFloat(c.dy).putFloat(c.dz).putFloat(c.glassIor)
                        hostCases.putFloat(c.nx).putFloat(c.ny).putFloat(c.nz).putFloat(0f)
                        hostCases.putFloat(c.r).putFloat(c.g).putFloat(c.b).putFloat(c.alpha)
                        hostCases.putFloat(c.dist).putInt(c.flags).putFloat(0f).putFloat(0f)
                    }
                    hostCases.flip()
                    caseBuffer.write(hostCases)
                } finally {
                    MemoryUtil.memFree(hostCases)
                }

                val bindings = VkDescriptorSetLayoutBinding.calloc(2, stack)
                bindings[0].binding(0).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                bindings[1].binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                val dslInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).`sType$Default`().pBindings(bindings)
                assertEquals(VK_SUCCESS, vkCreateDescriptorSetLayout(device, dslInfo, null, handle))
                val setLayout = handle[0]
                cleanup.addFirst { vkDestroyDescriptorSetLayout(device, setLayout, null) }

                val poolSizes = VkDescriptorPoolSize.calloc(1, stack)
                poolSizes[0].type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(2)
                val poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).`sType$Default`().maxSets(1).pPoolSizes(poolSizes)
                assertEquals(VK_SUCCESS, vkCreateDescriptorPool(device, poolInfo, null, handle))
                val descPool = handle[0]
                cleanup.addFirst { vkDestroyDescriptorPool(device, descPool, null) }

                val allocSetInfo = VkDescriptorSetAllocateInfo.calloc(stack).`sType$Default`()
                    .descriptorPool(descPool).pSetLayouts(stack.longs(setLayout))
                assertEquals(VK_SUCCESS, vkAllocateDescriptorSets(device, allocSetInfo, handle))
                val descSet = handle[0]

                val buf0 = VkDescriptorBufferInfo.calloc(1, stack).buffer(caseBuffer.handle()).range(caseBytes)
                val buf1 = VkDescriptorBufferInfo.calloc(1, stack).buffer(resultBuffer.handle()).range(resultBytes)
                val writes = org.lwjgl.vulkan.VkWriteDescriptorSet.calloc(2, stack)
                writes[0].`sType$Default`().dstSet(descSet).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(buf0)
                writes[1].`sType$Default`().dstSet(descSet).dstBinding(1).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(buf1)
                vkUpdateDescriptorSets(device, writes, null)

                val pipeLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).`sType$Default`()
                    .pSetLayouts(stack.longs(setLayout))
                assertEquals(VK_SUCCESS, vkCreatePipelineLayout(device, pipeLayoutInfo, null, handle))
                val pipeLayout = handle[0]
                cleanup.addFirst { vkDestroyPipelineLayout(device, pipeLayout, null) }

                val codeBuf = MemoryUtil.memAlloc(spirv.size)
                val shaderModule = try {
                    codeBuf.put(spirv).flip()
                    val modInfo = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(codeBuf)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, modInfo, null, handle))
                    handle[0]
                } finally {
                    MemoryUtil.memFree(codeBuf)
                }
                cleanup.addFirst { vkDestroyShaderModule(device, shaderModule, null) }

                val stage = VkPipelineShaderStageCreateInfo.calloc(stack).`sType$Default`()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main"))
                val pipeInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                pipeInfo[0].`sType$Default`().stage(stage).layout(pipeLayout)
                assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, VK_NULL_HANDLE, pipeInfo, null, handle))
                val pipeline = handle[0]
                cleanup.addFirst { vkDestroyPipeline(device, pipeline, null) }

                val cmd = gpu.context.allocateRecordingCommandBuffer()
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(descSet), null)
                vkCmdDispatch(cmd, cases.size, 1, 1)
                val memBar = VkMemoryBarrier.calloc(1, stack).`sType$Default`()
                    .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(
                    cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, memBar, null, null,
                )
                gpu.context.enqueueOnEngineEncoder(cmd)

                val readBuf = MemoryUtil.memAlloc(resultBytes.toInt()).order(ByteOrder.nativeOrder())
                try {
                    resultBuffer.read(readBuf)
                    readBuf.rewind()
                    repeat(cases.size) {
                        out += Result(
                            rx = readBuf.getFloat(),
                            ry = readBuf.getFloat(),
                            rz = readBuf.getFloat(),
                            reflectance = readBuf.getFloat(),
                            n1 = readBuf.getFloat(),
                            n2 = readBuf.getFloat(),
                            radianceScale = readBuf.getFloat(),
                            totalInternal = readBuf.getFloat() > 0.5f,
                            br = readBuf.getFloat(),
                            bg = readBuf.getFloat(),
                            bb = readBuf.getFloat(),
                            stepZ = readBuf.getFloat(),
                        )
                    }
                } finally {
                    MemoryUtil.memFree(readBuf)
                }
            }
        }
        return out
    }

    private companion object {
        const val WATER_IOR = 1f + 2f * 21f / 127f
        const val FLAG_WATER = 1
        const val FLAG_BACK = 2
        const val FLAG_SUBMERGED = 4
        const val FLAG_PANE = 8
        const val FLAG_EXITED_TO_AIR = 16
    }
}
