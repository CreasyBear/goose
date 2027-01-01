package com.noop.ble.companion

import android.app.Activity
import android.app.Instrumentation
import android.app.Service
import com.noop.NoopApplication
import android.app.ActivityManager
import android.app.ApplicationStartInfo
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import android.app.Application
import android.companion.ObservingDevicePresenceRequest
import org.robolectric.annotation.RealObject
import android.companion.DevicePresenceEvent
import android.companion.CompanionDeviceManager
import org.robolectric.shadows.AssociationInfoBuilder
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Offline API-level & Robolectric verification for optional CompanionDeviceManager association
 * (wo-cdm, #106). Runs under SDK 34 (offline cached jar) and exercises API 30 degradation via
 * [CompanionBackends.create] `sdkInt = 30`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CompanionPresenceApiLevelTest {

    private val strapMac = "AA:BB:CC:DD:EE:FF"

    private fun app(): Application = RuntimeEnvironment.getApplication()

    private fun prefsSwitch(app: Application) = object : CompanionSwitch {
        override var enabled: Boolean
            get() = NoopPrefs.companionPresence(app)
            set(value) = NoopPrefs.setCompanionPresence(app, value)
    }

    @Test
    fun defaultOffFreshPrefAndCorruptKeyFailClosedWithZeroCdmCalls() {
        val app = app()
        assertFalse("companionPresence must default false", NoopPrefs.companionPresence(app))

        // Corrupt wrong-typed value in noop_prefs must fail closed without throwing or wiping other keys.
        NoopPrefs.of(app).edit()
            .putString(NoopPrefs.KEY_COMPANION_PRESENCE, "corrupt-string")
            .putBoolean(NoopPrefs.KEY_BACKGROUND_CONNECTION, true)
            .commit()
        assertFalse("corrupt companionPresence key must fail closed", NoopPrefs.companionPresence(app))
        assertTrue("unrelated prefs must stay intact", NoopPrefs.backgroundConnection(app))

        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        var acquisitions = 0
        val ctrl = CompanionPresenceController(
            platformSupported = CompanionBackends.isPlatformSupported(app),
            createBackend = { acquisitions++; CompanionBackends.create(app) },
            switch = prefsSwitch(app),
            onAppeared = { _, _ -> fail("unreadable consent must not dispatch a presence callback") },
        )
        ctrl.reconcile()
        ctrl.deviceAppeared(strapMac)
        ctrl.disable()
        assertEquals("reading status and processing an OFF callback must not acquire the manager", 0, acquisitions)

        val cdm = requireNotNull(app.getSystemService(CompanionDeviceManager::class.java))
        val shadowCdm = shadowOf(cdm)

        assertEquals(CompanionStatus.OFF, ctrl.status.value)
        assertNull("no association request when OFF", shadowCdm.lastAssociationRequest)
        assertNull("no presence observation when OFF", shadowCdm.lastObservingDevicePresenceDeviceAddress)
    }

    @Test
    fun prefOpenFailureFailsClosed() {
        val unavailable = object : ContextWrapper(app()) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                throw IllegalStateException("prefs unavailable")
        }
        assertFalse(NoopPrefs.companionPresence(unavailable))
    }

    @Test
    fun api30DegradesToUnsupportedEvenWithFeaturePresent() {
        val app = app()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)

        var acquisitions = 0
        val backend = CompanionBackends.create(
            context = app,
            sdkInt = 30,
            real = { acquisitions++; null },
        )
        assertEquals(0, acquisitions)
        assertSame(UnsupportedCompanionBackend, backend)
        assertFalse(backend.supported)

        val ctrl = CompanionPresenceController(backend, prefsSwitch(app), {})
        assertEquals(CompanionStatus.UNSUPPORTED, ctrl.status.value)
        assertEquals(CompanionEnableStep.UNSUPPORTED, ctrl.requestEnable(strapMac))
        assertFalse(NoopPrefs.companionPresence(app))

        // Poisoned true pref on API 30 is cleared back to false by reconcile().
        NoopPrefs.setCompanionPresence(app, true)
        ctrl.reconcile()
        assertFalse("reconcile on API 30 must clear poisoned true pref", NoopPrefs.companionPresence(app))
        assertEquals(CompanionStatus.UNSUPPORTED, ctrl.status.value)
    }

    @Test
    fun api34WithoutCompanionFeatureDegradesToUnsupported() {
        val app = app()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, false)

        var acquisitions = 0
        val backend = CompanionBackends.create(
            context = app,
            sdkInt = 34,
            real = { acquisitions++; null },
        )
        assertEquals(0, acquisitions)
        assertSame(UnsupportedCompanionBackend, backend)
        assertFalse(backend.supported)
    }

    @Test
    fun api34ReadsTheReturnedAssociationNotTheRememberedTarget() {
        shadowOf(app().packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        val cdm = requireNotNull(app().getSystemService(CompanionDeviceManager::class.java))
        shadowOf(cdm).addAssociation(strapMac)
        val returned = cdm.myAssociations.single()
        val key = CompanionDeviceManager.EXTRA_ASSOCIATION

        val address = CompanionBackends.chooserAddress(Intent().putExtra(key, returned))
        assertEquals(strapMac, CompanionBackends.normalizedAddress(address))
        assertNull(CompanionBackends.chooserAddress(Intent().putExtra(key, strapMac)))
        assertNull(CompanionBackends.chooserAddress(Intent()))
    }

    @Test
    fun api34OnRegistersDevicePresenceWithShadowCompanionDeviceManager() {
        val app = app()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        val cdm = app.getSystemService(CompanionDeviceManager::class.java)!!
        val shadowCdm = shadowOf(cdm)
        shadowCdm.addAssociation(strapMac)

        val backend = CompanionBackends.create(app, sdkInt = 34)
        assertTrue(backend.supported)
        val logs = mutableListOf<String>()
        val ctrl = CompanionPresenceController(backend, prefsSwitch(app), {}, logs::add)

        val step = ctrl.requestEnable(strapMac)
        assertEquals(CompanionEnableStep.OBSERVING, step)
        assertEquals(CompanionStatus.OBSERVING, ctrl.status.value)
        assertTrue(NoopPrefs.companionPresence(app))
        assertEquals(strapMac, shadowCdm.lastObservingDevicePresenceDeviceAddress)
        assertEquals(emptyList<String>(), LinkLedgerRedactor.findPiiLeaks(logs.joinToString("\n")))
    }

    @Test
    fun api34ChooserUsesActivityContextSingleDeviceRequestAndFailureMapsToRefused() {
        val app = app()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val activityCdm = activity.getSystemService(CompanionDeviceManager::class.java)!!
            val shadowActivityCdm = shadowOf(activityCdm)

            val backend = CompanionBackends.create(app, sdkInt = 34)
            val logs = mutableListOf<String>()
            val ctrl = CompanionPresenceController(backend, prefsSwitch(app), {}, logs::add)

            assertEquals(CompanionEnableStep.NEEDS_CHOOSER, ctrl.requestEnable(strapMac))
            assertEquals(CompanionStatus.PENDING, ctrl.status.value)

            var failed = false
            AndroidCompanionDeviceBackend.requestAssociation(
                activity = activity,
                address = strapMac,
                onPending = { fail("unexpected onPending in failure test") },
                onFailure = {
                    failed = true
                    ctrl.onChooserFailed(strapMac, token = ctrl.currentPendingToken)
                },
            )

            val request = shadowActivityCdm.lastAssociationRequest
            assertNotNull("Activity CDM must receive the AssociationRequest", request)
            assertTrue("AssociationRequest must be single-device", request!!.isSingleDevice)

            val callback = shadowActivityCdm.lastAssociationCallback
            assertNotNull("Activity CDM must receive the association callback", callback)
            callback!!.onFailure("timeout for $strapMac")

            assertTrue(failed)
            assertEquals(CompanionStatus.REFUSED, ctrl.status.value)
            assertFalse(NoopPrefs.companionPresence(app))
            assertEquals(listOf(CompanionPresenceController.LOG_CHOOSER_FAILED), logs)
            assertEquals(emptyList<String>(), LinkLedgerRedactor.findPiiLeaks(logs.joinToString("\n")))
        } finally {
            controller.pause().stop().destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun legacyCallbacksAreExclusiveTo31Through35AndFailClosedWhenOff() {
        val dispatched = mutableListOf<Int>()
        for (sdk in 30..37) dispatchLegacyPresence(sdk) { dispatched += sdk }
        assertEquals((31..35).toList(), dispatched)

        val serviceController = Robolectric.buildService(StrapCompanionService::class.java).create()
        try {
            val service = serviceController.get()
            assertFalse(NoopPrefs.companionPresence(app()))
            @Suppress("DEPRECATION")
            service.onDeviceAppeared(strapMac)
            @Suppress("DEPRECATION")
            service.onDeviceDisappeared(strapMac)
        } finally {
            serviceController.destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Implements(className = "android.companion.DevicePresenceEvent", isInAndroidSdk = false)
    class PresenceEvent {
        var id = 0
        @Implementation fun getAssociationId(): Int = id
        @Implementation fun getEvent(): Int = DevicePresenceEvent.EVENT_BLE_APPEARED
    }

    @Implements(className = "android.companion.ObservingDevicePresenceRequest", isInAndroidSdk = false)
    class PresenceRequest {
        var id = -1
        @Implementation fun getAssociationId(): Int = id
    }

    @Implements(className = "android.companion.ObservingDevicePresenceRequest\$Builder", isInAndroidSdk = false)
    class PresenceBuilder {
        @RealObject lateinit var builder: ObservingDevicePresenceRequest.Builder
        private var id = -1
        @Implementation fun setAssociationId(value: Int): ObservingDevicePresenceRequest.Builder {
            id = value
            return builder
        }
        @Implementation fun build(): ObservingDevicePresenceRequest =
            Shadow.newInstanceOf(ObservingDevicePresenceRequest::class.java).also {
                Shadow.extract<PresenceRequest>(it).id = id
            }
    }

    @Test @Config(shadows = [PresenceEvent::class, PresenceRequest::class, PresenceBuilder::class])
    fun duplicateRecordsUseOneStableObserverAndCleanupEveryId() {
        val app = app()
        val cdm = requireNotNull(app.getSystemService(CompanionDeviceManager::class.java))
        for (id in listOf(9, 3)) {
            shadowOf(cdm).addAssociation(AssociationInfoBuilder.newBuilder().setId(id)
                .setPackageName(app.packageName).setDeviceMacAddress(strapMac).build())
        }
        val operations = mutableListOf<Pair<Int, Boolean>>()
        val backend = AndroidCompanionDeviceBackend(cdm, 36) { request, start ->
            val id = request.associationId
            operations += id to start
            if (!start && id == 3) error("observer already removed")
        }
        val seen = mutableListOf<String>()
        val controller = CompanionPresenceController(backend, prefsSwitch(app), seen::add)
        assertEquals(CompanionEnableStep.OBSERVING, controller.requestEnable(strapMac.lowercase()))
        assertEquals(listOf(3 to true), operations)
        val serviceController = Robolectric.buildService(StrapCompanionService::class.java).create()
        try {
            val service = serviceController.get()
            val noop = Instrumentation.newApplication(com.noop.TestBleApplication::class.java, app) as NoopApplication
            NoopApplication::class.java.getDeclaredField("companion\$delegate").apply { isAccessible = true }
                .set(noop, lazyOf(controller))
            Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }.set(service, noop)
            val event = Shadow.newInstanceOf(DevicePresenceEvent::class.java)
            val record = Shadow.extract<PresenceEvent>(event)
            for (id in listOf(9, 7, 3)) {
                record.id = id
                service.onDevicePresenceEvent(event)
            }
            assertEquals(listOf(strapMac.lowercase()), seen.map { it.lowercase() })
            controller.disable()
            assertEquals(listOf(3 to true, 3 to false, 9 to false), operations)
            assertTrue(cdm.myAssociations.isEmpty())
            service.onDevicePresenceEvent(event)
            assertEquals(1, seen.size)
        } finally {
            serviceController.destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Implements(ActivityManager::class)
    class StartHistory {
        var records = emptyList<ApplicationStartInfo>()
        val requestedCounts = mutableListOf<Int>()
        @Implementation fun getHistoricalProcessStartReasons(count: Int): List<ApplicationStartInfo> {
            requestedCounts += count
            return records
        }
    }

    @Test @Config(shadows = [StartHistory::class])
    fun startupReadsOneCurrentProcessRecordBeforeRearming() {
        val app = app()
        val pid = android.os.Process.myPid()
        val cdm = requireNotNull(app.getSystemService(CompanionDeviceManager::class.java))
        shadowOf(cdm).addAssociation(strapMac)
        val logs = mutableListOf<String>()
        val controller = CompanionPresenceController(AndroidCompanionDeviceBackend(cdm), prefsSwitch(app), {}, logs::add)
        NoopPrefs.setCompanionPresence(app, true)
        val manager = requireNotNull(app.getSystemService(ActivityManager::class.java))
        val platform = Shadow.extract<StartHistory>(manager)
        fun record(recordPid: Int): ApplicationStartInfo {
            val info = Shadow.newInstanceOf(ApplicationStartInfo::class.java)
            info.javaClass.getMethod("setPid", Int::class.javaPrimitiveType).invoke(info, recordPid)
            return info
        }
        val forced = record(pid)
        for (history in listOf(emptyList(), listOf(record(pid + 1)), listOf(record(pid)), listOf(forced))) {
            logs.clear()
            platform.requestedCounts.clear()
            platform.records = history
            CompanionStartup.reconcile(app, true, 35, { it === forced || it.pid != pid }) { controller }
            assertEquals(listOf(1), platform.requestedCounts)
            assertEquals(history.singleOrNull() === forced, logs.contains("Companion: re-arming after force stop"))
            assertEquals(1, logs.count { it == CompanionPresenceController.LOG_OBSERVING })
        }
    }

    @Test
    fun malformedAddressInChooserFailsGracefullyWithoutThrowing() {
        shadowOf(app().packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            var failed = false
            AndroidCompanionDeviceBackend.requestAssociation(
                activity = activity,
                address = "not-a-valid-mac",
                onPending = { fail("malformed MAC must not invoke onPending") },
                onFailure = { failed = true },
            )
            assertTrue("malformed MAC must invoke onFailure cleanly", failed)
        } finally {
            controller.pause().stop().destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test @Config(shadows = [PresenceEvent::class, PresenceRequest::class, PresenceBuilder::class])
    fun api36BackendCachesMyAssociationsAcrossPresenceEventsAndRefreshesOnReconcile() {
        val app = app()
        val cdm = requireNotNull(app.getSystemService(CompanionDeviceManager::class.java))
        shadowOf(cdm).addAssociation(
            AssociationInfoBuilder.newBuilder()
                .setId(42)
                .setPackageName(app.packageName)
                .setDeviceMacAddress(strapMac)
                .build(),
        )
        val backend = AndroidCompanionDeviceBackend(cdm, sdk = 36) { _, _ -> }
        val seen = mutableListOf<String>()
        val controller = CompanionPresenceController(backend, prefsSwitch(app), seen::add)
        assertEquals(CompanionEnableStep.OBSERVING, controller.requestEnable(strapMac))

        // Mutate shadow CDM behind the backend's back: repeated presence events must serve from the
        // in-memory association cache (0 Binder IPCs to cdm.myAssociations) rather than re-querying.
        cdm.disassociate(42)
        val expectedMac = strapMac.lowercase()
        assertEquals(expectedMac, backend.observedAddress(42)?.lowercase())
        assertEquals(setOf(expectedMac), backend.associations().map { it.lowercase() }.toSet())
        controller.presenceEvent(42, DevicePresenceEvent.EVENT_BLE_APPEARED)
        assertEquals(listOf(expectedMac), seen.map { it.lowercase() })

        // reconcile() refreshes the cache from CDM, observing the empty OS association list.
        controller.reconcile()
        assertTrue(backend.associations().isEmpty())
        assertEquals(CompanionStatus.OFF, controller.status.value)
    }
}
