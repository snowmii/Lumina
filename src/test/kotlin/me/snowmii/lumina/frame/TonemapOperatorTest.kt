package me.snowmii.lumina.frame

import kotlin.test.Test
import kotlin.test.assertEquals

class TonemapOperatorTest {

    @Test
    fun everyOperatorLoadsFromItsSavedIdAndUnknownIdsFallBack() {
        for (operator in TonemapOperator.entries) {
            assertEquals(operator, TonemapOperator.byId(operator.id))
            assertEquals(operator, TonemapOperator.byId(operator.id.uppercase()))
        }
        assertEquals(TonemapOperator.byId(null), TonemapOperator.byId("unknown"))
    }
}
