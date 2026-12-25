package me.snowmii.lumina.scene

/** How far from a surface a ray starts and stops, the same as in math.glsl. */
internal const val RAY_ORIGIN_EPSILON = 1e-4f

/** How far to look past a face for the block on that side of it. */
internal const val FACE_PROBE = 1f / 32f
