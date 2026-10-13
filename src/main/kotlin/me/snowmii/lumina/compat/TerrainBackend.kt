package me.snowmii.lumina.compat

import com.mojang.renderpearl.api.pipeline.RenderPipeline
import net.minecraft.resources.Identifier

/** Select by the actual vertex ABI, rather than whether Sodium happens to be installed. */
internal enum class TerrainBackend(private val shaderPath: String) {
    VANILLA("core/vanilla_terrain"),
    SODIUM("core/sodium_terrain");

    fun configure(builder: RenderPipeline.Builder) {
        val shader = Identifier.fromNamespaceAndPath("lumina", shaderPath)
        builder.withVertexShader(shader).withFragmentShader(shader)
    }

    companion object {
        fun forVertexShader(shader: Identifier?): TerrainBackend? = when (shader?.toString()) {
            "minecraft:core/terrain" -> VANILLA
            "sodium:blocks/block_layer_opaque" -> SODIUM
            else -> null
        }
    }
}
