package com.noop.ble

import com.noop.ble.clock.LinkClock
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattQueue

import com.noop.ble.link.LinkInput

import com.noop.ble.gatt.GattOps

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class GattOperationQueueTest {
    private class RecordingOps : GattOps {
        var mtuRequests = 0
        var discoveries = 0
        override fun requestMtuCompat(mtu: Int): Boolean { mtuRequests++; return true }
        var onRssi: () -> Unit = {}
        override fun readRemoteRssiCompat(): Boolean { onRssi(); return true }
        override fun discoverServicesCompat(): Boolean { discoveries++; return true }
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) = Unit
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int) = true
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
    }

    @Test fun duplicateConnectedAndRetiredBinderCallbacksHaveNoControllerEffects() {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
        val ops = RecordingOps()
        val client = WhoopBleClient(org.robolectric.RuntimeEnvironment.getApplication(), gattOpsFactory = { ops }, bleLooper = Looper.getMainLooper())
        fun field(name: String) = BleTestAccess.getField<Any?>(client, name)
        val callback = field("gattCallback") as BluetoothGattCallback
        fun open(): BluetoothGatt {
            BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), device, false, true)
            return field("gatt") as BluetoothGatt
        }
        val old = open()
        callback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
        ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
        val current = open()
        fun deliver() {
            callback.onConnectionStateChange(current, 0, BluetoothProfile.STATE_CONNECTED)
            callback.onConnectionStateChange(current, 0, BluetoothProfile.STATE_CONNECTED)
            callback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_CONNECTED)
            callback.onConnectionStateChange(old, 0, BluetoothProfile.STATE_DISCONNECTED)
            callback.onReadRemoteRssi(old, -55, 0)
            callback.onPhyUpdate(old, 2, 2, 0)
            callback.onReadRemoteRssi(current, -60, 0)
        }
        Thread { deliver() }.apply { start(); join() }
        assertEquals(1, ops.mtuRequests)
        ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
        assertSame(current, field("gatt"))
        assertEquals(2, ops.mtuRequests)
        assertEquals(-60, field("lastRssiDbm"))
        assertEquals(1, field("rssiReads"))
        assertTrue(client.linkLedger().any { it.event == "gatt-connected" && it.refused != null })
    }

    @Test fun rejectedDiscoveryRetriesOnceAndASecondFailedGenerationStopsRecovery() {
        val ops = RecordingOps()
        val client = WhoopBleClient(org.robolectric.RuntimeEnvironment.getApplication(), gattOpsFactory = { ops }, bleLooper = Looper.getMainLooper())
        fun field(name: String) = BleTestAccess.getField<Any?>(client, name)
        val callback = field("gattCallback") as BluetoothGattCallback
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
        repeat(2) { generation ->
            client.assembly.connectToDevice(device, false, true)
            val link = field("gatt") as BluetoothGatt
            ops.onRssi = { Handler(Looper.getMainLooper()).post { callback.onReadRemoteRssi(link, -55, 0) } }
            callback.onConnectionStateChange(link, 0, BluetoothProfile.STATE_CONNECTED)
            callback.onMtuChanged(link, 247, 0)
            repeat(2) { attempt ->
                ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
                assertEquals(2 * generation + attempt + 1, ops.discoveries)
                callback.onServicesDiscovered(link, BluetoothGatt.GATT_FAILURE)
            }
            assertNull(field("gatt"))
            callback.onServicesDiscovered(link, BluetoothGatt.GATT_SUCCESS)
        }
        client.assembly.connectToDevice(device, true, false)
        assertNull(field("gatt"))
        assertEquals(4, ops.discoveries)
    }

    @Test fun competingBatteryDisDescriptorAndWriteWaitForTheirOwnAttribute() {
        val client = WhoopBleClient(org.robolectric.RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        fun field(name: String) = BleTestAccess.fieldHandle(client, name)
        val callback = field("gattCallback").get(client) as BluetoothGattCallback
        fun uuid(code: String) = UUID.fromString("0000$code-0000-1000-8000-00805f9b34fb")
        fun characteristic(service: String, code: String, properties: Int): BluetoothGattCharacteristic {
            val ch = BluetoothGattCharacteristic(uuid(code), properties, 0)
            val svc = BluetoothGattService(uuid(service), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(ch)
            org.robolectric.Shadows.shadowOf(gatt).addDiscoverableService(svc)
            return ch
        }
        val battery = characteristic("180f", "2a19", BluetoothGattCharacteristic.PROPERTY_READ)
        val serial = characteristic("180a", "2a25", BluetoothGattCharacteristic.PROPERTY_READ)
        val hr = characteristic("180d", "2a37", BluetoothGattCharacteristic.PROPERTY_NOTIFY)
        val descriptor = BluetoothGattDescriptor(uuid("2902"), 0)
        hr.addDescriptor(descriptor)
        gatt.discoverServices()
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val calls = mutableListOf<Any>()
        val ops = object : GattOps by RecordingOps() {
            override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = calls.add(ch)
            override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = calls.add(descriptor)
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int) = calls.add(ch)
        }
        field("gatt").set(client, gatt)
        field("gattOps").set(client, ops)
        field("connectedFamily").set(client, com.noop.protocol.DeviceFamily.WHOOP5)
        field("familyEstablished").set(client, true)
        field("sessionStarted").set(client, true)
        client.linkEvent(LinkInput.DirectConnect(false))
        client.linkEvent(LinkInput.GattConnected)
        client.refreshBattery()
        assertTrue(client.readDisIdentity())
        @Suppress("UNCHECKED_CAST")
        (field("cccdQueue").get(client) as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
        BleTestAccess.invokeMethod(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), gatt)
        BleTestAccess.invokeMethod(client, "writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), gatt, cmd)
        callback.onCharacteristicRead(gatt, serial, byteArrayOf(), 0)
        callback.onDescriptorWrite(gatt, descriptor, 0)
        callback.onReadRemoteRssi(gatt, -45, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(battery), calls)
        callback.onCharacteristicRead(gatt, battery, byteArrayOf(70), 0)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(battery, serial), calls)
        callback.onCharacteristicRead(gatt, serial, "synthetic".toByteArray(), 0)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(battery, serial, descriptor), calls)
        callback.onDescriptorWrite(gatt, BluetoothGattDescriptor(uuid("2902"), 0), 0)
        ShadowLooper.idleMainLooper()
        assertEquals(3, calls.size)
        callback.onDescriptorWrite(gatt, descriptor, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(battery, serial, descriptor, cmd), calls)
        callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
        assertNull(client.msSinceClientHello)
    }

    @Test fun liveHrCannotRenewASilentWriteAndResetSettlesTheQueuedWaiter() {
        val client = WhoopBleClient(org.robolectric.RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val link = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:22")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(link, device)
        fun field(name: String) = BleTestAccess.fieldHandle(client, name)
        val callback = field("gattCallback").get(client) as BluetoothGattCallback
        val ch = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val writes = mutableListOf<Int>()
        var refuse = true
        val ops = object : GattOps by RecordingOps() {
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                writes += value[10].toInt() and 0xff
                return !refuse
            }
        }
        field("gatt").set(client, link)
        field("gattOps").set(client, ops)
        field("cmdCharacteristic").set(client, ch)
        field("connectedFamily").set(client, com.noop.protocol.DeviceFamily.WHOOP5)
        client.linkEvent(LinkInput.DirectConnect(false))
        client.linkEvent(LinkInput.GattConnected)
        val type = PendingWrite::class.java
        val enqueue = { c: WhoopBleClient, pw: Any -> c.assembly.enqueueWrite(pw as PendingWrite) }
        val waiter = kotlinx.coroutines.CompletableDeferred<com.noop.ble.offload.AckDisposition>()
        fun send(op: Int, waiting: Boolean = false) {
            val request = type.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
                .newInstance(com.noop.protocol.Framing.puffinCommandFrame(op, 3), true, null)
            if (waiting) type.getDeclaredField("ackResult").apply { isAccessible = true }.set(request, waiter)
            enqueue(client, request)
        }
        send(63)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertEquals(List(13) { 63 }, writes)
        assertSame(link, field("gatt").get(client))
        refuse = false
        send(11)
        send(98, waiting = true)
        repeat(11) {
            callback.onCharacteristicChanged(link, hr, byteArrayOf(0, 70))
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        }
        assertSame(link, field("gatt").get(client))
        assertFalse(waiter.isCompleted)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertNull(field("gatt").get(client))
        assertTrue(waiter.isCompleted)
        assertEquals(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT, kotlinx.coroutines.runBlocking { waiter.await() })
        callback.onCharacteristicWrite(link, ch, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(List(13) { 63 } + 11, writes)
        assertEquals(1, client.linkLedger().count { it.event.startsWith("disconnected(") })
    }

    private class LinkRig {
        val requests = mutableListOf<String>()
        var busy = false
        var silentRssi = false
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice("AA:BB:CC:DD:EE:22")
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val client = WhoopBleClient(org.robolectric.RuntimeEnvironment.getApplication(), gattOpsFactory = { g -> ops(g) }, bleLooper = Looper.getMainLooper())
        fun field(name: String) = BleTestAccess.fieldHandle(client, name)
        val callback get() = field("gattCallback").get(client) as BluetoothGattCallback
        val handle get() = field("gatt").get(client) as BluetoothGatt?
        fun ops(g: BluetoothGatt): GattOps = object : GattOps by RecordingOps() {
            override fun requestMtuCompat(mtu: Int) = requests.add("mtu")
            override fun discoverServicesCompat() = requests.add("discovery")
            override fun readRemoteRssiCompat(): Boolean {
                requests += "rssi"
                if (!silentRssi) Handler(Looper.getMainLooper()).post { callback.onReadRemoteRssi(g, -55, 0) }
                return true
            }
            override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = requests.add("read")
            override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) =
                requests.add("subscribe-${descriptor.characteristic.uuid}")
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                requests += "write-$writeType"
                return !busy || writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
        }
        fun open(deviceToOpen: BluetoothDevice = device, waitForRequest: Boolean = true): BluetoothGatt {
            BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), deviceToOpen, false, true)
            return handle!!.also {
                callback.onConnectionStateChange(it, 0, BluetoothProfile.STATE_CONNECTED)
                if (waitForRequest) advance(1500)
            }
        }
        fun ready(): BluetoothGatt {
            val g = open(waitForRequest = false)
            callback.onMtuChanged(g, 247, 0)
            advance(1500)
            callback.onServicesDiscovered(g, 0)
            field("cmdCharacteristic").set(client, cmd)
            field("familyEstablished").set(client, true)
            field("connectedFamily").set(client, com.noop.protocol.DeviceFamily.WHOOP5)
            return g
        }
        fun advance(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
        fun send(withResponse: Boolean) {
            val type = PendingWrite::class.java
            val request = type.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
                .newInstance(com.noop.protocol.Framing.puffinCommandFrame(63, 3), withResponse, null)
            BleTestAccess.invokeMethod(client, "enqueueWrite", arrayOf(type), request)
        }
        fun writes() = requests.filter { it.startsWith("write-") }
        fun battery(g: BluetoothGatt): BluetoothGattCharacteristic {
            val battery = BluetoothGattCharacteristic(SyntheticStrap.BATTERY_LEVEL_CHAR, BluetoothGattCharacteristic.PROPERTY_READ, 0)
            val svc = BluetoothGattService(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"), 0)
            svc.addCharacteristic(battery)
            org.robolectric.Shadows.shadowOf(g).addDiscoverableService(svc)
            g.discoverServices()
            return battery
        }
    }

    @Test fun round2NoResponseCompletionCannotAdvanceTwoConfirmedWrites() {
        val r = LinkRig()
        val g = r.ready()
        r.send(false)
        r.send(true)
        r.send(true)
        r.advance(50)
        r.callback.onCharacteristicWrite(g, r.cmd, 0)
        r.advance(50)
        assertEquals(listOf("write-1", "write-2"), r.writes())
        r.callback.onCharacteristicWrite(g, r.cmd, 0)
        r.advance(50)
        assertEquals(listOf("write-1", "write-2", "write-2"), r.writes())
    }

    @Test fun round2NoResponseCallbackCannotCancelItsSuccessorsBusyRetry() {
        val r = LinkRig()
        val g = r.ready()
        r.busy = true
        r.send(false)
        r.send(true)
        r.advance(9)
        assertEquals(listOf("write-1"), r.writes())
        r.callback.onCharacteristicWrite(g, r.cmd, 0)
        ShadowLooper.idleMainLooper()
        r.busy = false
        r.advance(200)
        assertEquals(listOf("write-1", "write-2", "write-2"), r.writes())
    }

    @Test fun smallerPassiveMtuStillRequestsAndAcceptsTheNegotiatedSize() {
        val r = LinkRig()
        val g = r.open(waitForRequest = false)
        r.callback.onMtuChanged(g, 23, BluetoothGatt.GATT_SUCCESS)
        r.advance(1499)
        assertTrue(r.requests.isEmpty())
        r.advance(1)
        assertEquals(listOf("mtu"), r.requests)
        r.callback.onMtuChanged(g, 185, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    // Robolectric 4.13 drops the supplied handler. Install the actual connectGatt arguments
    // so these replays exercise Android 14's runOrQueueCallback and the production handler.
    @org.robolectric.annotation.Implements(BluetoothDevice::class)
    class FrameworkCallbackDevice : org.robolectric.shadows.ShadowBluetoothDevice() {
        @org.robolectric.annotation.Implementation
        override fun connectGatt(context: android.content.Context, autoConnect: Boolean, callback: BluetoothGattCallback,
                                 transport: Int, phy: Int, handler: Handler): BluetoothGatt =
            super.connectGatt(context, autoConnect, callback, transport, phy, handler).also { g ->
                org.robolectric.util.ReflectionHelpers.setField(g, "mCallback", callback)
                org.robolectric.util.ReflectionHelpers.setField(g, "mHandler", handler)
            }
    }

    private fun frameworkReport(g: BluetoothGatt, method: String = "onConfigureMTU", value: Int = 517) {
        val binder = BluetoothGatt::class.java.getDeclaredField("mBluetoothGattCallback").apply { isAccessible = true }.get(g)
        binder.javaClass.getMethod(method, String::class.java, Int::class.java, Int::class.java)
            .apply { isAccessible = true }.invoke(binder, g.device.address, value, BluetoothGatt.GATT_SUCCESS)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuQueuedBeforeSubmissionCannotReleaseIssuedRequest() {
        val r = LinkRig()
        val g = r.open(waitForRequest = false)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(1501, TimeUnit.MILLISECONDS)
        frameworkReport(g)
        assertTrue(r.requests.isEmpty())
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu"), r.requests)
        frameworkReport(g)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuQueuedAtInclusiveDeadlineCompletesBeforeRetirement() {
        val r = LinkRig()
        val g = r.open()
        assertEquals(listOf("mtu"), r.requests)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(20_000, TimeUnit.MILLISECONDS)
        frameworkReport(g)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuAfterDeadlineTickWithRssiQueuedStillSettles() {
        val r = LinkRig()
        val g = r.open()
        r.advance(19_999)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
        frameworkReport(g, "onReadRemoteRssi", -55)
        val deadline = android.os.SystemClock.elapsedRealtime()
        ShadowLooper.getShadowMainLooper().runOneTask()
        assertEquals(deadline, android.os.SystemClock.elapsedRealtime())
        assertSame(g, r.handle)
        frameworkReport(g)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuAfterDeadlineTickWithEmptyQueueStillSettles() {
        val r = LinkRig()
        val g = r.open()
        r.advance(20_000)
        frameworkReport(g)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuReceivedInTimeSurvivesDelayedMainLooperDelivery() {
        val r = LinkRig()
        val g = r.open()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(19_999, TimeUnit.MILLISECONDS)
        frameworkReport(g)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(3_000, TimeUnit.MILLISECONDS)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkRssiAtDeadlineCannotSaveSilentMtu() {
        val r = LinkRig()
        val g = r.open()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(20_000, TimeUnit.MILLISECONDS)
        frameworkReport(g, "onReadRemoteRssi", -55)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        r.advance(1)
        assertNull(r.handle)
        assertEquals(listOf("mtu"), r.requests)
    }

    @Test @Config(shadows = [FrameworkCallbackDevice::class])
    fun frameworkMtuFirstEnqueuedAfterDeadlineCannotSaveHandle() {
        val r = LinkRig()
        val g = r.open()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(20_001, TimeUnit.MILLISECONDS)
        frameworkReport(g)
        ShadowLooper.idleMainLooper()
        assertNull(r.handle)
        assertEquals(listOf("mtu"), r.requests)
    }

    @Test fun requestedMtuCompletesAt250ms() {
        val r = LinkRig()
        val g = r.open()
        assertEquals(listOf("mtu"), r.requests)
        r.advance(250)
        r.callback.onMtuChanged(g, 517, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test fun firstCurrentMtuSettlesImmediatelyAndDuplicatesCannotReleaseDiscovery() {
        val r = LinkRig()
        val g = r.open()
        r.callback.onMtuChanged(g, 517, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("mtu", "discovery"), r.requests)
        r.callback.onMtuChanged(g, 517, BluetoothGatt.GATT_SUCCESS)
        r.advance(4_000) // The delayed RSSI read now waits behind discovery.
        assertSame(g, r.handle)
        assertEquals(listOf("mtu", "discovery"), r.requests)
        r.callback.onServicesDiscovered(g, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertTrue("the queued poll proceeds after discovery completes", "rssi" in r.requests)
    }

    @Test fun automaticTargetMtuBeforeRequestAvoidsAnExplicitExchange() {
        val r = LinkRig()
        val g = r.open(waitForRequest = false)
        r.callback.onMtuChanged(g, 517, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("discovery"), r.requests)
        r.advance(1500)
        assertEquals(listOf("discovery"), r.requests)
    }

    @Test fun silentRequestRetiresAtTwentySeconds() {
        val r = LinkRig()
        val g = r.open()
        r.advance(19_999)
        assertEquals(listOf("mtu"), r.requests)
        assertSame(g, r.handle)
        r.advance(1)
        assertSame(g, r.handle) // A reply can still arrive at 20,000 ms.
        r.advance(1)
        assertNull(r.handle)
        assertEquals(listOf("mtu"), r.requests)
    }

    @Test fun round2SlowRequestedMtuAtSixteenSecondsCanFinish() {
        val r = LinkRig()
        val g = r.open()
        r.advance(16_000)
        assertSame(g, r.handle)
        r.callback.onMtuChanged(g, 517, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("mtu", "discovery"), r.requests)
    }

    @Test fun resetRemovesPendingLinkCallbacksFromTheMainHandler() {
        val r = LinkRig()
        r.open()
        val callbacks = r.field("linkScopedRunnables").get(r.client) as Set<*>
        val pending = callbacks.filterIsInstance<Runnable>()
        val handler = r.field("handler").get(r.client) as Handler
        assertTrue(pending.isNotEmpty() && pending.all(handler::hasCallbacks))
        BleTestAccess.invokeMethod(r.client, "reset", emptyArray())
        assertTrue(callbacks.isEmpty())
        assertFalse(pending.any(handler::hasCallbacks))
    }

    @Test fun silentLocalWriteRetiresItsHandleBeforeAnySuccessorSubmission() {
        val r = LinkRig()
        val old = r.ready()
        r.send(false)
        r.send(true)
        r.advance(12_000)
        assertNull(r.handle)
        r.callback.onCharacteristicWrite(old, r.cmd, 0)
        assertEquals(listOf("write-1"), r.writes())
    }

    @Test fun retiredHandleAndWrongGenerationCannotCompleteAFreshMtu() {
        val r = LinkRig()
        val old = r.open()
        r.advance(20_001)
        assertNull(r.handle)
        val fresh = r.open()
        val requests = listOf("mtu", "mtu")
        assertNotSame(old, fresh)
        assertEquals(requests, r.requests)
        r.callback.onMtuChanged(old, 517, BluetoothGatt.GATT_SUCCESS)
        val queue = r.field("operations").get(r.client) as GattQueue
        val generation = r.field("connectGeneration").getInt(r.client)
        queue.mtuResult(fresh, generation - 1, true)
        ShadowLooper.idleMainLooper()
        assertSame(fresh, r.handle)
        assertEquals(requests, r.requests)
        r.callback.onMtuChanged(fresh, 23, BluetoothGatt.GATT_FAILURE)
        ShadowLooper.idleMainLooper()
        assertEquals(requests + "discovery", r.requests)
    }

    private fun verifyDownFence(owner: Boolean) {
        val r = LinkRig()
        val g = r.open()
        r.callback.onMtuChanged(g, 247, 0)
        if (owner) r.client.disconnect()
        else {
            r.client.linkEvent(LinkInput.BondRequested)
            r.client.onBondStateChanged(BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_NONE, r.device.address)
        }
        assertTrue(r.client.currentLinkState().isDown)
        r.advance(3100)
        r.callback.onServicesDiscovered(g, 0)
        assertEquals(listOf("mtu"), r.requests)
        r.callback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertNull(r.handle)
    }
    @Test fun round2OwnerStopRevokesOperationsBeforePhysicalDisconnect() = verifyDownFence(true)
    @Test fun round2BondRefusalRevokesOperationsBeforePhysicalDisconnect() = verifyDownFence(false)

    private fun verifyOptionalReadBudget(rssi: Boolean) {
        val r = LinkRig()
        r.silentRssi = rssi
        val g = r.ready()
        if (!rssi) r.battery(g)
        // T2-2: optional RSSI / BATTERY timeouts past 12s must NOT tear down a healthy GATT link
        // with GATT_FAILURE (status=257) — they release the queue slot, increment silentReads, and
        // suppress further polls after 2 silent timeouts while keeping the SAME link alive.
        repeat(2) {
            if (rssi) {
                if (it > 0) r.client.assembly.readLinkRssi()
            } else {
                r.client.refreshBattery()
            }
            r.advance(14_000)
            assertSame("optional poll timeout must NOT tear down healthy GATT link", g, r.handle)
        }
        // 3rd attempt on the same owner is suppressed by silentReads >= 2.
        if (rssi) r.client.assembly.readLinkRssi() else r.client.refreshBattery()
        r.advance(14_000)
        assertSame("link remains healthy and third silent poll is suppressed", g, r.handle)
        assertEquals(2, r.requests.count { it == (if (rssi) "rssi" else "read") })
        // Switching to a different owner clears silentReads so polls resume cleanly.
        r.client.preferredAddress = "AA:BB:CC:DD:EE:33"
        val other = r.open(r.adapter.getRemoteDevice(r.client.preferredAddress), waitForRequest = false)
        r.callback.onMtuChanged(other, 247, 0)
        r.advance(1500)
        r.callback.onServicesDiscovered(other, 0)
        if (!rssi) {
            r.field("familyEstablished").set(r.client, true)
            r.field("connectedFamily").set(r.client, com.noop.protocol.DeviceFamily.WHOOP5)
            r.battery(other)
            r.client.refreshBattery()
        }
        r.advance(1500)
        assertEquals(3, r.requests.count { it == (if (rssi) "rssi" else "read") })
    }
    @Test fun round2SilentRssiHasAnOwnerScopedBudget() = verifyOptionalReadBudget(true)
    @Test fun round2SilentBatteryHasAnOwnerScopedBudget() = verifyOptionalReadBudget(false)

    @Test fun resetClearsStandardHrContactCacheForNextLinkSession() {
        val r = LinkRig()
        r.ready()
        r.client.assembly.livePersistence.lastStandardHrContactByOwner["whoop-1"] =
            com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
        assertTrue(r.client.assembly.livePersistence.lastStandardHrContactByOwner.isNotEmpty())
        BleTestAccess.invokeMethod(r.client, "reset", emptyArray())
        assertTrue(
            "reset() must clear lastStandardHrContactByOwner so each link records its opening contact state",
            r.client.assembly.livePersistence.lastStandardHrContactByOwner.isEmpty(),
        )
    }

    @Test fun round2MissingPuffinResponseChannelRecoversAfterPartialReadiness() {
        val r = LinkRig()
        val g = r.ready()
        val service = BluetoothGattService(WhoopBleClient.WHOOP5_SERVICE, 0)
        val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        fun channel(uuid: UUID) = BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).also {
            it.addDescriptor(BluetoothGattDescriptor(cccd, 0))
            service.addCharacteristic(it)
        }
        val missing = channel(SyntheticStrap.WHOOP5_RESPONSE_CHAR)
        val good = channel(SyntheticStrap.WHOOP5_EVENT_CHAR)
        org.robolectric.Shadows.shadowOf(g).addDiscoverableService(service)
        g.discoverServices()
        r.client.linkEvent(LinkInput.OsBondState(true))
        r.client.linkEvent(LinkInput.EncryptedResult(true, protocolAcknowledged = true))
        @Suppress("UNCHECKED_CAST")
        val queue = r.field("cccdQueue").get(r.client) as java.util.Queue<BluetoothGattCharacteristic>
        queue.add(missing)
        queue.add(good)
        BleTestAccess.invokeMethod(r.client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), g)
        r.callback.onDescriptorWrite(g, missing.getDescriptor(cccd), BluetoothGatt.GATT_FAILURE)
        r.callback.onDescriptorWrite(g, good.getDescriptor(cccd), 0)
        repeat(com.noop.ble.link.LinkController.CCCD_MAX_RETRIES) {
            r.callback.onDescriptorWrite(g, missing.getDescriptor(cccd), BluetoothGatt.GATT_FAILURE)
        }
        assertTrue(r.client.state.value.historyReady)
        repeat(2) { r.callback.onCharacteristicWrite(g, r.cmd, 0); ShadowLooper.idleMainLooper() }
        val before = r.requests.count { it == "subscribe-${missing.uuid}" }
        assertEquals(1 + com.noop.ble.link.LinkController.CCCD_MAX_RETRIES, before)
        BleTestAccess.invokeMethod(r.client, "keepAliveFire", emptyArray())
        ShadowLooper.idleMainLooper()
        assertEquals(before + 1, r.requests.count { it == "subscribe-${missing.uuid}" })
        assertEquals(1, r.requests.count { it == "subscribe-${good.uuid}" })
    }

    @Test fun round2BusyCannotSubmitAfterThreeSlowReadsExceedThirtySeconds() {
        val r = LinkRig()
        val g = r.ready()
        val battery = r.battery(g)
        r.busy = true
        r.send(true)
        repeat(3) {
            r.client.refreshBattery()
            r.advance(11_000)
            r.callback.onCharacteristicRead(g, battery, byteArrayOf(72), 0)
            ShadowLooper.idleMainLooper()
        }
        val writes = r.writes().size
        r.busy = false
        r.advance(100)
        assertEquals(3, r.requests.count { it == "read" })
        assertEquals(3, writes)
        assertEquals(writes, r.writes().size)
        assertNull(r.field("pendingRetry").get(r.client))
    }

    @Test fun onlyTheActiveAttributeAndGenerationCanReleaseTheQueue() {
        val link = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val old = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val attribute = Any()
        val submissions = mutableListOf<String>()
        val queue = GattQueue.create(Handler(Looper.getMainLooper()), { false }, { _, _ -> fail("unexpected retirement") }, LinkClock { android.os.SystemClock.elapsedRealtime() })
        assertTrue(queue.submit(link, 3, GattOpKind.READ, attribute, 500) { true })
        listOf("identity", "battery", "battery").forEach { name -> assertTrue(queue.defer(name) { submissions += name }) }
        assertFalse(queue.complete(old, 3, GattOpKind.READ, attribute))
        assertFalse(queue.complete(link, 2, GattOpKind.READ, attribute))
        assertFalse(queue.complete(link, 3, GattOpKind.RSSI))
        assertFalse(queue.complete(link, 3, GattOpKind.READ, Any()))
        ShadowLooper.idleMainLooper()
        assertTrue(submissions.isEmpty())
        assertTrue(queue.complete(link, 3, GattOpKind.READ, attribute))
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("identity", "battery"), submissions)
    }

    @Test fun resetOnTimeoutSettlesOnceAndDiscardsDeferredOperations() {
        val old = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val fresh = Shadow.newInstanceOf(BluetoothGatt::class.java)
        var retirements = 0
        lateinit var queue: GattQueue
        queue = GattQueue.create(Handler(Looper.getMainLooper()), { false }, { handle, generation ->
            assertSame(old, handle)
            assertEquals(1, generation)
            retirements++
            queue.reset()
        }, LinkClock { android.os.SystemClock.elapsedRealtime() })
        queue.submit(old, 1, GattOpKind.LOCAL_WRITE, null, 100) { true }
        queue.defer("battery") { fail("old read") }
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        assertEquals(1, retirements)
        queue.submit(fresh, 2, GattOpKind.LOCAL_WRITE, null, 100) { true }
        assertFalse(queue.complete(old, 1, GattOpKind.LOCAL_WRITE))
        assertTrue(queue.complete(fresh, 2, GattOpKind.LOCAL_WRITE))
    }

    @Test fun optionalPollTimeoutReleasesSlotAndDrainsDeferredOpsWithoutRetiring() {
        val link = Shadow.newInstanceOf(BluetoothGatt::class.java)
        var retirements = 0
        val optionalTimeouts = mutableListOf<GattOpKind>()
        val drained = mutableListOf<String>()
        val queue = GattQueue.create(
            handler = Handler(Looper.getMainLooper()),
            writeOrDescriptorActive = { false },
            retire = { _, _ -> retirements++ },
            clock = LinkClock { android.os.SystemClock.elapsedRealtime() },
            onOptionalReadTimeout = { _, _, kind -> optionalTimeouts += kind },
        )
        assertTrue(queue.submit(link, 1, GattOpKind.RSSI, null, 100) { true })
        assertTrue(queue.defer("write") { drained += "write" })
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        assertEquals("optional RSSI timeout must never retire link", 0, retirements)
        assertEquals(listOf(GattOpKind.RSSI), optionalTimeouts)
        assertEquals(listOf("write"), drained)
        assertNull(queue.activeKind)
    }
}
