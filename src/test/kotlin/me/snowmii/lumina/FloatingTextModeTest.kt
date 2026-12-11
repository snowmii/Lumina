package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.features.EntityCaptureRole
import me.snowmii.lumina.engine.accel.features.classifyFloatingEntity
import me.snowmii.lumina.setting.FloatingTextMode
import kotlin.test.Test
import kotlin.test.assertEquals

class FloatingTextModeTest {
    @Test
    fun textDisplayRoutesByFloatingTextMode() {
        assertEquals(
            EntityCaptureRole.OVERLAY_ONLY,
            classifyFloatingEntity(isTextDisplay = true, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.RAYTRACE,
            classifyFloatingEntity(isTextDisplay = true, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = FloatingTextMode.RAYTRACED),
        )
    }

    @Test
    fun invisibleEmptyArmorStandSkipsMarkersAndRoutesHologramsByMode() {
        assertEquals(
            EntityCaptureRole.OVERLAY_ONLY,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = true, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.RAYTRACE,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = true, mode = FloatingTextMode.RAYTRACED),
        )
        assertEquals(
            EntityCaptureRole.SKIP,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = false, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.SKIP,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = false, mode = FloatingTextMode.RAYTRACED),
        )
        for (mode in FloatingTextMode.entries) {
            assertEquals(
                EntityCaptureRole.RAYTRACE,
                classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = mode),
            )
        }
    }
}
