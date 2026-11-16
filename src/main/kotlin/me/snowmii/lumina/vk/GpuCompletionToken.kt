package me.snowmii.lumina.vk

@JvmRecord
data class GpuCompletionToken(val contextId: Long, val value: Long) : Comparable<GpuCompletionToken> {
    init {
        require(contextId > 0L) { "contextId must be positive" }
        require(value >= 0L) { "value must not be negative" }
    }

    override fun compareTo(other: GpuCompletionToken): Int {
        require(contextId == other.contextId) { "Cannot compare completion tokens from different Vulkan contexts" }
        return value.compareTo(other.value)
    }
}
