package com.noop.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.ble.link.LinkInput
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.Whoop5EcgProbe
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.UUID

/**
 * RC-H4.1a: end-to-end BLE probe tests pinning all 3 ECG turn-on probe report copy fixes:
 *  - Single opcode suffix (`TOGGLE_LABRADOR_DATA_GENERATION(124)`, never `(124)(124)`);
 *  - Sequence-correlated `COMMAND_RESPONSE` recording into `probes.ecgProbeSteps` via
 *    `Whoop5EcgProbe.outcome(frame)` + `replyHex` on both START and STOP;
 *  - Preserving START steps alongside STOP steps when stopping during the terminal-grace window
 *    (`beginEcgProbeRun(keepingEvidence = true)`), with no false `"Zero is the EXPECTED result here"`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcgProbeReportCopyTest {

    private class CapturingGattOps(val writes: MutableList<ByteArray>) : GattOps {
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun newConnectedMgClient(writes: MutableList<ByteArray>): Pair<WhoopBleClient, BluetoothGatt> {
        val ctx = RuntimeEnvironment.getApplication()
        val client = WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-mg-ecg-probe",
            bleLooper = Looper.getMainLooper(),
        )
        client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:42")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        client.assembly.link.gatt = gatt
        client.assembly.link.gattOps = CapturingGattOps(writes)
        client.assembly.capture.cmdCharacteristic = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, 0, 0)
        client.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        client.assembly.history.connectGeneration = 1
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        client.assembly.linkEvent(LinkInput.GattConnected)
        client.assembly.link.lastDevice = device
        client.assembly.diagnostics.disModelNumber = "MG"
        client.assembly.diagnostics.disSerial = "5AM000420"
        val state = client.assembly.projection._state
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true, worn = true)
        return client to gatt
    }

    private fun commandResponseFrame(opcode: Int, echoedSeq: Int, status: Int): ByteArray =
        Framing.puffinCommandFrame(
            cmd = opcode,
            seq = 1,
            payload = byteArrayOf(echoedSeq.toByte(), status.toByte()),
            type = 36,
        )

    private fun r17Frame(sequence: Int, progress: Int, state: Int): ByteArray {
        val inner = ByteArray(26 + 4)
        inner[0] = 43 // REALTIME_RAW_DATA
        inner[1] = 17 // R17
        inner[3] = (sequence and 0xFF).toByte()
        inner[13] = 2 // quality
        inner[14] = 0x0C // presence + transition
        inner[16] = state.toByte()
        inner[17] = progress.toByte()
        inner[19] = 62 // averageHR
        inner[20] = 64 // liveHR
        inner[24] = 2 // 2 i16 samples
        inner[25] = 0
        return Framing.puffinCommandFrame(
            cmd = inner[2].toInt() and 0xFF,
            seq = inner[1].toInt() and 0xFF,
            payload = inner.copyOfRange(3, inner.size),
            type = inner[0].toInt() and 0xFF,
        )
    }

    @Test fun whoop5HrProfileRefusesWithoutExistingGrantAndRechecksQueuedOn() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = PuffinExperiment.from(app)
        val writes = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writes)
        val a = client.assembly
        prefs.broadcastHr = false
        prefs.standardHrService = true
        a.setStandardHrService(true)
        assertTrue(a.strapLog.logBuffer.any { it.contains("REFUSED — no command queued") })
        assertTrue(writes.isEmpty())

        a.commands.writeInFlight = true
        prefs.broadcastHr = true
        assertTrue(a.send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, byteArrayOf(1)))
        prefs.broadcastHr = false
        a.commands.writeInFlight = false
        a.drainWriteQueue()
        assertTrue(writes.isEmpty())
        assertTrue(a.strapLog.logBuffer.any { it.contains("HR profile opt-in revoked") })

        assertTrue(a.send(CommandNumber.TOGGLE_GENERIC_HR_PROFILE, byteArrayOf(0)))
        val off = writes.single()
        assertEquals(14, off[10].toInt())
        assertEquals(0, off[11].toInt())
    }

    @Test fun senderSkipsWrappedEcgSequenceAndSendsUnverifiedOffAtExhaustion() {
        val writes = mutableListOf<ByteArray>()
        val (client, _) = newConnectedMgClient(writes)
        val a = client.assembly
        val gen = a.history.connectGeneration
        val cmd = CommandNumber.TOGGLE_LABRADOR_RAW_SAVE
        val on = byteArrayOf(1, 1)
        val off = byteArrayOf(1, 0)
        val first = a.allocateMgSequence(cmd, on, gen)
        a.link.seq.addAndGet(255)
        val attempt = a.probes.ecgCaptureStopLatch.onStopRequested(a.deviceId, gen)
        val wrapped = a.allocateMgSequence(cmd, off, gen, attempt)
        assertTrue(first != wrapped)
        while (a.allocateMgSequence(cmd, on, gen) != null) Unit
        val last = a.allocateMgSequence(cmd, off, gen, attempt)
        assertTrue(last != null && last != EcgCaptureStopLatch.UNVERIFIED_OFF_SEQ)
        a.probes.ecgProbeArmed = true
        assertTrue(a.sendCommand(cmd, off, withResponse = false, ecgStopAttemptId = attempt))
        val sent = writes.single()
        assertEquals(cmd.rawValue, sent[10].toInt() and 0xff)
        assertEquals(EcgCaptureStopLatch.UNVERIFIED_OFF_SEQ, sent[9].toInt() and 0xff)
        a.handleFrame(commandResponseFrame(cmd.rawValue, echoedSeq = 255, status = 1))
        assertTrue(a.probes.ecgCaptureStopLatch.ackedOffOpcodesFor(a.deviceId).isEmpty())
    }

    @Test
    fun activeCaptureAndStopDuringGraceRendersSingleOpcodeSuffixSuccessAcksAndPreservedStartSteps() {
        CoreRuntime.resetScopeForTest()
        try {
            val app = RuntimeEnvironment.getApplication()
            PuffinExperiment.from(app).ecgEnabled = true
            val writes = mutableListOf<ByteArray>()
            val (client, _) = newConnectedMgClient(writes)
            val a = client.assembly
            val owner = a.deviceId
            client.commitActiveSelection(owner, true)
            val ticket = requireNotNull(a.projection.transferLease.beginEcgTicket(owner))
            val dispatch = ClaspStartDispatch(owner, 1, StrapNativeSession.activeSelection, ticket)

            // 1. Start capture: sends 139=1, 125=1, 20(abort), 124=2.
            assertTrue(a.sendClaspStart(dispatch))
            assertEquals(3, a.probes.ecgProbeSteps.size)
            assertEquals(3, a.probes.ecgProbeStepMeta.size)
            assertEquals(
                listOf(
                    "TOGGLE_LABRADOR_FILTERED(139)",
                    "TOGGLE_LABRADOR_RAW_SAVE(125)",
                    "TOGGLE_LABRADOR_DATA_GENERATION(124)",
                ),
                a.probes.ecgProbeSteps.map { it.label },
            )
            // No double `(124)(124)` suffix anywhere.
            assertTrue(a.probes.ecgProbeSteps.none { it.label.contains(")(") })

            // 2. Deliver 5/MG COMMAND_RESPONSE SUCCESS(1) through WhoopFrameDecoder for every START ECG command.
            for (meta in a.probes.ecgProbeStepMeta) {
                val seq = requireNotNull(meta.seq)
                a.handleFrame(commandResponseFrame(meta.opcode, echoedSeq = seq, status = 1))
            }
            assertTrue(a.probes.ecgProbeSteps.all { it.outcome == Whoop5EcgProbe.CommandOutcome.Success })
            assertTrue(a.probes.ecgProbeSteps.all { !it.replyHex.isNullOrEmpty() })

            // 3. Deliver running + terminal R17 frames so terminal grace opens while ecgProbeListening == true.
            a.noteEcgProbeCandidate(r17Frame(sequence = 1, progress = 50, state = 1))
            a.noteEcgProbeCandidate(r17Frame(sequence = 2, progress = 100, state = 2))
            assertEquals(2, a.probes.ecgProbePacketsSeen)
            assertTrue(a.probes.ecgProbeListening)

            // 4. Stop during terminal grace: START steps MUST be preserved alongside STOP steps!
            val stopAttemptId = a.probes.ecgCaptureStopLatch.onStopRequested(owner, a.history.connectGeneration)
            a.sendClaspStop(reportsResult = true, stopAttemptId = stopAttemptId)
            assertEquals(6, a.probes.ecgProbeSteps.size)
            assertEquals(6, a.probes.ecgProbeStepMeta.size)

            // Deliver SUCCESS(1) replies through WhoopFrameDecoder for all 3 STOP commands (indices 3..5).
            for (i in 3 until 6) {
                val meta = a.probes.ecgProbeStepMeta[i]
                val seq = requireNotNull(meta.seq)
                a.handleFrame(commandResponseFrame(meta.opcode, echoedSeq = seq, status = 1))
            }

            val report = Whoop5EcgProbe.report(
                steps = a.probes.ecgProbeSteps.toList(),
                ecgPacketsSeen = a.probes.ecgProbePacketsSeen,
                candidateFrames = a.probes.ecgProbeCandidates.toList(),
                windowSeconds = 42,
            )

            assertTrue(report.contains("2 revision-17 ECG packet(s) decoded"))
            assertTrue(report.contains("TOGGLE_LABRADOR_DATA_GENERATION(124): SUCCESS(1) — asks for realtime ECG data"))
            assertTrue(report.contains("TOGGLE_LABRADOR_DATA_GENERATION(124): SUCCESS(1) — cannot produce ECG data"))
            assertFalse("must never emit double opcode suffix", report.contains("(124)(124)"))
            assertFalse("must never leave acked steps as no reply", report.contains("no reply"))
            assertFalse(
                "must never claim zero packets expected when R17 packets arrived",
                report.contains("Zero is the EXPECTED result here"),
            )
            assertTrue(report.contains("Raw replies:"))
        } finally {
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test
    fun staleMismatchedSeqResponseNeverMisattributesToTrackedStepAndUnsequencedFallbackStillWorks() {
        CoreRuntime.resetScopeForTest()
        try {
            val app = RuntimeEnvironment.getApplication()
            PuffinExperiment.from(app).ecgEnabled = true
            val writes = mutableListOf<ByteArray>()
            val (client, _) = newConnectedMgClient(writes)
            val a = client.assembly
            val owner = a.deviceId
            client.commitActiveSelection(owner, true)
            val ticket = requireNotNull(a.projection.transferLease.beginEcgTicket(owner))
            val dispatch = ClaspStartDispatch(owner, 1, StrapNativeSession.activeSelection, ticket)

            assertTrue(a.sendClaspStart(dispatch))
            val genIdx = a.probes.ecgProbeStepMeta.indexOfFirst { it.opcode == Whoop5Ecg.MAIN_CONTROL_ECG_DATA_GENERATION_CMD }
            assertTrue(genIdx >= 0)
            val allocatedSeq = requireNotNull(a.probes.ecgProbeStepMeta[genIdx].seq)
            val staleSeq = (allocatedSeq xor 0x55) and 0xFF

            // A stale COMMAND_RESPONSE with a mismatched seq must NOT overwrite a step whose seq was captured.
            assertFalse(
                a.recordEcgProbeResponse(
                    commandResponseFrame(
                        opcode = Whoop5Ecg.MAIN_CONTROL_ECG_DATA_GENERATION_CMD,
                        echoedSeq = staleSeq,
                        status = 0, // FAILURE(0)
                    ),
                ),
            )
            assertEquals(Whoop5EcgProbe.CommandOutcome.NoReply, a.probes.ecgProbeSteps[genIdx].outcome)
            assertEquals(null, a.probes.ecgProbeSteps[genIdx].replyHex)

            // Exact (opcode, allocatedSeq) still matches cleanly.
            assertTrue(
                a.recordEcgProbeResponse(
                    commandResponseFrame(
                        opcode = Whoop5Ecg.MAIN_CONTROL_ECG_DATA_GENERATION_CMD,
                        echoedSeq = allocatedSeq,
                        status = 1, // SUCCESS(1)
                    ),
                ),
            )
            assertEquals(Whoop5EcgProbe.CommandOutcome.Success, a.probes.ecgProbeSteps[genIdx].outcome)

            // When a step genuinely lacks a captured seq (`seq == null`), fallback still attributes by opcode.
            val rawIdx = a.probes.ecgProbeStepMeta.indexOfFirst { it.opcode == Whoop5Ecg.TOGGLE_SAVE_RAW_ECG_CMD }
            a.probes.ecgProbeStepMeta[rawIdx].seq = null
            assertTrue(
                a.recordEcgProbeResponse(
                    commandResponseFrame(
                        opcode = Whoop5Ecg.TOGGLE_SAVE_RAW_ECG_CMD,
                        echoedSeq = 0x77,
                        status = 1,
                    ),
                ),
            )
            assertEquals(Whoop5EcgProbe.CommandOutcome.Success, a.probes.ecgProbeSteps[rawIdx].outcome)
        } finally {
            CoreRuntime.resetScopeForTest()
        }
    }
}
