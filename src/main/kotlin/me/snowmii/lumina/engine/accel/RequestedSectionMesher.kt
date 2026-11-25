package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexSorting
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.util.Util
import net.minecraft.world.phys.Vec3

/**
 * Compiler for ray-requested sections. Only the vertex meshes are read, so `SectionCompilerMixin` skips
 * translucent index sorting and visibility-graph resolution for it.
 */
class RayOnlySectionCompiler internal constructor(mc: Minecraft) : SectionCompiler(
    mc.options.ambientOcclusion().get(),
    mc.options.cutoutLeaves().get(),
    mc.modelManager.blockStateModelSet,
    mc.modelManager.fluidStateModelSet,
    mc.blockColors,
)

internal object RequestedSectionMesher {
    private class Task(val pos: SectionPos, val region: RenderSectionRegion, val compiler: SectionCompiler, val finished: () -> Unit)

    private val tasks = ArrayList<Task>()
    @Volatile var camera: Vec3 = Vec3.ZERO

    fun compiler(): SectionCompiler = RayOnlySectionCompiler(Minecraft.getInstance())

    fun submit(level: ClientLevel, key: Long, compiler: SectionCompiler, regions: RenderRegionCache, finished: () -> Unit) {
        val task = Task(SectionPos.of(key), regions.createRegion(level, key), compiler, finished)
        synchronized(tasks) { tasks.add(task) }
        Util.backgroundExecutor().execute(::runNearest)
    }

    private fun runNearest() {
        val pool = Minecraft.getInstance().gameRenderer.renderBuffers().sectionBufferPool()
        val pack = pool.acquire() ?: return
        val task = takeNearest()
        if (task == null) {
            pool.release(pack)
            return
        }
        try {
            task.compiler.compile(task.pos, task.region, VertexSorting.DISTANCE_TO_ORIGIN, pack).release()
        } finally {
            pack.clearAll()
            pool.release(pack)
            task.finished()
            Util.backgroundExecutor().execute(::runNearest)
        }
    }

    private fun takeNearest(): Task? = synchronized(tasks) {
        val eye = camera
        val index = tasks.indices.minByOrNull { distanceSqr(tasks[it].pos, eye) } ?: return null
        val last = tasks.removeLast()
        if (index == tasks.size) last else tasks.set(index, last)
    }

    private fun distanceSqr(pos: SectionPos, eye: Vec3): Double {
        val dx = pos.minBlockX() + 8.0 - eye.x
        val dy = pos.minBlockY() + 8.0 - eye.y
        val dz = pos.minBlockZ() + 8.0 - eye.z
        return dx * dx + dy * dy + dz * dz
    }

    fun clear() = synchronized(tasks) { tasks.clear() }
}
