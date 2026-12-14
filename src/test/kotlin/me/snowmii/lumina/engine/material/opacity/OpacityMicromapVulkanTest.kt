package me.snowmii.lumina.engine.material.opacity

import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.fillTriangleGeometry
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR
import org.lwjgl.vulkan.KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_BIND_POINT_COMPUTE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkCmdBindPipeline
import org.lwjgl.vulkan.VK10.vkCmdCopyBuffer
import org.lwjgl.vulkan.VK10.vkCmdDispatch
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VK10.vkCmdPushConstants
import org.lwjgl.vulkan.VK10.vkCreateComputePipelines
import org.lwjgl.vulkan.VK10.vkCreatePipelineLayout
import org.lwjgl.vulkan.VK10.vkCreateShaderModule
import org.lwjgl.vulkan.VK10.vkDestroyPipeline
import org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout
import org.lwjgl.vulkan.VK10.vkDestroyShaderModule
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityMicromapVulkanTest {
    @Test
    fun hardwareMicromapsPreserveCoverageAndReduceCandidateCallbacks() {
        val shader = Path.of("build/opacity_micromap_test.spv")
        withTestGpu { gpu ->
            check(Files.exists(shader)) { "Compile src/test/shaders/opacity_micromap.comp to $shader first" }
            val context = gpu.context
            val device = gpu.device
            val cleanup = gpu.cleanup
            val scratchAlignment = VulkanMemory.scratchAlignment(context.requireVkPhysicalDevice())
            val cmd = context.allocateRecordingCommandBuffer()
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                    VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
                    VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
                    VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT or VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
                val arena = GpuBufferPool(device, usage, maxOf(256L, scratchAlignment), "test")
                cleanup.addFirst { arena.close() }
                fun alloc(size: Long, alignment: Long): GpuBufferPool.Slice = arena.allocate(size, alignment).also {
                    cleanup.addFirst { it.close() }
                }
                fun barrier() {
                    val memory = VkMemoryBarrier.calloc(1, stack)
                    memory[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        0, memory, null, null)
                }
                fun upload(size: Long, fill: (ByteBuffer) -> Unit): Long {
                    val slice = alloc(size, 256L)
                    val staging = DeviceBuffer.createStaging(device, size)
                    cleanup.addFirst { staging.close() }
                    val host = MemoryUtil.memCalloc(size.toInt())
                    try {
                        fill(host)
                        host.position(0).limit(size.toInt())
                        staging.write(host)
                    } finally { MemoryUtil.memFree(host) }
                    val copy = VkBufferCopy.calloc(1, stack)
                    copy[0].srcOffset(0).dstOffset(0L).size(size)
                    vkCmdCopyBuffer(cmd, staging.handle(), slice.handle, copy)
                    return slice.deviceAddress()
                }
                val alpha = IntArray(128)
                for (i in 0 until 256) {
                    val value = if ((i % 16 / 4 + i / 16 / 4) % 2 == 0) 255 else 0
                    alpha[i / 2] = alpha[i / 2] or (value shl ((i % 2) * 16))
                }
                val atlas = AtlasAlphaMask(16, 16, alpha)
                val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
                val level = OpacityMicromapData.levelFor(atlas, uv, BlasSizer.maxMicromapLevel)
                val baked = OpacityMicromapData.bakeTriangle(atlas, uv, level)
                val levelUsage = IntArray(level + 1).also { it[level] = 1 }
                val opacity = OpacityMicromapData(intArrayOf(0), listOf(baked), listOf(levelUsage), booleanArrayOf(true))
                val geometryLayout = listOf(BlasGeometry(1, opaque = false))
                BlasSizer.querySizing(geometryLayout, opacity = opacity.layout)
                val micromaps = List(2) {
                    OpacityMicromap.create(device, opacity.layout.levelUsage)
                        .also { cleanup.addFirst(it::close) }
                }
                val sizing = BlasSizer.querySizing(geometryLayout, opacity = opacity.layout, micromapHandle = micromaps[0].handle)
                val scratch = alloc(maxOf(sizing.scratchBytes, 1024 * 1024L), scratchAlignment)
                val micromapSizes = queryMicromapSizing(device, opacity.layout.levelUsage)
                val secondScratch = alloc(maxOf(micromapSizes.scratchBytes, 1L), scratchAlignment)
                val micromapBuilds = listOf(
                    micromaps[0].build(opacity.layout, upload(opacity.layout.uploadBytes, opacity::write), scratch.deviceAddress()),
                    micromaps[1].build(opacity.layout, upload(opacity.layout.uploadBytes, opacity::write), secondScratch.deviceAddress()),
                )
                val vertices = upload(36L) { it.asFloatBuffer().put(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)) }
                cmd.barrierAfterTransfer()
                cmd.buildOpacityMicromaps(micromapBuilds)
                fun build(geometries: VkAccelerationStructureGeometryKHR.Buffer, type: Int,
                    synchronize: Boolean = true): AccelerationStructure {
                    if (synchronize) barrier()
                    val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
                    info[0].sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR).type(type)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).geometryCount(1).pGeometries(geometries)
                    val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
                    vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        info[0], stack.ints(1), sizes)
                    assertTrue(sizes.buildScratchSize() <= scratch.size)
                    val storage = alloc(sizes.accelerationStructureSize(), 256L)
                    val result = AccelerationStructure.create(device, storage.buffer, type)
                    cleanup.addFirst { result.close() }
                    info[0].dstAccelerationStructure(result.handle())
                    info[0].scratchData().deviceAddress(scratch.deviceAddress())
                    val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                    range[0].primitiveCount(1)
                    vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
                    return result
                }
                fun scene(micromap: OpacityMicromap.Build?, synchronize: Boolean = true): AccelerationStructure {
                    val geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    fillTriangleGeometry(stack, geometries[0], vertices, TerrainLayout.VERTEX_BYTES, 2, false)
                    if (micromap != null && opacity.layout.geometryEnabled.getOrElse(0) { false }) {
                        geometries[0].geometry().triangles().attachOpacityMicromap(
                            stack, opacity.layout.geometryUsage[0], micromap.handle, micromap.indicesAddress,
                        )
                    }
                    val blas = build(geometries, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, synchronize)
                    val instances = upload(64L) {
                        for (r in 0..2) for (c in 0..3) it.putFloat(if (r == c) 1f else 0f)
                        it.putInt(255 shl 24).putInt(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24)
                            .putLong(blas.deviceAddress())
                    }
                    val top = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    top[0].sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                        .geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR)
                    top[0].geometry().instances().sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
                        .data().deviceAddress(instances)
                    return build(top, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                }
                val scenes = listOf(scene(micromapBuilds[0], synchronize = false), scene(micromapBuilds[1]), scene(null))
                val rays = 4096
                val bytesPerRay = 2 * Int.SIZE_BYTES
                val bytesPerScene = rays * bytesPerRay
                val output = DeviceBuffer.createHostVisible(device, bytesPerScene.toLong() * scenes.size,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true)
                cleanup.addFirst { output.close() }
                val bytes = Files.readAllBytes(shader)
                val spirv = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
                try {
                    val moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO).pCode(spirv)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, moduleInfo, null, handle))
                } finally { MemoryUtil.memFree(spirv) }
                val module = handle[0]
                cleanup.addFirst { vkDestroyShaderModule(device, module, null) }
                val constants = VkPushConstantRange.calloc(1, stack)
                constants[0].stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16)
                val layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pPushConstantRanges(constants)
                assertEquals(VK_SUCCESS, vkCreatePipelineLayout(device, layoutInfo, null, handle))
                val layout = handle[0]
                cleanup.addFirst { vkDestroyPipelineLayout(device, layout, null) }
                val pipelineInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                pipelineInfo[0].sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
                pipelineInfo[0].stage().sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))
                assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, 0L, pipelineInfo, null, handle))
                val pipeline = handle[0]
                cleanup.addFirst { vkDestroyPipeline(device, pipeline, null) }
                barrier()
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
                for ((i, tlas) in scenes.withIndex()) {
                    val params = stack.malloc(16).putLong(tlas.deviceAddress())
                        .putLong(output.deviceAddress(device) + i * bytesPerScene.toLong()).flip()
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, params)
                    vkCmdDispatch(cmd, 64, 1, 1)
                }
                val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, hostBarrier, null, null)
                context.enqueueOnEngineEncoder(cmd)
                val readback = MemoryUtil.memAlloc(output.size().toInt())
                try {
                    output.read(readback)
                    val candidates = IntArray(scenes.size)
                    for (i in 0 until rays) {
                        val rayBase = i * bytesPerRay
                        val expected = readback.getInt(scenes.lastIndex * bytesPerScene + rayBase)
                        for (scene in scenes.indices) {
                            val record = scene * bytesPerScene + rayBase
                            assertEquals(expected, readback.getInt(record), "coverage at ray $i in scene $scene")
                            candidates[scene] += readback.getInt(record + Int.SIZE_BYTES)
                        }
                    }
                    val baselineCandidates = candidates.last()
                    assertTrue(baselineCandidates > 0)
                    for (scene in micromapBuilds.indices) {
                        assertTrue(candidates[scene] < baselineCandidates,
                            "${candidates[scene]} vs $baselineCandidates callbacks in scene $scene")
                    }
                    println("Opacity micromap GPU: $rays rays, exact coverage; candidates ${candidates.toList()}")
                } finally { MemoryUtil.memFree(readback) }
            }
        }
    }
}
