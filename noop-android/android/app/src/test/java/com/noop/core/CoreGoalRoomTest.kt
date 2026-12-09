package com.noop.core

import com.noop.ui.goals.GoalsFixtures
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `hasRoom` decides whether Keep both is offered: an answer that leaves it out must never pass the goal ceiling. */
class CoreGoalRoomTest {
    @Test
    fun anOmittedHasRoomReadsAsNoRoom() {
        assertFalse(GoalsFixtures.onboarding(CoreGoalOnboarding.Draft(), limitKind = true, hasRoom = null).hasRoom)
        assertFalse(GoalsFixtures.editor(CoreGoalEditor.Draft(title = "Run"), limitKind = true, hasRoom = null).hasRoom)
    }

    @Test
    fun aSentHasRoomIsKept() {
        assertTrue(GoalsFixtures.onboarding(CoreGoalOnboarding.Draft(), hasRoom = true).hasRoom)
        assertTrue(GoalsFixtures.editor(CoreGoalEditor.Draft(title = "Run"), hasRoom = true).hasRoom)
    }
}
