package me.snowmii.lumina.vk

import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature

object VulkanFeatureContributions {
    private val features = linkedSetOf<VulkanFeature>()

    @JvmStatic
    @Synchronized
    fun register(contribution: Collection<VulkanFeature>) {
        features.addAll(contribution)
    }

    @JvmStatic
    @Synchronized
    fun all(): Set<VulkanFeature> = features.toSet()
}
