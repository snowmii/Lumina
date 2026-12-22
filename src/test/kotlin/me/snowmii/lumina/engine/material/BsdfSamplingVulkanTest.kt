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
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BsdfSamplingVulkanTest {
    private data class Case(
        val ar: Float, val ag: Float, val ab: Float, val diffWeight: Float = 1f,
        val f0r: Float = 0f, val f0g: Float = 0f, val f0b: Float = 0f, val roughness: Float = 1f,
        val vx: Float = 0.5f, val vy: Float = 0.8660254f, val vz: Float = 0f, val trans: Float = 0f,
        val diffRem: Int = 4, val bounceRem: Int = 4, val samples: Int = 4096, val seed: Int = 1,
        val packCode: Int = -1,
    )

    private data class Result(
        val fr: Float, val fg: Float, val fb: Float, val maxPdfErr: Float,
        val backFrac: Float, val rrR: Float, val rrG: Float, val rrB: Float,
        val deltaFrac: Float, val invalidHits: Float,
    )

    @Test
    fun bsdfSamplingConservesEnergyMatchesPdfAndKeepsRouletteUnbiased() {
        val cases = listOf(
            Case(1f, 1f, 1f, f0r = 0f, f0g = 0f, f0b = 0f, roughness = 1f, seed = 1),
            Case(1f, 1f, 1f, f0r = 0f, f0g = 0f, f0b = 0f, roughness = 1f, trans = 1f, seed = 2),
            Case(1f, 1f, 1f, f0r = 0.04f, f0g = 0.04f, f0b = 0.04f, roughness = 0.16f, seed = 3),
            Case(1f, 1f, 1f, f0r = 0.04f, f0g = 0.04f, f0b = 0.04f, roughness = 0.16f, trans = 1f, seed = 5),
            Case(0f, 0f, 0f, diffWeight = 0f, f0r = 1f, f0g = 1f, f0b = 1f, roughness = 0.25f, seed = 7),
            Case(0f, 0f, 0f, diffWeight = 0f, f0r = 0.9f, f0g = 0.7f, f0b = 0.5f, roughness = 0f, seed = 9),
            Case(1f, 1f, 1f, f0r = 0.2f, f0g = 0.2f, f0b = 0.2f, roughness = 0.16f, diffRem = 0, bounceRem = 2, seed = 10),
            Case(1f, 1f, 1f, f0r = 0.04f, f0g = 0.04f, f0b = 0.04f, roughness = 0.8f, diffRem = 0, bounceRem = 2, seed = 11),
        )

        val results = runOnGpu(cases)

        for ((index, r) in results.withIndex()) {
            assertEquals(0f, r.invalidHits, "Case $index produced NaN/Inf weights")
        }

        assertEquals(1f, results[0].fr, 0.03f)
        assertEquals(0f, results[0].backFrac, 1e-6f)
        assertTrue(results[0].maxPdfErr < 1e-3f, "Lambertian PDF mismatch: ${results[0].maxPdfErr}")

        assertEquals(1f, results[1].fr, 0.03f)
        assertEquals(0.5f, results[1].backFrac, 0.04f)
        assertTrue(results[1].maxPdfErr < 1e-3f, "Thin-sheet PDF mismatch: ${results[1].maxPdfErr}")

        assertTrue(results[2].fr in 0.75f..1.03f, "Glossy dielectric furnace: ${results[2].fr}")
        assertTrue(results[2].maxPdfErr < 1e-3f, "Glossy dielectric PDF mismatch: ${results[2].maxPdfErr}")

        assertTrue(results[3].fr in 0.75f..1.03f, "Glossy thin-sheet furnace: ${results[3].fr}")
        assertTrue(results[3].backFrac > 0.2f, "Glossy thin-sheet back fraction too low: ${results[3].backFrac}")
        assertTrue(results[3].maxPdfErr < 1e-3f, "Glossy thin-sheet PDF mismatch: ${results[3].maxPdfErr}")

        assertTrue(results[4].fr in 0.55f..1.03f, "Rough metal furnace: ${results[4].fr}")
        assertTrue(results[4].maxPdfErr < 1e-3f, "Rough metal PDF mismatch: ${results[4].maxPdfErr}")

        val nDotV = 0.8660254f / sqrt(0.5f * 0.5f + 0.8660254f * 0.8660254f)
        val fresnelTerm = (1f - nDotV).pow(5)
        assertEquals(1f, results[5].deltaFrac, 1e-6f)
        assertEquals(0.9f + 0.1f * fresnelTerm, results[5].fr, 1e-4f)
        assertEquals(0.7f + 0.3f * fresnelTerm, results[5].fg, 1e-4f)
        assertEquals(0.5f + 0.5f * fresnelTerm, results[5].fb, 1e-4f)

        assertTrue(results[6].maxPdfErr < 1e-3f, "Specular-only PDF mismatch: ${results[6].maxPdfErr}")
        assertTrue(results[6].fr in 0.05f..0.4f, "Specular-only furnace: ${results[6].fr}")
        assertEquals(0f, results[7].fr, 1e-6f, "Matte rough specular should stop when diffuse budget is exhausted")

        assertEquals(0.3f, results[0].rrR, 0.025f)
        assertEquals(0.2f, results[0].rrG, 0.02f)
        assertEquals(0.1f, results[0].rrB, 0.015f)
        assertEquals(0.3f, results[1].rrR, 1e-5f)
        assertEquals(0.2f, results[1].rrG, 1e-5f)
        assertEquals(0.1f, results[1].rrB, 1e-5f)
    }

    @Test
    fun shinyPackTexturesReflectInTheirOwnColour() {
        val gold = Case(0.77f, 0.53f, 0.04f, roughness = 0f)
        val (bell, metal, named, lacquer) = runOnGpu(listOf(228, 255, 230, 61).map { gold.copy(packCode = it, samples = 16384) })
        for (r in listOf(bell, metal, named)) assertTrue(r.fb < 0.15f * r.fr, "Lost its colour: ${r.fr} ${r.fg} ${r.fb}")
        assertTrue(bell.fr in 0.9f * metal.fr..metal.fr, "Nearly metallic should look like metal: ${bell.fr} vs ${metal.fr}")
        assertTrue(lacquer.fb > 0.2f, "A dielectric reflects white: ${lacquer.fb}")
    }

    private fun runOnGpu(cases: List<Case>): List<Result> {
        val spirv = checkNotNull(javaClass.classLoader.getResourceAsStream("bsdf_sampling_test.spv")) {
            "Missing compiled bsdf_sampling_test.spv test resource"
        }.use { it.readBytes() }

        val out = ArrayList<Result>(cases.size)
        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val caseBytes = cases.size * 80L
                val resultBytes = cases.size * 48L
                val caseBuffer = DeviceBuffer.createHostVisible(device, caseBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                val resultBuffer = DeviceBuffer.createHostVisible(device, resultBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                cleanup.addFirst { caseBuffer.close() }
                cleanup.addFirst { resultBuffer.close() }

                val hostCases = MemoryUtil.memAlloc(caseBytes.toInt()).order(ByteOrder.nativeOrder())
                try {
                    for (c in cases) {
                        hostCases.putFloat(c.ar).putFloat(c.ag).putFloat(c.ab).putFloat(c.diffWeight)
                        hostCases.putFloat(c.f0r).putFloat(c.f0g).putFloat(c.f0b).putFloat(c.roughness)
                        hostCases.putFloat(c.vx).putFloat(c.vy).putFloat(c.vz).putFloat(c.trans)
                        hostCases.putInt(c.diffRem).putInt(c.bounceRem).putInt(c.samples).putInt(c.seed)
                        hostCases.putInt(c.packCode).putInt(0).putInt(0).putInt(0)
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
                val writes = VkWriteDescriptorSet.calloc(2, stack)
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

                val stage = VkPipelineShaderStageCreateInfo.calloc(1, stack)
                stage[0].`sType$Default`().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule)
                    .pName(stack.UTF8("main"))
                val pipeInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                pipeInfo[0].`sType$Default`().stage(stage[0]).layout(pipeLayout)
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
                            fr = readBuf.getFloat(),
                            fg = readBuf.getFloat(),
                            fb = readBuf.getFloat(),
                            maxPdfErr = readBuf.getFloat(),
                            backFrac = readBuf.getFloat(),
                            rrR = readBuf.getFloat(),
                            rrG = readBuf.getFloat(),
                            rrB = readBuf.getFloat(),
                            deltaFrac = readBuf.getFloat(),
                            invalidHits = readBuf.getFloat(),
                        )
                        readBuf.getFloat()
                        readBuf.getFloat()
                    }
                } finally {
                    MemoryUtil.memFree(readBuf)
                }
            }
        }
        return out
    }
}
