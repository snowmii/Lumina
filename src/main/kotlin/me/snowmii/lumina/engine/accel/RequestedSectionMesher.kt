package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexSorting
import me.snowmii.lumina.LuminaRenderState
import me.snowmii.lumina.engine.geometry.CaptureScratch
import me.snowmii.lumina.engine.geometry.captureSectionMeshes
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.SectionBufferBuilderPack
import net.minecraft.client.renderer.SectionBufferBuilderPool
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.util.Util
import net.minecraft.world.phys.Vec3
import org.slf4j.LoggerFactory
import java.util.WeakHashMap

/**
 * Compiler for ray-requested sections. `SectionCompilerMixin` skips translucent index sorting for it.
 */
class RayOnlySectionCompiler internal constructor(mc: Minecraft) : SectionCompiler(
    false,
    mc.options.cutoutLeaves().get(),
    mc.modelManager.blockStateModelSet,
    mc.modelManager.fluidStateModelSet,
    mc.blockColors,
) {
    override fun compile(
        pos: SectionPos, region: RenderSectionRegion, sorting: VertexSorting, pack: SectionBufferBuilderPack,
    ): Results = LuminaRenderState.buildForRays { super.compile(pos, region, sorting, pack) }
}

internal fun sectionDistanceSqr(key: Long, eye: Vec3): Double {
    val half = SectionPos.SECTION_SIZE / 2.0
    val dx = SectionPos.sectionToBlockCoord(SectionPos.x(key)) + half - eye.x
    val dy = SectionPos.sectionToBlockCoord(SectionPos.y(key)) + half - eye.y
    val dz = SectionPos.sectionToBlockCoord(SectionPos.z(key)) + half - eye.z
    return dx * dx + dy * dy + dz * dz
}

internal interface SectionMeshingPool {
    fun `lumina$packCapacity`(): Int
}

/** Runs one compile and ray-mesh capture per acquired vanilla buffer pack. */
internal object RequestedSectionMesher {
    private val logger = LoggerFactory.getLogger("lumina-mesher")
    private val scratchByPack = WeakHashMap<SectionBufferBuilderPack, CaptureScratch>()

    private var cachedCompiler: RayOnlySectionCompiler? = null
    private var cachedCutoutLeaves = false
    private var cachedBlockModels: Any? = null
    private var cachedFluidModels: Any? = null

    fun retainedScratchBytes(): Long = synchronized(scratchByPack) {
        scratchByPack.values.sumOf { it.retainedBytes }
    }

    fun compiler(): SectionCompiler {
        val mc = Minecraft.getInstance()
        val cutout = mc.options.cutoutLeaves().get()
        val blocks = mc.modelManager.blockStateModelSet
        val fluids = mc.modelManager.fluidStateModelSet
        val current = cachedCompiler
        if (current != null && cachedCutoutLeaves == cutout &&
            cachedBlockModels === blocks && cachedFluidModels === fluids) {
            return current
        }
        return RayOnlySectionCompiler(mc).also {
            cachedCompiler = it
            cachedCutoutLeaves = cutout
            cachedBlockModels = blocks
            cachedFluidModels = fluids
        }
    }

    fun pool(): SectionBufferBuilderPool = Minecraft.getInstance().gameRenderer.renderBuffers().sectionBufferPool()

    fun submit(
        key: Long,
        request: Long,
        region: RenderSectionRegion,
        compiler: SectionCompiler,
        pack: SectionBufferBuilderPack,
        post: (MeshResult) -> Unit,
    ) {
        val pool = pool()
        Util.backgroundExecutor().execute {
            var packet: SectionBuildPacket? = null
            try {
                packet = mesh(key, region, compiler, pack)
            } finally {
                pool.release(pack)
                post(MeshResult(key, request, packet))
            }
        }
    }

    private fun mesh(key: Long, region: RenderSectionRegion, compiler: SectionCompiler,
        pack: SectionBufferBuilderPack): SectionBuildPacket? = try {
        val origin = SectionPos.of(key)
        val results = compiler.compile(origin, region, VertexSorting.DISTANCE_TO_ORIGIN, pack)
        try {
            var packet: SectionBuildPacket? = null
            val scratch = synchronized(scratchByPack) { scratchByPack.getOrPut(pack, ::CaptureScratch) }
            val visibility = packVisibilitySet(results.visibilitySet)
            captureSectionMeshes(region, origin.origin(), results, scratch) {
                packet = packSectionBuild(key, it, visibility, scratch.packScratch)
            }
            packet
        } finally {
            results.release()
        }
    } catch (failure: RuntimeException) {
        logger.error("Meshing section {} failed", SectionPos.of(key), failure)
        null
    } finally {
        pack.clearAll()
    }
}
