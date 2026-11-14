package me.snowmii.lumina.engine.material

import kotlin.test.Test
import kotlin.test.assertEquals

class EmissiveSpriteRuleTest {
    private fun state(emitting: Boolean, vararg sprites: String) = StateSprites(emitting, sprites.toSet())

    @Test
    fun exclusiveEmitterSpritesGlowAndSharedSpritesDoNot() {
        val unlit = state(false, "furnace_front", "furnace_side", "furnace_top")
        val lit = state(true, "furnace_front_on", "furnace_side", "furnace_top")
        val glowing = EmissiveSpriteRule.emissiveSprites(listOf(unlit, lit))
        assertEquals(emptySet(), glowing[0])
        assertEquals(setOf("furnace_front_on"), glowing[1])
    }

    @Test
    fun litRedstoneLampGlowsOnlyWithItsOwnSprite() {
        val off = state(false, "lamp")
        val on = state(true, "lamp_on")
        assertEquals(setOf("lamp_on"), EmissiveSpriteRule.emissiveSprites(listOf(off, on))[1])
    }

    @Test
    fun campfireFireGlowsAndSharedLogDoesNot() {
        val unlit = state(false, "campfire_log")
        val lit = state(true, "campfire_log_lit", "campfire_fire", "campfire_log")
        assertEquals(setOf("campfire_log_lit", "campfire_fire"), EmissiveSpriteRule.emissiveSprites(listOf(unlit, lit))[1])
    }

    @Test
    fun emitterWithoutExclusiveSpriteGlowsWithAllItsSprites() {
        val unlit = state(false, "ore")
        val lit = state(true, "ore")
        assertEquals(setOf("ore"), EmissiveSpriteRule.emissiveSprites(listOf(unlit, lit))[1])
    }

    @Test
    fun spritesSharedOnlyBetweenEmittersStayExclusive() {
        val a = state(true, "flame", "a_base")
        val b = state(true, "flame")
        val glowing = EmissiveSpriteRule.emissiveSprites(listOf(a, b))
        assertEquals(setOf("flame", "a_base"), glowing[0])
        assertEquals(setOf("flame"), glowing[1])
    }

    @Test
    fun emitterSpritesSharedWithAnyNonEmitterAreExcluded() {
        val stone = state(false, "y")
        val emitter = state(true, "x", "y")
        assertEquals(setOf("x"), EmissiveSpriteRule.emissiveSprites(listOf(stone, emitter))[1])
    }

    @Test
    fun fireStatesAreEachOtherExclusiveAndNonEmittersNeverGlow() {
        val fire0 = state(true, "fire_0", "fire_1")
        val fire1 = state(true, "fire_0")
        val air = state(false)
        val glowing = EmissiveSpriteRule.emissiveSprites(listOf(fire0, fire1, air))
        assertEquals(setOf("fire_0", "fire_1"), glowing[0])
        assertEquals(setOf("fire_0"), glowing[1])
        assertEquals(emptySet(), glowing[2])
    }
}
