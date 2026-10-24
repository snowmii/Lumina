package me.snowmii.lumina.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * One Vulkan buffer + dedicated memory allocation.
 *
 * <p>Prefer the factories:
 * <ul>
 *   <li>{@link #createStaging} — host-visible, {@code TRANSFER_SRC} only (no device address)</li>
 *   <li>{@link #createDeviceLocal} — device-local VRAM, optional buffer device address</li>
 * </ul>
 *
 * <p>Never request {@code DEVICE_ADDRESS} memory without
 * {@link VK12#VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT} in usage — that combination is invalid
 * and a common source of {@code VK_ERROR_DEVICE_LOST}.
 */
public final class DeviceBuffer {
	private long buffer;
	private long memory;
	private final long memoryOffset;
	private final long size;
	private final boolean deviceAddress;
	private final boolean ownsMemory;
	private final AllocationRangeTracker.Range backingRange;
	private long mappedAddress = 0L;

	private DeviceBuffer(
		final long buffer,
		final long memory,
		final long memoryOffset,
		final long size,
		final boolean deviceAddress,
		final boolean ownsMemory,
		final AllocationRangeTracker.Range backingRange
	) {
		this.buffer = buffer;
		this.memory = memory;
		this.memoryOffset = memoryOffset;
		this.size = size;
		this.deviceAddress = deviceAddress;
		this.ownsMemory = ownsMemory;
		this.backingRange = backingRange;
	}

	public long handle() {
		return buffer;
	}

	public long size() {
		return size;
	}

	public boolean hasDeviceAddress() {
		return deviceAddress;
	}

	/** Device address; only valid when created with buffer device address usage. */
	public long deviceAddress(final VkDevice device) {
		Objects.requireNonNull(device, "device");
		if (!deviceAddress) {
			throw new IllegalStateException("Buffer was not created with shader device address");
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkBufferDeviceAddressInfo info = VkBufferDeviceAddressInfo.calloc(stack)
				.sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
				.buffer(buffer);
			final long address = VK12.vkGetBufferDeviceAddress(device, info);
			VulkanAlignments.requireAligned(
				address, VulkanAlignments.MIN_BUFFER_DEVICE_ADDRESS, "Buffer device address"
			);
			if (TRACK_ADDRESSES) {
				LIVE_ADDRESSES.put(buffer, new long[] {address, size});
			}
			return address;
		}
	}

	// Opt-in (-Dlumina.debug.deviceFault=true): lets a device fault name the buffer it hit.
	private static final boolean TRACK_ADDRESSES = Boolean.getBoolean("lumina.debug.deviceFault");
	private static final Map<Long, long[]> LIVE_ADDRESSES = new ConcurrentHashMap<>();
	private static final Deque<long[]> DESTROYED_ADDRESSES = new ConcurrentLinkedDeque<>();

	/** Which device-address buffer, live or recently destroyed, holds {@code address}. */
	public static String describeAddress(final long address) {
		if (!TRACK_ADDRESSES) {
			return "address tracking off";
		}
		long[] below = null;
		for (final long[] range : LIVE_ADDRESSES.values()) {
			if (Long.compareUnsigned(range[0], address) <= 0) {
				if (Long.compareUnsigned(address - range[0], range[1]) < 0) {
					return "inside live buffer 0x" + Long.toHexString(range[0]) + " size " + range[1];
				}
				if (below == null || Long.compareUnsigned(range[0], below[0]) > 0) {
					below = range;
				}
			}
		}
		for (final long[] range : DESTROYED_ADDRESSES) {
			if (Long.compareUnsigned(address - range[0], range[1]) < 0) {
				return "inside DESTROYED buffer 0x" + Long.toHexString(range[0]) + " size " + range[1];
			}
		}
		return "outside " + LIVE_ADDRESSES.size() + " live buffers" + (below == null ? "" :
			"; nearest below 0x" + Long.toHexString(below[0]) + " size " + below[1] +
				", past its end by 0x" + Long.toHexString(address - below[0] - below[1]));
	}

	/**
	 * Maps the entire buffer into host address space persistently.
	 * Returns the mapped pointer address.
	 */
	public long mapPersistently(final VkDevice device) {
		Objects.requireNonNull(device, "device");
		if (mappedAddress != 0L) {
			return mappedAddress;
		}
		if (memory == 0L) {
			throw new IllegalStateException("Buffer has no memory bound");
		}
		final PointerBuffer mapped = MemoryUtil.memAllocPointer(1);
		try {
			VulkanMemory.checkVk(
				VK10.vkMapMemory(device, memory, memoryOffset, size, 0, mapped),
				"vkMapMemory"
			);
			mappedAddress = mapped.get(0);
			return mappedAddress;
		} finally {
			MemoryUtil.memFree(mapped);
		}
	}

	/** Returns true if this buffer has a persistent host mapping. */
	public boolean isMapped() {
		return mappedAddress != 0L;
	}

	/** Returns the persistent mapped pointer address, or 0 if not mapped. */
	public long mappedAddress() {
		return mappedAddress;
	}

	/** Maps and copies {@code data} into the start of this buffer (host-visible only). */
	public void write(final VkDevice device, final ByteBuffer data) {
		write(device, 0L, data);
	}

	/** Maps and copies {@code data} into one range of this buffer (host-visible only). */
	public void write(final VkDevice device, final long offset, final ByteBuffer data) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(data, "data");
		if (offset < 0L || offset > size - data.remaining()) {
			throw new IllegalArgumentException("Upload exceeds buffer range");
		}
		if (mappedAddress != 0L) {
			MemoryUtil.memCopy(MemoryUtil.memAddress(data), mappedAddress + offset, data.remaining());
			return;
		}
		final PointerBuffer mapped = MemoryUtil.memAllocPointer(1);
		boolean mappedMemory = false;
		try {
			VulkanMemory.checkVk(
				VK10.vkMapMemory(device, memory, memoryOffset + offset, data.remaining(), 0, mapped),
				"vkMapMemory"
			);
			mappedMemory = true;
			MemoryUtil.memCopy(MemoryUtil.memAddress(data), mapped.get(0), data.remaining());
		} finally {
			if (mappedMemory) VK10.vkUnmapMemory(device, memory);
			MemoryUtil.memFree(mapped);
		}
	}

	/** Reads host-coherent memory. Caller must ensure GPU writes and their host barrier completed. */
	public void read(final VkDevice device, final ByteBuffer destination) {
		if (destination.remaining() > size) throw new IllegalArgumentException("Read exceeds buffer range");
		if (mappedAddress != 0L) {
			MemoryUtil.memCopy(mappedAddress, MemoryUtil.memAddress(destination), destination.remaining());
			return;
		}
		try (var stack = MemoryStack.stackPush()) {
			var mapped = stack.mallocPointer(1);
			VulkanMemory.checkVk(VK10.vkMapMemory(device, memory, memoryOffset, destination.remaining(), 0, mapped), "vkMapMemory");
			try {
				MemoryUtil.memCopy(mapped.get(0), MemoryUtil.memAddress(destination), destination.remaining());
			} finally {
				VK10.vkUnmapMemory(device, memory);
			}
		}
	}

	/** Keeps the backing allocation range live until this submission completes. */
	public void retireBackingRange(final VulkanContext context, final GpuCompletionToken token) {
		if (backingRange == null || backingRange.isReleased()) return;
		Objects.requireNonNull(context, "context");
		Objects.requireNonNull(token, "token");
		backingRange.retire(context, token);
	}

	public void destroy(final VkDevice device) {
		Objects.requireNonNull(device, "device");
		final long bufferToDestroy = buffer;
		final long memoryToFree = memory;
		final long addressToUnmap = mappedAddress;
		buffer = 0L;
		memory = 0L;
		mappedAddress = 0L;
		if (addressToUnmap != 0L && memoryToFree != 0L) {
			VK10.vkUnmapMemory(device, memoryToFree);
		}
		if (bufferToDestroy != 0L) {
			VK10.vkDestroyBuffer(device, bufferToDestroy, null);
			final long[] range = TRACK_ADDRESSES ? LIVE_ADDRESSES.remove(bufferToDestroy) : null;
			if (range != null) {
				DESTROYED_ADDRESSES.addFirst(range);
				while (DESTROYED_ADDRESSES.size() > 256) {
					DESTROYED_ADDRESSES.pollLast();
				}
			}
		}
		if (ownsMemory && memoryToFree != 0L) {
			VK10.vkFreeMemory(device, memoryToFree, null);
		}
		// ponytail: range-backed buffers release memory via retireBackingRange(); never close here.
	}

	/**
	 * Host-visible coherent staging buffer. Never uses buffer device address.
	 * Persistently mapped upon creation.
	 */
	public static DeviceBuffer createStaging(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size
	) {
		final DeviceBuffer staging = create(
			device,
			physicalDevice,
			Math.max(size, 256L),
			VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
			VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
			false
		);
		staging.mapPersistently(device);
		return staging;
	}

	/**
	 * Device-local buffer. When {@code deviceAddress} is true, usage must already include
	 * {@link VK12#VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT} (or it is added).
	 */
	public static DeviceBuffer createDeviceLocal(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size,
		final int usage,
		final boolean deviceAddress
	) {
		int resolvedUsage = usage | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
		if (deviceAddress) {
			resolvedUsage |= VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
		}
		return create(
			device,
			physicalDevice,
			Math.max(size, 256L),
			resolvedUsage,
			VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
			deviceAddress
		);
	}

	/** Creates a buffer bound to a claimed range of caller-owned device memory. */
	public static DeviceBuffer createOnRange(
		final VkDevice device,
		final DeviceMemoryAllocation backing,
		final long memoryOffset,
		final long size,
		final int usage,
		final boolean deviceAddress
	) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(backing, "backing");
		if (size <= 0L) throw new IllegalArgumentException("size must be positive");
		if (deviceAddress && !backing.hasDeviceAddress()) {
			throw new IllegalArgumentException("Device-address buffer requires device-address backing memory");
		}
		final int resolvedUsage = deviceAddress ? usage | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT : usage;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
				.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
				.size(size)
				.usage(resolvedUsage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
			final LongBuffer out = stack.mallocLong(1);
			VulkanMemory.checkVk(VK10.vkCreateBuffer(device, info, null, out), "vkCreateBuffer");
			final long createdBuffer = out.get(0);
			AllocationRangeTracker.Range range = null;
			try {
				final VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
				VK10.vkGetBufferMemoryRequirements(device, createdBuffer, requirements);
				range = backing.claim(
					memoryOffset, requirements.size(), requirements.alignment(), requirements.memoryTypeBits()
				);
				VulkanMemory.checkVk(
					VK10.vkBindBufferMemory(device, createdBuffer, backing.memory(), memoryOffset),
					"vkBindBufferMemory"
				);
				return new DeviceBuffer(createdBuffer, backing.memory(), memoryOffset, size, deviceAddress, false, range);
			} catch (RuntimeException | Error failure) {
				if (range != null) range.close();
				VK10.vkDestroyBuffer(device, createdBuffer, null);
				throw failure;
			}
		}
	}

	public static DeviceBuffer create(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size,
		final int usage,
		final int memoryProperties,
		final boolean deviceAddress
	) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(physicalDevice, "physicalDevice");
		if (deviceAddress && (usage & VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT) == 0) {
			throw new IllegalArgumentException(
				"deviceAddress=true requires VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT in usage"
			);
		}

		final VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc();
		final VkMemoryRequirements requirements = VkMemoryRequirements.calloc();
		final VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc();
		final VkMemoryAllocateFlagsInfo allocateFlags = deviceAddress ? VkMemoryAllocateFlagsInfo.calloc() : null;
		long createdBuffer = 0L;
		long allocatedMemory = 0L;
		try {
			bufferInfo.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO);
			bufferInfo.size(size);
			bufferInfo.usage(usage);
			bufferInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);

			final LongBuffer bufferHandle = MemoryUtil.memAllocLong(1);
			try {
				VulkanMemory.checkVk(VK10.vkCreateBuffer(device, bufferInfo, null, bufferHandle), "vkCreateBuffer");
				createdBuffer = bufferHandle.get(0);
				VK10.vkGetBufferMemoryRequirements(device, createdBuffer, requirements);

				allocateInfo.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
				allocateInfo.allocationSize(requirements.size());
				allocateInfo.memoryTypeIndex(
					VulkanMemory.findMemoryType(physicalDevice, requirements.memoryTypeBits(), memoryProperties)
				);
				if (allocateFlags != null) {
					allocateFlags.sType(VK12.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO);
					allocateFlags.flags(VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
					allocateInfo.pNext(allocateFlags.address());
				}

				final LongBuffer memoryHandle = MemoryUtil.memAllocLong(1);
				try {
					VulkanMemory.checkVk(
						VK10.vkAllocateMemory(device, allocateInfo, null, memoryHandle),
						"vkAllocateMemory"
					);
					allocatedMemory = memoryHandle.get(0);
					VulkanMemory.checkVk(
						VK10.vkBindBufferMemory(device, createdBuffer, allocatedMemory, 0),
						"vkBindBufferMemory"
					);
					return new DeviceBuffer(createdBuffer, allocatedMemory, 0L, size, deviceAddress, true, null);
				} finally {
					MemoryUtil.memFree(memoryHandle);
				}
			} finally {
				MemoryUtil.memFree(bufferHandle);
			}
		} catch (RuntimeException | Error failure) {
			if (createdBuffer != 0L) {
				VK10.vkDestroyBuffer(device, createdBuffer, null);
			}
			if (allocatedMemory != 0L) {
				VK10.vkFreeMemory(device, allocatedMemory, null);
			}
			throw failure;
		} finally {
			if (allocateFlags != null) {
				allocateFlags.free();
			}
			allocateInfo.free();
			requirements.free();
			bufferInfo.free();
		}
	}
}
