package me.snowmii.lumina.frame

import me.snowmii.lumina.display.DisplayOutputPass
import me.snowmii.lumina.display.HdrDisplay
import me.snowmii.lumina.display.WindowsHdrDisplay
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageTransition
import me.snowmii.lumina.vk.commands.imageBarriers
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.Platform
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferImageCopy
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HdrPipelineVulkanTest {
    private data class TonemapCase(val r: Float, val g: Float, val b: Float, val headroom: Float, val mode: Int)
    private data class TonemapOutput(
        val mr: Float, val mg: Float, val mb: Float,
        val er: Float, val eg: Float, val eb: Float,
    )

    @Test
    fun windowsHdrQueryAndHeadroomMathBehaveSafely() {
        val prevManual = LuminaConfig.hdrManualCalibration
        val prevPaper = LuminaConfig.hdrPaperWhiteNits
        val prevPeak = LuminaConfig.hdrPeakNits
        try {
            if (Platform.get() == Platform.WINDOWS) {
                val metrics = WindowsHdrDisplay.queryForHwnd(0L)
                assertTrue(metrics != null, "Windows DisplayConfig/DXGI probe should return monitor metrics")
                assertTrue(metrics.paperWhiteNits in 80f..480f, "Unexpected paper white: ${metrics.paperWhiteNits}")
                assertTrue(metrics.peakNits in 200f..10_000f, "Unexpected peak luminance: ${metrics.peakNits}")
            }

            HdrDisplay.configure(
                enabled = LuminaConfig.hdrEnabled,
                manualCalibration = true,
                paperWhiteNits = 200f,
                peakNits = 1000f,
            )
            assertEquals(200f, HdrDisplay.effectivePaperWhiteNits(), 1e-4f)
            assertEquals(1000f, HdrDisplay.effectivePeakNits(), 1e-4f)

            HdrDisplay.configure(
                enabled = LuminaConfig.hdrEnabled,
                manualCalibration = true,
                paperWhiteNits = 400f,
                peakNits = 200f,
            )
            assertTrue(HdrDisplay.headroomRatio() >= 1f)
        } finally {
            HdrDisplay.configure(
                enabled = LuminaConfig.hdrEnabled,
                manualCalibration = prevManual,
                paperWhiteNits = prevPaper.toFloat(),
                peakNits = prevPeak.toFloat(),
            )
        }
    }

    @Test
    fun allEightTonemapCurvesPreserveMidtonesAndRollOffToHdrHeadroom() {
        val ramp = floatArrayOf(0.0f, 0.05f, 0.18f, 0.5f, 1.0f, 2.0f, 5.0f, 20.0f, 100.0f, 500.0f)
        val headrooms = floatArrayOf(1.0f, 5.0f, 10.0f)
        val cases = ArrayList<TonemapCase>()
        val rampIndex = HashMap<Triple<Int, Float, Int>, Int>()
        val saturatedIndex = HashMap<Pair<Int, Float>, Int>()

        for (mode in 0..7) {
            for (h in headrooms) {
                ramp.forEachIndexed { idx, v ->
                    rampIndex[Triple(mode, h, idx)] = cases.size
                    cases += TonemapCase(v, v, v, h, mode)
                }
                saturatedIndex[mode to h] = cases.size
                cases += TonemapCase(50.0f, 0.5f, 0.1f, h, mode)
            }
        }

        val results = runTonemapCases(cases)

        for (mode in 0..7) {
            val midSdr = results[rampIndex.getValue(Triple(mode, 1.0f, 2))].mr
            for (h in headrooms) {
                var prev = -1e-6f
                for (i in ramp.indices) {
                    val out = results[rampIndex.getValue(Triple(mode, h, i))]
                    assertTrue(out.mr.isFinite() && out.mg.isFinite() && out.mb.isFinite(), "mode=$mode h=$h x=${ramp[i]}")
                    assertTrue(out.mr >= -1e-5f && out.mr <= h + 1e-3f, "mode=$mode h=$h x=${ramp[i]} -> ${out.mr}")
                    assertTrue(out.mr + 1e-4f >= prev, "Non-monotonic mode=$mode h=$h x=${ramp[i]}: ${out.mr} < $prev")
                    prev = out.mr
                }

                val midHdr = results[rampIndex.getValue(Triple(mode, h, 2))].mr
                val whiteHdr = results[rampIndex.getValue(Triple(mode, h, 4))].mr
                val brightHdr = results[rampIndex.getValue(Triple(mode, h, 8))].mr
                val encodedBright = results[rampIndex.getValue(Triple(mode, h, 8))].er

                if (h > 1.0f) {
                    assertTrue(
                        abs(midHdr - midSdr) <= 0.04f,
                        "Mid-grey shifted too far for mode=$mode h=$h: sdr=$midSdr hdr=$midHdr",
                    )
                    assertTrue(whiteHdr <= 1.35f, "Paper-white blew up for mode=$mode h=$h: $whiteHdr")
                    assertTrue(brightHdr > 1.5f, "Curve failed to use HDR headroom for mode=$mode h=$h: $brightHdr")
                    assertTrue(encodedBright > 1.0f, "Linear HDR output clamped bright HDR for mode=$mode h=$h: $encodedBright")
                } else {
                    assertTrue(encodedBright <= 1.0001f, "SDR displayColor exceeded 1.0 for mode=$mode: $encodedBright")
                }

                val sat = results[saturatedIndex.getValue(mode to h)]
                for (ch in floatArrayOf(sat.mr, sat.mg, sat.mb, sat.er, sat.eg, sat.eb)) {
                    assertTrue(ch.isFinite() && ch >= -1e-5f, "Invalid saturated output mode=$mode h=$h: $sat")
                }
                assertTrue(sat.mr <= h + 1e-2f, "Saturated highlight exceeded headroom mode=$mode h=$h: ${sat.mr}")
            }
        }
    }

    @Test
    fun hdrOutputPassEncodesPq10AndPremultipliedUiWithYFlip() {
        val width = 4
        val height = 2
        val paperWhiteNits = 200f

        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            val pass = DisplayOutputPass(gpu.context)
            cleanup.addFirst { pass.close() }

            val worldImg = GpuImage.create2D(
                device, width, height, VK_FORMAT_R16G16B16A16_SFLOAT,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_SAMPLED_BIT,
            )
            val uiSrcImg = GpuImage.create2D(
                device, width, height, VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_SAMPLED_BIT,
            )
            val pq10Dst = GpuImage.create2D(
                device, width, height, VK_FORMAT_A2B10G10R10_UNORM_PACK32,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            )
            val uiDst = GpuImage.create2D(
                device, width, height, VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            )
            cleanup.addFirst { worldImg.close() }
            cleanup.addFirst { uiSrcImg.close() }
            cleanup.addFirst { pq10Dst.close() }
            cleanup.addFirst { uiDst.close() }

            val worldStaging = DeviceBuffer.createHostVisible(device, (width * height * 8).toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
            val uiStaging = DeviceBuffer.createHostVisible(device, (width * height * 4).toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
            val pq10Readback = DeviceBuffer.createHostVisible(device, (width * height * 4).toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            val uiReadback = DeviceBuffer.createHostVisible(device, (width * height * 4).toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT)
            cleanup.addFirst { worldStaging.close() }
            cleanup.addFirst { uiStaging.close() }
            cleanup.addFirst { pq10Readback.close() }
            cleanup.addFirst { uiReadback.close() }

            val worldPixels = arrayOf(
                floatArrayOf(0f, 0f, 0f, 1f),
                floatArrayOf(1f, 1f, 1f, 1f),
                floatArrayOf(5f, 5f, 5f, 1f),
                floatArrayOf(1f, 0f, 0f, 1f),
                floatArrayOf(0f, 0f, 0f, 1f),
                floatArrayOf(0f, 0f, 0f, 1f),
                floatArrayOf(0f, 0f, 0f, 1f),
                floatArrayOf(0f, 0f, 0f, 1f),
            )
            val hostWorld = ByteBuffer.allocateDirect(width * height * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (px in worldPixels) {
                for (c in px) hostWorld.putShort(java.lang.Float.floatToFloat16(c))
            }
            hostWorld.flip()
            worldStaging.write(hostWorld)

            val uiPixels = intArrayOf(
                0x00000000,
                0x00000000,
                0x00000000,
                0x00000000,
                0x00000000,
                0xFFFFFFFF.toInt(),
                0x80808080.toInt(),
                0xFF000000.toInt(),
            )
            val hostUi = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (px in uiPixels) hostUi.putInt(px)
            hostUi.flip()
            uiStaging.write(hostUi)

            MemoryStack.stackPush().use { stack ->
                val cmd = gpu.context.allocateRecordingCommandBuffer()
                cmd.imageBarriers(
                    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    listOf(
                        ImageTransition(
                            worldImg.image,
                            VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_GENERAL,
                            0,
                            VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT,
                        ),
                        ImageTransition(
                            uiSrcImg.image,
                            VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_GENERAL,
                            0,
                            VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT,
                        ),
                        ImageTransition(
                            pq10Dst.image,
                            VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            0,
                            VK_ACCESS_TRANSFER_WRITE_BIT,
                        ),
                        ImageTransition(
                            uiDst.image,
                            VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_GENERAL,
                            0,
                            VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT,
                        ),
                    ),
                )
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
                copy[0].imageExtent().set(width, height, 1)
                vkCmdCopyBufferToImage(cmd, worldStaging.handle(), worldImg.image, VK_IMAGE_LAYOUT_GENERAL, copy)
                vkCmdCopyBufferToImage(cmd, uiStaging.handle(), uiSrcImg.image, VK_IMAGE_LAYOUT_GENERAL, copy)

                pass.encodeToSwapchainImage(
                    cmd,
                    DisplayOutputPass.Mode.COMPOSITE_HDR,
                    worldImg.view,
                    uiSrcImg.view,
                    pq10Dst.image,
                    HdrDisplay.HDR_SWAPCHAIN_FORMAT,
                    width,
                    height,
                    paperWhiteNits,
                    dither = false,
                )
                pass.encode(cmd, DisplayOutputPass.Mode.FG_UI_HDR, uiDst.view, width, height, uiView = uiSrcImg.view, paperWhiteNits = paperWhiteNits)

                cmd.imageBarriers(
                    VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,
                    listOf(
                        ImageTransition(
                            pq10Dst.image,
                            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            VK_ACCESS_TRANSFER_WRITE_BIT,
                            VK_ACCESS_TRANSFER_READ_BIT,
                        ),
                    ),
                )
                vkCmdCopyImageToBuffer(cmd, pq10Dst.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, pq10Readback.handle(), copy)
                vkCmdCopyImageToBuffer(cmd, uiDst.image, VK_IMAGE_LAYOUT_GENERAL, uiReadback.handle(), copy)

                val memBar = VkMemoryBarrier.calloc(1, stack).`sType$Default`()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(
                    cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, memBar, null, null,
                )
                gpu.context.enqueueOnEngineEncoder(cmd)
            }

            val pqBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            val uiBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            pq10Readback.read(pqBuf)
            uiReadback.read(uiBuf)
            pqBuf.rewind()
            uiBuf.rewind()

            val flippedSrcRow0Offset = width
            val black = unpackA2B10G10R10(pqBuf.getInt((flippedSrcRow0Offset + 0) * 4))
            val white = unpackA2B10G10R10(pqBuf.getInt((flippedSrcRow0Offset + 1) * 4))
            val hdr5x = unpackA2B10G10R10(pqBuf.getInt((flippedSrcRow0Offset + 2) * 4))
            val red709 = unpackA2B10G10R10(pqBuf.getInt((flippedSrcRow0Offset + 3) * 4))

            assertEquals(0f, decodePqNits(black[0]), 0.1f)
            assertEquals(200f, decodePqNits(white[0]), 2.5f)
            assertEquals(200f, decodePqNits(white[1]), 2.5f)
            assertEquals(200f, decodePqNits(white[2]), 2.5f)
            assertEquals(1000f, decodePqNits(hdr5x[0]), 12f)
            assertEquals(0.6274039f * 200f, decodePqNits(red709[0]), 2.5f)
            assertEquals(0.06909729f * 200f, decodePqNits(red709[1]), 1.0f)
            assertEquals(0.01639144f * 200f, decodePqNits(red709[2]), 0.5f)

            val uiClear = unpackRgba8(uiBuf.getInt(0 * 4))
            val uiWhite = unpackRgba8(uiBuf.getInt(1 * 4))
            val uiHalf = unpackRgba8(uiBuf.getInt(2 * 4))
            val uiBlack = unpackRgba8(uiBuf.getInt(3 * 4))

            assertEquals(0f, uiClear[3], 1e-4f)
            assertEquals(0f, uiClear[0], 1e-4f)
            val expectedPq200 = encodePq(200f)
            assertEquals(expectedPq200, uiWhite[0], 1f / 255f + 1e-3f)
            assertEquals(1f, uiWhite[3], 1e-4f)
            assertEquals(expectedPq200 * 0.5f, uiHalf[0], 1f / 255f + 1e-3f)
            assertEquals(0.5f, uiHalf[3], 1f / 255f + 1e-3f)
            assertEquals(0f, uiBlack[0], 1e-4f)
            assertEquals(1f, uiBlack[3], 1e-4f)
        }
    }

    private fun runTonemapCases(cases: List<TonemapCase>): List<TonemapOutput> {
        val spirv = checkNotNull(javaClass.classLoader.getResourceAsStream("hdr_tonemap_test.spv")) {
            "Missing compiled hdr_tonemap_test.spv test resource"
        }.use { it.readBytes() }

        val out = ArrayList<TonemapOutput>(cases.size)
        withTestGpu { gpu ->
            val device = gpu.device
            val cleanup = gpu.cleanup
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val caseBytes = cases.size * 32L
                val resultBytes = cases.size * 32L
                val caseBuffer = DeviceBuffer.createHostVisible(device, caseBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                val resultBuffer = DeviceBuffer.createHostVisible(device, resultBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                cleanup.addFirst { caseBuffer.close() }
                cleanup.addFirst { resultBuffer.close() }

                val hostCases = ByteBuffer.allocateDirect(caseBytes.toInt()).order(ByteOrder.nativeOrder())
                for (c in cases) {
                    hostCases.putFloat(c.r).putFloat(c.g).putFloat(c.b).putFloat(c.headroom)
                    hostCases.putInt(c.mode).putInt(0).putInt(0).putInt(0)
                }
                hostCases.flip()
                caseBuffer.write(hostCases)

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

                val codeBuf = ByteBuffer.allocateDirect(spirv.size).put(spirv).flip()
                val modInfo = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(codeBuf)
                assertEquals(VK_SUCCESS, vkCreateShaderModule(device, modInfo, null, handle))
                val shaderModule = handle[0]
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

                val readBuf = ByteBuffer.allocateDirect(resultBytes.toInt()).order(ByteOrder.nativeOrder())
                resultBuffer.read(readBuf)
                readBuf.rewind()
                repeat(cases.size) {
                    val mr = readBuf.getFloat()
                    val mg = readBuf.getFloat()
                    val mb = readBuf.getFloat()
                    readBuf.getFloat()
                    val er = readBuf.getFloat()
                    val eg = readBuf.getFloat()
                    val eb = readBuf.getFloat()
                    readBuf.getFloat()
                    out += TonemapOutput(mr, mg, mb, er, eg, eb)
                }
            }
        }
        return out
    }

    private companion object {
        fun encodePq(nits: Float): Float {
            val m1 = 0.1593017578125
            val m2 = 78.84375
            val c1 = 0.8359375
            val c2 = 18.8515625
            val c3 = 18.6875
            val y = (nits / 10000.0).coerceIn(0.0, 1.0)
            val ym1 = y.pow(m1)
            return ((c1 + c2 * ym1) / (1.0 + c3 * ym1)).pow(m2).toFloat()
        }

        fun decodePqNits(pq: Float): Float {
            val m1 = 0.1593017578125
            val m2 = 78.84375
            val c1 = 0.8359375
            val c2 = 18.8515625
            val c3 = 18.6875
            val e = pq.toDouble().coerceIn(0.0, 1.0).pow(1.0 / m2)
            val num = (e - c1).coerceAtLeast(0.0)
            val den = (c2 - c3 * e).coerceAtLeast(1e-12)
            return ((num / den).pow(1.0 / m1) * 10000.0).toFloat()
        }

        fun unpackA2B10G10R10(packed: Int): FloatArray = floatArrayOf(
            (packed and 0x3FF) / 1023f,
            ((packed ushr 10) and 0x3FF) / 1023f,
            ((packed ushr 20) and 0x3FF) / 1023f,
            ((packed ushr 30) and 0x3) / 3f,
        )

        fun unpackRgba8(packed: Int): FloatArray = floatArrayOf(
            (packed and 0xFF) / 255f,
            ((packed ushr 8) and 0xFF) / 255f,
            ((packed ushr 16) and 0xFF) / 255f,
            ((packed ushr 24) and 0xFF) / 255f,
        )
    }
}
