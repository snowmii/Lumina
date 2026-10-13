package me.snowmii.lumina.compat

import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderType
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.resources.Identifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TerrainBackendTest {
    @Test
    fun vanillaSeparateAndIndirectLayersUseOwnedShadersWithoutChangingTheirAbi() {
        val sources = listOf(
            RenderPipelines.SOLID_TERRAIN, RenderPipelines.SOLID_TERRAIN_MULTIDRAW,
            RenderPipelines.CUTOUT_TERRAIN, RenderPipelines.CUTOUT_TERRAIN_MULTIDRAW,
            RenderPipelines.TRANSLUCENT_TERRAIN, RenderPipelines.TRANSLUCENT_TERRAIN_MULTIDRAW,
        )
        for (source in sources) {
            val backend = TerrainBackend.forVertexShader(source.shaders[ShaderType.VERTEX])
            assertEquals(TerrainBackend.VANILLA, backend)
            val snippet = if (source.vertexFormatBindings[1] != null) {
                RenderPipelines.MULTIDRAW_TERRAIN_SNIPPET
            } else RenderPipelines.TERRAIN_SNIPPET
            val builder = RenderPipeline.builder(snippet)
                .withLocation(Identifier.fromNamespaceAndPath("lumina", "test/terrain"))
                .withShaderDefine("LUMINA_NORMALS")
            backend!!.configure(builder)
            val adapted = builder.build()
            assertEquals(source.vertexFormatBindings, adapted.vertexFormatBindings)
            assertEquals(source.primitiveTopology, adapted.primitiveTopology)
            assertEquals(source.pushConstantSize(), adapted.pushConstantSize())
            for (stage in listOf(ShaderType.VERTEX, ShaderType.FRAGMENT)) {
                assertEquals("lumina:core/vanilla_terrain", adapted.shaders[stage].toString())
            }
        }
    }

    @Test
    fun sodiumSelectionRequiresItsVertexAbiAndDoesNotClaimOtherShaders() {
        val backend = TerrainBackend.forVertexShader(Identifier.parse("sodium:blocks/block_layer_opaque"))
        assertEquals(TerrainBackend.SODIUM, backend)
        val builder = RenderPipeline.builder(RenderPipelines.TERRAIN_SNIPPET)
            .withLocation(Identifier.parse("lumina:test/sodium"))
        backend!!.configure(builder)
        assertEquals("lumina:core/sodium_terrain", builder.build().shaders[ShaderType.FRAGMENT].toString())
        assertNull(TerrainBackend.forVertexShader(Identifier.parse("minecraft:core/entity")))
        assertNull(TerrainBackend.forVertexShader(null))
    }
}
