package me.snowmii.lumina.vk.commands

import me.snowmii.lumina.vk.CompletionToken

/** The latest submission that touches a reusable GPU resource. */
class GpuUse {
    private var last: CompletionToken? = null

    fun mark(token: CompletionToken) {
        if (last?.let { it < token } != false) last = token
    }

    fun isBusy(completed: CompletionToken): Boolean = last?.let { it > completed } == true
}
