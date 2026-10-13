package me.snowmii.lumina.engine.geometry

import org.joml.Matrix4fc

internal fun normalizeRigidPositions(positions: FloatArray, inverse: Matrix4fc) {
    for (offset in positions.indices step 3) {
        val x = positions[offset]
        val y = positions[offset + 1]
        val z = positions[offset + 2]
        positions[offset] = inverse.m00() * x + inverse.m10() * y + inverse.m20() * z + inverse.m30()
        positions[offset + 1] = inverse.m01() * x + inverse.m11() * y + inverse.m21() * z + inverse.m31()
        positions[offset + 2] = inverse.m02() * x + inverse.m12() * y + inverse.m22() * z + inverse.m32()
    }
}

/** Keep double-precision world coordinates out of the float rotation/scale matrix until section subtraction. */
internal fun rigidSectionTransform(pose: Matrix4fc, cameraX: Double, cameraY: Double, cameraZ: Double,
                                   sectionX: Int, sectionY: Int, sectionZ: Int): FloatArray = floatArrayOf(
    pose.m00(), pose.m10(), pose.m20(), (cameraX + pose.m30() - sectionX * 16.0).toFloat(),
    pose.m01(), pose.m11(), pose.m21(), (cameraY + pose.m31() - sectionY * 16.0).toFloat(),
    pose.m02(), pose.m12(), pose.m22(), (cameraZ + pose.m32() - sectionZ * 16.0).toFloat(),
)
