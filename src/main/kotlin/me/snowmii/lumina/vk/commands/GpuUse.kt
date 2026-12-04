package me.snowmii.lumina.vk.commands

import me.snowmii.lumina.vk.device.GpuCompletionToken

/** The latest submission that touches a reusable GPU resource. */
class GpuUse {
    private var last: GpuCompletionToken? = null

    fun mark(token: GpuCompletionToken) {
        if (last?.let { it < token } != false) last = token
    }

    fun isBusy(completed: GpuCompletionToken): Boolean = last?.let { it > completed } == true
}
