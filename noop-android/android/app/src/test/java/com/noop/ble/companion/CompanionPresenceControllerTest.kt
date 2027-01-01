package com.noop.ble.companion

import com.noop.ble.ledger.LinkLedgerRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.companion.DevicePresenceEvent
import org.junit.Test

/**
 * Pure JVM state-machine verification for `SM-21` ([CompanionPresenceController]; wo-cdm, #106).
 * Covers every row of the transition table, exact OS-casing preservation, staleness fencing,
 * fail-closed disable ordering under exceptions, and zero MAC/PII leakage in emitted logs.
 */
class CompanionPresenceControllerTest {
    @Test fun associationEventsRejectUnknownAndAdvisoryEventsNeverReconnect() {
        val events = mutableListOf<String>()
        fun deliver(id: Int, kind: Int) = dispatchBlePresence(id, kind,
            { if (it == 5) "synthetic" else null }, { events += it }, { events += "gone" })
        deliver(7, DevicePresenceEvent.EVENT_BLE_APPEARED)
        deliver(5, DevicePresenceEvent.EVENT_BT_CONNECTED)
        deliver(5, DevicePresenceEvent.EVENT_BLE_APPEARED)
        deliver(5, DevicePresenceEvent.EVENT_BLE_DISAPPEARED)
        assertEquals(listOf("synthetic", "gone"), events)
    }


    private class FakeSwitch(override var enabled: Boolean = false) : CompanionSwitch

    private class RecordingBackend(
        override val supported: Boolean = true,
        var currentAssociations: Set<String> = emptySet(),
        var associationsThrows: Throwable? = null,
        var startThrows: Throwable? = null,
        var refusesToWatch: String? = null,
        var stopThrows: Throwable? = null,
        var disassociateThrows: Throwable? = null,
        var beforeAssociations: () -> Unit = {},
    ) : CompanionDeviceBackend {
        val calls = mutableListOf<String>()

        override fun associations(): Set<String> {
            beforeAssociations()
            calls += "associations"
            associationsThrows?.let { throw it }
            return currentAssociations
        }

        override fun startObserving(address: String) {
            calls += "startObserving($address)"
            startThrows?.let { throw it }
            check(address != refusesToWatch) { "not watched: $address" }
        }

        override fun stopObserving(address: String) {
            calls += "stopObserving($address)"
            stopThrows?.let { throw it }
        }

        override fun disassociate(address: String) {
            calls += "disassociate($address)"
            disassociateThrows?.let { throw it }
        }
    }

    private val macUpper = "AA:BB:CC:DD:EE:FF"
    private val macMixed = "aa:Bb:Cc:dd:EE:ff"
    private val otherMac = "11:22:33:44:55:66"

    @Test
    fun defaultOffReconcileMakesZeroBackendCalls() {
        val backend = RecordingBackend(supported = true, currentAssociations = setOf(macUpper))
        val sw = FakeSwitch(false)
        val appeared = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, appeared::add, logs::add)

        assertEquals(CompanionStatus.OFF, ctrl.status.value)
        ctrl.reconcile()

        assertTrue("default OFF reconcile must make 0 backend calls", backend.calls.isEmpty())
        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.OFF, ctrl.status.value)
        assertTrue(appeared.isEmpty())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun unsupportedReconcileClearsEnabledSwitchWithZeroBackendCalls() {
        val backend = RecordingBackend(supported = false)
        val sw = FakeSwitch(true)
        val ctrl = CompanionPresenceController(backend, sw, {})

        assertEquals(CompanionStatus.UNSUPPORTED, ctrl.status.value)
        ctrl.reconcile()

        assertTrue(backend.calls.isEmpty())
        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.UNSUPPORTED, ctrl.status.value)
    }

    @Test
    fun reconcileEnabledWithNoAssociationSwitchesOffAndAnUnreadableOneLeavesTheChoice() {
        val emptyBackend = RecordingBackend(supported = true, currentAssociations = emptySet())
        val sw1 = FakeSwitch(true)
        val ctrl1 = CompanionPresenceController(emptyBackend, sw1, {})

        ctrl1.reconcile()
        assertEquals(listOf("associations"), emptyBackend.calls)
        assertFalse(sw1.enabled)
        assertEquals(CompanionStatus.OFF, ctrl1.status.value)

        val throwingBackend = RecordingBackend(
            supported = true,
            associationsThrows = SecurityException("no perm for $macUpper"),
        )
        val sw2 = FakeSwitch(true)
        val logs = mutableListOf<String>()
        val ctrl2 = CompanionPresenceController(throwingBackend, sw2, {}, logs::add)

        // The phone did not answer. That is not "no association", so what the user chose stands until the next start.
        ctrl2.reconcile()
        assertEquals(listOf("associations"), throwingBackend.calls)
        assertTrue(sw2.enabled)
        assertEquals(listOf(CompanionPresenceController.LOG_ASSOCIATIONS_UNREADABLE), logs)
        assertNoMacInLogs(logs)
    }

    @Test
    fun reconcileEnabledStartsObservingEachAssociationAndHandlesStartFailure() {
        val backend = RecordingBackend(supported = true, currentAssociations = linkedSetOf(macMixed, otherMac))
        val sw = FakeSwitch(true)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        ctrl.reconcile()
        assertEquals(
            listOf("associations", "startObserving($macMixed)", "startObserving($otherMac)"),
            backend.calls,
        )
        assertTrue(sw.enabled)
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertTrue(logs.contains(CompanionPresenceController.LOG_OBSERVING))

        val failing = RecordingBackend(
            supported = true,
            currentAssociations = setOf(macMixed),
            startThrows = IllegalStateException("Device $macUpper not associated"),
        )
        val swFail = FakeSwitch(true)
        val failLogs = mutableListOf<String>()
        val ctrlFail = CompanionPresenceController(failing, swFail, {}, failLogs::add)

        ctrlFail.reconcile()
        assertTrue(swFail.enabled)
        assertEquals(CompanionStatus.ASSOCIATED, ctrlFail.status.value)
        assertTrue("the log says what went wrong: $failLogs", failLogs.single().startsWith("${CompanionPresenceController.LOG_START_FAILED} ("))
        assertNoMacInLogs(failLogs)
    }

    /** Two straps are linked, and the phone watches for the old one only. The page speaks of the one in use. */
    @Test
    fun theStatusIsThatOfTheStrapInUse() {
        val backend = RecordingBackend(currentAssociations = linkedSetOf(macMixed, otherMac), refusesToWatch = macMixed)
        val logs = mutableListOf<String>()
        var inUse: String? = macUpper
        val ctrl = CompanionPresenceController(backend, FakeSwitch(true), {}, logs::add, strapInUse = { inUse })
        ctrl.reconcile()
        assertEquals(CompanionStatus.ASSOCIATED, ctrl.status.value)
        inUse = otherMac
        ctrl.strapInUseChanged()
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        inUse = macUpper
        ctrl.strapInUseChanged()
        assertEquals(CompanionStatus.ASSOCIATED, ctrl.status.value)
        backend.refusesToWatch = null
        assertEquals("a tap tries again", CompanionEnableStep.OBSERVING, ctrl.requestEnable(macUpper))
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertNoMacInLogs(logs)
    }

    /** The strap is linked already. The phone cannot say so when the user taps again, and the chooser comes to nothing. */
    @Test
    fun aFailedReadOrAClosedChooserTakesBackNoEarlierChoice() {
        for (end in listOf("failed", "closed", "approved, and not linked")) {
            val backend = RecordingBackend(currentAssociations = setOf(macMixed), startThrows = IllegalStateException("busy"))
            val sw = FakeSwitch(true)
            val logs = mutableListOf<String>()
            val ctrl = CompanionPresenceController(backend, sw, {}, logs::add, strapInUse = { macUpper })
            ctrl.reconcile()
            backend.associationsThrows = RuntimeException("err $macUpper")
            assertEquals(CompanionEnableStep.NEEDS_CHOOSER, ctrl.requestEnable(macUpper))
            assertTrue(end, CompanionPresenceController.LOG_ASSOCIATIONS_UNREADABLE in logs)
            backend.associationsThrows = null
            backend.currentAssociations = emptySet()
            when (end) {
                "failed" -> ctrl.onChooserFailed(macUpper, ctrl.currentPendingToken)
                "closed" -> ctrl.onChooserResult(macUpper, granted = false, token = ctrl.currentPendingToken)
                else -> ctrl.onChooserResult(macUpper, granted = true, token = ctrl.currentPendingToken)
            }
            assertTrue("$end: the choice is kept for the next start", sw.enabled)
            assertEquals(end, CompanionStatus.ASSOCIATED, ctrl.status.value)
            assertNoMacInLogs(logs)
        }
    }

    @Test
    fun requestEnableUnsupportedMakesZeroCallsAndKeepsSwitchFalse() {
        val backend = RecordingBackend(supported = false)
        val sw = FakeSwitch(false)
        val ctrl = CompanionPresenceController(backend, sw, {})

        val step = ctrl.requestEnable(macUpper)
        assertEquals(CompanionEnableStep.UNSUPPORTED, step)
        assertTrue(backend.calls.isEmpty())
        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.UNSUPPORTED, ctrl.status.value)
    }

    @Test
    fun requestEnableAlreadyAssociatedPreservesExactOsCasing() {
        val backend = RecordingBackend(supported = true, currentAssociations = setOf(macMixed))
        val sw = FakeSwitch(false)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        val step = ctrl.requestEnable(macUpper)
        assertEquals(CompanionEnableStep.OBSERVING, step)
        assertEquals(listOf("associations", "startObserving($macMixed)"), backend.calls)
        assertTrue(sw.enabled)
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertEquals(listOf(CompanionPresenceController.LOG_OBSERVING), logs)

        val failing = RecordingBackend(
            supported = true,
            currentAssociations = setOf(macMixed),
            startThrows = SecurityException("boom $macUpper"),
        )
        val sw2 = FakeSwitch(false)
        val logs2 = mutableListOf<String>()
        val ctrl2 = CompanionPresenceController(failing, sw2, {}, logs2::add)

        assertEquals(CompanionEnableStep.ASSOCIATED, ctrl2.requestEnable(macUpper))
        assertTrue(sw2.enabled)
        assertEquals(CompanionStatus.ASSOCIATED, ctrl2.status.value)
        assertTrue("the log says what went wrong: $logs2", logs2.single().startsWith("${CompanionPresenceController.LOG_START_FAILED} ("))
        assertNoMacInLogs(logs2)
    }

    @Test
    fun requestEnableNotAssociatedTransitionsToPendingAndNeedsChooser() {
        val backend = RecordingBackend(supported = true, currentAssociations = emptySet())
        val sw = FakeSwitch(false)
        val ctrl = CompanionPresenceController(backend, sw, {})

        assertEquals(CompanionEnableStep.NEEDS_CHOOSER, ctrl.requestEnable(macUpper))
        assertEquals(listOf("associations"), backend.calls)
        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.PENDING, ctrl.status.value)

        // Throwing associations() also yields NEEDS_CHOOSER without enabling the switch.
        val throwing = RecordingBackend(supported = true, associationsThrows = RuntimeException("err $macUpper"))
        val sw2 = FakeSwitch(false)
        val ctrl2 = CompanionPresenceController(throwing, sw2, {})
        assertEquals(CompanionEnableStep.NEEDS_CHOOSER, ctrl2.requestEnable(macUpper))
        assertFalse(sw2.enabled)
        assertEquals(CompanionStatus.PENDING, ctrl2.status.value)
    }

    @Test
    fun chooserGrantedStartsObservingAndRefusedOrAbsentAssociationYieldsRefused() {
        // Granted + present (case-insensitive, exact OS string passed to startObserving)
        val backend = RecordingBackend(supported = true, currentAssociations = emptySet())
        val sw = FakeSwitch(false)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        assertEquals(CompanionEnableStep.NEEDS_CHOOSER, ctrl.requestEnable(macUpper))
        backend.calls.clear()
        backend.currentAssociations = setOf(macMixed)
        ctrl.onChooserResult(macUpper, granted = true, token = ctrl.currentPendingToken)

        assertEquals(listOf("associations", "startObserving($macMixed)"), backend.calls)
        assertTrue(sw.enabled)
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertEquals(listOf(CompanionPresenceController.LOG_OBSERVING), logs)

        // Granted + startObserving throws -> ASSOCIATED
        val backendFail = RecordingBackend(
            supported = true,
            currentAssociations = emptySet(),
            startThrows = IllegalStateException("fail $macUpper"),
        )
        val swFail = FakeSwitch(false)
        val logsFail = mutableListOf<String>()
        val ctrlFail = CompanionPresenceController(backendFail, swFail, {}, logsFail::add)
        ctrlFail.requestEnable(macUpper)
        backendFail.currentAssociations = setOf(macMixed)
        ctrlFail.onChooserResult(macUpper, granted = true, token = ctrlFail.currentPendingToken)
        assertTrue(swFail.enabled)
        assertEquals(CompanionStatus.ASSOCIATED, ctrlFail.status.value)
        assertTrue("the log says what went wrong: $logsFail", logsFail.single().startsWith("${CompanionPresenceController.LOG_START_FAILED} ("))
        assertNoMacInLogs(logsFail)

        // Refused (granted = false)
        val backendRefuse = RecordingBackend(supported = true, currentAssociations = emptySet())
        val swRefuse = FakeSwitch(false)
        val logsRefuse = mutableListOf<String>()
        val ctrlRefuse = CompanionPresenceController(backendRefuse, swRefuse, {}, logsRefuse::add)
        ctrlRefuse.requestEnable(macUpper)
        backendRefuse.calls.clear()
        ctrlRefuse.onChooserResult(macUpper, granted = false, token = ctrlRefuse.currentPendingToken)
        assertTrue("refused chooser must not call backend", backendRefuse.calls.isEmpty())
        assertFalse(swRefuse.enabled)
        assertEquals(CompanionStatus.REFUSED, ctrlRefuse.status.value)
        assertEquals(listOf(CompanionPresenceController.LOG_REFUSED), logsRefuse)

        // Granted = true, but target NOT in associations() -> REFUSED, zero startObserving
        val backendAbsent = RecordingBackend(supported = true, currentAssociations = emptySet())
        val swAbsent = FakeSwitch(false)
        val logsAbsent = mutableListOf<String>()
        val ctrlAbsent = CompanionPresenceController(backendAbsent, swAbsent, {}, logsAbsent::add)
        ctrlAbsent.requestEnable(macUpper)
        backendAbsent.calls.clear()
        ctrlAbsent.onChooserResult(macUpper, granted = true, token = ctrlAbsent.currentPendingToken)
        assertEquals(listOf("associations"), backendAbsent.calls)
        assertFalse(swAbsent.enabled)
        assertEquals(CompanionStatus.REFUSED, ctrlAbsent.status.value)
        assertEquals(listOf(CompanionPresenceController.LOG_REFUSED), logsAbsent)
    }

    @Test
    fun staleAndSupersededChooserResultsAreStrictlyIgnored() {
        val backend = RecordingBackend(supported = true, currentAssociations = emptySet())
        val sw = FakeSwitch(false)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        // No pending request at all
        ctrl.onChooserResult(macUpper, granted = true, token = ctrl.currentPendingToken)
        assertTrue(backend.calls.isEmpty())
        assertEquals(CompanionStatus.OFF, ctrl.status.value)

        // Pending for macUpper, then disable() clears pending -> stale chooser result ignored
        ctrl.requestEnable(macUpper)
        val firstToken = ctrl.currentPendingToken
        ctrl.disable()
        assertEquals("abandoning a pending chooser must not enumerate OS associations", listOf("associations"), backend.calls)
        backend.calls.clear()
        backend.currentAssociations = setOf(macUpper)
        ctrl.onChooserResult(macUpper, granted = true, token = firstToken)
        assertTrue("stale result after disable must be ignored", backend.calls.isEmpty())
        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.OFF, ctrl.status.value)

        // Pending for macUpper, superseded by new request for otherMac -> old target ignored
        backend.currentAssociations = emptySet()
        ctrl.requestEnable(macUpper)
        val oldToken = ctrl.currentPendingToken
        ctrl.requestEnable(otherMac)
        val newToken = ctrl.currentPendingToken
        assertTrue(newToken > oldToken)
        backend.calls.clear()
        backend.currentAssociations = setOf(macUpper, otherMac)
        assertFalse(ctrl.isChooserPending(macUpper, oldToken))
        assertTrue(ctrl.isChooserPending(otherMac, newToken))
        ctrl.onChooserFailed(macUpper, token = oldToken)

        ctrl.onChooserResult(macUpper, granted = true, token = oldToken)
        assertTrue("mismatched target/token must be ignored", backend.calls.isEmpty())
        assertEquals(CompanionStatus.PENDING, ctrl.status.value)

        // Same-target superseded token is also rejected
        backend.currentAssociations = emptySet()
        ctrl.requestEnable(macUpper)
        val staleSameTargetToken = ctrl.currentPendingToken
        ctrl.disable()
        ctrl.requestEnable(macUpper)
        val freshSameTargetToken = ctrl.currentPendingToken
        assertTrue(freshSameTargetToken > staleSameTargetToken)
        backend.calls.clear()
        backend.currentAssociations = setOf(macUpper)

        ctrl.onChooserResult(macUpper, granted = true, token = staleSameTargetToken)
        assertTrue("stale token for same address must be ignored", backend.calls.isEmpty())
        assertEquals(CompanionStatus.PENDING, ctrl.status.value)

        // Matching fresh token succeeds
        ctrl.onChooserResult(macUpper, granted = true, token = freshSameTargetToken)
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertTrue(sw.enabled)
        assertNoMacInLogs(logs)
    }

    @Test
    fun disableFlipsSwitchOffFirstAndCallsStopThenDisassociateEvenWhenBothThrow() {
        val backend = RecordingBackend(
            supported = true,
            currentAssociations = setOf(macMixed),
            stopThrows = RuntimeException("DeviceNotAssociatedException: $macUpper"),
            disassociateThrows = SecurityException("Denied for $macUpper"),
        )
        val sw = FakeSwitch(true)
        backend.beforeAssociations = { assertFalse("switch must be off before OS teardown", sw.enabled) }
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        ctrl.disable()

        assertFalse("switch must end false even when stop and disassociate throw", sw.enabled)
        assertEquals(
            listOf("associations", "stopObserving($macMixed)", "disassociate($macMixed)"),
            backend.calls,
        )
        assertEquals(CompanionStatus.OFF, ctrl.status.value)
        assertTrue(logs.contains(CompanionPresenceController.LOG_STOP_FAILED))
        assertFalse("failed OS teardown must not log success", logs.contains(CompanionPresenceController.LOG_STOPPED))
        assertNoMacInLogs(logs)
    }

    @Test
    fun deviceAppearedGatesOnSwitchAndAssociationAndDisappearedIsLogOnly() {
        val backend = RecordingBackend(supported = true, currentAssociations = setOf(macMixed))
        val sw = FakeSwitch(false)
        val appeared = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, appeared::add, logs::add)

        // When OFF: zero backend calls, no callback, no disappeared log
        ctrl.deviceAppeared(macUpper)
        ctrl.deviceDisappeared()
        assertTrue(backend.calls.isEmpty())
        assertTrue(appeared.isEmpty())
        assertTrue(logs.isEmpty())

        // Enable observing
        sw.enabled = true
        ctrl.reconcile()
        backend.calls.clear()
        logs.clear()

        // Wrong / unassociated MAC: ignored
        ctrl.deviceAppeared(otherMac)
        assertEquals(listOf("associations"), backend.calls)
        assertTrue(appeared.isEmpty())
        assertTrue(logs.isEmpty())

        // Associated MAC (case-insensitive): delivers exact OS string
        backend.calls.clear()
        ctrl.deviceAppeared(macUpper)
        assertEquals(listOf("associations"), backend.calls)
        assertEquals(listOf(macMixed), appeared)
        assertEquals(listOf(CompanionPresenceController.LOG_APPEARED), logs)

        // Disappeared: log-only, zero backend calls, zero additional appeared callbacks
        backend.calls.clear()
        ctrl.deviceDisappeared()
        assertTrue(backend.calls.isEmpty())
        assertEquals(1, appeared.size)
        assertEquals(
            listOf(CompanionPresenceController.LOG_APPEARED, CompanionPresenceController.LOG_DISAPPEARED),
            logs,
        )
        assertNoMacInLogs(logs)
    }

    @Test
    fun chooserFailedTransitionsToRefusedWithFixedLogString() {
        val backend = RecordingBackend(supported = true, currentAssociations = emptySet())
        val sw = FakeSwitch(false)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, sw, {}, logs::add)

        ctrl.requestEnable(macUpper)
        ctrl.onChooserFailed(macUpper, token = ctrl.currentPendingToken)

        assertFalse(sw.enabled)
        assertEquals(CompanionStatus.REFUSED, ctrl.status.value)
        assertEquals(listOf(CompanionPresenceController.LOG_CHOOSER_FAILED), logs)
        assertNoMacInLogs(logs)
    }

    @Test
    fun enableDoesNotRegisterIfConsentCouldNotBeSaved() {
        val backend = RecordingBackend(currentAssociations = setOf(macMixed))
        val unreadableSwitch = object : CompanionSwitch {
            override var enabled: Boolean
                get() = false
                set(_) {}
        }
        val ctrl = CompanionPresenceController(backend, unreadableSwitch, {})

        assertEquals(CompanionEnableStep.REFUSED, ctrl.requestEnable(macUpper))
        assertEquals(CompanionStatus.REFUSED, ctrl.status.value)
        assertEquals(listOf("associations"), backend.calls)
    }

    @Test
    fun queuedAppearanceConsentIsInvalidatedEvenAfterReenablingSameStrap() {
        val backend = RecordingBackend(currentAssociations = setOf(macMixed))
        val ctrl = CompanionPresenceController(backend, FakeSwitch(), {})
        ctrl.requestEnable(macUpper)
        val firstGeneration = ctrl.currentPendingToken
        assertTrue(ctrl.isEnabledForGeneration(firstGeneration))

        ctrl.disable()
        ctrl.requestEnable(macUpper)

        assertFalse(ctrl.isEnabledForGeneration(firstGeneration))
        assertTrue(ctrl.isEnabledForGeneration(ctrl.currentPendingToken))
    }

    @Test
    fun redundantFlapsWhileAlreadyConnectedAreSuppressedIntoCounters() {
        val backend = RecordingBackend(supported = true, currentAssociations = setOf(macMixed))
        val sw = FakeSwitch(true)
        val appeared = mutableListOf<String>()
        val logs = mutableListOf<String>()
        var connected = true
        val ctrl = CompanionPresenceController(
            backend = backend,
            switch = sw,
            onAppeared = appeared::add,
            log = logs::add,
            isAlreadyConnected = { connected },
        )
        ctrl.reconcile()
        logs.clear()

        repeat(5) {
            ctrl.deviceAppeared(macUpper)
            ctrl.deviceDisappeared()
        }
        assertTrue("already-connected flaps must not invoke onAppeared", appeared.isEmpty())
        assertTrue("already-connected flaps must not spam logs", logs.isEmpty())
        assertEquals(5L, ctrl.suppressedAppearedCount)
        assertEquals(5L, ctrl.suppressedDisappearedCount)

        // Once disconnected, presence events resume normal logging and reconnect dispatch.
        connected = false
        ctrl.deviceAppeared(macUpper)
        ctrl.deviceDisappeared()
        assertEquals(listOf(macMixed), appeared)
        assertEquals(
            listOf(CompanionPresenceController.LOG_APPEARED, CompanionPresenceController.LOG_DISAPPEARED),
            logs,
        )
        assertEquals(5L, ctrl.suppressedAppearedCount)
        assertEquals(5L, ctrl.suppressedDisappearedCount)
    }

    private fun assertNoMacInLogs(logs: List<String>) {
        val joined = logs.joinToString("\n")
        assertFalse("raw MAC must never appear in logs: $joined", joined.contains(macUpper, ignoreCase = true))
        assertFalse("other MAC must never appear in logs: $joined", joined.contains(otherMac, ignoreCase = true))
        assertEquals(
            "LinkLedgerRedactor must report zero PII leaks in companion logs",
            emptyList<String>(),
            LinkLedgerRedactor.findPiiLeaks(joined),
        )
    }
}
