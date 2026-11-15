package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexSorting
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.SectionBufferBuilderPack
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor

internal object RequestedSectionMesher {
    private val workers = Executors.newFixedThreadPool(WORKER_COUNT) { task ->
        Thread(task, "Lumina section mesher").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    } as ThreadPoolExecutor
    private val buffers = ThreadLocal.withInitial { SectionBufferBuilderPack() }

    val backlog: Int get() = workers.queue.size

    fun compiler(): SectionCompiler {
        val mc = Minecraft.getInstance()
        return SectionCompiler(
            mc.options.ambientOcclusion().get(),
            mc.options.cutoutLeaves().get(),
            mc.modelManager.blockStateModelSet,
            mc.modelManager.fluidStateModelSet,
            mc.blockColors,
        )
    }

    fun submit(level: ClientLevel, key: Long, compiler: SectionCompiler, regions: RenderRegionCache) {
        val region = regions.createRegion(level, key)
        val pos = SectionPos.of(key)
        workers.execute {
            val pack = buffers.get()
            try {
                compiler.compile(pos, region, VertexSorting.DISTANCE_TO_ORIGIN, pack).release()
            } finally {
                pack.clearAll()
            }
        }
    }

    private const val WORKER_COUNT = 2
}
