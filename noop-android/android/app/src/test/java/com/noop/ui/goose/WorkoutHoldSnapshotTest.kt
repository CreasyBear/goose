package com.noop.ui.goose


import com.noop.ui.strain.holdMountedSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Saving a workout edit changes the detail key; the page must keep its mounted content until the new load lands. */
class WorkoutHoldSnapshotTest {
    @Test fun aReloadAfterAnEditKeepsTheMountedContent() {
        assertEquals("running page", holdMountedSnapshot(null, "running page"))
    }

    @Test fun theNewLoadReplacesTheMountedContent() {
        assertEquals("cycling page", holdMountedSnapshot("cycling page", "running page"))
    }

    @Test fun nothingIsShownBeforeTheFirstLoad() {
        assertNull(holdMountedSnapshot<String>(null, null))
    }
}
