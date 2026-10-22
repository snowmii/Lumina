package me.snowmii.lumina.engine.accel.slot

/**
 * Constants and byte-offset math for Paged Geometry Table Indexing.
 *
 * Each logical slot s is assigned a fixed 176-byte page (2 records * 88 bytes)
 * corresponding to Opaque (geom=0) and Non-Opaque (geom=1) geometry layers.
 * The instanceCustomIndex in the TLAS descriptor is set to s * 2, so that
 * shaders directly evaluate:
 *   tableIndex = instanceCustomIndex + geom = s * 2 + geom
 * which directly maps to std430 offset: (s * 2 + geom) * 88 = s * 176 + geom * 88 bytes.
 */
object PagedGeometryTable {
    /** 88 bytes matching `struct LuminaGeometryInfo` in rt_query.glsl. */
    const val GEOMETRY_INFO_BYTES = 88L

    /** Maximum geometry layers per section BLAS (Opaque = 0, Non-Opaque = 1). */
    const val MAX_SECTION_GEOMETRIES = 2

    /** 176 bytes per logical slot page (2 * 88 bytes). */
    const val SLOT_GEOMETRY_PAGE_BYTES = MAX_SECTION_GEOMETRIES * GEOMETRY_INFO_BYTES // 176L

    /** 64 bytes matching `VkAccelerationStructureInstanceKHR`. */
    const val INSTANCE_BYTES = 64L

    /** Computes the byte offset in the GPU GeometryTable buffer for slot [slot]. */
    fun geometryTableOffset(slot: Int): Long = slot.toLong() * SLOT_GEOMETRY_PAGE_BYTES

    /** Computes the base geometry record index for slot [slot] encoded into instanceCustomIndex. */
    fun baseGeometryRecordIndex(slot: Int): Int = slot * MAX_SECTION_GEOMETRIES
}
