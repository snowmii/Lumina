package me.snowmii.lumina.scene.features

import net.minecraft.SharedConstants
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

    @Test
    fun everythingVanillaDrawsWithoutWorldLightGlows() {
        assertTrue(RenderTypes.eyes(texture).ignoresWorldLight())
        assertTrue(RenderTypes.entityTranslucentEmissive(texture).ignoresWorldLight())
        assertTrue(RenderTypes.energySwirl(texture, 0f, 0f).ignoresWorldLight())
        assertTrue(RenderTypes.lightning().ignoresWorldLight())
        assertTrue(RenderTypes.beaconBeam(texture, false).ignoresWorldLight())
    }

    @Test
    fun ordinaryMobSkinsDoNotGlow() {
        val skins = RenderTypes::class.java.methods.filter {
            Modifier.isStatic(it.modifiers) && it.returnType == RenderType::class.java &&
                it.parameterTypes.contentEquals(arrayOf(Identifier::class.java)) && it.name.startsWith("entity") && "missive" !in it.name
        }
        assertFalse(skins.isEmpty())
        assertEquals(emptyList(), skins.filter { (it.invoke(null, texture) as RenderType).ignoresWorldLight() }.map { it.name })
    }
}
