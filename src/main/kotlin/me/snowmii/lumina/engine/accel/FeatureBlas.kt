package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.vk.AccelerationStructure
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice

internal class FeatureBlas(private val device: VkDevice, private val reusable: Boolean) : AutoCloseable {
    private var storage: DeviceBuffer? = null
    private var records: DeviceBuffer? = null
    private var acceleration: AccelerationStructure? = null
    var lastUse: GpuCompletionToken? = null
        private set
    var valid = true
        private set
    var origin = Long.MIN_VALUE
        private set
    var geometries: List<BlasGeometry> = emptyList()
        private set
    private var textureIndices = EMPTY_TEXTURES
    var debugBounds: AccelDebugBlas? = null
        private set
    var recordsAddress = 0L
        private set
    var recordsOffset = 0L
        private set
    val handle: Long get() = requireNotNull(acceleration).handle()
    val address: Long get() = requireNotNull(acceleration).deviceAddress()
    val recordsHandle: Long get() = requireNotNull(records).handle()
    val allocatedBytes: Long get() = (storage?.size() ?: 0L) + (records?.size() ?: 0L)

    private fun recordCapacity(recordBytes: Long): Long = recordBytes + TriangleRecord.DEVICE_ALIGNMENT - 1L

    fun fits(storageBytes: Long, recordBytes: Long): Boolean =
        (storage?.size() ?: 0L) >= storageBytes && (records?.size() ?: 0L) >= recordCapacity(recordBytes)

    fun reserve(storageBytes: Long, recordBytes: Long, geometry: List<BlasGeometry>, origin: Long, bounds: AccelDebugBlas,
        textures: IntArray = EMPTY_TEXTURES) {
        var newStorage: DeviceBuffer? = null
        var newAcceleration: AccelerationStructure? = null
        var newRecords: DeviceBuffer? = null
        try {
            if ((storage?.size() ?: 0L) < storageBytes) {
                newStorage = DeviceBuffer.createDeviceLocal(device, capacity(storageBytes), AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
                newAcceleration = AccelerationStructure.create(device, newStorage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
            }
            val recordCapacity = recordCapacity(recordBytes)
            if ((records?.size() ?: 0L) < recordCapacity) {
                newRecords = DeviceBuffer.createDeviceLocal(device, capacity(recordCapacity), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)
                val address = newRecords.deviceAddress(device)
                recordsAddress = VulkanMemory.alignUp(address, TriangleRecord.DEVICE_ALIGNMENT)
                recordsOffset = recordsAddress - address
            }
        } catch (failure: Throwable) {
            newRecords?.close()
            newAcceleration?.close()
            newStorage?.close()
            throw failure
        }
        if (newStorage != null) {
            acceleration?.close()
            storage?.close()
            storage = newStorage
            acceleration = newAcceleration
        }
        if (newRecords != null) {
            records?.close()
            records = newRecords
        }
        this.geometries = geometry
        this.textureIndices = textures
        this.origin = origin
        debugBounds = bounds
        valid = true
    }

    fun markUsed(token: GpuCompletionToken) {
        if (lastUse?.let { it < token } != false) lastUse = token
    }

    fun invalidate() {
        valid = false
    }

    fun invalidateTextures(indices: IntArray) {
        if (!valid || indices.isEmpty()) return
        for (index in textureIndices) {
            if (index in indices) {
                invalidate()
                return
            }
        }
        for (geometry in geometries) {
            if (geometry.textureIndex in indices) {
                invalidate()
                return
            }
        }
    }

    override fun close() {
        acceleration?.close()
        storage?.close()
        records?.close()
        acceleration = null
        storage = null
        records = null
    }

    private fun capacity(bytes: Long): Long =
        if (!reusable || bytes <= 1L) bytes else java.lang.Long.highestOneBit(bytes - 1L) shl 1

    private companion object {
        val EMPTY_TEXTURES = IntArray(0)
    }
}

internal data class FeatureTail(
    val static: FeatureBlas? = null,
    val staticOwners: Set<Any> = emptySet(),
    val staticRevision: Long = Long.MIN_VALUE,
    val changing: FeatureBlas? = null,
    val changingRevision: Long = Long.MIN_VALUE,
    val viewer: FeatureBlas? = null,
    val viewerRevision: Long = Long.MIN_VALUE,
    val textureEpoch: Long = 0L,
) {
    val count: Int get() = (if (static == null) 0 else 1) + (if (changing == null) 0 else 1) + (if (viewer == null) 0 else 1)
    val geometryCount: Int get() = (static?.geometries?.size ?: 0) + (changing?.geometries?.size ?: 0) + (viewer?.geometries?.size ?: 0)
    val valid: Boolean get() = static?.valid != false && changing?.valid != false && viewer?.valid != false

    fun markUsed(token: GpuCompletionToken) {
        static?.markUsed(token)
        changing?.markUsed(token)
        viewer?.markUsed(token)
    }

    fun invalidateTextures(indices: IntArray) {
        static?.invalidateTextures(indices)
        changing?.invalidateTextures(indices)
        viewer?.invalidateTextures(indices)
    }

    fun invalidate() {
        static?.invalidate()
        changing?.invalidate()
        viewer?.invalidate()
    }

    companion object {
        val EMPTY = FeatureTail()
    }
}
