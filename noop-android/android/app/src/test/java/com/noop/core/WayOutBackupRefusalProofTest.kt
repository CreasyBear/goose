package com.noop.core

import android.app.Application
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Way-out behaviour proof, audit finding 6 "a stuck food action blocks every backup and the screen does not say why".
 *
 * Export refuses while a food write is unfinished (CoreBackup.kt:122-124) with `unfinishedFoodExport`, whose text is
 * the same sentence as every other export failure (CoreBackup.kt:105-106, :138-139). The backup screen shows that
 * sentence with a Retry that runs the same export again (GooseLocalBackupScreen.kt:1321-1329), and the prompt to finish
 * the stuck action only shows on that action's own day (GooseRoot.kt:480).
 *
 * Expected to FAIL on rc-h16 (identical text). Not run: written without a build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WayOutBackupRefusalProofTest {

    @Test fun theUnfinishedFoodRefusalSaysWhatToFinish() {
        assertNotEquals(
            "the refusal must name the unfinished food change, not the generic failure",
            "The backup could not be verified. Your data is still on this device.",
            CoreBackup.unfinishedFoodExport.why,
        )
    }
}
