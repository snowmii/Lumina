package me.snowmii.lumina.vk;

public final class VulkanContextRegistry {
	private static volatile VulkanContext currentContext;

	private VulkanContextRegistry() {
	}

	public static VulkanContext getCurrent() {
		return currentContext;
	}

	public static void register(final VulkanContext context) {
		currentContext = context;
	}
}
