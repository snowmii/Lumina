package me.snowmii.lumina.materials

import kotlin.test.Test
import kotlin.test.assertEquals

class EmissiveSpriteRuleTest {
    private fun state(emitting: Boolean, vararg sprites: String) = StateSprites(emitting, sprites.toSet())

    private fun resolve(states: List<StateSprites<String>>): List<Set<String>> {
        val nonEmitting = HashSet<String>()
        for (s in states) if (!s.emitting) nonEmitting += s.sprites
        return EmissiveSpriteRule.emissiveSprites(states, nonEmitting)
    }

    @Test
    fun exclusiveEmitterSpritesGlowAndSharedSpritesDoNot() {
        val unlit = state(false, "furnace_front", "furnace_side", "furnace_top")
        val lit = state(true, "furnace_front_on", "furnace_side", "furnace_top")
        val glowing = resolve(listOf(unlit, lit))
        assertEquals(emptySet(), glowing[0])
        assertEquals(setOf("furnace_front_on"), glowing[1])
    }

    @Test
    fun litRedstoneLampGlowsOnlyWithItsOwnSprite() {
        val off = state(false, "lamp")
        val on = state(true, "lamp_on")
        assertEquals(setOf("lamp_on"), resolve(listOf(off, on))[1])
    }

    @Test
    fun campfireFireGlowsAndSharedLogDoesNot() {
        val unlit = state(false, "campfire_log")
        val lit = state(true, "campfire_log_lit", "campfire_fire", "campfire_log")
        assertEquals(setOf("campfire_log_lit", "campfire_fire"), resolve(listOf(unlit, lit))[1])
    }

    @Test
    fun emitterWithoutExclusiveSpriteGlowsWithAllItsSprites() {
        val unlit = state(false, "ore")
        val lit = state(true, "ore")
        assertEquals(setOf("ore"), resolve(listOf(unlit, lit))[1])
    }

    @Test
    fun spritesSharedOnlyBetweenEmittersStayExclusive() {
        val a = state(true, "flame", "a_base")
        val b = state(true, "flame")
        val glowing = resolve(listOf(a, b))
        assertEquals(setOf("flame", "a_base"), glowing[0])
        assertEquals(setOf("flame"), glowing[1])
    }

    @Test
    fun emitterSpritesSharedWithAnyNonEmitterAreExcluded() {
        val stone = state(false, "y")
        val emitter = state(true, "x", "y")
        assertEquals(setOf("x"), resolve(listOf(stone, emitter))[1])
    }

    @Test
    fun fireStatesAreEachOtherExclusiveAndNonEmittersNeverGlow() {
        val fire0 = state(true, "fire_0", "fire_1")
        val fire1 = state(true, "fire_0")
        val air = state(false)
        val glowing = resolve(listOf(fire0, fire1, air))
        assertEquals(setOf("fire_0", "fire_1"), glowing[0])
        assertEquals(setOf("fire_0"), glowing[1])
        assertEquals(emptySet(), glowing[2])
    }

    @Test
    fun aModelThatMarksItsGlowIsTakenAtItsWord() {
        val bush = StateSprites(true, setOf("bush", "fireflies"), declared = setOf("fireflies"))
        assertEquals(setOf("fireflies"), resolve(listOf(bush))[0])
    }
}
