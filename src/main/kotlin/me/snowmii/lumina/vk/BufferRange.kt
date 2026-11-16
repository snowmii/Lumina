package me.snowmii.lumina.vk

@JvmRecord
data class BufferRange(val buffer: DeviceBuffer, val offset: Long, val size: Long) {
    init {
        require(offset >= 0L && size > 0L && offset <= buffer.size() - size) { "Range exceeds buffer" }
    }
}
