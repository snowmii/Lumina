package me.snowmii.lumina.scene.features

import net.minecraft.SharedConstants
import net.minecraft.client.renderer.rendertype.RenderSetup
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.rendertype.RenderTypes
import net.minecraft.resources.Identifier
import net.minecraft.server.Bootstrap
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnlitRenderTypeTest {
    init {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val texture = Identifier.withDefaultNamespace("textures/entity/test.png")
    private val stateField = RenderType::class.java.getDeclaredField("state").apply { isAccessible = true }
    private val useLightmapField = RenderSetup::class.java.getDeclaredField("useLightmap").apply { isAccessible = true }

    private fun RenderType.ignoresWorldLightDirect(): Boolean =
        ignoresWorldLight(useLightmapField.getBoolean(stateField.get(this)))

    @Test
    fun everythingVanillaDrawsWithoutWorldLightGlows() {
        assertTrue(RenderTypes.eyes(texture).ignoresWorldLightDirect())
        assertTrue(RenderTypes.entityTranslucentEmissive(texture).ignoresWorldLightDirect())
        assertTrue(RenderTypes.energySwirl(texture, 0f, 0f).ignoresWorldLightDirect())
        assertTrue(RenderTypes.lightning().ignoresWorldLightDirect())
        assertTrue(RenderTypes.beaconBeam(texture, false).ignoresWorldLightDirect())
    }

    @Test
    fun ordinaryMobSkinsDoNotGlow() {
        val skins = RenderTypes::class.java.methods.filter {
            Modifier.isStatic(it.modifiers) && it.returnType == RenderType::class.java &&
                it.parameterTypes.contentEquals(arrayOf(Identifier::class.java)) && it.name.startsWith("entity") && "missive" !in it.name
        }
        assertFalse(skins.isEmpty())
        assertEquals(emptyList(), skins.filter { (it.invoke(null, texture) as RenderType).ignoresWorldLightDirect() }.map { it.name })
    }
}
