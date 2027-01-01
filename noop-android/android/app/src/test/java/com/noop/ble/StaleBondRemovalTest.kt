package com.noop.ble

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.TestBleApplication
import com.noop.ui.BluetoothControl
import com.noop.ui.BluetoothGate
import com.noop.ui.BluetoothSafetyPage
import com.noop.ui.DiagnosticsRead
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #1635: when NOOP may delete a pairing from the user's phone, and reachable Diagnostics UI toggle wiring.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class StaleBondRemovalTest {
    @get:Rule val composeRule = createComposeRule()

    private fun ok(
        optedIn: Boolean = true,
        isWhoop5: Boolean = true,
        osBonded: Boolean = true,
        failures: Int = STALE_BOND_REMOVAL_THRESHOLD,
        already: Boolean = false,
    ) = shouldRemoveStaleBond(optedIn, isWhoop5, osBonded, failures, already)

    @Test
    fun `the streak at threshold, opted in, on a bonded 5MG, clears the pairing`() {
        assertTrue(ok())
    }

    @Test
    fun `no switch, no bond removal - deleting a pairing never rides in on other consent`() {
        assertFalse(ok(optedIn = false))
        // ...not even far past the threshold.
        assertFalse(ok(optedIn = false, failures = 500))
    }

    @Test
    fun `a WHOOP 4 is never touched - it bonds by the route it always has`() {
        assertFalse(ok(isWhoop5 = false))
    }

    @Test
    fun `nothing to remove when the OS holds no bond`() {
        assertFalse(ok(osBonded = false))
    }

    @Test
    fun `one drop is a transient, not a stale pairing`() {
        for (n in 0 until STALE_BOND_REMOVAL_THRESHOLD) {
            assertFalse("failures=$n must not remove", ok(failures = n))
        }
        assertTrue(ok(failures = STALE_BOND_REMOVAL_THRESHOLD))
    }

    @Test
    fun `exactly once per streak - a second failure does not delete a second pairing`() {
        assertFalse(ok(already = true))
        assertFalse(ok(already = true, failures = 500))
    }

    @Test
    fun `it waits longer than the guide, which asks the user first`() {
        // The re-pair guide appears at 2. Acting before the user has had cycles to act themselves would
        // take the choice away from them; this is what happens when asking did not work.
        assertTrue(STALE_BOND_REMOVAL_THRESHOLD > 2)
    }

    @Test
    fun `the line separates asking from happening, and carries no PII`() {
        val accepted = staleBondRemovalLine(5, accepted = true)
        val refused = staleBondRemovalLine(5, accepted = false)
        assertTrue(accepted.contains("Android accepted"))
        assertTrue(refused.contains("REFUSED"))
        assertTrue("a refusal must say nothing changed", refused.contains("Nothing has changed"))
        assertEquals(2, listOf(accepted, refused).count { it.contains("5 failed") })
        // A bare ":" is prose punctuation here, so match the SHAPE of a MAC rather than the character.
        val macLike = Regex("[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}")
        for (line in listOf(accepted, refused)) {
            assertFalse("no MAC in a shared log: $line", macLike.containsMatchIn(line))
            assertFalse("no serial prefix", line.contains("MGB"))
        }
    }

    @Test
    fun `the toggle is wired somewhere a user can actually reach`() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = PuffinExperiment.from(ctx)
        prefs.clearStaleBond = false
        assertFalse(PuffinExperiment.from(ctx).clearStaleBond)

        var uiChecked by mutableStateOf(prefs.clearStaleBond)
        composeRule.setContent {
            GooseTheme {
                BluetoothSafetyPage(
                    DiagnosticsRead(
                        sample = false,
                        gates = listOf(
                            BluetoothGate(
                                control = BluetoothControl.Repair,
                                group = "Pairing",
                                title = "Remove a broken pairing",
                                detail = "Removes the phone bond after repeated fast connection drops.",
                                checked = uiChecked,
                            ),
                        ),
                    ),
                ) { change ->
                    if (change.control == BluetoothControl.Repair) {
                        prefs.clearStaleBond = change.enabled
                        uiChecked = prefs.clearStaleBond
                    }
                }
            }
        }

        // Negative control first: leaving the toggle off with STALE_BOND_REMOVAL_THRESHOLD fast drops
        // triggers zero OS bond removals and keeps settings off.
        var osBondRemovals = 0
        fun evaluateStaleDrop() {
            if (shouldRemoveStaleBond(
                    optedIn = PuffinExperiment.from(ctx).clearStaleBond,
                    isWhoop5 = true,
                    osBonded = true,
                    consecutiveStaleFailures = STALE_BOND_REMOVAL_THRESHOLD,
                    alreadyRemovedThisRun = false,
                )
            ) {
                osBondRemovals += 1
            }
        }
        composeRule.onNodeWithText("Remove a broken pairing").assertIsDisplayed()
        evaluateStaleDrop()
        assertFalse(PuffinExperiment.from(ctx).clearStaleBond)
        assertEquals(0, osBondRemovals)

        // Positive: user taps the accessible Diagnostics toggle; policy persists across reopening PuffinExperiment
        // and enables the stale-bond cleanup decision for the synthetic stale 5/MG bond.
        composeRule.onNodeWithText("Remove a broken pairing").performClick()
        composeRule.waitForIdle()
        assertTrue("toggle must persist clearStaleBond across fresh PuffinExperiment reopen", PuffinExperiment.from(ctx).clearStaleBond)
        evaluateStaleDrop()
        assertEquals(1, osBondRemovals)
    }
}
