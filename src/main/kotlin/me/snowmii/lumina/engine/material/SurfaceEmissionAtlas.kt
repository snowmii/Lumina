package me.snowmii.lumina.engine.material

/** First-frame texel emission, distinct from sprite maxima used for triangle admission. */
internal class SurfaceEmissionAtlas(val width: Int, val height: Int, val pixels: ByteArray) {
    companion object {
        val EMPTY = SurfaceEmissionAtlas(0, 0, ByteArray(0))
    }
}
