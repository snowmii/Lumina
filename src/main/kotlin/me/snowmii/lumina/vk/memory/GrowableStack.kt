package me.snowmii.lumina.vk.memory

import org.lwjgl.system.MemoryStack

/** A reusable native stack for batches too large for the thread's default one. */
class GrowableStack {
    private var stack: MemoryStack? = null

    fun ofAtLeast(bytes: Int): MemoryStack =
        stack?.takeIf { it.size >= bytes } ?: MemoryStack.create(bytes).also { stack = it }
}
