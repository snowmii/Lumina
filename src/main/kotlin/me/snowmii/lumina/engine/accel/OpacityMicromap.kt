package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.accel.MICROMAP_TRIANGLE_BYTES
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleExtension
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer

internal fun opacityExtension(data: OpacityMicromapData, handle: Long, indicesAddress: Long) =
    TriangleExtension { stack, triangles, geometry, firstTriangle ->
        if (data.geometryEnabled.getOrElse(geometry) { false }) {
            triangles.attachOpacityMicromap(stack, data.geometryUsage[geometry], OpacityMicromapData.LEVEL,
                handle, indicesAddress + firstTriangle * Int.SIZE_BYTES.toLong())
        }
    }

internal fun OpacityMicromap.stage(
    data: OpacityMicromapData,
    scratchAddress: Long,
    upload: (Long, (ByteBuffer) -> Unit) -> Long,
): OpacityMicromap.Build {
    check(handle != VK10.VK_NULL_HANDLE && data.indices.isNotEmpty())
    val address = upload(data.uploadBytes) { host ->
        host.asIntBuffer().put(data.indices)
        host.position(data.triangleOffset.toInt())
        for (i in data.triangles.indices) {
            host.putInt(i * OpacityMicromapData.BYTES_PER_TRIANGLE)
                .putShort(OpacityMicromapData.LEVEL.toShort())
                .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
        }
        host.position(data.dataOffset.toInt())
        for (triangle in data.triangles) host.put(triangle)
        host.position(data.uploadBytes.toInt())
    }
    return OpacityMicromap.Build(handle, address, address + data.dataOffset, address + data.triangleOffset,
        scratchAddress, data.triangles.size, OpacityMicromapData.LEVEL)
}

private val OpacityMicromapData.triangleOffset: Long
    get() = VulkanMemory.alignUp(indices.size * Int.SIZE_BYTES.toLong(), OpacityMicromapData.ALIGNMENT)

private val OpacityMicromapData.dataOffset: Long
    get() = triangleOffset + VulkanMemory.alignUp(
        triangles.size * MICROMAP_TRIANGLE_BYTES, OpacityMicromapData.ALIGNMENT,
    )
