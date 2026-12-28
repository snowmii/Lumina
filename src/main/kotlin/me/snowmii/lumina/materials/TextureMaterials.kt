package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import me.snowmii.lumina.mixin.accessor.TextureAtlasAccessor
import me.snowmii.lumina.vk.PatchedTextureSpec
import me.snowmii.lumina.vk.commands.Rgba8Patch
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.math.roundToInt

/** Pack materials of every texture outside the block atlas: a normal and a material texture laid out like the texture itself. */
internal object TextureMaterials {
    const val TEXTURES = 2
    private val logger = LoggerFactory.getLogger("lumina-pbr")

    private class Region(val id: Identifier, val x: Int, val y: Int, val width: Int, val height: Int)

    /** Null when the pack has nothing for this texture. The returned work reads files, so it runs in the background. */
    fun of(resources: ResourceManager, location: Identifier, texture: AbstractTexture): (() -> List<PatchedTextureSpec>?)? {
        val width = texture.textureView.getWidth(0)
        val height = texture.textureView.getHeight(0)
        if (texture !is TextureAtlas) return ofFile(resources, location, width, height)
        val glow = BlockAtlasIngest.packGlow
        val regions = (texture as TextureAtlasAccessor).`lumina$sprites`().mapNotNull { sprite ->
            val id = sprite.contents().name()
            if (!BlockAtlasIngest.mayHaveCompanion(resources, id) && glow.alphasOf(resources, id).isEmpty()) null
            else Region(
                id, (sprite.u0 * width).roundToInt(), (sprite.v0 * height).roundToInt(),
                sprite.contents().width(), sprite.contents().height(),
            )
        }
        return if (regions.isEmpty()) null else load(resources, location, width, height, regions)
    }

    fun ofFile(resources: ResourceManager, file: Identifier, width: Int, height: Int): (() -> List<PatchedTextureSpec>?)? =
        if (!SpriteSource.TEXTURE_ID_CONVERTER.matches(file)) null
        else ofSprite(resources, SpriteSource.TEXTURE_ID_CONVERTER.fileToId(file), width, height, file)

    fun ofSprite(
        resources: ResourceManager, id: Identifier, width: Int, height: Int, location: Identifier = id,
    ): (() -> List<PatchedTextureSpec>?)? =
        if (width <= 0 || height <= 0 || !BlockAtlasIngest.mayHaveCompanion(resources, id)) null
        else load(resources, location, width, height, listOf(Region(id, 0, 0, width, height)))

    private fun load(
        resources: ResourceManager, location: Identifier, width: Int, height: Int, regions: List<Region>,
    ): () -> List<PatchedTextureSpec>? {
        val revision = BlockAtlasIngest.revision
        return {
            val emission = EmissionTexels(width, height)
            specs(resources, width, height, regions, emission)?.also {
                if (emission.glows && BlockAtlasIngest.revision == revision) Emission.setAtlas(emission, location)
            }
        }
    }

    private fun specs(
        resources: ResourceManager, width: Int, height: Int, regions: List<Region>, emission: EmissionTexels,
    ): List<PatchedTextureSpec>? {
        val normals = ArrayList<Rgba8Patch>(regions.size)
        val materials = ArrayList<Rgba8Patch>(regions.size)
        for (region in regions) try {
            val (normal, material) = read(resources, region, emission) ?: continue
            normals += region.patch(normal); materials += region.patch(material)
        } catch (e: IOException) {
            logger.warn("Drawing {} without its pack material", region.id, e)
        }
        return if (materials.isEmpty()) null else listOf(
            PatchedTextureSpec(width, height, DEFAULT_NORMAL_AO, normals),
            PatchedTextureSpec(width, height, DEFAULT_UNMAPPED_MATERIAL, materials),
        )
    }

    private fun read(resources: ResourceManager, region: Region, emission: EmissionTexels): Pair<IntArray, IntArray>? {
        val w = region.width
        val h = region.height
        val base = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(region.id))
            .orElse(null)?.open()?.use(NativeImage::read) ?: return null
        base.use {
            val (normal, specular) =
                BlockAtlasIngest.loadCompanionPair(resources, region.id, base.width, base.height, w, h)
            normal.use {
                specular.use {
                    val alphas = BlockAtlasIngest.packGlow.alphasOf(resources, region.id)
                    val material = IntArray(w * h) { i ->
                        val authored = specular?.get(i % w, i / w) ?: DEFAULT_MATERIAL
                        if (base.getPixel(i % w, i / w) ushr 24 in alphas) withEmissionByte(authored, EMISSION_AUTHORED_MAX)
                        else authored
                    }
                    val glows = material.any { emissionByte(it) > 0 }
                    if (normal == null && specular == null && !glows) return null
                    if (!glows) for (i in material.indices) material[i] = unmappedEmissionPixel(material[i])
                    else writeEmissionTexels(
                        emission, region.x, region.y, w, h,
                        ShortArray(w * h) { i ->
                            glowTexel(base.getPixel(i % w, i / w), LabPbrAdapter.emissionStrength(emissionByte(material[i]))).toShort()
                        },
                        authored = true,
                    )
                    return IntArray(w * h) { normal?.get(it % w, it / w) ?: DEFAULT_NORMAL_AO } to material
                }
            }
        }
    }

    private fun Region.patch(argb: IntArray): Rgba8Patch {
        val rgba = ByteArray(argb.size * 4)
        for ((i, px) in argb.withIndex()) {
            rgba[i * 4] = (px ushr 16).toByte(); rgba[i * 4 + 1] = (px ushr 8).toByte()
            rgba[i * 4 + 2] = px.toByte(); rgba[i * 4 + 3] = (px ushr 24).toByte()
        }
        return Rgba8Patch(x, y, width, height, rgba)
    }
}

/** Texture opacities that a pack's item shader draws as glowing, read from the list the pack ships with that shader. */
internal class PackGlow private constructor(private val pack: String?, private val alphas: Set<Int>) {
    fun alphasOf(resources: ResourceManager, id: Identifier): Set<Int> =
        if (pack != null && pack == resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)?.sourcePackId()) alphas
        else emptySet()

    companion object {
        val NONE = PackGlow(null, emptySet())
        private val LIST = Identifier.withDefaultNamespace("shaders/include/emissives.glsl")
        private val GLOWING_ALPHA = Regex("""alphaByte\s*==\s*(\d+)""")

        fun of(resources: ResourceManager): PackGlow = resources.getResource(LIST).orElse(null)
            ?.let { list -> PackGlow(list.sourcePackId(), parse(list.openAsReader().use { it.readText() })) } ?: NONE

        fun parse(shader: String): Set<Int> = GLOWING_ALPHA.findAll(shader).mapTo(HashSet()) { it.groupValues[1].toInt() }
    }
}
