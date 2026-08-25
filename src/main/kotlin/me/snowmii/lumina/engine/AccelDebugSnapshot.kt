package me.snowmii.lumina.engine

/** World-space bounds of one BLAS instance in the current TLAS. */
data class AccelDebugBlas(
	val minBlockX: Int,
	val minBlockY: Int,
	val minBlockZ: Int,
	val maxBlockX: Int,
	val maxBlockY: Int,
	val maxBlockZ: Int,
	val cluster: Boolean,
	val triangleCount: Int,
)

/** Snapshot of the live HW acceleration structures for debug rendering. */
data class AccelDebugSnapshot(
	val ready: Boolean,
	val tlasInstanceCount: Int,
	val cameraSectionMinX: Int,
	val cameraSectionMinY: Int,
	val cameraSectionMinZ: Int,
	val blases: List<AccelDebugBlas>,
)
