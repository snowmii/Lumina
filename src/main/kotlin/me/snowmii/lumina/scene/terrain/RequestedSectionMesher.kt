package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.VertexSorting
import me.snowmii.lumina.LuminaRenderState
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.SectionBufferBuilderPack
import net.minecraft.client.renderer.SectionBufferBuilderPool
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.SectionPos
import net.minecraft.util.Util
import org.slf4j.LoggerFactory
import java.util.WeakHashMap

class RayOnlySectionCompiler internal constructor(mc: Minecraft) : SectionCompiler(
    false, mc.options.cutoutLeaves().get(), mc.modelManager.blockStateModelSet, mc.modelManager.fluidStateModelSet, mc.blockColors,
) {
    override fun compile(
        pos: SectionPos, region: RenderSectionRegion, sorting: VertexSorting, pack: SectionBufferBuilderPack,
    ): Results = LuminaRenderState.buildForRays { super.compile(pos, region, sorting, pack) }
}

internal interface SectionMeshingPool {
    fun `lumina$packCapacity`(): Int
}

internal object RequestedSectionMesher {
    private val logger = LoggerFactory.getLogger("lumina-mesher")
    private val scratchByPack = WeakHashMap<SectionBufferBuilderPack, CaptureScratch>()
    private var cachedCompiler: RayOnlySectionCompiler? = null
    private var cachedCutoutLeaves = false
    private var cachedBlockModels: Any? = null
    private var cachedFluidModels: Any? = null

    fun retainedScratchBytes(): Long = synchronized(scratchByPack) { scratchByPack.values.sumOf { it.retainedBytes } }

    fun compiler(): SectionCompiler {
        val mc = Minecraft.getInstance()
        val cutout = mc.options.cutoutLeaves().get()
        val blocks = mc.modelManager.blockStateModelSet
        val fluids = mc.modelManager.fluidStateModelSet
        cachedCompiler?.takeIf { cachedCutoutLeaves == cutout && cachedBlockModels === blocks && cachedFluidModels === fluids }
            ?.let { return it }
        return RayOnlySectionCompiler(mc).also {
            cachedCompiler = it; cachedCutoutLeaves = cutout; cachedBlockModels = blocks; cachedFluidModels = fluids
        }
    }

    fun pool(): SectionBufferBuilderPool = Minecraft.getInstance().gameRenderer.renderBuffers().sectionBufferPool()

    fun submit(
        key: Long, request: Long, region: RenderSectionRegion, compiler: SectionCompiler,
        pack: SectionBufferBuilderPack, maxMicromapLevel: Int, post: (MeshResult) -> Unit,
    ) {
        val pool = pool()
        Util.backgroundExecutor().execute {
            var packet: SectionBuildPacket? = null
            try {
                val origin = SectionPos.of(key)
                val results = compiler.compile(origin, region, VertexSorting.DISTANCE_TO_ORIGIN, pack)
                try {
                    val scratch = synchronized(scratchByPack) { scratchByPack.getOrPut(pack, ::CaptureScratch) }
                    captureSectionMeshes(region, origin.origin(), results, scratch) { mesh ->
                        packet = packSectionBuild(key, mesh, maxMicromapLevel)
                    }
                } finally {
                    results.release()
                }
            } catch (failure: RuntimeException) {
                logger.error("Meshing section {} failed", SectionPos.of(key), failure)
            } finally {
                pack.clearAll()
                pool.release(pack)
                post(MeshResult(key, request, packet))
            }
        }
    }
}
