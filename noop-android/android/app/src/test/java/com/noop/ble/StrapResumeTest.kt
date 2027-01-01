package com.noop.ble

import com.noop.ble.link.LinkInput

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class StrapResumeTest {
    private fun prepareColdLaunch(app: com.noop.NoopApplication) {
        app.crashAcknowledged()
        app.adoptionResolved(true)
        assertTrue(com.noop.prefs.NoopPrefs.commitConsent(
            com.noop.prefs.NoopPrefs.of(app), com.noop.ui.device.Terms.CURRENT_VERSION, java.time.Instant.EPOCH,
        ))
    }

    @Test fun hrTicksDispatchBatteryPoliciesOnlyOnChangedRoundedPercentOrCharging() {
        val service = WhoopConnectionService()
        val battery = mutableListOf<Pair<Int?, Boolean?>>()
        val critical = mutableListOf<Pair<Int?, Boolean?>>()
        fun dispatch(state: LiveState) = service.dispatchBatteryAlerts(state,
            { _, percent, charging -> battery += percent to charging },
            { _, percent, charging -> critical += percent to charging })
        val baseline = LiveState(batteryPct = 75.1, charging = false)
        repeat(60) { dispatch(baseline.copy(rrSeq = it + 1L)) }
        dispatch(baseline.copy(batteryPct = 75.4))
        dispatch(baseline.copy(batteryPct = 74.0))
        dispatch(baseline.copy(batteryPct = 74.1, charging = true))
        assertEquals(listOf(75 to false, 74 to false, 74 to true), battery)
        assertEquals(battery, critical)
    }

    @Test fun notificationSliceCollapses1HzHrTicks() {
        val baseline = LiveState(batteryPct = 82.2, charging = false)
        val slices = (1..60).map { NotificationLiveSlice.from(baseline.copy(rrSeq = it.toLong())) }.distinct()
        assertEquals(listOf(NotificationLiveSlice(charging = false, batteryPctRounded = 82)), slices)
        val changed = listOf(
            NotificationLiveSlice.from(baseline.copy(batteryPct = 82.4)),
            NotificationLiveSlice.from(baseline.copy(batteryPct = 81.9)),
            NotificationLiveSlice.from(baseline.copy(batteryPct = 81.9, charging = true)),
        )
        assertEquals(
            listOf(
                NotificationLiveSlice(charging = false, batteryPctRounded = 82),
                NotificationLiveSlice(charging = false, batteryPctRounded = 82),
                NotificationLiveSlice(charging = true, batteryPctRounded = 82),
            ),
            changed,
        )
    }

    @Test fun illnessDispatchMemoizesOnDaysIdentityIllnessAndLocalKey() {
        val service = WhoopConnectionService()
        val calls = mutableListOf<String?>()
        val daysA = List(14) { i -> com.noop.data.DailyMetric(deviceId = "whoop-test", day = "2026-11-${"%02d".format(i + 1)}") }
        val daysB = daysA.toList() // distinct list instance
        fun state(days: List<com.noop.data.DailyMetric>, illness: String?, localKey: String) = NotifyDayState(
            todayRecovery = null, widgetRecovery = null, widgetRest = null, widgetStrainTenths = null,
            illness = illness, days = days, localKey = localKey,
        )
        fun eval(s: NotifyDayState) = service.dispatchIllnessAlert(
            dayState = s,
            evaluate = { _, alert -> calls += alert },
            formatWindow = { _, alert, _ -> "$alert (window)" },
        )

        // 60 repeated 1 Hz ticks with same (daysA, null, "2026-11-14") invoke evaluator once.
        repeat(60) { eval(state(daysA, null, "2026-11-14")) }
        assertEquals(listOf<String?>(null), calls)

        // Illness raised on same day list re-evaluates once.
        repeat(10) { eval(state(daysA, "Elevated RHR", "2026-11-14")) }
        assertEquals(listOf(null, "Elevated RHR (window)"), calls)

        // Local-day rollover re-evaluates once.
        repeat(10) { eval(state(daysA, "Elevated RHR", "2026-11-15")) }
        assertEquals(listOf(null, "Elevated RHR (window)", "Elevated RHR (window)"), calls)

        // New Room emission (new days list identity) re-evaluates once.
        eval(state(daysB, "Elevated RHR", "2026-11-15"))
        assertEquals(4, calls.size)
    }

    @Test fun smartAlarmObserveScheduleTracksArmingChangesWithoutPolling() = kotlinx.coroutines.runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val store = com.noop.alarm.SmartAlarmStore.from(ctx)
        store.enabled = false
        store.scheduledDeadlineMs = 0L
        store.scheduledWindowStartMs = 0L

        val observed = mutableListOf<com.noop.alarm.SmartAlarmSchedule>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            store.observeSchedule().collect {
                observed += it
                if (observed.size == 1 && !gate.isCompleted) gate.complete(Unit)
            }
        }
        gate.await()
        assertEquals(listOf(com.noop.alarm.SmartAlarmSchedule(false, 0L, 0L)), observed)
        assertFalse(observed.last().isArmed)

        // M2: arming writes deadline before windowStart (matching SmartAlarmScheduler.arm());
        // transient SmartAlarmSchedule(true, 0L, deadline) must NOT report isArmed = true!
        store.enabled = true
        assertFalse(observed.last().isArmed)
        store.scheduledDeadlineMs = 2_000L
        assertFalse("transient windowStartMs=0 must not arm window (M2)", observed.last().isArmed)
        store.scheduledWindowStartMs = 2_000L
        assertFalse("empty window (deadline <= windowStart) must not arm (M2)", observed.last().isArmed)
        store.scheduledWindowStartMs = 1_000L
        assertTrue(observed.last().isArmed)
        assertEquals(com.noop.alarm.SmartAlarmSchedule(true, 1_000L, 2_000L), observed.last())

        // Disarming emits an unarmed schedule immediately.
        store.enabled = false
        assertFalse(observed.last().isArmed)
        job.cancel()
    }

    @Test fun bootAndUpdateUseTheSelectedTargetAndCoalesceBeforePromotion() {
        val host = RuntimeEnvironment.getApplication()
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java, host) as com.noop.NoopApplication
        prepareColdLaunch(app)
        val delivery = object : android.content.ContextWrapper(host) {
            override fun getApplicationContext(): android.content.Context = app
        }
        val shadow = org.robolectric.Shadows.shadowOf(host)
        shadow.grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
        org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val address = "AA:BB:CC:DD:EE:11"
        com.noop.prefs.NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
        val receiver = StrapResumeReceiver()
        fun wake(action: String) = receiver.onReceive(delivery, android.content.Intent(action))
        wake(android.content.Intent.ACTION_BOOT_COMPLETED)
        assertNull(shadow.nextStartedService)
        app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-test", true, address)
        com.noop.prefs.NoopPrefs.setBackgroundConnection(app, false)
        wake(android.content.Intent.ACTION_BOOT_COMPLETED)
        assertNull(shadow.nextStartedService)
        com.noop.prefs.NoopPrefs.setBackgroundConnection(app, true)
        StrapResume.ownerAction(app, stopped = true)
        wake(android.content.Intent.ACTION_MY_PACKAGE_REPLACED)
        assertNull(shadow.nextStartedService)
        StrapResume.ownerAction(app, stopped = false)
        wake(android.content.Intent.ACTION_BOOT_COMPLETED)
        wake(android.content.Intent.ACTION_MY_PACKAGE_REPLACED)
        val pending = shadow.peekNextStartedService()
        assertEquals(StrapResume.ACTION, shadow.nextStartedService.action)
        assertNull(shadow.nextStartedService)
        finishQueuedLaunch(app, pending)
        shadow.denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN)
        wake(android.content.Intent.ACTION_MY_PACKAGE_REPLACED)
        assertNull(shadow.nextStartedService)
    }

    @Test fun stickyRecreationChecksSelectionPermissionsAndPromotesConnectedDeviceOnly() {
        val host = RuntimeEnvironment.getApplication()
        // This JVM variant omits application resources from the default test context.
        val resources = listOf(
            "build/intermediates/processed_res/fullDebug/processFullDebugResources/out/resources-fullDebug.ap_",
            "build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_",
        ).map { java.io.File(it) }.firstOrNull { it.isFile }
        check(resources != null) { "Missing processed resources .ap_ for fullDebug/demoDebug" }
        android.content.res.AssetManager::class.java.getMethod("addAssetPath", String::class.java)
            .invoke(host.assets, resources.absolutePath)
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java, host) as com.noop.NoopApplication
        prepareColdLaunch(app)
        val shadow = org.robolectric.Shadows.shadowOf(host)
        val adapter = org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter())
        val address = "AA:BB:CC:DD:EE:11"
        fun recreate(expected: Int) {
            val controller = org.robolectric.Robolectric.buildService(WhoopConnectionService::class.java)
            val service = controller.get()
            org.robolectric.util.ReflectionHelpers.setField(service, "mApplication", app)
            controller.create()
            assertEquals(expected, service.onStartCommand(null, 0, 1))
            if (expected == android.app.Service.START_STICKY) {
                assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
            } else {
                assertTrue(org.robolectric.Shadows.shadowOf(service).isStoppedBySelf)
                assertFalse(WhoopConnectionService.serviceActive.value)
            }
            controller.destroy()
        }
        shadow.grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
        com.noop.prefs.NoopPrefs.setBackgroundConnection(app, true)
        adapter.setEnabled(true)
        com.noop.prefs.NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
        app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "other", false, address)
        recreate(android.app.Service.START_NOT_STICKY)
        app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-test", true, address)
        recreate(android.app.Service.START_NOT_STICKY)
        assertNotNull(StrapResume.ticket(app))
        com.noop.prefs.NoopPrefs.of(app).edit().putString(com.noop.prefs.NoopPrefs.KEY_LAST_DEVICE_MODEL, "unknown").commit()
        recreate(android.app.Service.START_NOT_STICKY)
        com.noop.prefs.NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
        adapter.setEnabled(false)
        recreate(android.app.Service.START_NOT_STICKY)
        adapter.setEnabled(true)
        shadow.denyPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        recreate(android.app.Service.START_NOT_STICKY)
        shadow.grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        recreate(android.app.Service.START_STICKY)
    }

    @Test fun radioLossInvalidatesQueuedScansOnceAndRadioOnDefersUntilOwnerReturns() {
        val host = RuntimeEnvironment.getApplication()
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java, host) as com.noop.NoopApplication
        val shadow = org.robolectric.Shadows.shadowOf(host)
        shadow.grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
        org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val address = "AA:BB:CC:DD:EE:11"
        com.noop.prefs.NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
        com.noop.prefs.NoopPrefs.setBackgroundConnection(app, true)
        app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-test", true, address)
        val observer = app.radioObserver
        fun radio(state: Int) = observer.onReceive(app, android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, state))
        var denied = 0
        var started = 0
        fun scan() = BudgetedScan.forApplication(app, android.os.Looper.getMainLooper()).start({ true }, { denied++ }) { started++ }
        repeat(5) { scan() }
        assertEquals(4, started)
        radio(android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF)
        assertEquals(1, denied)
        repeat(5) { scan() }
        radio(android.bluetooth.BluetoothAdapter.STATE_OFF)
        assertEquals(1, denied)
        assertEquals(8, started)
        radio(android.bluetooth.BluetoothAdapter.STATE_ON)
        radio(android.bluetooth.BluetoothAdapter.STATE_ON)
        assertTrue(StrapResume.pending(app))
        assertNull(shadow.nextStartedService)
        val owner = android.app.Activity()
        observer.onActivityStarted(owner)
        observer.onActivityResumed(owner)
        val pending = shadow.peekNextStartedService()
        assertEquals(StrapResume.ACTION, shadow.nextStartedService.action)
        observer.onActivityResumed(owner)
        assertNull(shadow.nextStartedService)
        finishQueuedLaunch(app, pending)
    }

    @Test fun foregroundPairingReceivesOnlyTheSelectedDevicesBondTransitionsWithoutAService() {
        val host = RuntimeEnvironment.getApplication()
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java, host) as com.noop.NoopApplication
        org.robolectric.Shadows.shadowOf(host).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        val selected = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        val other = adapter.getRemoteDevice("AA:BB:CC:DD:EE:22")
        val client = app.ble
        client.preferredAddress = selected.address
        BleTestAccess.setField(client, "lastDevice", selected)
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        client.assembly.linkEvent(LinkInput.GattConnected)
        fun bond(device: android.bluetooth.BluetoothDevice) = app.radioObserver.onReceive(app,
            android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDING)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED))
        val before = client.linkLedger().size
        bond(other)
        assertEquals(before, client.linkLedger().size)
        bond(selected)
        assertEquals(before + 1, client.linkLedger().size)
        assertTrue(client.assembly.currentLinkState().osBonded)
        assertFalse(client.state.value.encryptedBond)
    }

    private fun service(app: com.noop.NoopApplication): org.robolectric.android.controller.ServiceController<WhoopConnectionService> {
        val resources = listOf(
            "build/intermediates/processed_res/fullDebug/processFullDebugResources/out/resources-fullDebug.ap_",
            "build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_",
        ).map { java.io.File(it) }.firstOrNull { it.isFile }
        check(resources != null) { "Missing processed resources .ap_ for fullDebug/demoDebug" }
        android.content.res.AssetManager::class.java.getMethod("addAssetPath", String::class.java)
            .invoke(app.assets, resources.absolutePath)
        return org.robolectric.Robolectric.buildService(WhoopConnectionService::class.java).also {
            org.robolectric.util.ReflectionHelpers.setField(it.get(), "mApplication", app)
            it.create()
        }
    }

    private fun finishQueuedLaunch(app: com.noop.NoopApplication, pending: android.content.Intent) {
        WhoopConnectionService.stop(app)
        val controller = service(app)
        try { controller.get().onStartCommand(pending, 0, 1) } finally { controller.destroy() }
    }

    private inner class ResumeRig {
        val host = RuntimeEnvironment.getApplication()
        val app = android.app.Instrumentation.newApplication(com.noop.TestBleApplication::class.java, host) as com.noop.NoopApplication
        val shadow = org.robolectric.Shadows.shadowOf(host)
        val radio = org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter())
        val delivery = object : android.content.ContextWrapper(host) {
            override fun getApplicationContext(): android.content.Context = app
        }
        init {
            prepareColdLaunch(app)
            val address = "AA:BB:CC:DD:EE:11"
            shadow.grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.ACCESS_FINE_LOCATION)
            radio.setEnabled(true)
            com.noop.prefs.NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
            com.noop.prefs.NoopPrefs.setBackgroundConnection(app, true)
            app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-test", true, address)
        }
    }

    @Test fun savedStrapDoesNotStartAtBootDuringSafeModeExpiredConsentOrPendingAdoption() {
        val rig = ResumeRig()
        val receiver = StrapResumeReceiver()
        fun noStart() {
            receiver.onReceive(rig.delivery, android.content.Intent(android.content.Intent.ACTION_BOOT_COMPLETED))
            assertNull(rig.shadow.nextStartedService)
            assertFalse(rig.app.isBleInitialized())
            assertFalse(rig.app.isRepositoryBuilt())
        }
        rig.app.adoptionResolved(false)
        noStart()
        rig.app.adoptionResolved(true)
        assertTrue(com.noop.prefs.NoopPrefs.commitConsent(com.noop.prefs.NoopPrefs.of(rig.app), "expired", java.time.Instant.EPOCH))
        noStart()
        prepareColdLaunch(rig.app)
        assertTrue(com.noop.CrashCapture.recordCrashAt(rig.app, 1_000L, threshold = 1))
        noStart()
    }

    @Test fun round2ExplicitLaunchStoppedBeforeDeliveryPromotesAndImmediatelyRemoves() {
        val r = ResumeRig()
        val resources = listOf(
            "build/intermediates/processed_res/fullDebug/processFullDebugResources/out/resources-fullDebug.ap_",
            "build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_",
        ).map { java.io.File(it) }.firstOrNull { it.isFile } ?: java.io.File("build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_")
        if (resources.isFile) {
            android.content.res.AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                .invoke(r.host.assets, resources.absolutePath)
        }
        WhoopConnectionService.start(r.app, restore = true)
        val intent = r.shadow.nextStartedService
        assertEquals(StrapResume.ACTION, intent.action)
        StrapResume.ownerAction(r.app, stopped = true)
        val controller = org.robolectric.Robolectric.buildService(WhoopConnectionService::class.java)
        val service = controller.get()
        org.robolectric.util.ReflectionHelpers.setField(service, "mApplication", r.app)
        controller.create()
        try {
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
            val shadow = org.robolectric.Shadows.shadowOf(service)
            assertTrue("explicit startForegroundService created a promotion obligation", shadow.lastForegroundNotificationId > 0)
            assertTrue(shadow.isForegroundStopped && shadow.isStoppedBySelf)
            assertFalse(WhoopConnectionService.serviceActive.value)
            assertTrue(StrapResume.ownerStopped(r.app))
            assertFalse(r.app.ble.state.value.scanning)
        } finally { controller.destroy() }
    }

    @Test fun round3DirectStopBeforeDeliveryLeavesThePromotionObligationIntact() {
        val r = ResumeRig()
        var physicalStops = 0
        val caller = object : android.content.ContextWrapper(r.delivery) {
            override fun stopService(service: android.content.Intent): Boolean {
                physicalStops++
                return super.stopService(service)
            }
        }
        WhoopConnectionService.start(caller, restore = true)
        val intent = r.shadow.nextStartedService
        assertEquals(StrapResume.ACTION, intent.action)
        WhoopConnectionService.stop(caller)
        assertEquals("unpromoted service must receive the pending start", 0, physicalStops)
        val controller = service(r.app)
        try {
            val service = controller.get()
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
            val shadow = org.robolectric.Shadows.shadowOf(service)
            assertTrue(shadow.lastForegroundNotificationId > 0)
            assertTrue(shadow.isForegroundStopped && shadow.isStoppedBySelf)
            assertFalse(WhoopConnectionService.serviceActive.value)
            assertFalse(r.app.ble.state.value.scanning)
            assertTrue(r.app.ble.linkLedger().isEmpty())
        } finally { controller.destroy() }
    }

    @Test fun directStopOfPromotedServiceImmediatelyReachesAndroid() {
        val r = ResumeRig()
        WhoopConnectionService.start(r.app)
        val controller = service(r.app)
        try {
            controller.get().onStartCommand(r.shadow.nextStartedService, 0, 1)
            assertTrue(WhoopConnectionService.serviceActive.value)
            WhoopConnectionService.stop(r.app)
            assertEquals(WhoopConnectionService::class.java.name, r.shadow.nextStoppedService.component?.className)
            assertFalse(WhoopConnectionService.serviceActive.value)
        } finally { controller.destroy() }
    }

    @Test fun directStopAfterFirstPromotionWithAnotherStartQueued() {
        val r = ResumeRig()
        WhoopConnectionService.start(r.app)
        WhoopConnectionService.start(r.app)
        val first = r.shadow.nextStartedService
        val second = r.shadow.nextStartedService
        assertNotNull(second)
        val controller = service(r.app)
        try {
            val service = controller.get()
            service.onStartCommand(first, 0, 1)
            assertTrue(WhoopConnectionService.serviceActive.value)
            WhoopConnectionService.stop(r.app)
            assertNotNull("direct stop must reach an already-promoted service", r.shadow.nextStoppedService)
            assertFalse(WhoopConnectionService.serviceActive.value)
            service.onStartCommand(second, 0, 2)
            assertTrue(org.robolectric.Shadows.shadowOf(service).isStoppedBySelf)
            assertFalse(WhoopConnectionService.serviceActive.value)
        } finally { controller.destroy() }
    }

    @Test fun round3WorkoutEndStopsServiceWhenStrapOwnerRemainsStopped() {
        val r = ResumeRig()
        StrapResume.ownerAction(r.app, true)
        com.noop.location.GpsSession.start(1L, "Walking")
        val controller = service(r.app)
        try {
            WhoopConnectionService.start(r.app)
            val service = controller.get()
            service.onStartCommand(r.shadow.nextStartedService, 0, 1)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            assertEquals(types, service.foregroundServiceType)
            assertTrue(WhoopConnectionService.serviceActive.value)
            com.noop.location.GpsSession.stop()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertTrue(com.noop.prefs.NoopPrefs.backgroundConnection(r.app))
            assertTrue(StrapResume.ownerStopped(r.app))
            assertFalse("workout-only promotion must end with the workout", WhoopConnectionService.serviceActive.value)
            val shadow = org.robolectric.Shadows.shadowOf(service)
            assertTrue(shadow.isForegroundStopped && shadow.isStoppedBySelf)
        } finally {
            com.noop.location.GpsSession.stop()
            controller.destroy()
        }
    }

    @Test fun round2OwnerStopSuppressesOrdinaryLaunchButAllowsAnActiveWorkout() {
        val r = ResumeRig()
        StrapResume.ownerAction(r.app, true)
        WhoopConnectionService.start(r.app)
        assertNull(r.shadow.nextStartedService)
        com.noop.location.GpsSession.start(1L, "Walking")
        try {
            WhoopConnectionService.start(r.app)
            val pending = r.shadow.peekNextStartedService()
            assertNotNull(r.shadow.nextStartedService)
            assertTrue(StrapResume.ownerStopped(r.app))
            finishQueuedLaunch(r.app, pending)
        } finally { com.noop.location.GpsSession.stop() }
    }

    @Test fun round2ProcessStartedWithRadioOffReceivesTheFirstOnWake() {
        val r = ResumeRig()
        r.radio.setEnabled(false)
        val observer = r.app.radioObserver
        observer.register()
        r.radio.setEnabled(true)
        observer.onReceive(r.app, android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON))
        assertTrue(StrapResume.pending(r.app))
        assertNull(r.shadow.nextStartedService)
    }

    @Test fun round2IndependentBootAndUpdateWakesSurviveEarlierDeferrals() {
        val r = ResumeRig()
        val receiver = StrapResumeReceiver()
        for ((reason, action) in listOf("radio-on-background" to android.content.Intent.ACTION_BOOT_COMPLETED,
                "launch-disallowed" to android.content.Intent.ACTION_MY_PACKAGE_REPLACED)) {
            StrapResume.defer(r.app, reason)
            repeat(2) { receiver.onReceive(r.delivery, android.content.Intent(action)) }
            val pending = r.shadow.peekNextStartedService()
            assertEquals(StrapResume.ACTION, r.shadow.nextStartedService?.action)
            assertNull(r.shadow.nextStartedService)
            finishQueuedLaunch(r.app, pending)
        }
    }

    @Test fun bootPolicyStopsAtTheInstalledSdkBoundary() {
        for (sdk in listOf(31, 33, 34, 35, 36)) assertTrue(StrapResume.bootStartSupported(sdk))
        assertFalse(StrapResume.bootStartSupported(37))
    }

    @Test fun launchAndPromotionDenialsWaitForAnotherEligibleOwnerAction() {
        val app = RuntimeEnvironment.getApplication()
        for (stage in listOf("launch", "promotion")) {
            var calls = 0
            for (failure in listOf(SecurityException(), ForegroundServiceStartNotAllowedException("test"))) {
                StrapResume.ownerAction(app, stopped = false)
                assertFalse(StrapResume.startOrDefer(app, stage) { calls++; throw failure })
                assertTrue(StrapResume.pending(app))
                StrapResume.ownerAction(app, stopped = true)
                assertTrue(StrapResume.ownerStopped(app))
                assertFalse(StrapResume.pending(app))
            }
            assertEquals(2, calls)
            StrapResume.ownerAction(app, stopped = false)
            assertFalse(StrapResume.ownerStopped(app))
            assertTrue(StrapResume.startOrDefer(app, stage) { calls++ })
            assertEquals(3, calls)
        }
    }
}
