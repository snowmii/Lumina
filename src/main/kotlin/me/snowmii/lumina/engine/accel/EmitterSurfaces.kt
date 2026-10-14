package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Fifteen words per affine UV rectangle: cell, origin xyz, full U/V edges, UV min/max, encoded emission.
 * Rectangles are direction proposals, so nonrectangular triangles may overdraw without inventing emission.
 * Paired quad triangles share a rectangle. Worker-side extraction retains no borrowed mesh arrays.
 */
internal fun sectionEmitterSurfaces(accel: SectionAccelArrays): IntArray {
    val faces = HashMap<Int, MutableList<FloatArray>>()
    val out = ArrayList<Int>()
    for (t in 0..<accel.triangleCount) {
        val attr = t * TriangleRecord.UINTS
        val emission = Float.fromBits(accel.attrs[attr + 7])
        if (emission == 0f || !emission.isFinite()) continue
        val b = t * 9
        val cell = emitterCell(accel.vertices, b)
        if (cell < 0) continue
        val uv = FloatArray(6) { Float.fromBits(accel.attrs[attr + it]) }
        val u0 = minOf(uv[0], uv[2], uv[4]); val u1 = maxOf(uv[0], uv[2], uv[4])
        val v0 = minOf(uv[1], uv[3], uv[5]); val v1 = maxOf(uv[1], uv[3], uv[5])
        val determinant = (uv[2] - uv[0]) * (uv[5] - uv[1]) - (uv[4] - uv[0]) * (uv[3] - uv[1])
        if (abs(determinant) < 1e-12f || !(u1 > u0 && v1 > v0)) continue
        val face = FloatArray(14)
        for (axis in 0..2) {
            val p0 = accel.vertices[b + axis]
            val e1 = accel.vertices[b + 3 + axis] - p0
            val e2 = accel.vertices[b + 6 + axis] - p0
            val du = (e1 * (uv[5] - uv[1]) - e2 * (uv[3] - uv[1])) / determinant
            val dv = (e2 * (uv[2] - uv[0]) - e1 * (uv[4] - uv[0])) / determinant
            val origin = when (axis) { 0 -> cell and 15; 1 -> (cell shr 4) and 15; else -> cell shr 8 }
            face[axis] = p0 + du * (u0 - uv[0]) + dv * (v0 - uv[1]) - origin
            face[3 + axis] = du * (u1 - u0)
            face[6 + axis] = dv * (v1 - v0)
        }
        val nx = face[4] * face[8] - face[5] * face[7]
        val ny = face[5] * face[6] - face[3] * face[8]
        val nz = face[3] * face[7] - face[4] * face[6]
        if (!(sqrt(nx * nx + ny * ny + nz * nz) > 1e-7f)) continue
        face[9] = u0; face[10] = v0; face[11] = u1; face[12] = v1; face[13] = emission
        if (face.any { !it.isFinite() }) continue
        val previous = faces.getOrPut(cell) { ArrayList() }
        if (previous.any { old -> face.indices.all { abs(face[it] - old[it]) < 1e-5f } }) continue
        // Bound shader PDF work for unusual models; uniform box proposal retains their support.
        if (previous.size >= 32) continue
        previous.add(face)
        out.add(cell)
        face.forEach { out.add(it.toRawBits()) }
    }
    return out.toIntArray()
}
