package me.snowmii.lumina.engine.material

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReliefMarchVulkanTest {
    private data class Case(
        val matOriginX: Int, val matOriginY: Int,
        val sizeW: Int, val sizeH: Int,
        val ox: Float, val oy: Float, val oz: Float, val maxDt: Float,
        val sx: Float, val sy: Float, val sz: Float, val reliefDepth: Float,
        val openEdges: Int, val smooth: Boolean,
        val mipLevel: Int = 0,
        val footprint: Float = 0.01f,
    )

    private data class Result(
        val hit: Boolean, val budget: Boolean, val wallCode: Int,
        val dt: Float, val tx: Float, val ty: Float, val effDepth: Float,
        val nx: Float, val ny: Float, val nz: Float, val chosenMip: Float,
    )

    @Test
    fun sharpAndSmoothMarchProduceExpectedHitsWallsSilhouettesWrapsClosedGuardMipsAndFade() {
        val atlasW = 32
        val atlasH = 32
        val heightsMip0 = ByteArray(atlasW * atlasH) { 255.toByte() }
        fun setH0(x: Int, y: Int, h: Float) {
            heightsMip0[y * atlasW + x] = (h.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        }

        for (y in 0..<10) for (x in 0..<12) setH0(x, y, 0.25f)
        for (y in 4..5) for (x in 5..6) setH0(x, y, 1.0f)
        setH0(0, 2, 1.0f)

        for (y in 0..<16) for (x in 0..<16) setH0(16 + x, y, 1.0f - x / 15.0f)

        for (y in 0..<16) for (x in 0..<16) setH0(x, 16 + y, 0.0f)

        val mip1W = atlasW / 2
        val mip1H = atlasH / 2
        val heightsMip1 = ByteArray(mip1W * mip1H) { idx ->
            val x = (idx % mip1W) * 2
            val y = (idx / mip1W) * 2
            val avg = (
                (heightsMip0[y * atlasW + x].toInt() and 0xFF) +
                    (heightsMip0[y * atlasW + x + 1].toInt() and 0xFF) +
                    (heightsMip0[(y + 1) * atlasW + x].toInt() and 0xFF) +
                    (heightsMip0[(y + 1) * atlasW + x + 1].toInt() and 0xFF)
                ) / 4
            avg.toByte()
        }

        val cases = listOf(
            Case(0, 0, 12, 10, 5.5f, 4.5f, 0f, 10f, 2f, 0f, 4f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 2.5f, 2.5f, 0f, 10f, 0f, 0f, 4f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 4.5f, 4.5f, 0f, 10f, 10f, 0f, 1f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 7.5f, 4.5f, 0f, 10f, -10f, 0f, 1f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 5.5f, 3.5f, 0f, 10f, 0f, 10f, 1f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 5.5f, 6.5f, 0f, 10f, 0f, -10f, 1f, 0.25f, 0, false),
            Case(0, 0, 12, 10, 11.5f, 2.5f, 0f, 10f, 10f, 0f, 1f, 0.25f, 2, false),
            Case(0, 0, 12, 10, 11.5f, 2.5f, 0f, 10f, 10f, 0f, 1f, 0.25f, 0, false),
            Case(0, 16, 16, 16, 0.5f, 0.5f, 0f, 200f, 100f, 0f, 0.01f, 0.25f, 0, false),
            Case(16, 0, 16, 16, 3.5f, 4.5f, 0f, 10f, 0f, 0f, 4f, 0.25f, 0, true),
            Case(16, 0, 16, 16, 15.5f, 4.5f, 0f, 10f, 10f, 0f, 1f, 0.25f, 2, true),
            Case(0, 16, 16, 16, 15.5f, 14.5f, 0f, 1.0001f, 10f, 5f, 1f, 0.25f, 8, false),
            Case(0, 16, 16, 16, 15.5f, 14.5f, 0f, 1.0001f, 10f, 5f, 1f, 0.25f, 8, true),
            Case(8, 0, 8, 8, 2.5f, 2.5f, 0f, 10f, 0f, 0f, 4f, 0.25f, 0, true, mipLevel = 1, footprint = 0.25f),
            Case(0, 0, 16, 16, 2.5f, 2.5f, 0f, 10f, 0f, 0f, 4f, 0.20f, 0, false, mipLevel = 0, footprint = 0.13333334f),
        )

        val results = runOnGpu(atlasW, atlasH, heightsMip0, heightsMip1, cases)

        assertTrue(results[0].hit)
        assertEquals(0, results[0].wallCode)
        assertEquals(0f, results[0].dt, 1e-4f)

        assertTrue(results[1].hit)
        assertEquals(0, results[1].wallCode)
        assertEquals(0.75f / 4f, results[1].dt, 5e-3f)
        assertEquals(1f, results[1].nz, 1e-4f)

        assertTrue(results[2].hit)
        assertEquals(1, results[2].wallCode)
        assertEquals(0.05f, results[2].dt, 1e-3f)
        assertEquals(-1f, results[2].nx, 1e-4f)
        assertTrue(results[2].tx in 5.0f..6.0f, "hit texel should lie inside pillar x=5..6, got ${results[2].tx}")

        assertTrue(results[3].hit)
        assertEquals(2, results[3].wallCode)
        assertEquals(0.05f, results[3].dt, 1e-3f)
        assertEquals(1f, results[3].nx, 1e-4f)
        assertTrue(results[3].tx in 6.0f..7.0f, "hit texel should lie inside pillar x=6..7, got ${results[3].tx}")

        assertTrue(results[4].hit)
        assertEquals(3, results[4].wallCode)
        assertEquals(0.05f, results[4].dt, 1e-3f)
        assertEquals(-1f, results[4].ny, 1e-4f)

        assertTrue(results[5].hit)
        assertEquals(4, results[5].wallCode)
        assertEquals(0.05f, results[5].dt, 1e-3f)
        assertEquals(1f, results[5].ny, 1e-4f)

        assertFalse(results[6].hit, "ray leaving open edge in air must miss for silhouette")
        assertFalse(results[6].budget)

        assertTrue(results[7].hit)
        assertEquals(1, results[7].wallCode)
        assertEquals(0.05f, results[7].dt, 1e-3f)
        assertTrue(results[7].tx in 0.0f..1.0f, "wrapped texel should be in column 0, got ${results[7].tx}")

        assertFalse(results[8].hit)
        assertTrue(results[8].budget)

        assertTrue(results[9].hit)
        assertEquals(5, results[9].wallCode)
        val expectedDepth = 1.0f - (Math.round((1.0f - 3f / 15f) * 255f) / 255f)
        assertEquals(expectedDepth / 4f, results[9].dt, 5e-3f)
        val slopeX = 0.25f * 16f * (1f / 15f)
        val nLen = sqrt(slopeX * slopeX + 1f)
        assertTrue(abs(results[9].nx - slopeX / nLen) < 0.05f, "expected nx≈${slopeX / nLen}, got ${results[9].nx}")
        assertTrue(abs(results[9].ny) < 1e-3f)
        assertTrue(abs(results[9].nz - 1f / nLen) < 0.05f)

        assertFalse(results[10].hit, "smooth ray leaving open edge in air must miss for silhouette")
        assertFalse(results[10].budget)

        assertTrue(results[11].hit, "sharp ray crossing closed edge before open edge must not leak")
        assertFalse(results[11].budget)

        assertTrue(results[12].hit, "smooth ray crossing closed edge before open edge must not leak")
        assertFalse(results[12].budget)

        assertTrue(results[13].hit, "mip-1 smooth march should hit downsampled ramp")
        assertEquals(0f, results[13].effDepth, 1e-5f, "dispPx=1.0 should fade effective depth to 0")
        assertEquals(2f, results[13].chosenMip, 1e-5f, "projTexels = 0.25 * 8 / 0.5 = 4 -> mip 2")

        assertEquals(0.10f, results[14].effDepth, 1e-3f, "dispPx=1.5 should fade effective depth to half")
    }

    private fun runOnGpu(
        atlasW: Int,
        atlasH: Int,
        heightsMip0: ByteArray,
        heightsMip1: ByteArray,
        cases: List<Case>,
    ): List<Result> {
        val spirv = checkNotNull(javaClass.classLoader.getResourceAsStream("relief_march_test.spv")) {
            "Missing compiled relief_march_test.spv test resource"
        }.use { it.readBytes() }

        val out = ArrayList<Result>(cases.size)
        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            MemoryStack.stackPush().use { stack ->
                val vma = VulkanMemory.allocatorOf(device)
                val handle = stack.mallocLong(1)

                fun packRgba(heights: ByteArray): ByteArray {
                    val rgba = ByteArray(heights.size * 4)
                    for (i in heights.indices) {
                        rgba[i * 4] = 128.toByte()
                        rgba[i * 4 + 1] = 128.toByte()
                        rgba[i * 4 + 2] = heights[i]
                        rgba[i * 4 + 3] = 255.toByte()
                    }
                    return rgba
                }

                val rgba0 = packRgba(heightsMip0)
                val rgba1 = packRgba(heightsMip1)
                val staging = DeviceBuffer.createHostVisible(
                    device, (rgba0.size + rgba1.size).toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                )
                cleanup.addFirst { staging.close() }
                val stageBuf = MemoryUtil.memAlloc(rgba0.size + rgba1.size)
                try {
                    stageBuf.put(rgba0).put(rgba1).flip()
                    staging.write(stageBuf)
                } finally {
                    MemoryUtil.memFree(stageBuf)
                }

                val imgInfo = VkImageCreateInfo.calloc(stack).`sType$Default`()
                    .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM).mipLevels(2).arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_SAMPLED_BIT)
                imgInfo.extent().set(atlasW, atlasH, 1)
                val allocOut = stack.mallocPointer(1)
                val allocInfo = VmaAllocationCreateInfo.calloc(stack).requiredFlags(VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                assertEquals(VK_SUCCESS, Vma.vmaCreateImage(vma, imgInfo, allocInfo, handle, allocOut, null))
                val image = handle[0]
                val imageAlloc = allocOut[0]
                cleanup.addFirst { Vma.vmaDestroyImage(vma, image, imageAlloc) }

                val viewInfo = VkImageViewCreateInfo.calloc(stack).`sType$Default`()
                    .image(image).viewType(VK_IMAGE_VIEW_TYPE_2D_ARRAY).format(VK_FORMAT_R8G8B8A8_UNORM)
                viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(2).layerCount(1)
                assertEquals(VK_SUCCESS, vkCreateImageView(device, viewInfo, null, handle))
                val imageView = handle[0]
                cleanup.addFirst { vkDestroyImageView(device, imageView, null) }

                val samplerInfo = VkSamplerCreateInfo.calloc(stack).`sType$Default`()
                    .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .maxLod(2f)
                assertEquals(VK_SUCCESS, vkCreateSampler(device, samplerInfo, null, handle))
                val sampler = handle[0]
                cleanup.addFirst { vkDestroySampler(device, sampler, null) }

                val caseBytes = cases.size * 64L
                val resultBytes = cases.size * 48L
                val caseBuffer = DeviceBuffer.createHostVisible(device, caseBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                val resultBuffer = DeviceBuffer.createHostVisible(device, resultBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                cleanup.addFirst { caseBuffer.close() }
                cleanup.addFirst { resultBuffer.close() }

                val hostCases = MemoryUtil.memAlloc(caseBytes.toInt()).order(ByteOrder.nativeOrder())
                try {
                    for (c in cases) {
                        hostCases.putInt(c.matOriginX).putInt(c.matOriginY).putInt(c.sizeW).putInt(c.sizeH)
                        hostCases.putFloat(c.ox).putFloat(c.oy).putFloat(c.oz).putFloat(c.maxDt)
                        hostCases.putFloat(c.sx).putFloat(c.sy).putFloat(c.sz).putFloat(c.reliefDepth)
                        hostCases.putInt(c.openEdges).putInt(if (c.smooth) 1 else 0).putInt(c.mipLevel)
                            .putInt(java.lang.Float.floatToRawIntBits(c.footprint))
                    }
                    hostCases.flip()
                    caseBuffer.write(hostCases)
                } finally {
                    MemoryUtil.memFree(hostCases)
                }

                val bindings = VkDescriptorSetLayoutBinding.calloc(3, stack)
                bindings[0].binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                bindings[1].binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                bindings[2].binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                val dsLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).`sType$Default`().pBindings(bindings)
                assertEquals(VK_SUCCESS, vkCreateDescriptorSetLayout(device, dsLayoutInfo, null, handle))
                val dsLayout = handle[0]
                cleanup.addFirst { vkDestroyDescriptorSetLayout(device, dsLayout, null) }

                val poolSizes = VkDescriptorPoolSize.calloc(2, stack)
                poolSizes[0].type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                poolSizes[1].type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(2)
                val poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).`sType$Default`().maxSets(1).pPoolSizes(poolSizes)
                assertEquals(VK_SUCCESS, vkCreateDescriptorPool(device, poolInfo, null, handle))
                val dsPool = handle[0]
                cleanup.addFirst { vkDestroyDescriptorPool(device, dsPool, null) }

                val dsAllocInfo = VkDescriptorSetAllocateInfo.calloc(stack).`sType$Default`()
                    .descriptorPool(dsPool).pSetLayouts(stack.longs(dsLayout))
                assertEquals(VK_SUCCESS, vkAllocateDescriptorSets(device, dsAllocInfo, handle))
                val ds = handle[0]

                val imgDesc = VkDescriptorImageInfo.calloc(1, stack)
                imgDesc[0].sampler(sampler).imageView(imageView).imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                val caseDesc = VkDescriptorBufferInfo.calloc(1, stack)
                caseDesc[0].buffer(caseBuffer.handle()).offset(0L).range(caseBytes)
                val resDesc = VkDescriptorBufferInfo.calloc(1, stack)
                resDesc[0].buffer(resultBuffer.handle()).offset(0L).range(resultBytes)
                val writes = VkWriteDescriptorSet.calloc(3, stack)
                writes[0].`sType$Default`().dstSet(ds).dstBinding(0).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(imgDesc)
                writes[1].`sType$Default`().dstSet(ds).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(caseDesc)
                writes[2].`sType$Default`().dstSet(ds).dstBinding(2).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(resDesc)
                vkUpdateDescriptorSets(device, writes, null)

                val pipeLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).`sType$Default`().pSetLayouts(stack.longs(dsLayout))
                assertEquals(VK_SUCCESS, vkCreatePipelineLayout(device, pipeLayoutInfo, null, handle))
                val pipeLayout = handle[0]
                cleanup.addFirst { vkDestroyPipelineLayout(device, pipeLayout, null) }

                val codeBuf = MemoryUtil.memAlloc(spirv.size)
                val module = try {
                    codeBuf.put(spirv).flip()
                    val modInfo = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(codeBuf)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, modInfo, null, handle))
                    handle[0]
                } finally {
                    MemoryUtil.memFree(codeBuf)
                }
                cleanup.addFirst { vkDestroyShaderModule(device, module, null) }

                val stage = VkPipelineShaderStageCreateInfo.calloc(stack).`sType$Default`()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))
                val pipeInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                pipeInfo[0].`sType$Default`().stage(stage).layout(pipeLayout)
                assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, VK_NULL_HANDLE, pipeInfo, null, handle))
                val pipeline = handle[0]
                cleanup.addFirst { vkDestroyPipeline(device, pipeline, null) }

                val cmd = gpu.context.allocateRecordingCommandBuffer()
                val toDst = VkImageMemoryBarrier.calloc(1, stack)
                toDst[0].`sType$Default`().image(image)
                    .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                toDst[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(2).layerCount(1)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, toDst)

                val copies = VkBufferImageCopy.calloc(2, stack)
                copies[0].bufferOffset(0L)
                copies[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                copies[0].imageExtent().set(atlasW, atlasH, 1)
                copies[1].bufferOffset(rgba0.size.toLong())
                copies[1].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(1).baseArrayLayer(0).layerCount(1)
                copies[1].imageExtent().set(atlasW / 2, atlasH / 2, 1)
                vkCmdCopyBufferToImage(cmd, staging.handle(), image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copies)

                val toRead = VkImageMemoryBarrier.calloc(1, stack)
                toRead[0].`sType$Default`().image(image)
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                toRead[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(2).layerCount(1)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, toRead)

                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(ds), null)
                vkCmdDispatch(cmd, cases.size, 1, 1)

                val toHost = VkMemoryBarrier.calloc(1, stack)
                toHost[0].`sType$Default`().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, toHost, null, null)

                gpu.context.enqueueOnEngineEncoder(cmd)

                val hostResults = MemoryUtil.memAlloc(resultBytes.toInt()).order(ByteOrder.nativeOrder())
                try {
                    resultBuffer.read(hostResults)
                    for (i in cases.indices) {
                        val hit = hostResults.int != 0
                        val budget = hostResults.int != 0
                        val wall = hostResults.int
                        hostResults.int
                        val dt = hostResults.float
                        val tx = hostResults.float
                        val ty = hostResults.float
                        val effDepth = hostResults.float
                        val nx = hostResults.float
                        val ny = hostResults.float
                        val nz = hostResults.float
                        val chosenMip = hostResults.float
                        out += Result(hit, budget, wall, dt, tx, ty, effDepth, nx, ny, nz, chosenMip)
                    }
                } finally {
                    MemoryUtil.memFree(hostResults)
                }
            }
        }
        return out
    }
}
