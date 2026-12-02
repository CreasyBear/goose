package com.noop.ui.goose

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class GooseMotionSpecTest {
    @Test fun transitionDurationsMatchTheNavigationContract() {
        assertEquals(160, GooseMotion.TAB_ENTER_MS)
        assertEquals(120, GooseMotion.TAB_EXIT_MS)
        assertEquals(180, GooseMotion.PUSH_ENTER_MS)
        assertEquals(120, GooseMotion.PUSH_EXIT_MS)
        assertEquals(150, GooseMotion.POP_MS)
    }

    @Test fun motionKeepsTheTwoEntryPointsWithoutPushScale() {
        val source = File("src/main/java/com/noop/ui/goose/GooseComponents.kt").readText()
        val motion = source.substringAfter("object GooseMotion {").substringBefore("\n}")
        assertTrue(motion.contains("fun drillTransition(isPush: Boolean)"))
        assertTrue(motion.contains("fun tabTransition()"))
        assertFalse(motion.contains("scaleIn("))
    }
}
