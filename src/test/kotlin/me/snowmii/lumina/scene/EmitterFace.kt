package me.snowmii.lumina.scene

import net.minecraft.core.BlockPos
import org.joml.Vector2f
import org.joml.Vector3f

/** One glowing face spelled out, for building lights by hand and looking into collected ones. */
data class EmitterFace(
    val origin: Vector3f, val e1: Vector3f, val e2: Vector3f,
    val uv: Vector2f, val uvE1: Vector2f, val uvE2: Vector2f,
    val emission: Float, val tint: Int, val texture: Int, val flags: Int,
) {
    val lone: Boolean get() = flags and EmissiveQuads.LONE != 0
    val tiles: Int get() = (flags ushr EmissiveQuads.TILES_SHIFT and EmissiveQuads.MAX_TILES - 1) + 1
}

fun surfaceLight(owner: LightOwner, origin: BlockPos, faces: List<EmitterFace>) = SurfaceLight(
    owner, origin,
    EmitterFaces(
        faces.size,
        faces.flatMap { listOf(it.origin.x, it.origin.y, it.origin.z, it.e1.x, it.e1.y, it.e1.z, it.e2.x, it.e2.y, it.e2.z, it.uv.x, it.uv.y, it.uvE1.x, it.uvE1.y, it.uvE2.x, it.uvE2.y, it.emission) }.toFloatArray(),
        faces.flatMap { listOf(it.tint, it.texture, it.flags) }.toIntArray(),
    ),
)

val SurfaceLight.quads: List<EmitterFace>
    get() = List(faces.count) { i ->
        val f = faces.floats.copyOfRange(i * EmitterFaces.FLOAT_STRIDE, (i + 1) * EmitterFaces.FLOAT_STRIDE)
        val k = faces.ints.copyOfRange(i * EmitterFaces.INT_STRIDE, (i + 1) * EmitterFaces.INT_STRIDE)
        EmitterFace(
            Vector3f(f[0], f[1], f[2]), Vector3f(f[3], f[4], f[5]), Vector3f(f[6], f[7], f[8]),
            Vector2f(f[9], f[10]), Vector2f(f[11], f[12]), Vector2f(f[13], f[14]),
            f[15], k[EmitterFaces.TINT], k[EmitterFaces.TEXTURE], k[EmitterFaces.FLAGS],
        )
    }
