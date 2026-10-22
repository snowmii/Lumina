package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.nio.LongBuffer;
import java.util.Objects;

/** Owns an acceleration-structure handle and its backing storage. */
public final class AccelerationStructure implements AutoCloseable {
	private final VkDevice device;
	private final DeviceBuffer storage;
	private long handle;
	private final long deviceAddress;
	private final boolean ownsStorage;

	private AccelerationStructure(
		final VkDevice device,
		final DeviceBuffer storage,
		final long handle,
		final long deviceAddress,
		final boolean ownsStorage
	) {
		this.device = device;
		this.storage = storage;
		this.handle = handle;
		this.deviceAddress = deviceAddress;
		this.ownsStorage = ownsStorage;
	}

	public static AccelerationStructure create(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size,
		final int type
	) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(physicalDevice, "physicalDevice");
		if (size <= 0L) {
			throw new IllegalArgumentException("size must be positive");
		}

		final DeviceBuffer storage = DeviceBuffer.createDeviceLocal(
			device,
			physicalDevice,
			size,
			KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR,
			true
		);
		try {
			return createOnRange(device, storage, 0L, size, type, true);
		} catch (RuntimeException | Error failure) {
			storage.destroy(device);
			throw failure;
		}
	}

	/** Creates an acceleration structure on a caller-owned buffer range. */
	public static AccelerationStructure createOnRange(
		final VkDevice device,
		final BufferRange storage,
		final int type
	) {
		Objects.requireNonNull(storage, "storage");
		return createOnRange(device, storage.buffer(), storage.offset(), storage.size(), type, false);
	}

	/**
	 * Like {@link #createOnRange(VkDevice, BufferRange, int)} with queried AS-storage alignment.
	 * Prefer this when {@link VkPhysicalDevice} is available.
	 */
	public static AccelerationStructure createOnRange(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final BufferRange storage,
		final int type
	) {
		Objects.requireNonNull(physicalDevice, "physicalDevice");
		VulkanAlignments.query(device, physicalDevice).requireAccelerationStructureStorageOffset(storage.offset());
		return createOnRange(device, storage, type);
	}

	/** Creates an acceleration structure on caller-owned buffer storage. */
	public static AccelerationStructure createOnRange(
		final VkDevice device,
		final DeviceBuffer storage,
		final long offset,
		final long size,
		final int type
	) {
		return createOnRange(device, storage, offset, size, type, false);
	}

	private static AccelerationStructure createOnRange(
		final VkDevice device,
		final DeviceBuffer storage,
		final long offset,
		final long size,
		final int type,
		final boolean ownsStorage
	) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(storage, "storage");
		if (offset < 0L || size <= 0L || offset > storage.size() - size) {
			throw new IllegalArgumentException("Acceleration structure range exceeds storage buffer");
		}
		VulkanAlignments.requireAligned(
			offset,
			VulkanAlignments.MIN_ACCELERATION_STRUCTURE_STORAGE,
			"Acceleration structure storage offset"
		);
		long handle = 0L;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkAccelerationStructureCreateInfoKHR info = VkAccelerationStructureCreateInfoKHR.calloc(stack)
				.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
				.buffer(storage.handle())
				.offset(offset)
				.size(size)
				.type(type);
			final LongBuffer handleOut = stack.mallocLong(1);
			VulkanMemory.checkVk(
				KHRAccelerationStructure.vkCreateAccelerationStructureKHR(device, info, null, handleOut),
				"vkCreateAccelerationStructureKHR"
			);
			handle = handleOut.get(0);
			final VkAccelerationStructureDeviceAddressInfoKHR addressInfo =
				VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
					.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR)
					.accelerationStructure(handle);
			return new AccelerationStructure(
				device, storage, handle,
				KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device, addressInfo),
				ownsStorage
			);
		} catch (RuntimeException | Error failure) {
			if (handle != 0L) {
				KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handle, null);
			}
			throw failure;
		}
	}

	public long handle() {
		return handle;
	}

	public DeviceBuffer storage() {
		return storage;
	}

	public long deviceAddress() {
		return deviceAddress;
	}

	@Override
	public void close() {
		destroy();
	}

	public void destroy() {
		final long handleToDestroy = handle;
		handle = 0L;
		if (handleToDestroy != 0L) {
			KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handleToDestroy, null);
		}
		if (ownsStorage) storage.destroy(device);
	}
}
