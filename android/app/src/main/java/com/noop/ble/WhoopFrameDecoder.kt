package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.os.Looper
import com.noop.ble.offload.RangeSnapshot
import com.noop.NoopApplication
import com.noop.data.InsertCounts
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.Whoop5RawImu
import com.noop.protocol.wireName
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.GenericHrProfileGate
import com.noop.protocol.Framing
import com.noop.protocol.Reassembler
import com.noop.protocol.StandardHrContact
import com.noop.protocol.Whoop5Config
import com.noop.core.CoreShadowHost
import com.noop.core.StrapNativeSession
import com.noop.core.StrapReceiptOwner
import com.noop.core.runCatchingCancellable
import com.noop.analytics.BatterySocLine
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.link.LinkInput

internal class WhoopFrameDecoderState(private val a: WhoopClientAssembly) {
    internal val gattCallback: BluetoothGattCallback by lazy { a.buildGattCallback() }



    /** #1809: per-connection inbound accounting for the link epitaph - the strap log could not previously
     *  say whether the strap transmitted anything at all. Twin of the Swift counters. */
    internal var inboundFrames = 0

    internal var inboundBytes = 0

    internal var cmdChannelFrames = 0

    /** T1-3: lightweight counter of strap `CONSOLE_LOGS` (type 50) packets seen on this link,
     *  incremented even when UTF-8 decode and strap-log mirroring are gated off in normal daily wear. */
    internal var consoleLogPacketsThisLink = 0

    /**
     * Frames this link REJECTED, per reason, plus the one named counter for the class that used to pass
     * the gates (payload CRC32 verified, envelope not). Per CONNECTION, because that is the unit the
     * readout is about; cleared with the inbound tally at connect and at teardown. Twin of the Swift
     * `FrameRouter.rejectTally`.
     */
    internal val rejectTally = FrameRejectTally()

    /**
     * Reasons already reported on this connection, so the Test Centre line is one per REASON rather than
     * one per frame: a noisy link rejects continuously, and a per-frame line would bury the transition
     * that carries the information.
     */
    internal val loggedRejectReasons = HashSet<com.noop.protocol.FrameRejectReason>()

    /**
     * `(rawType << 16) | routingU16` keys already noted on this link for wire-valid WHOOP 5/MG
     * `W5_DATA_05` Puffin historical wrappers (`53`/`54`/`55`) carrying unfamiliar offset-4 routing
     * words, so each distinct routing word is logged once per link without raw payload/PII.
     */
    internal val loggedPuffinWrapperRoutings = HashSet<Int>()

    /**
     * Reassembler on [WHOOP5_UNNAMED_NOTIFY_CHAR] that dropped unframed bytes during a sync before
     * delivering any valid frame, so a subsequent valid frame on that channel still reports the earlier
     * loss without treating non-framed traffic as missing at `HISTORY_END`.
     */
    internal var unnamedUnheardLossOn: Reassembler? = null

    // #1635: rows ACCEPTED on this link, split by PATH. The realtime decoder only
    // ever produces hr/rr/events/battery; gravity, resp, skinTemp, spo2 and steps arrive solely through
    // the offload's historical decoder. Counting one path and naming streams from the other printed a
    // constant dressed as a finding, which is what the live-only first cut did.
    //
    // ATOMIC because the writers are not one thread: the live pair is folded in from `flushLive` and
    // `flushStandardHr`, two independent `ioScope.launch` coroutines, the offload pair from the
    // sync's own coroutine, and the teardown read is a third context again.
    internal val liveHr = java.util.concurrent.atomic.AtomicInteger(0)

    internal val liveRr = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadHr = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadRr = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadGravity = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadResp = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadSkinTemp = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadSpo2 = java.util.concurrent.atomic.AtomicInteger(0)

    internal val offloadSteps = java.util.concurrent.atomic.AtomicInteger(0)

    /** Chunks the offload actually persisted on this link. Separates "never ran" from "nothing new". */
    internal val offloadChunks = java.util.concurrent.atomic.AtomicInteger(0)

    /** #1809: was realtime armed at ANY point on THIS link. Not the same thing as [realtimeArmed], which
     *  is persistent edge state: it can carry true in from a previous link, or read false at the drop
     *  after a mid-link disarm. The epitaph needs the per-link fact, which is what the Apple twin's
     *  `realtimeArmedAt` gives (it is cleared on every disconnect). Reset with the counters on connect.
     *
     *  @Volatile for the same reason [realtimeArmed] is: the arm sites include the reconcile path, which
     *  does not run on the GATT callback thread that reads this at the drop. A stale read here would print
     *  "armed=no" for a link that WAS armed, and that word is what a reader uses to decide whether #80
     *  applies. The frame/byte counters above are deliberately plain - ++ is not atomic whatever we
     *  annotate them with, and an approximate count still answers "did anything arrive at all". */
    @Volatile internal var realtimeArmedThisLink = false

    /** The Test Centre gate, bound once to the app's single "noop_testcentre" prefs file. Lazily built so
     *  the zero-cost gate below is one SharedPreferences.getBoolean read, never a fresh prefs open per
     *  reading (#713, Test Centre). */
    internal val testCentre by lazy { com.noop.testcentre.TestCentre.from(a.context) }
}

/**
 * RC-H6 T3-1 fast-path predicate: true when an offload `HISTORICAL_DATA` (47) frame can bypass
 * synchronous `Framing.parseFrame` + CRC verification on `goose-ble-gatt` and be verified/decoded
 * once on `ioScope` inside [HistorySync]. Always false for live/non-historical frames (`EVENT`,
 * `METADATA`, `COMMAND_RESPONSE`, `REALTIME_DATA`, etc.) and whenever capture/probe/IMU-repair
 * observers require synchronous GATT-thread inspection.
 */
internal fun canSkipGattParseForHistoricalOffload(
    offloadFrame: Boolean,
    rawType: Int?,
    connectedFamily: DeviceFamily,
    frame: ByteArray,
    captureActive: Boolean,
    unbondedProbeAwaitingReply: Boolean,
    ecgProbeListening: Boolean,
    ecgStopPending: Boolean,
    connectionTestActive: Boolean,
): Boolean {
    if (!offloadFrame || rawType != com.noop.protocol.PacketType.HISTORICAL_DATA.rawValue) return false
    if (captureActive || unbondedProbeAwaitingReply || ecgProbeListening || ecgStopPending || connectionTestActive) {
        return false
    }
    if (connectedFamily == DeviceFamily.WHOOP5 && Whoop5RawImu.hasShape(frame)) return false
    return true
}

/** Fold one LIVE persist round into the per-link tally (hr/rr are all the realtime decoder yields). */
internal fun WhoopClientAssembly.addBankedLive(c: InsertCounts) {
    decoder.liveHr.addAndGet(c.hr); decoder.liveRr.addAndGet(c.rr)
}

/** Fold one OFFLOAD persist round in. This is where the bond shows: an unbonded strap defers it. */
internal fun WhoopClientAssembly.addBankedOffload(owner: com.noop.ble.ledger.LinkSessionAccumulator?, c: InsertCounts) =
    synchronized(diagnostics.diagnosticLinkLock) {
        if (owner !== diagnostics.activeLinkSession) return@synchronized
        decoder.offloadChunks.incrementAndGet()
        decoder.offloadHr.addAndGet(c.hr); decoder.offloadRr.addAndGet(c.rr)
        decoder.offloadGravity.addAndGet(c.gravity); decoder.offloadResp.addAndGet(c.resp)
        decoder.offloadSkinTemp.addAndGet(c.skinTemp); decoder.offloadSpo2.addAndGet(c.spo2)
        decoder.offloadSteps.addAndGet(c.steps)
        owner?.recordHistoryServed(c.hr + c.rr + c.gravity + c.resp + c.skinTemp + c.spo2 + c.steps)
    }

internal fun WhoopClientAssembly.onInbound(
    g: BluetoothGatt,
    uuid: UUID,
    bytes: ByteArray,
    receipt: StrapReceiptOwner,
    rxElapsedMs: Long = diagnostics.diagnosticElapsedClock(),
    acceptanceEpoch: Long = diagnostics.streamAcceptanceEpoch,
    hrRecvMs: Long? = null,
) {
    // Count BEFORE any routing below, so the tally covers every inbound frame including ones no branch
    // consumes - the epitaph must answer "did anything arrive at all".
    decoder.inboundFrames++
    decoder.inboundBytes += bytes.size
    if (uuid == CMD_NOTIFY_CHAR) decoder.cmdChannelFrames++
    val receivedAtMs = System.currentTimeMillis()
    livePersistence.lastDataAtMs = diagnostics.diagnosticElapsedClock()   // feeds the keep-alive liveness watchdog
    livePersistence.resubscribedSinceData = false               // data is flowing again — re-arm the one-shot resubscribe
    when {
        uuid == HEART_RATE_CHAR -> parseStandardHr(bytes, checkNotNull(hrRecvMs), receipt.id)  // 0x2A37
        // 0x2A19 = percent — 5/MG ONLY. On a WHOOP 4.0 this characteristic is a stub (the real value
        // is the GET_BATTERY_LEVEL COMMAND_RESPONSE, u16/10), and it's also SUBSCRIBED, so an
        // unsolicited stub notification could flip the display to a wrong number (#77). NOT always the
        // constant 100 this comment used to claim: a WHOOP 4.0 field log read 81 from it against a
        // true 39.2, so the value is plausible enough to pass any range check — hence the source, not
        // the value, has to be the gate. `!= WHOOP4` is not that gate while the family is still a guess.
        uuid == BATTERY_CHAR -> {
            val pct = decodeStandardBatteryPct(bytes, link.familyEstablished, link.connectedFamily)
            if (pct != null) {
                setBattery(pct.toDouble())
                synchronized(livePersistence.collectorLock) {
                    if (com.noop.data.BatteryProvenance.shouldBank2a19(livePersistence.lastBanked2a19Pct, pct)) {
                        livePersistence.lastBanked2a19Pct = pct
                        ingestBattery(pct, receivedAtMs / 1000L, receipt.id)
                    }
                }
            }
        }
        // #520 DIS identity. NUL-terminated ASCII per the DIS spec, so trim padding. Each string that
        // lands issues the next read of the walk (Android serializes GATT ops).
        uuid in DIS_CHARS -> {
            val v = bytes.toString(Charsets.UTF_8).trim { it == '\u0000' || it.isWhitespace() }
            if (v.isNotEmpty()) history.disLanded.add(uuid)
            when (uuid) {
                DIS_SERIAL_CHAR -> { diagnostics.disSerial = v; noteWhoop5VariantFromDis(g) }
                DIS_HW_REV_CHAR -> { diagnostics.disHwRev = v; noteWhoop5VariantFromDis(g) }
                DIS_FW_REV_CHAR -> {
                    diagnostics.activeLinkSession?.setDis(fwRev = v)
                    if (shouldPublishDisFirmware(v, projection._state.value.strapFirmware)) {
                        projection._state.update { it.copy(strapFirmware = v) }
                        runCatching { NoopPrefs.setFirmwareFor(context, link.lastDeviceAddress, v) }
                        recordDiagnosticFirmware(v, com.noop.ble.ledger.LinkIdentity.FW_SOURCE_DIS)
                        // Named as the DIS source, because it is not the same reading as the decoded one the
                        // 4.0 shows and a capture must not have to guess which it is looking at.
                        log("DIS: firmware=$v (standard profile, no bond required)")
                        if (link.loggedFirmwareGate != null && diagnostics.activeLinkSession?.hasDecodedHello() != true) {
                            log("fw gate: qualified via DIS_0x2A26 ($v) after undecoded GET_HELLO")
                            persistDiagnosticLinkIdentity()
                        }
                    } else {
                        log("DIS: firmware=${v.ifBlank { "?" }} not published — a decoded value already stands")
                    }
                }
                else -> {
                    // #520: the model number is the ONE DIS extra that is not merely diagnostic. A field
                    // capture showed serial prefix "MGB" and hwRev "WS50_r03" matching none of the variant
                    // heuristics, on a strap whose model number said "MG" — so this is what finally resolves it.
                    if (uuid == DIS_MODEL_NUMBER_CHAR) {
                        diagnostics.disModelNumber = v.ifBlank { null }
                        noteWhoop5VariantFromDis(g)
                    }
                    val label = when (uuid) {
                        DIS_MANUFACTURER_CHAR -> "manufacturer"
                        DIS_MODEL_NUMBER_CHAR -> "modelNumber"
                        else -> "softwareRev"
                    }
                    // Log only — nothing gates on the manufacturer or software revision.
                    log("DIS: $label=${v.ifBlank { "(empty)" }}")
                }
            }
            readNextDis(uuid)
        }
        // WHOOP4 custom notify chars, OR the WHOOP 5/MG puffin notify chars (fd4b0003/4/5/7) once
        // bonded — both carry framed records (REALTIME_DATA etc.) through the family-aware reassembler.
        uuid == CMD_NOTIFY_CHAR || uuid == EVENT_NOTIFY_CHAR || uuid == DATA_NOTIFY_CHAR ||
            uuid in WHOOP5_NOTIFY_CHARS -> {
            // Reassemble (no-op for already-complete frames) then route each complete frame.
            // Port of: for frame in reassembler.feed(bytes) { router.handle(frame:) }.
            //
            // A byte run whose declared total is below the family minimum is dropped INSIDE the
            // reassembler and reaches no parser and no archive, so its monotonic drop count is folded
            // into the connection's reject tally right after the feed that may have grown it —
            // otherwise it would disappear without trace. Idempotent, so once per notification is
            // both correct and cheap. Twin of the Swift `FrameRouter.noteReassemblerDrops`.
            // A partial frame cannot be completed by bytes from another receipt owner.
            if (link.reassemblyOwner != receipt) {
                link.reassemblers.values.forEach { it.reset() }
                decoder.unnamedUnheardLossOn = null
                link.reassemblyOwner = receipt
            }
            val notifyChannel = com.noop.ble.offload.NotifyChannel.fromUuid(uuid)
            val reassembler = link.reassemblers.getOrPut(uuid) { Reassembler(link.connectedFamily) }
            val completedFrames = reassembler.feedTimed(bytes, rxElapsedMs, acceptanceEpoch, history.logUnexpectedMetadata)
            decoder.rejectTally.absorbReassemblerDrops(link.reassemblers.values.sumOf { it.belowMinimumLengthDrops })
            decoder.rejectTally.absorbReassemblerHeaderDrops(link.reassemblers.values.sumOf { it.headerChecksumDrops })
            decoder.rejectTally.absorbReassemblerNoStartDrops(link.reassemblers.values.sumOf { it.noStartDrops })
            for (timed in completedFrames) {
              if (timed.bytes.isEmpty()) {
                  // Only bytes lost on the history DATA channel (W4_DATA_05 / W5_DATA_05) can be lost
                  // history frames. Drops on EVENT_04, CMD_03, or UNNAMED_07 must never poison the open block.
                  if (history.backfilling && !isSampleMode && isHistoryDataChannel(notifyChannel)) {
                      historyFrameMissed(receipt, notifyChannel)
                  }
                  continue
              }
              val frame = timed.bytes
              // Whether the sync has this frame, or has no need of it.
              var isHandedOver = false
              val firstFragmentElapsedMs = timed.firstFragmentElapsedMs
              // #453 defense-in-depth: this loop runs on the GATT binder thread; an uncaught throw
              // from ANY frame op (handleFrame, a decoder, the inline date-format, log) would crash
              // the whole app — the exact chain the redactPii bug escaped through. Wrap the whole
              // body so a bad frame drops ONE frame and the link stays up. (log() is itself total.)
              try {
                val rawType = com.noop.protocol.HistoryMetadata.rawType(frame, link.connectedFamily)
                val onHistoryDataChannel = isHistoryDataChannel(notifyChannel)
                val isBrokenInSync = history.backfilling && onHistoryDataChannel && canBeAnyType(frame, link.connectedFamily)
                val isPreAcceptanceIntactEvent = history.backfilling && !history.activeHistoryWriteAccepted &&
                    !isBrokenInSync && rawType == com.noop.protocol.PacketType.EVENT.rawValue &&
                    Framing.verifyFrame(frame, link.connectedFamily).ok
                val isWireValidWhoop5HistoryBody = link.connectedFamily == DeviceFamily.WHOOP5 &&
                    Framing.isWireValidWhoop5HistoryBodyFrame(frame, link.connectedFamily)
                val isUnfamiliarWhoop5HistoryBody = isWireValidWhoop5HistoryBody &&
                    !Framing.verifyFrame(frame, link.connectedFamily).ok
                val isPreAcceptanceUnfamiliarHistoryBody = history.backfilling && !history.activeHistoryWriteAccepted &&
                    !isBrokenInSync && isUnfamiliarWhoop5HistoryBody
                val isAdmittedWhoop5HistoryBody = history.backfilling && history.activeHistoryWriteAccepted &&
                    !isBrokenInSync && notifyChannel == com.noop.ble.offload.NotifyChannel.W5_DATA_05 &&
                    isWireValidWhoop5HistoryBody
                val isCmdChannelIntactMetadata = isHistoryCommandChannel(notifyChannel) &&
                    rawType != null && rawType in history.historyMetadataTypes &&
                    Framing.verifyFrame(frame, link.connectedFamily).ok
                // The Android core's collector uses the legacy Swift decoder and can retain raw
                // frames. Keep cmd 145 in Kotlin's bounded control path, not in either collector.
                if (link.connectedFamily == DeviceFamily.WHOOP5 && com.noop.protocol.HelloDecoder.isResponse(frame)) {
                    if (isBrokenInSync) historyFrameMissed(receipt, notifyChannel)
                    val parsed = Framing.parseFrame(frame, link.connectedFamily)
                    noteUnbondedProbeFrame(parsed)
                    handleFrameTimed(frame, parsed, false, rxElapsedMs, firstFragmentElapsedMs, timed.firstFragmentAcceptanceEpoch, g)
                    writeWhoop5BackfillCapture(uuid.toString(), frame, parsed)
                    continue
                }
                // Every DATA_05 event of an accepted sync also goes the live way, before anything here can throw on it or drop it.
                // Live EVENT_04 events stay out of historyIngress and take the live path once below (no double ingest).
                if (history.backfilling && onHistoryDataChannel && !isPreAcceptanceIntactEvent &&
                    rawType == com.noop.protocol.PacketType.EVENT.rawValue
                ) {
                    ingestLiveFrame(frame, (receivedAtMs / 1000L).toInt(), receipt.id)
                }
                // Compute the offload-frame flag ONCE — it feeds both the R22 telemetry note and
                // handleFrame's replayedOffload gate, so evaluating it twice bounds-checked + indexed
                // every offloaded frame for nothing. (The Swift 5/MG inbound loop already hoists this.)
                history.logUnexpectedMetadata(frame)
                if (link.connectedFamily == DeviceFamily.WHOOP5 && (onHistoryDataChannel || isCmdChannelIntactMetadata) &&
                    rawType in history.historyTypes &&
                    ((!history.backfilling && history.linkHasUnsettledHistoryAttempt) || (history.backfilling && !history.activeHistoryWriteAccepted))) {
                    // The tail of what another request asked for. The END of its block can come after ours was accepted.
                    historyFrameMissed(receipt, notifyChannel)
                    continue
                }
                // The END stands for each frame before it; check only DATA_NOTIFY_CHAR for partial half-frames
                // so asynchronous fragments on EVENT_04, CMD_03, or UNNAMED_07 never poison a clean DATA_05 block.
                if (history.backfilling && com.noop.protocol.HistoryMetadata.isEnd(frame, link.connectedFamily) &&
                    link.reassemblers.count { (channel, other) ->
                        coverageAtEnd(channel, other) == ChannelCoverage.MISSING
                    } > 0) {
                    historyFrameMissed(receipt, notifyChannel)
                }
                val channelAdmitsHistory = onHistoryDataChannel || isCmdChannelIntactMetadata
                val historyIngress = if (isBrokenInSync ||
                    (history.backfilling && channelAdmitsHistory && !isPreAcceptanceIntactEvent &&
                        !isPreAcceptanceUnfamiliarHistoryBody && isOffloadFrame(frame, link.connectedFamily))
                ) {
                    history.sync.bind(frame, receipt, notifyChannel) ?: continue
                } else null
                if (historyIngress == null && rawType == com.noop.protocol.PacketType.EVENT.rawValue) {
                    val strapNow = commands.strapClock.knownBehindSec?.let { behind ->
                        (com.noop.domain.GooseSessionClocks.current().nowMs() / 1000L) - behind
                    }
                    val phase = when {
                        history.backfilling && history.activeHistoryWriteAccepted ->
                            com.noop.ble.offload.EventObservePhase.IN_BLOCK
                        history.backfilling -> com.noop.ble.offload.EventObservePhase.PRE_START
                        else -> com.noop.ble.offload.EventObservePhase.OUTSIDE_SYNC
                    }
                    log(com.noop.ble.offload.HistoryChannelTelemetry.formatEventObservation(
                        phase = phase,
                        channel = notifyChannel,
                        frame = frame,
                        family = link.connectedFamily,
                        strapNowSec = strapNow,
                    ))
                }
                val offloadFrame = historyIngress != null
                noteWhoop5R22Telemetry(frame, offloadFrame)  // #174
                // RC-H6 T3-1: when backfilling and raw type is HISTORICAL_DATA (47), skip full
                // Framing.parseFrame + CRC verification on goose-ble-gatt completely and hand raw
                // bytes straight to routeBackfillFrame (CRC verification + single-pass decode +
                // packet-inventory accounting run strictly on ioScope). Live/non-historical frames
                // (EVENT, METADATA, COMMAND_RESPONSE, REALTIME_DATA, etc.) and active capture/probe
                // modes stay on the full parse path.
                if (canSkipGattParseForHistoricalOffload(
                        offloadFrame = offloadFrame,
                        rawType = rawType,
                        connectedFamily = link.connectedFamily,
                        frame = frame,
                        captureActive = captureArchive.captureWriter != null,
                        unbondedProbeAwaitingReply = link.unbondedProbeAwaitingReply,
                        ecgProbeListening = probes.ecgProbeListening,
                        ecgStopPending = link.connectedFamily == DeviceFamily.WHOOP5 &&
                            probes.ecgCaptureStopLatch.stateFor(deviceId) == EcgCaptureLifecycleState.STOP_PENDING,
                        connectionTestActive = decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION),
                    )
                ) {
                    if (link.connectedFamily == DeviceFamily.WHOOP5) {
                        writeWhoop5DeepBufferIfBig(uuid.toString(), frame, true)
                        storeWhoop5RawImuIfBuffer(frame)
                    }
                    heardHistory(rawType)
                    val activeSession = diagnostics.activeLinkSession
                    val linkGen = history.connectGeneration
                    val frameFamily = link.connectedFamily
                    val firstFragEpoch = timed.firstFragmentAcceptanceEpoch
                    val admittedUnfamiliarBody = isAdmittedWhoop5HistoryBody
                    val fastIngress = checkNotNull(historyIngress).withAccounting {
                        val check = Framing.verifyFrame(frame, frameFamily)
                        if (check.ok || (admittedUnfamiliarBody && check.reason == com.noop.protocol.FrameRejectReason.INVALID_ROUTING)) {
                            activeSession?.recordPacketType("HISTORICAL_DATA")
                            if (activeSession != null && diagnostics.activeLinkSession === activeSession) {
                                notePacketInventory(
                                    frame = frame,
                                    rxElapsedMs = rxElapsedMs,
                                    firstFragmentElapsedMs = firstFragmentElapsedMs,
                                    replayedOffload = true,
                                    firstFragmentAcceptanceEpoch = firstFragEpoch,
                                    familyOverride = frameFamily,
                                )
                            }
                            if (!check.ok && frame.size >= 6) {
                                val routing = (frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)
                                val routingKey = ((rawType ?: 0) shl 16) or routing
                                handler.post {
                                    if (history.connectGeneration == linkGen && decoder.loggedPuffinWrapperRoutings.add(routingKey)) {
                                        log(
                                            "Backfill: admitted wire-valid WHOOP 5 history body frame " +
                                                "type=HISTORICAL_DATA routing=0x%04X on W5_DATA_05".format(routing),
                                        )
                                    }
                                }
                            }
                        } else {
                            val rejectedParsed = com.noop.protocol.ParsedFrame(
                                ok = false,
                                crcOk = check.crc32Ok,
                                typeName = "HISTORICAL_DATA",
                                parsed = emptyMap(),
                                rejectReason = check.reason,
                            )
                            handler.post {
                                if (history.connectGeneration == linkGen) noteRejectedFrame(rejectedParsed)
                            }
                        }
                    }
                    if (!isSampleMode) routeBackfillFrame(fastIngress)
                    isHandedOver = true
                    continue
                }
                val receivedAtSec = (receivedAtMs / 1000L).toInt()
                val highRate = link.connectedFamily == DeviceFamily.WHOOP5 && (com.noop.ble.offload.bankedHighRate(frame) || Whoop5RawImu.hasShape(frame))
                val deviceId = receipt.id
                // #47: decode this frame ONCE and thread it to both consumers (the router below and the
                // live collector) instead of each re-parsing it — steady-state drops 2→1 parse per live
                // frame. Family-aware, so it's correct for WHOOP4 and 5/MG alike.
                // T1-3 / H1: only evaluate shouldMirrorConsoleLogs (including testCentre.anyActive())
                // for CONSOLE_LOGS (type 50) packets — never on every inbound BLE frame.
                val isConsoleLog = rawType == com.noop.protocol.PacketType.CONSOLE_LOGS.rawValue
                val mirrorConsoleLogs = isConsoleLog && shouldMirrorConsoleLogs(
                    debugLogcat = strapLog.debugLogcat,
                    captureLogActive = strapLog.captureLogWriter != null || captureArchive.captureWriter != null,
                    testCentreActive = decoder.testCentre.anyActive(),
                )
                val parsed = Framing.parseFrame(frame, link.connectedFamily, decodeConsoleText = mirrorConsoleLogs)
                // Only a frame whose payload CRC verified is evidence of an orphaned IMU producer.
                if (parsed.ok) stopUnexpectedRealtimeImu(frame, offloadFrame)
                // #1635: while the unbonded probe is listening, this frame is the measurement. Gated
                // inside the call so a normal link pays one boolean read per frame.
                noteUnbondedProbeFrame(parsed)
                // A frame replayed as part of the historical offload (type 47/48/… during a backfill)
                if (parsed.ok && !offloadFrame && receipt.id == this.deviceId) capture.imuSession.packet(frame, rxElapsedMs)
                if (parsed.ok && receipt.id == this.deviceId && link.connectedFamily == DeviceFamily.WHOOP5 &&
                    parsed.typeName == "COMMAND_RESPONSE") capture.imuSession.reply(frame, rxElapsedMs)
                if (parsed.ok) projection.imuHistoryRepair.packet(deviceId,frame,receivedAtMs)
                // must not drive LIVE-only state (the charging pill). (PR #568 reimpl)
                //
                // NOT the same shape as iOS, despite what this said before. THIS side calls the handler
                // for EVERY frame and gates only the live-only effects; iOS skips the router outright
                // for offload frames and carves out the few things that must still fire (a live
                // gesture, and now the strap's console narration). Same outcome for the charging pill,
                // opposite structure — so a reader porting behaviour either way has to check which
                // frames reach the handler at all, not assume it matches. That assumption is exactly
                // how the console mirror shipped dead on iOS: decoded, keyed correctly, never called.
                if (isAdmittedWhoop5HistoryBody && !parsed.ok &&
                    parsed.rejectReason == com.noop.protocol.FrameRejectReason.INVALID_ROUTING
                ) {
                    // Accepted WHOOP 5/MG W5_DATA_05 non-control, non-metadata history body frame
                    // (e.g. 53/54/55 or future auxiliary wrapper) with unfamiliar offset-4 routing:
                    // full wire integrity (Format 1, exact length, CRC-16, CRC-32) passed. Do NOT
                    // emit frameReject reason=invalidRouting or bump rejectTally; record packet
                    // inventory and log the uint16 routing word once per (type, routing) per link.
                    diagnostics.activeLinkSession?.recordPacketType(parsed.typeName)
                    notePacketInventory(
                        frame = frame,
                        rxElapsedMs = rxElapsedMs,
                        firstFragmentElapsedMs = firstFragmentElapsedMs,
                        replayedOffload = offloadFrame,
                        firstFragmentAcceptanceEpoch = timed.firstFragmentAcceptanceEpoch,
                    )
                    val routing = (frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)
                    val routingKey = ((rawType ?: 0) shl 16) or routing
                    if (decoder.loggedPuffinWrapperRoutings.add(routingKey)) {
                        log(
                            "Backfill: admitted wire-valid WHOOP 5 history body frame " +
                                "type=${parsed.typeName} routing=0x%04X on W5_DATA_05".format(routing),
                        )
                    }
                } else {
                    handleFrameTimed(frame, parsed, offloadFrame, rxElapsedMs, firstFragmentElapsedMs, timed.firstFragmentAcceptanceEpoch, g)
                }

                // The WHOOP 5/MG response envelope shifts the command byte four positions.
                val cmdOff = if (link.connectedFamily == DeviceFamily.WHOOP5) 10 else 6
                val responseOpcode = if (parsed.ok && Framing.payloadLimit(frame, link.connectedFamily) > cmdOff &&
                    com.noop.protocol.DataRangeReply.isCommandResponsePacketType(frame[cmdOff - 2].toInt() and 0xff, link.connectedFamily)
                ) frame[cmdOff].toInt() and 0xff else null
                if (responseOpcode == CommandNumber.HISTORICAL_DATA_RESULT.rawValue &&
                    Framing.payloadLimit(frame, link.connectedFamily) > cmdOff + 2 &&
                    frame[cmdOff + 2].toInt() == 1 && commands.ackGeneration == history.connectGeneration) {
                    val sequence = frame[cmdOff + 1].toInt() and 0xff
                    val sent = commands.submittedAcks[sequence]
                    if (sent != null && sent.ownerGatt === g && sent.cmd == CommandNumber.HISTORICAL_DATA_RESULT &&
                        sent.commandSeq == sequence && rememberSubmission(sent, "confirmed")) {
                        commands.submittedAcks.remove(sequence)
                        commands.submittedAckDeadlineMs.remove(sequence)
                    }
                }
                // #592 opcode probe: dump the raw GET_EXTENDED_BATTERY_INFO(98) response in FULL (no
                // prefix cap — the tail fields are the evidence) so a normal strap-log export settles
                // the disputed number: a battery-shaped payload (mV etc.) confirms 98 on this firmware;
                // a short generic stub keeps it ambiguous (see the probe note on the enum case).
                if (responseOpcode == CommandNumber.GET_EXTENDED_BATTERY_INFO.rawValue) {
                    // Format the #592 result (pure + testable), then BOTH log it (so it rides the strap-log
                    // bundle) AND publish it to the StateFlow the Devices dialog shows + copies — so a
                    // capture doesn't require a full log export. Diffs against the persisted previous
                    // payload to help map the fields across captures.
                    val prevHex = NoopPrefs.of(context).getString(KEY_592_PREV_PAYLOAD, null)
                    val (text, payHex) = formatExtendedBatteryProbe(
                        frame, cmdOff, link.connectedFamily == DeviceFamily.WHOOP5, prevHex,
                    )
                    log("Extended-battery probe (#592):\n$text")
                    probes._extendedBatteryProbe.value = text
                    if (payHex != null) NoopPrefs.of(context).edit().putString(KEY_592_PREV_PAYLOAD, payHex).apply()
                }
                // #690 opcode probe: dump the raw GET_BODY_LOCATION_AND_STATUS(84) response in FULL,
                // decode the 4-byte revision/location/confidence/status record, log it (rides the
                // strap-log bundle) AND publish to the StateFlow the Devices dialog shows + copies.
                // Gated on a probe being IN-FLIGHT (the waiting sentinel) — stricter than the #592
                // probe on purpose: 0x54 could coincidentally be a data/event frame's cmd-offset byte,
                // and this is a strictly user-triggered diagnostic, so a stray match must never pop the
                // result dialog. (A reply arriving after the 8s timeout is dropped — acceptable.)
                if (responseOpcode == CommandNumber.GET_BODY_LOCATION_AND_STATUS.rawValue &&
                    probes._bodyLocationProbe.value == WAITING_BODY_LOCATION_PROBE) {
                    val prevHex = NoopPrefs.of(context).getString(KEY_690_PREV_PAYLOAD, null)
                    val (text, payHex) = formatBodyLocationProbe(
                        frame, cmdOff, link.connectedFamily == DeviceFamily.WHOOP5, prevHex,
                    )
                    log("Body-location probe (#690):\n$text")
                    probes._bodyLocationProbe.value = text
                    if (payHex != null) NoopPrefs.of(context).edit().putString(KEY_690_PREV_PAYLOAD, payHex).apply()
                }
                // cmd-151 battery-pack probe: decode the pack's charge/serial/address into the Devices
                // dialog and the strap log. In-flight-guarded like #690 above — 0x97 could
                // coincidentally be some data frame's cmd-offset byte, and this is strictly a
                // user-triggered diagnostic, so a stray match must never pop the result dialog.
                if (responseOpcode == CommandNumber.GET_BATTERY_PACK_INFO.rawValue &&
                    probes._batteryPackProbe.value == WAITING_BATTERY_PACK_PROBE) {
                    val text = formatBatteryPackProbe(frame, cmdOff)
                    log("Battery-pack probe (151):\n$text")
                    // Scrub the DIALOG copy too. log() already redacts on the way to the strap log,
                    // but this value is rendered behind a copy-to-clipboard button, so it is a second
                    // sink the scrubber otherwise never sees — and the `raw:` frame dump carries the
                    // serial as ASCII inside the hex, which is exactly what redactStrapLogPii masks.
                    probes._batteryPackProbe.value = redactStrapLogPii(text)
                }
                if (link.connectedFamily == DeviceFamily.WHOOP5 && parsed.ok && parsed.typeName == "COMMAND_RESPONSE" &&
                    Framing.payloadLimit(frame, link.connectedFamily) >= 13 &&
                    (frame[10].toInt() and 0xff) == CommandNumber.GET_ADVERTISING_NAME.rawValue
                ) {
                    handleAdvertisingNameResponse(frame)
                }
                if (responseOpcode == CommandNumber.START_FF_KEY_EXCHANGE.rawValue ||
                    responseOpcode == CommandNumber.SEND_NEXT_FF.rawValue
                ) {
                    handleFeatureFlagProbeResponse(frame)
                }
                if (frame.size > cmdOff && (frame[cmdOff - 2].toInt() and 0xff) == 0x24) {
                    when (val op = frame[cmdOff].toInt() and 0xff) {
                        121, 128 -> routeConfigReadResponse(frame, op)
                        120 -> if (link.connectedFamily == DeviceFamily.WHOOP5 && parsed.ok &&
                            Framing.payloadLimit(frame, link.connectedFamily) >= 13) {
                            val status = frame[12].toInt() and 0xff
                            if (status != 2) handleR22DisableResponse(op, writeStatus = status, echoedSeq = frame[11].toInt() and 0xff)
                        }
                        119 -> {
                            handleEcgGateWriteAck(frame, cmdOff)
                            handleBroadcastHrGateWriteAck(frame, cmdOff)
                        }
                    }
                }
                // W3.2: gate on BOTH packet type (0x24 COMMAND_RESPONSE, or 0x26 PUFFIN_COMMAND_RESPONSE
                // on WHOOP 5/MG) AND opcode GET_DATA_RANGE(34), killing the EVENT(0x30) BLE_REALTIME_HR_OFF(34)
                // routing collision before any raw dump, backlog decode, or window update.
                if (com.noop.protocol.DataRangeReply.isDataRangeResponseCandidate(frame, link.connectedFamily)) {
                    val wallNow = System.currentTimeMillis() / 1000L
                    val reply = com.noop.protocol.DataRangeReply.parse(
                        frame = frame,
                        family = link.connectedFamily,
                        integrityOk = parsed.ok,
                        wallNowUnix = wallNow,
                        futureSkewSeconds = AUTO_CONTINUE_FUTURE_SKEW_SECONDS,
                    )
                    // T1-4: emit raw hex dump only on anomalous replies (Malformed / HeuristicFallback /
                    // Failed) or when diagnostic / Test Centre mode is active — never on routine
                    // PENDING / Structured replies.
                    if (shouldDumpDataRangeRawFrame(
                            reply = reply,
                            debugLogcat = strapLog.debugLogcat,
                            captureLogActive = strapLog.captureLogWriter != null,
                            testCentreActive = decoder.testCentre.anyActive(),
                        )
                    ) {
                        val hex = frame.joinToString("") { "%02x".format(it) }
                        log("Get Data Range raw frame (#451 — for offset analysis): $hex")
                    }
                    log(com.noop.protocol.DataRangeReply.logLine(reply))
                    if (reply is com.noop.protocol.DataRangeReply.Result.Malformed &&
                        reply.reason == com.noop.protocol.DataRangeReply.MalformedReason.INTEGRITY
                    ) {
                        log(
                            "Get Data Range reply REJECTED by the frame-integrity check " +
                                "(reason=${parsed.rejectReason.wireName}) — the strap's banked-record " +
                                "window is left unchanged (#547 plausibility bounds keep their previous " +
                                "values). The raw frame above is the evidence.",
                        )
                    }
                    // Pending / Failed / Malformed yield readout == null and MUST NOT overwrite
                    // backlogAtConnect, pagesBehindAtConnect, strapNewestTs, or lastStructuredRange.
                    val origin = when (reply) {
                        is com.noop.protocol.DataRangeReply.Result.Structured -> reply.originSeq
                        is com.noop.protocol.DataRangeReply.Result.HeuristicFallback -> reply.originSeq
                        is com.noop.protocol.DataRangeReply.Result.Failed -> reply.originSeq
                        is com.noop.protocol.DataRangeReply.Result.Pending -> reply.originSeq
                        is com.noop.protocol.DataRangeReply.Result.Malformed -> null
                    }
                    val matchedAttemptRange = history.backfilling &&
                        origin != null &&
                        origin == diagnostics.offloadRangeBeforeSeq &&
                        diagnostics.offloadRangeBeforeGeneration == history.offloadGeneration.get()
                    val pre = matchedAttemptRange && !history.historicalKickSent
                    val lateMatchedRange = matchedAttemptRange && history.historicalKickSent
                    val post = diagnostics.pendingPostAttemptRange?.takeIf { origin != null && origin == it.originSeq }
                    val readout = reply.readout()
                    if (readout != null) {
                        diagnostics.strapOldestTs = readout.oldestUnix
                        if (post == null) history.sync.oldestUnix = null
                        val pagesInt = readout.backlogPages?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
                        projection._state.update { it.copy(backlogAtConnect = readout, pagesBehindAtConnect = pagesInt) }
                    }
                    if (reply is com.noop.protocol.DataRangeReply.Result.Structured) {
                        diagnostics.lastStructuredRange = reply
                        if (pre) {
                            history.sync.rangeAtStart = reply
                        } else if (lateMatchedRange) {
                            // Blocker 9: forward the first valid correlated SUCCESS(1) range arriving
                            // after the 2s fallback kick without double-kicking or backdating pre-range telemetry.
                            history.sync.recordLateCorrelatedExternalRange(reply)
                        }
                    }
                    if (matchedAttemptRange && reply !is com.noop.protocol.DataRangeReply.Result.Pending) {
                        diagnostics.offloadRangeBeforeSeq = null
                        diagnostics.offloadRangeBeforeGeneration = null
                    }
                    val snap = com.noop.ble.offload.RangeSnapshot.from(reply)
                    if (post != null && reply !is com.noop.protocol.DataRangeReply.Result.Pending) {
                        completePendingPostAttemptRange(rangeAfter = snap, expected = post)
                    }
                    if (pre && snap != null) {
                        diagnostics.activeOffloadRangeBefore = snap
                        runCatching { history.historyOffloadLedger.updateRangeBefore(history.activeOffloadAttemptId, snap) }
                    }
                    readout?.newestUnix?.let {
                        diagnostics.strapNewestTs = it
                        // #34: persist the strap's newest banked record, for the debug export.
                        // Keyed by the address that sent THIS reply as well as the legacy global, because
                        // the global cannot say which strap it came from: on a two-strap install it made the
                        // alarm section assert "alarm unreliable" about an active 5/MG from a paired 4.0's
                        // clock. The global stays for single-strap installs across the upgrade.
                        runCatching { NoopPrefs.of(context).edit().putLong("strap.newestRecordTs", it).apply() }
                        runCatching { NoopPrefs.setStrapNewestRecordTsFor(context, link.lastDeviceAddress, it) }
                        // #928: flag an implausibly FUTURE "newest" (written while the clock was ahead) right where
                        // it lands, so a Test Centre export shows WHY auto-continue refused the range.
                        if (isFutureDatedNewest(it, wallNow)) {
                            log("Strap newest banked record reads ${(it - wallNow) / 3600L}h AHEAD of the wall clock (implausible; it was written while the strap's clock was ahead, #928). Auto-continue will not trust this range.")
                        }
                        // #547: the previous lower bound was cleared above; only a distinct
                        // body-only heuristic oldest can close this session's window again.
                        if (post == null) history.sync.newestUnix = it
                        // Observability for "last night didn't sync" (#364): log the NEWEST record the
                        // strap actually holds. With the persisted-N line, one connect distinguishes a
                        // banked-but-not-yet-reached backlog (newest == last night, cursor grinding) from
                        // a genuinely un-banked night (newest is older) — mirrors the Swift line.
                        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                        log("Strap newest banked record: ${fmt.format(java.util.Date(it * 1000L))} (from data range)")
                        val oldestUnix = readout.oldestUnix
                        if (oldestUnix != null) {
                            if (post == null) history.sync.oldestUnix = oldestUnix
                            val spanDays = (it - oldestUnix) / 86_400L
                            log("Strap banked history span: ${fmt.format(java.util.Date(oldestUnix * 1000L))} → newest " +
                                "(~$spanDays day${if (spanDays == 1L) "" else "s"} of backlog, drained oldest-first)")
                        }
                        // CAPTURE-B parity: promote the CLOCK-DRIFT picture from the buried raw frames to
                        // one upfront line in the UNIVERSAL block - the strap-reported [oldest, newest]
                        // window vs wall clock with a FUTURE-DATE flag (#767 / #754 / #72 cluster). A
                        // wandering / un-clocked strap is the single most common root cause (live HR works
                        // but offloaded history lands months off), so this rides EVERY Test Centre export
                        // (gate = active(UNIVERSAL) == any mode on), tagged .universal, not just the
                        // Connection mode. Matches the universal dayOwner line. Gated zero-cost; pure
                        // formatter, no behaviour change. Twin of the macOS data-range emit.
                        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.UNIVERSAL)) {
                            val line = com.noop.analytics.ConnectionTrace.clockDriftLine(
                                oldestUnix = oldestUnix,
                                newestUnix = it,
                                wallNowUnix = wallNow,
                            )
                            log(line, com.noop.testcentre.TestDomain.UNIVERSAL)
                        }
                        // #2117: the R-R TRANSPORT picture, beside the clock-drift line and for the
                        // same reason. A WHOOP 5 window is pinned to one transport, so a window with
                        // no beat on a scorable channel reads back empty and everything beat-derived
                        // (HRV, respiratory rate) blanks while heart-rate values carry on. The HRV
                        // analyzer cannot explain that: handed nothing it honestly says nInput=0, with
                        // no way to tell "banked nothing" from "banked beats the policy refused".
                        // These two facts separate those, and the store already has both. Rides EVERY
                        // export, because the wearer who needs it is the one who did not know to turn
                        // a mode on. Pure formatter, no behaviour change. Twin of the Apple emit.
                        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.UNIVERSAL)) {
                            // Three indexed reads, so OFF the BLE callback thread: this is
                            // observability and must never sit in front of the connection path.
                            ioScope.launch {
                                val rrLine = runCatching {
                                    // The two MINs only feed a line the formatter suppresses unless
                                    // this is strict, so a device the policy does not govern stops
                                    // after the one registry read. Not hypothetical: a 4.0 in a
                                    // reconnect burst (#1120) runs this repeatedly, and would other-
                                    // wise fetch them from the store the backfill is writing through,
                                    // to discard them every time. Twin of the Apple early-out.
                                    if (!repository.isWhoop5RrSource(deviceId)) {
                                        null
                                    } else {
                                        com.noop.analytics.ConnectionTrace.rrTransportLine(
                                            strictWhoop5 = true,
                                            firstRecordedUnix = repository.firstRecordedRrTs(deviceId),
                                            firstLabelledUnix =
                                                repository.firstScorableWhoop5RrTs(deviceId),
                                        )
                                    }
                                }.getOrNull()
                                // Silent when it cannot read its inputs: a diagnostic that cannot
                                // measure says nothing rather than guessing, so the line is absent.
                                if (rrLine != null) {
                                    log(rrLine, com.noop.testcentre.TestDomain.UNIVERSAL)
                                }
                            }
                        }
                        // #1164: recompute the "strap has banked records newer than our frontier" flag
                        // so the Today Rest card can show "Pending sync" right after connect (before the
                        // first offload starts), not only after an offload completes. The frontier read
                        // is async; the flag settles a beat after the range lands.
                        val newestForPending = it
                        val generation = history.connectGeneration
                        val selection = StrapNativeSession.activeSelection
                        ioScope.launch {
                            val f = runCatchingCancellable { repository.latestHrSampleTs(receipt.id) }.getOrNull()
                                ?: return@launch
                            withContext(bleDispatcher) {
                                // A range read can finish after a replacement takes over. It belongs
                                // only to the GATT, device and selection that supplied the range.
                                if (link.gatt !== g || history.connectGeneration != generation ||
                                    this@onInbound.deviceId != receipt.id || StrapNativeSession.activeSelection !== selection ||
                                    diagnostics.strapNewestTs != newestForPending) return@withContext
                                // #928/#1012: a strap whose clock is set in the FUTURE reads ahead
                                // of ANY frontier, so without this the gap never closes and Rest is
                                // pinned to "Pending sync" for good. The phantom-gap guard used at the
                                // post-offload site cannot apply here: no offload has run yet, so there
                                // is no row evidence to weigh. The first completed pass corrects it.
                                val wallNowP = System.currentTimeMillis() / 1000L
                                val p = !isFutureDatedNewest(newestForPending, wallNowP) &&
                                    (newestForPending - f) > AUTO_CONTINUE_BEHIND_GAP_SECONDS
                                if (projection._state.value.historyPendingSync != p) {
                                    // #2012: say WHY, on the flip only. This half of the Rest
                                    // "Pending sync" state used to change in total silence.
                                    log(
                                        PendingSyncDiagnostic.line(
                                            pending = p,
                                            site = PendingSyncDiagnostic.SITE_CONNECT,
                                            newestUnix = newestForPending,
                                            frontierUnix = f,
                                            futureDated = isFutureDatedNewest(newestForPending, wallNowP),
                                            persistedRows = null,
                                            thresholdSec = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
                                        ),
                                    )
                                    projection._state.update { it.copy(historyPendingSync = p) }
                                }
                            }
                        }
                    }
                    if (pre && snap != null) sendHistoricalKick()
                }

                // PERSISTENCE / OFFLOAD ROUTING — port of the didUpdateValueFor tail block.
                // Durable EVENT-frame log for deep-data research (#103) — BEFORE the offload
                // branch, so it sees both live events and their history replays (either path
                // may be the only one that delivers a given record). Single byte compare when
                // the frame is not an EVENT; no-op unless the capture toggle is on.
                if (link.connectedFamily == DeviceFamily.WHOOP5) {
                    writeWhoop5EventLogIfEvent(uuid.toString(), frame)
                    // Durable log of the big high-rate R22 deep buffers (type-0x2F ≥ 1 KB) for #423
                    // reverse-engineering — its own file the bulk-capture eviction never churns.
                    // BEFORE the offload branch so it catches the burst; no-op unless capture is on.
                    writeWhoop5DeepBufferIfBig(uuid.toString(), frame, isOffloadFrame(frame, link.connectedFamily))
                    // #423: the queryable twin of that diagnostics line — persist the decoded IMU
                    storeWhoop5RawImuIfBuffer(frame)
                }
                // Opt-in raw capture: record EVERY frame of the session (offload AND live flood —
                // the offload flag lets analysis filter), BEFORE routing so frames are retained
                // before the trim ack deletes the strap's copy. No-op (single null check) when the
                // toggle is off. (#78 fork)
                //
                // Deliberately OUTSIDE the `backfilling` gate, where it used to sit. The comment
                // already claimed "every frame of the session" and the gate made that false: live and
                // event frames arriving between syncs were never recorded at all.
                //
                // This does NOT rescue a strap that never bonds, and it is worth saying so here so the
                // next reader does not assume it did. The frames that reach this path are the puffin
                // notify characteristics, and those are subscribed only in the CLIENT_HELLO-ack
                // branch — so an unbonded 5/MG still produces an empty capture. Making that case
                // yield anything means capturing the standard-profile notifications instead, which is
                // a different feature and mostly already-decoded data (#1635).
                if (link.connectedFamily == DeviceFamily.WHOOP5 && captureArchive.captureWriter != null) {
                    writeWhoop5BackfillCapture(uuid.toString(), frame, parsed)
                }
                if (history.backfilling) {
                    // What belongs to the block that is open, and what can, goes through the serial drain, which keeps the order.
                    // A live frame goes the live way below, as at any other time: feeding it to the drain
                    // only delays each chunk's insert->trim-ack and stalls the strap.
                    if (historyIngress != null) {
                        // Refresh the 60s offload idle watchdog on ALL intact DATA_05 historical body
                        // frames (47, 48, 49, 50, 52, 53, 54, 55, 56, etc.) so long off-wrist
                        // console/event/wrapper runs never hit false idle timeouts.
                        if (isBrokenInSync || rawType in history.historyTypes) {
                            heardHistory(rawType)
                        } else if (onHistoryDataChannel && (parsed.ok || isAdmittedWhoop5HistoryBody)) {
                            armBackfillTimeout()
                        }
                        if (isConsoleLog && !mirrorConsoleLogs && !isBrokenInSync) history.consoleFramesThisSession++
                        // The strap's text goes with the others: the number in the END counts it too, and [HistorySync] counts the blocks of
                        // nothing else.
                        if (!isSampleMode) routeBackfillFrame(historyIngress)
                        isHandedOver = true
                        if (link.connectedFamily == DeviceFamily.WHOOP5 &&
                            diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.PEEK && parsed.ok &&
                            com.noop.protocol.HistoryMetadata.isEnd(frame, link.connectedFamily)) {
                            armPeekEndQuiet()
                        }
                    } else if (!highRate) {
                        ingestLiveFrame(frame, receivedAtSec, deviceId)
                        isHandedOver = true
                    }
                } else if (!highRate) {
                    ingestLiveFrame(frame, receivedAtSec, deviceId)
                    isHandedOver = true
                }
              } catch (t: Throwable) {
                log("inbound frame handling threw ${t.javaClass.simpleName} — the link stays up")
                if (!isHandedOver) handOverAfterAll(frame, receivedAtMs, receipt, notifyChannel)
              }
            }
        }
        else -> { /* ignore */ }
    }
}

/** A frame of history came, so the sync goes on and its silence begins anew. */
private fun WhoopClientAssembly.heardHistory(rawType: Int?) {
    history.offloadFramesThisSession++
    if (rawType in history.historyRecordTypes) history.recordFramesThisSession++
    diagnostics.activeLinkSession?.recordHistoryReplyFrame()
    armBackfillTimeout()
}

/**
 * Something threw on [frame] before anybody had it. It goes where it was to go all the same, because what throws on the way
 * mostly counts or shows it, and does not store it.
 * What nobody stores is left out: the strap's console text outside a sync, its hello, and a high-rate record outside a sync.
 */
private fun WhoopClientAssembly.handOverAfterAll(
    frame: ByteArray,
    receivedAtMs: Long,
    receipt: StrapReceiptOwner,
    channel: com.noop.ble.offload.NotifyChannel = com.noop.ble.offload.NotifyChannel.UNKNOWN,
) {
    val family = link.connectedFamily
    var isOfSync = history.backfilling
    try {
        val rawType = com.noop.protocol.HistoryMetadata.rawType(frame, family)
        val onHistoryDataChannel = isHistoryDataChannel(channel)
        val isBrokenInSync = isOfSync && onHistoryDataChannel && canBeAnyType(frame, family)
        val isPreAcceptanceIntactEvent = isOfSync && !isBrokenInSync && !history.activeHistoryWriteAccepted &&
            rawType == com.noop.protocol.PacketType.EVENT.rawValue &&
            Framing.verifyFrame(frame, family).ok
        val isPreAcceptanceUnfamiliarHistoryBody = isOfSync && !isBrokenInSync && !history.activeHistoryWriteAccepted &&
            family == DeviceFamily.WHOOP5 &&
            Framing.isWireValidWhoop5HistoryBodyFrame(frame, family) &&
            !Framing.verifyFrame(frame, family).ok
        val isCmdChannelIntactMetadata = isHistoryCommandChannel(channel) &&
            rawType != null && rawType in history.historyMetadataTypes &&
            Framing.verifyFrame(frame, family).ok
        val channelAdmitsHistory = onHistoryDataChannel || isCmdChannelIntactMetadata
        isOfSync = isBrokenInSync || (isOfSync && channelAdmitsHistory && !isPreAcceptanceIntactEvent &&
            !isPreAcceptanceUnfamiliarHistoryBody && isOffloadFrame(frame, family))
        val isConsole = !isBrokenInSync &&
            rawType == com.noop.protocol.PacketType.CONSOLE_LOGS.rawValue
        when {
            (isConsole && !isOfSync) || (isOfSync && isSampleMode) -> Unit
            isConsole -> history.sync.bind(frame, receipt, channel)?.let { routeBackfillFrame(it) }
            isOfSync && family == DeviceFamily.WHOOP5 && com.noop.protocol.HelloDecoder.isResponse(frame) -> historyFrameMissed(receipt, channel)
            isOfSync -> history.sync.bind(frame, receipt, channel)?.let { routeBackfillFrame(it) }
            family == DeviceFamily.WHOOP5 && (com.noop.protocol.HelloDecoder.isResponse(frame) ||
                com.noop.ble.offload.bankedHighRate(frame) || Whoop5RawImu.hasShape(frame)) -> Unit
            else -> ingestLiveFrame(frame, (receivedAtMs / 1000L).toInt(), receipt.id)
        }
    } catch (t: Throwable) {
        if (isOfSync) history.sync.frameLost()
        log("inbound frame could not be handed over, ${t.javaClass.simpleName}" + if (isOfSync) "; nothing more of this sync is acknowledged" else "")
    }
}

/** The strap sent something during a sync that no reader gets. The core hears of it as an empty frame, in its place among the others. */
private fun WhoopClientAssembly.historyFrameMissed(
    receipt: StrapReceiptOwner,
    channel: com.noop.ble.offload.NotifyChannel = com.noop.ble.offload.NotifyChannel.UNKNOWN,
) {
    if (!history.backfilling || isSampleMode) return
    history.sync.bind(ByteArray(0), receipt, channel)?.let { routeBackfillFrame(it) }
}

/**
 * EXPERIMENTAL R22 telemetry (#174) — port of macOS BLEManager.noteWhoop5R22Telemetry.
 * (1) A COMMAND_RESPONSE (type 0x24) to a SET_CONFIG (0x78) = the strap ACKing one enable_r22 flag.
 * (2) A type-0x2F record OUTSIDE our own history offload is NOT a separate live stream. #494 showed
 *     these are historical-offload data: they appear when a SECOND BLE client pulls the strap's
 *     history (SendHistoricalData) — the burst scales with the disconnect/backlog time, not
 *     wall-clock — and the SET_CONFIG enable_r22_* sequence (accepted 15/15) starts no separate
 *     stream. type-0x2F is only ever the historical offload (confirmed across #344's v20/v21 captures
 *     too). We still surface these as a diagnostic, but as what they are — another client's backlog
 *     reaching us over the shared notify channel — not a live R22 "unlock".
 * 5/MG puffin layout: packet_type @ byte 8, the responded-to cmd @ byte 10.
 *
 * #174 cooldown: when our own offload ENDS, the strap can keep flushing a few trailing type-0x2F
 * records AFTER `backfilling` has already flipped false. So we stamp [lastOffloadFrameAtMs] on every
 * offload frame (and at HISTORY_COMPLETE) and skip a non-offload 0x2F within
 * [DEEP_PACKET_LIVE_COOLDOWN_MS] of it. The flag-ACK counting (1) is unchanged.
 */
internal fun WhoopClientAssembly.noteWhoop5R22Telemetry(frame: ByteArray, duringOffload: Boolean) {
    // R22 deep-data is a WHOOP 5/MG concept only. On a WHOOP 4 a type-0x2F frame is something else
    // entirely, so counting it as a "deep packet" gave 4.0 owners a bogus deep-data counter (#346).
    if (link.connectedFamily != DeviceFamily.WHOOP5) return
    if (frame.size <= 10) return
    val type = frame[8].toInt() and 0xFF
    // MG-F03 / P2 #7: a SET_CONFIG response increments r22FlagsAccepted ONLY when:
    // (1) an R22 enable sequence is actively in flight (not a disable run or unrelated write),
    // (2) the frame verifies CRC and its echoed sequence (frame[11]) matches an actually dispatched
    //     R22 enable command of the CURRENT (runToken, connectGeneration), and
    // (3) it carries explicit SUCCESS status byte (0x01) at frame[12].
    // PENDING (0x02) keeps the pending slot open without incrementing; terminal responses consume
    // the sequence slot at most once so duplicate SUCCESS never double-counts.
    if (type == 0x24 && (frame[10].toInt() and 0xFF) == CommandNumber.SET_CONFIG.rawValue &&
        commands.r22EnableInFlight && !isR22DisableActive()
    ) {
        if (frame.size >= 17 && Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok) {
            val echoedSeq = frame[11].toInt() and 0xFF
            val status = frame[12].toInt() and 0xFF
            val matched = synchronized(commands.r22EnableLock) {
                val entry = commands.r22PendingBySeq[echoedSeq]
                if (entry != null &&
                    entry.runToken == commands.r22EnableRunToken &&
                    entry.linkGeneration == history.connectGeneration
                ) {
                    if (status != 0 && status != 1 && status != 3) {
                        // Nonterminal or unknown: do NOT consume the pending slot; await terminal response.
                        entry to false
                    } else {
                        // Terminal response (SUCCESS or error): consume sequence at most once.
                        commands.r22PendingBySeq.remove(echoedSeq)
                        commands.r22EnablePendingCount = commands.r22RemainingUnsent + commands.r22PendingBySeq.size
                        if (commands.r22EnablePendingCount == 0) {
                            commands.r22EnableInFlight = false
                            commands.r22EnableTimeoutRunnable?.let(handler::removeCallbacks)
                        }
                        entry to true
                    }
                } else {
                    null
                }
            }
            if (matched != null) {
                val (entry, terminal) = matched
                if (!terminal) {
                    log("Deep-data: SET_CONFIG(120) key=${entry.configKey} seq=$echoedSeq status=PENDING(0x02) — keeping slot open")
                } else if (status == 0x01) {
                    val n = projection._state.value.r22FlagsAccepted + 1
                    projection._state.update { it.copy(r22FlagsAccepted = n) }
                    val total = Whoop5Config.enableR22Sequence.size
                    if (n == total) log("Deep-data: strap ACCEPTED all $n/$total R22 flags ✓ — keep it on; watching for deep packets.")
                } else {
                    log("Deep-data: strap REJECTED SET_CONFIG(120) key=${entry.configKey} seq=$echoedSeq with status=0x%02x — NOT counting toward r22FlagsAccepted".format(status))
                }
            }
        }
    }
    if (type == 0x2F) {
        if (duringOffload) {
            // Trailing-history reference point: a 0x2F during the offload is banked history. Remember
            // when it landed so the cooldown below can discount the few that dribble in after the end.
            history.lastOffloadFrameAtMs = diagnostics.diagnosticElapsedClock()
            return
        }
        // Cooldown guard: a 0x2F within DEEP_PACKET_LIVE_COOLDOWN_MS of our own last offload
        // frame/HISTORY_COMPLETE is a trailing historical record from that session.
        if (history.lastOffloadFrameAtMs != 0L &&
            diagnostics.diagnosticElapsedClock() - history.lastOffloadFrameAtMs < DEEP_PACKET_LIVE_COOLDOWN_MS
        ) {
            return
        }
        // A 0x2F outside our offload is historical-offload data, not a live R22 stream (#494) —
        // typically another BLE client pulling the strap's backlog over the shared notify channel.
        // Surface it as a diagnostic, but don't claim a live-stream "unlock".
        val n = projection._state.value.deepPacketsThisSession + 1
        projection._state.update { it.copy(deepPacketsThisSession = n) }
        if (n == 1) log("Deep-data: type-0x2F received outside our offload — this is historical-offload data (another BLE client pulling the strap's history, or a trailing flush), not a live R22 stream (#494).")
        else if (n % 50 == 0) log("Deep-data: $n type-0x2F historical-offload frames seen outside our session.")
    }
}

/**
 * Count one rejected frame and say something about it exactly once (D3).
 *
 * Two different visibility rules, on purpose:
 *
 *  - The class where the payload CRC32 VERIFIED while the envelope did not is announced always-on,
 *    at its first sighting. It is the class that passed every gate before this change, it is what
 *    the hardware run's abort criterion reads, and it costs nothing on a link where it never
 *    happens — which is the whole point of leaving rare-event evidence unconditional.
 *  - The ordinary per-connection detail sits behind the Test Centre's Connection domain, one line
 *    per REASON. A resync after a lost notification rejects frames routinely and always has; a line
 *    per frame would be noise, and the general per-reason counter is explicitly NOT the abort signal.
 *
 * Each line reports only what the parse result observed: the reason the verifier gave, and the
 * packet type the decoder actually read (a rejected frame keeps it). Twin of the Swift
 * `FrameRouter.noteRejectedFrame`.
 */
internal fun WhoopClientAssembly.noteRejectedFrame(parsed: com.noop.protocol.ParsedFrame) {
    val hadAdmittedClass = decoder.rejectTally.payloadCrcOkButEnvelopeRejected > 0
    val reason = decoder.rejectTally.note(parsed)
    if (!hadAdmittedClass && decoder.rejectTally.payloadCrcOkButEnvelopeRejected > 0) {
        log(
            "Frame rejected while its payload CRC32 verified " +
                "(reason=${reason.wireName}, type=${parsed.typeName}) — the frame class that " +
                "reached live state before the integrity gate.",
        )
    }
    if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION) &&
        decoder.loggedRejectReasons.add(reason)
    ) {
        log(
            "frameReject reason=${reason.wireName} type=${parsed.typeName}",
            com.noop.testcentre.TestDomain.CONNECTION,
        )
    }
}

/**
 * Pure decode→state router for one COMPLETE frame.
 * Direct port of `FrameRouter.handle(frame:)`.
 */
/** Parse-then-route shim (#47). Kept for any caller/test that passes raw bytes; the live dispatcher
 *  parses ONCE and calls the overload below with the result. */
internal fun WhoopClientAssembly.handleFrame(frame: ByteArray, replayedOffload: Boolean = false) =
    handleFrame(frame, Framing.parseFrame(frame, link.connectedFamily), replayedOffload)

/** #47: the dispatcher decodes each frame ONCE and threads it here, so a live frame is parsed once
 *  instead of twice (this router path + the live-collector flush). `frame` is still passed for the
 *  byte-level sub-decoders. */
/** A strap BLE_BONDED event confirms a genuine bond only when it is live (not a record replayed in an offload)
 *  and the OS itself reports this link's device bonded. The strap's say-so alone never promotes a link (#87). */
internal fun WhoopClientAssembly.onStrapEventBond(ev: String, replayedOffload: Boolean = false) {
    if (!ev.startsWith("BLE_BONDED") || replayedOffload) return
    if (!osReportsBonded(link.lastDevice)) return
    linkEvent(LinkInput.OsBondState(true))
    if (!linkEvent(LinkInput.EncryptedResult(true))) return
    replayPendingImuStopIfReady()
    runReadyReplacement()
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.osReportsBonded(d: BluetoothDevice?): Boolean =
    try { d?.bondState == BluetoothDevice.BOND_BONDED } catch (t: SecurityException) { false }

internal fun WhoopClientAssembly.handleFrame(
    frame: ByteArray,
    parsed: com.noop.protocol.ParsedFrame,
    replayedOffload: Boolean = false,
) = handleFrameTimed(
    frame = frame,
    parsed = parsed,
    replayedOffload = replayedOffload,
    rxElapsedMs = diagnostics.diagnosticElapsedClock(),
)

internal fun WhoopClientAssembly.handleFrameTimed(
    frame: ByteArray,
    parsed: com.noop.protocol.ParsedFrame,
    replayedOffload: Boolean = false,
    rxElapsedMs: Long = diagnostics.diagnosticElapsedClock(),
    firstFragmentElapsedMs: Long = rxElapsedMs,
    firstFragmentAcceptanceEpoch: Long = diagnostics.streamAcceptanceEpoch,
    g: BluetoothGatt? = null,
) {
    // ONE gate, the verifier's FULL verdict: header checksum, payload CRC32 and structural length
    // together. This used to be two steps — a parse-succeeded flag, then a separate payload-CRC
    // check — and between them sat the class this change closes: a frame whose payload CRC32 is
    // right while its header checksum or declared length is not. Never let bad bytes drive state.
    // Twin of the Swift `FrameRouter.handle`.
    if (!parsed.ok) {
        noteRejectedFrame(parsed)
        return
    }
    diagnostics.activeLinkSession?.recordPacketType(parsed.typeName)
    notePacketInventory(
        frame = frame,
        rxElapsedMs = rxElapsedMs,
        firstFragmentElapsedMs = firstFragmentElapsedMs,
        replayedOffload = replayedOffload,
        firstFragmentAcceptanceEpoch = firstFragmentAcceptanceEpoch,
    )

    // MG ECG probe: offer every VERIFIED frame to the R17 decode while a run is listening.
    // Placed after the verifier so bad bytes can never be counted as a candidate, and gated on the
    // window so an ordinary frame pays one boolean. Without this the probe reports zero packets
    // forever and every run reads as "accepted but silent" even while a trace is streaming.
    if (probes.ecgProbeListening) noteEcgProbeCandidate(frame)
    if (link.connectedFamily == DeviceFamily.WHOOP5 && parsed.typeName in setOf("COMMAND_RESPONSE","PUFFIN_COMMAND_RESPONSE")) capture.mgRecon.response(frame)
    if (parsed.typeName == "REALTIME_RAW_DATA") capture.claspEcg.packet(frame, rxElapsedMs)
    // MG-F02: while STOP_PENDING, any verified R17 packet resets the quiet-window timer so
    // ecgMayBeRunning cannot clear while packets are still flowing.
    if (link.connectedFamily == DeviceFamily.WHOOP5 &&
        probes.ecgCaptureStopLatch.stateFor(deviceId) == EcgCaptureLifecycleState.STOP_PENDING &&
        Whoop5Ecg.r17FromFrame(frame) != null
    ) {
        probes.ecgCaptureStopLatch.onR17FrameReceived(deviceId, rxElapsedMs)
        handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
        handler.postDelayed(capture.ecgStopQuietWindowRunnable, probes.ecgCaptureStopLatch.quietWindowMs)
    }

    // Connection test mode: accumulate frames by type and flush ONE `frameTiming` SUMMARY line per
    // rolling window (#1151), instead of a line per frame-TYPE transition — during offloads/command
    // bursts the type flips constantly, so the old per-transition log was ~a third of a real capture and
    // aged actionable history out of the 8MB rolling buffer. Gated FIRST so a frame on the non-test path
    // touches no extra state at all. (Android-only diagnostic; macOS uses FrameRouter's own lastFrameType
    // for the Live console — a different surface, untouched here.)
    if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
        val nowMs = diagnostics.diagnosticElapsedClock()
        if (history.connFrameWindowStartMs == 0L) history.connFrameWindowStartMs = nowMs
        history.connFrameCounts[parsed.typeName] = (history.connFrameCounts[parsed.typeName] ?: 0) + 1
        if (nowMs - history.connFrameWindowStartMs >= FRAME_TIMING_SUMMARY_WINDOW_MS) flushFrameTimingSummary()
    }

    when (parsed.typeName) {
        "REALTIME_DATA" -> {
            // Reject 0 / out-of-range spikes; only accept physiologically plausible HR.
            (parsed.parsed["heart_rate"] as? Int)?.let { hr ->
                // #1865: only a LIVE sample restarts the stall clock. Replayed offload frames reach
                // this branch too (handleFrame carries `replayedOffload`, and stopUnexpectedRealtimeImu
                // gates on it for exactly that reason), so counting them would let a history sync mask
                // a dead realtime stream — which is the very shape of the bug this recovers from:
                // healthy-looking traffic hiding the absence of HR.
                if (hr in 30..220 && !replayedOffload) noteLiveHr()
                if (hr in 30..220) linkDataFlowing()
            }
            // The realtime stream usually reports rr_count=0; only update R-R when this frame
            // actually carries intervals, so we don't wipe R-R sourced from the 0x2A37 profile.
            intArrayValue(parsed.parsed["rr_intervals"])?.let { rr ->
                if (rr.isNotEmpty()) projection._state.update { it.withRRIntervals(rr) }
            }
            if (!replayedOffload) {
                val liveHrVal = (parsed.parsed["heart_rate"] as? Int)?.takeIf { it in 30..220 }
                val liveRrVals = intArrayValue(parsed.parsed["rr_intervals"]).orEmpty()
                // The frame says nothing about skin. The strap's heart-rate service has, a moment ago.
                projection.noteHeart(liveHrVal, liveRrVals.filter { it > 0 }, livePersistence.contactThisLink)
                if (liveHrVal != null || liveRrVals.isNotEmpty()) {
                    val strapTs = (parsed.parsed["timestamp"] as? Number)?.toLong()
                    diagnostics.liveProvenanceRing.record(
                        com.noop.ble.ledger.TimestampProvenance.tagLiveRealtimeFrame(
                            hrBpm = liveHrVal,
                            rrIntervalsMs = liveRrVals,
                            strapTimestampSec = strapTs,
                            phoneRxAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }

        "COMMAND_RESPONSE" -> {
            doubleValue(parsed.parsed["battery_pct"])?.let { setBattery(it) }
            // #592: GET_EXTENDED_BATTERY_INFO / GET_BATTERY_LEVEL responses may carry pack voltage.
            (parsed.parsed["battery_mV"] as? Int)?.let { mv -> projection._state.update { it.copy(batteryMv = mv) } }
            // The hello's verdict, as the decoder gave it. Keyed on hello_state, which only a GET_HELLO
            // reply carries, and recorded before the firmware below so the capability row is written
            // knowing it.
            if (link.connectedFamily == DeviceFamily.WHOOP5) {
                val helloLen = (parsed.parsed["hello_len"] as? Int) ?: -1
                when (parsed.parsed["hello_state"] as? String) {
                    com.noop.ble.ledger.LinkIdentity.HELLO_DECODED -> diagnostics.activeLinkSession?.setHelloDecoded(
                        helloLen, (parsed.parsed["hello_prep_bits"] as? Number)?.toLong(),
                    )
                    // A pending reply is a wait state: no firmware, no shape, no gate line.
                    com.noop.ble.ledger.LinkIdentity.HELLO_PENDING -> diagnostics.activeLinkSession?.setHelloPending()
                    com.noop.ble.ledger.LinkIdentity.HELLO_UNKNOWN_SHAPE -> diagnostics.activeLinkSession?.setHelloUnknownShape(
                        helloLen, parsed.parsed["hello_window"] as? String,
                    )
                    else -> Unit
                }
            }
            // Firmware version from the handshake: 4.0 reports fw_harvard (REPORT_VERSION_INFO),
            // 5/MG reports fw_version (GET_HELLO). Keyed on whichever field decoded rather than
            // resp_cmd, so a single branch covers both families. Stable for the connection, so we
            // only republish state when it actually changes.
            (parsed.parsed["fw_version"] as? String ?: parsed.parsed["fw_harvard"] as? String)?.let { fw ->
                recordDiagnosticFirmware(fw, com.noop.ble.ledger.LinkIdentity.FW_SOURCE_HELLO)
                if (projection._state.value.strapFirmware != fw) {
                    projection._state.update { it.copy(strapFirmware = fw) }
                    // Persist so the debug export can name the firmware offline (state clears on disconnect).
                    // Keyed by the address THIS connection used, not globally: a second strap would otherwise
                    // overwrite the first's value and both would report whichever connected last - a 5/MG showing
                    // a 4.0's 41.17.6.0.
                    runCatching { NoopPrefs.setFirmwareFor(context, link.lastDeviceAddress, fw) }
                }
                persistDiagnosticLinkIdentity()
            }

            // Unknown shape is evidence only until this link has a decoded hello.
            // E-LIVE-04: unify (GET_HELLO || DIS 0x2A26) qualification so an undecoded 109-byte
            // GET_HELLO does not emit a misleading "no version decoded" failure once DIS 0x2A26
            // has attested the firmware version, while keeping helloDecoded strictly false.
            (parsed.parsed["fw_gate"] as? String)?.let { gate ->
                if (diagnostics.activeLinkSession?.hasDecodedHello() != true && link.loggedFirmwareGate != gate) {
                    link.loggedFirmwareGate = gate
                    val disFw = diagnostics.activeLinkSession?.snapshot()?.disFwRev?.takeIf { it.isNotBlank() }
                        ?: projection._state.value.strapFirmware?.takeIf { it.isNotBlank() }
                    val helloLen = (parsed.parsed["hello_len"] as? Int) ?: -1
                    val helloWin = (parsed.parsed["hello_window"] as? String).orEmpty()
                    val qual = com.noop.protocol.qualifyWhoop5Firmware(
                        hello = com.noop.protocol.HelloDecoder.Hello.Unknown(helloLen, helloWin),
                        disFirmware = disFw,
                    )
                    log(qual.diagnosticLine ?: gate)
                    persistDiagnosticLinkIdentity()
                }
            }
            // RC-H4.1a: record 5/MG ECG probe COMMAND_RESPONSE outcomes (123/124/125/139) onto the
            // matching step in `probes.ecgProbeSteps` while a START or STOP probe window is open.
            if (link.connectedFamily == DeviceFamily.WHOOP5 &&
                probes.ecgProbeListening &&
                Framing.payloadLimit(frame, DeviceFamily.WHOOP5) > 12
            ) {
                recordEcgProbeResponse(frame)
            }
            // MG-F02 / P1 #3: track verified, sequence- & attempt-correlated OFF command
            // responses (124, 125, 139) while STOP_PENDING.
            if (link.connectedFamily == DeviceFamily.WHOOP5 &&
                Framing.payloadLimit(frame, DeviceFamily.WHOOP5) > 12 &&
                probes.ecgCaptureStopLatch.stateFor(deviceId) == EcgCaptureLifecycleState.STOP_PENDING
            ) {
                val respOpcode = frame[10].toInt() and 0xFF
                if (respOpcode in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES) {
                    val echoedSeq = frame[11].toInt() and 0xFF
                    val isSuccess = (frame[12].toInt() and 0xFF) == 0x01
                    val allAcked = probes.ecgCaptureStopLatch.onOffCommandResponse(
                        deviceId = deviceId,
                        linkGeneration = history.connectGeneration,
                        opcode = respOpcode,
                        echoedCommandSeq = echoedSeq,
                        success = isSuccess,
                        nowMs = rxElapsedMs,
                    )
                    if (allAcked) {
                        handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
                        handler.postDelayed(capture.ecgStopQuietWindowRunnable, probes.ecgCaptureStopLatch.quietWindowMs)
                    }
                }
            }
            val respCmd = parsed.parsed["resp_cmd"] as? String
            val result = parsed.parsed["result"] as? String
            // #1303: capture aid for WHOOP-4.0 stable-serial identity — the strap serial lives in the
            // GET_HELLO_HARVARD (cmd 35) response. This used to dump the payload RAW, which answered the
            // question — the serial is the 9-char alnum run at offset 14 — but a captured 4.0 response is
            // 131 bytes carrying TWO alnum runs, and the second (offset 24, 54 chars) is the device key.
            // Reporters attach strap logs to public issues, and Test Centre is normally enabled BECAUSE
            // they were asked for one, so the gate selects for the logs most likely to be shared.
            //
            // The structural probe answers the same question without that: every printable run by offset
            // and length, quoting only alnum runs 6..20 chars. The serial (9) still shows; the key (54)
            // falls outside and is withheld inside the probe rather than by this caller.
            // knownNameOffset = -1 because 16 is the 5/MG device-name offset and means nothing in a
            // cmd-35 payload. Log-only; decodes/persists nothing. Twin of the Swift FrameRouter probe.
            if (link.connectedFamily == DeviceFamily.WHOOP4 && respCmd?.startsWith("GET_HELLO_HARVARD") == true) {
                val helloPay = whoop4CommandResponsePayload(frame) ?: ByteArray(0)
                // #1193: the identity read is UNGATED, unlike the probe below it. Adoption has to work
                // for every 4.0 user, and Test Centre is off for almost all of them — gating it would
                // ship a stable id only to the people already debugging. The decoder reads a fixed
                // 9-byte window and can never reach the device key beside it.
                com.noop.protocol.Whoop4HelloSerial.decode(helloPay)?.let { noteHarvardSerial(it, g) }
                if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                log(
                    com.noop.protocol.HelloIdentityProbe.report(
                        helloPay,
                        block = "HELLO_HARVARD(35)",
                        knownNameOffset = -1,
                    ) + " — locate the strap serial offset (#1303)",
                )
                }
            }
            // No identity probe on the 5/MG GET_HELLO(145) reply: its body carries the serial, an address
            // and a session token, and HelloDecoder is the only reader of it.
            // The 5/MG battery pack (cmd 151). `BatteryPackInfo` has decoded this reply since its
            // offsets were captured, and until now nothing sent the command — so the decoder had no
            // caller and the offsets have never been seen against a live strap.
            //
            // LOG-ONLY, deliberately. Those offsets are an unvalidated candidate re-derived from two
            // frames, and a wrong one does not fail: it renders a confident wrong number. So this
            // reports what it read AND whether it passes the `displayable` sanity check, which is the
            // evidence a card needs before it can honestly show anything. Twin of the Swift
            // FrameRouter branch. Test Centre gated; persists nothing.
            if (link.connectedFamily == DeviceFamily.WHOOP5 &&
                respCmd?.startsWith("GET_BATTERY_PACK_INFO(") == true &&
                decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)
            ) {
                val info = com.noop.protocol.BatteryPackInfo.decode(frame)
                if (info != null) {
                    val soc = info.socPct?.let { String.format("%.1f%%", it) } ?: "—"
                    // logSafe, NOT the raw serial. The log redaction keys on a literal "WHOOP " prefix
                    // or a `whoop-` id, and a bare `serial=BB5AP…` matches neither — so the rule that
                    // protects the strap's serial would have let the pack's through to an exportable
                    // log. Three characters is enough to tell two packs apart.
                    val safeSerial = com.noop.data.WhoopSerialIdentity.logSafe(info.serial)
                    log(
                        "[pack] present=${info.present} soc=$soc serial=$safeSerial " +
                            "displayable=${info.displayable} (#1303)",
                    )
                } else {
                    log("[pack] cmd 151 replied but did not decode — offsets may have moved")
                }
            }
            if (respCmd?.startsWith("SEND_HISTORICAL_DATA") == true) diagnostics.activeLinkSession?.recordHistoryReplyFrame()
            // A correlated GET reports the RTC, not whether the preceding SET latched.
            if (!replayedOffload && respCmd?.startsWith("GET_CLOCK") == true) {
                val reply = com.noop.ble.ledger.ClockOffsetCalculator.extractGetClockReply(
                    frame = frame,
                    parsed = parsed,
                    family = link.connectedFamily,
                )
                if (reply != null) onStrapClockRead(reply.strapClockSec, System.currentTimeMillis() / 1000L)
                val session = diagnostics.activeLinkSession
                if (reply != null && session != null) {
                    val measurement = session.clockOffsetTracker.onGetClockReply(
                        strapClockSec = reply.strapClockSec,
                        wallRecvMs = diagnostics.linkClock.wallMs(),
                        monoRecvMs = diagnostics.linkClock.monoMs(),
                        subsecTicks32768 = reply.subsecTicks32768,
                        respSeq = reply.respSeq,
                    )
                    if (session.recordClockMeasurement(measurement)) {
                        persistDiagnosticLinkIdentity(session)
                    }
                }
            }
            if (respCmd?.startsWith("SET_CLOCK") == true || respCmd?.startsWith("GET_CLOCK") == true) {
                log(
                    "clock: $respCmd reply result=${result ?: "none"} " +
                        "frame=${frame.joinToString("") { "%02x".format(it) }}",
                )
            }
            if (!replayedOffload && respCmd?.startsWith("TOGGLE_GENERIC_HR_PROFILE") == true) onHrProfileAnswered()
            if (link.connectedFamily == DeviceFamily.WHOOP4 &&
                respCmd?.startsWith("TOGGLE_GENERIC_HR_PROFILE") == true
            ) {
                // #2400: an acknowledgement is evidence that opcode 14 was answered, not a read-back
                // of the advertising state. Keep the decoded result and full frame for comparison
                // across firmware without presenting either as confirmation of the physical effect.
                log(
                    "Broadcast HR: WHOOP 4 command response received " +
                        "result=${result ?: "none"}, effect not confirmed " +
                        "frame=${frame.joinToString("") { "%02x".format(it) }}",
                )
            }
            // 5/MG range-query gate is handled via parsed DataRangeReply.Result above so
            // ZERO_BODY is never mistaken for a valid range.
            // Surface non-success command results in the strap log — a result=UNSUPPORTED line
            // here is how the MG haptics rejection (#48) would have shown itself in-app.
            //
            // A reply that DELIVERED ITS VALUE is annotated rather than reported as a bare failure.
            // The 4.0 GET_BATTERY_LEVEL replies on record carry a zeroed [seq][result] prefix, so a
            // battery read that returned a perfectly good percentage logs as
            // "FAILURE(0)" — and a log line saying a battery read failed, next to a battery gauge
            // showing 42%, is the kind of artefact that gets quoted in an issue as evidence of a
            // fault that is not there. That is how #900 started. The line still prints, because
            // hiding it would hide the anomaly itself; it just no longer reads as a failure.
            val cmdOffset = com.noop.protocol.DataRangeReply.commandOffset(link.connectedFamily)
            if (result != null && DeviceConfigReadProbe.isReadOnlyOpcode(frame[cmdOffset].toInt() and 0xff)) {
                // The decoder found a complete result prefix. Config records after it stay private.
                log("RX opcode=${frame[cmdOffset].toInt() and 0xff} result=${frame[cmdOffset + 2].toInt() and 0xff}")
            } else if (result != null && !result.startsWith("SUCCESS")) {
                val decodedValue = doubleValue(parsed.parsed["battery_pct"])
                val note = if (decodedValue != null) {
                    " (the reply still carried a value: battery ${"%.1f".format(decodedValue)}%" +
                        " — the result byte on this reply is not established, see #900)"
                } else {
                    ""
                }
                log("Command response: ${respCmd ?: "?"} → $result$note")
                // #900: dump the FULL raw frame once per command per connection, so a normal (shareable)
                // strap-log export carries the disputed [seq][result] prefix bytes with known provenance —
                // the one capture the issue is blocked on. Full frame (not whoop4CommandResponsePayload,
                // which skips those very bytes); matches the GET_DATA_RANGE raw-frame line (#451). Rate-
                // limited: a 4.0 hits this branch on every battery poll. Twin of the macOS FrameRouter dump.
                // …with ONE command held back, DEFENSIVELY. A WHOOP 4.0 GET_HELLO_HARVARD(35) response
                // is 131 bytes whose body carries the strap's DEVICE KEY (the 54-char alnum run at
                // offset 24, beside the serial at 14), and this dump is ungated — "normal (shareable)"
                // is the point of it. On the captures on record cmd 35 answers SUCCESS, so it does not
                // reach this branch today; the skip is not fixing an observed leak. It exists because
                // the branch's own premise is that a 4.0 misreports its result: the documented zeroed
                // [seq][result] artefact is why GET_BATTERY_LEVEL lands here while carrying a good
                // value, and nothing makes cmd 35 immune to it on another firmware. One command whose
                // body is a secret is the one #900 can spare — it needs the PREFIX provenance, which
                // every other command reaching here supplies. Cmd 35's content stays covered,
                // structurally and with the key withheld, by the HelloIdentityProbe line above. Twin of
                // the macOS FrameRouter skip.
                // The 5/MG GET_HELLO(145) is held back for the same reason and unconditionally: its body
                // is identity blocks and a session token, so no raw 145 frame reaches any log.
                if (respCmd?.startsWith("GET_HELLO") != true && commands.rawDumpedRespCmds.add(respCmd ?: "?")) {
                    log("  raw frame (#900 — [seq][result] provenance): " +
                        frame.joinToString("") { "%02x".format(it) })
                }
            }
            // The answers about the alarm go to the core as they came (StrapAlarm.kt). Of the result codes only a 5/MG's are known: yes (1), no
            // (0, 3) or not yet (2, and its last word follows). A 4.0's say no more than that the command came.
            if (!replayedOffload) {
                val result = frame.getOrNull(12)?.toInt().takeIf { link.connectedFamily == DeviceFamily.WHOOP5 }
                val isSet = respCmd?.startsWith("SET_ALARM_TIME") == true
                if ((isSet || respCmd?.startsWith("DISABLE_ALARM") == true) && (result == 1 || result == 0 || result == 3)) {
                    strapAlarmAnswered(clear = !isSet, isAccepted = result == 1)
                }
                if (respCmd?.startsWith("GET_ALARM_TIME") == true && result != 2) {
                    val body = (if (link.connectedFamily == DeviceFamily.WHOOP5) whoop5CommandResponsePayload(frame)
                        else whoop4CommandResponsePayload(frame)) ?: ByteArray(0)
                    // What a 5/MG answers here has never been captured, and a 4.0 has more than one form: the bytes are the evidence.
                    log("Alarm: the strap answered which one it holds [raw ${body.joinToString(" ") { "%02x".format(it) }}]")
                    strapAlarmHeld(body, isAccepted = result == 1)
                }
            }
            // #34 (issue comment 2026-07-12): the strap's OWN answer to the arm we just sent — the
            // accept/reject datum previously thrown away. The log line of the SET itself only proves that
            // NOOP transmitted the frame; if the firmware drops it the
            // GET_ALARM_TIME readback then reads back epoch 0 (a silently-unpersisted alarm — the exact
            // signature in this report). Logging the raw result byte lets a future report distinguish a
            // strap that accepted the arm from one that rejected it. LOG-ONLY, never gates behaviour. The
            // WHOOP 4.0 result-code meaning is UNVERIFIED (the 5/MG puffin table is 0=FAILURE 1=SUCCESS
            // 2=PENDING 3=UNSUPPORTED, but the 4.0 reboot probe assumed 0=accepted), so no verdict is
            // claimed — it surfaces the byte, nothing more. Twin of Swift FrameRouter. WHOOP4-only: the
            // 4.0 result byte sits at frame[8]; the 5/MG result lives at a different offset (decoded as
            // the `result` string above) and its alarm path is the Experimental one.
            if (link.connectedFamily == DeviceFamily.WHOOP4 && respCmd?.startsWith("SET_ALARM_TIME") == true) {
                val r = frame.getOrNull(8)?.toInt()?.and(0xFF)
                val rhex = if (r != null) "0x%02x".format(r) else "none"
                log("Alarm: strap answered the arm (SET_ALARM_TIME) with result=$rhex — log-only, 4.0 result-code meaning unverified")
            }
        }

        "CONSOLE_LOGS" -> {
            decoder.consoleLogPacketsThisLink++
            // The 5/MG strap narrates its own sync engine here ("BLE: PullStats: Data: N…",
            // "RTC timestamp … is invalid") — gold for protocol research, so mirror it into the
            // strap log (capped; the ring buffer holds 2k lines). (#78 fork)
            // T1-3 / H1: Framing.parseFrame already skipped UTF-8 decode of "log" whenever
            // mirrorConsoleLogs == false (normal daily wear), so gating directly on the decoded
            // string avoids a second testCentre.anyActive() scan.
            (parsed.parsed["log"] as? String)?.let { txt ->
                log("strap: ${txt.take(300)}")
            }
        }

        "EVENT" -> {
            (parsed.parsed["event"] as? String)?.let { ev ->
                // Test-Centre-gated census of EVERY event the strap pushes. Nothing logs event names
                // today, so a strap log cannot answer "does this strap emit CHARGING_ON?" or
                // "does it emit BATTERY_PACK_CONNECTED?" — the absence of a line proves nothing,
                // because no line was ever written. That blind spot is what made the charging-pill
                // bug and the cmd-151 dead end hard to reason about. Logs the name, whether the frame
                // is a replayed offload record (so a historical event is never mistaken for a live
                // one), and the 5/MG opaque payload hex — which is where a pack charge would live if
                // any event carries one. Read-only; sends nothing and decodes nothing into state.
                if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                    val payHex = (parsed.parsed["event_payload_hex"] as? String)
                        ?.let { maskPackAddrInEventPayload(it, frame) }
                    log("[event] $ev${if (replayedOffload) " (replayed offload)" else ""}" +
                        (payHex?.let { " payload=$it" } ?: ""))
                }
                // Event strings are "NAME(rawValue)", e.g. "WRIST_ON(9)" (see Schema.enumName).
                // Pure [isGestureEvent] so the gesture-vs-non-gesture routing is unit-testable (PR #577).
                val isGesture = isGestureEvent(ev)
                if (!replayedOffload) {
                    when {
                        ev.startsWith("WRIST_OFF") -> diagnostics.activeLinkSession?.recordRrWristEvent(false)
                        ev.startsWith("WRIST_ON") -> diagnostics.activeLinkSession?.recordRrWristEvent(true)
                    }
                }

                // A BLE_BONDED event confirms a GENUINE encrypted bond (belt-and-suspenders; the
                // confirmed-write ACK also sets this).
                // Not on a link whose hello was acked with no Android bond (#87): that link is unpaired.
                onStrapEventBond(ev, replayedOffload)

                // The ONLY outcome worth reporting for TOGGLE_GENERIC_HR_PROFILE(14): the strap states
                // the resulting state of its standard heart-rate service itself. Always on, not gated
                // behind a test mode — a strap that holds this service off delivers no live heart rate
                // at all, and this line plus the `Previously Saved HRS State` boot line are the only
                // two places that say so. It costs nothing when nothing happens, which is the
                // rare-event rule. Twin of the Swift FrameRouter line.
                GenericHrProfileGate.liveStateFromEvent(ev, replayedOffload)?.let { hrProfileOn ->
                    log(
                        "Strap: standard heart-rate service is now " +
                            (if (hrProfileOn) "ON" else "OFF") + " (strap event $ev)",
                    )
                    onHrProfileSaid(hrProfileOn)
                }
                if (!replayedOffload && ev.startsWith("STRAP_DRIVEN_ALARM_SET")) strapAlarmChanged(clear = false)
                if (!replayedOffload && ev.startsWith("STRAP_DRIVEN_ALARM_DISABLED")) strapAlarmChanged(clear = true)

                if (!isGesture) {
                    // Non-gesture events (BLE_BONDED, BATTERY_LEVEL, …) surface in "Last Event" —
                    // except the live-HR stream toggle (BLE_REALTIME_HR_ON/OFF), which is internal
                    // plumbing that fires on every connect and just confuses users (#92).
                    if (!ev.startsWith("BLE_REALTIME_HR")) {
                        projection._state.update { it.copy(lastEvent = ev) }
                    }
                    // Charging flag — wire observation: BATTERY_LEVEL u8 bit0 (4.0 @26 / 5/MG @29).
                    // PR #568 reimpl: drop the old 45s time-freshness gate (which suppressed the bolt
                    // for the first ~45s of every connect on a strap with a stale RTC). The only thing
                    // we must still exclude is a HISTORICAL BATTERY_LEVEL event replayed mid-backfill —
                    // and that's exactly [replayedOffload], the same offload discriminator iOS relies on
                    // by skipping its live router. A genuine live battery event now lights the pill
                    // immediately, regardless of its event_timestamp.
                    if (ev.startsWith("BATTERY_LEVEL") && shouldApplyChargingFromBatteryEvent(replayedOffload)) {
                        (parsed.parsed["battery_charging"] as? Int)?.let {
                            projection._state.update { s -> s.copy(charging = it != 0) }
                        }
                        // The parser separately bounds the strap voltage from this same event.
                        (parsed.parsed["battery_mV"] as? Int)?.let { mv ->
                            projection._state.update { s -> s.copy(batteryMv = mv) }
                        }
                        // The same pushed BATTERY_LEVEL event also carries the real SoC% (soc@17/10, what
                        // history already banks) — drive the LIVE battery % from it too, not only from the
                        // polled GET_BATTERY_LEVEL command-response. Otherwise a stalled/late poll (or fresh
                        // state after relaunch) blanks the % while charging — read from THIS same event —
                        // keeps updating (the WHOOP 4.0 report). Same live-only guard as charging above.
                        doubleValue(parsed.parsed["battery_pct"])?.let { pct ->
                            setBattery(pct)
                            if (link.connectedFamily == DeviceFamily.WHOOP5) {
                                link.lastBatteryEventAtMs = diagnostics.diagnosticElapsedClock()
                            }
                        }
                    }
                    // The strap raises CHARGING_ON(7)/CHARGING_OFF(8) the instant a pack goes on or comes
                    // off — so flip the charging pill directly instead of waiting on the ~8-min
                    // BATTERY_LEVEL cadence, which was the only thing moving it before. Same historical-
                    // replay exclusion as the battery event: a replayed offload event must not move the
                    // LIVE pill. Ported from tanarchytan/noop.
                    if (shouldApplyChargingFromBatteryEvent(replayedOffload)) {
                        if (ev.startsWith("CHARGING_ON")) {
                            projection._state.update { s -> s.copy(charging = true) }
                        } else if (ev.startsWith("CHARGING_OFF")) {
                            projection._state.update { s -> s.copy(charging = false) }
                        }
                        // BATTERY_PACK_CONNECTED(21) / BATTERY_PACK_REMOVED(22) are defined in
                        // EventNumber and handled NOWHERE. On a 5/MG they fire reliably on every
                        // attach and detach, and they LEAD the 7/8 edges above, so handling them here
                        // is what makes the pill respond the moment a pack goes on or comes off.
                        //
                        // Measured on WHOOP MG fw 50.39.1.0 over two attach/detach cycles, with every
                        // pushed event logged:
                        //
                        //   01:40:51  BATTERY_PACK_CONNECTED(21)      <- attach
                        //   01:40:51  CHARGING_ON(7)
                        //   01:41:06  CHARGING_OFF(8)
                        //   01:41:11  BATTERY_PACK_REMOVED(22)        <- detach
                        //
                        // Both families fire; 21/22 are simply the ones nothing was listening to. The
                        // 7/8 branch above is kept exactly as it is -- this adds a second source for
                        // the same flag, it does not replace one.
                        //
                        // Same replayedOffload gate as the branch above, and it is load-bearing: the
                        // strap REPLAYS these edges during the next historical offload with identical
                        // payloads, so an accepted replay would switch the pill back on minutes after
                        // the pack was physically removed.
                        if (ev.startsWith("BATTERY_PACK_CONNECTED")) {
                            projection._state.update { s -> s.copy(charging = true) }
                        } else if (ev.startsWith("BATTERY_PACK_REMOVED")) {
                            // Removal clears the readout too: a detached pack must not leave a stale
                            // charge sitting on the card.
                            projection._state.update { s -> s.copy(charging = false, packSocPct = null) }
                        }
                        // The pack's own charge. The strap volunteers the full pack record — present
                        // flag, BT address, serial and SoC — in the UNCATALOGUED event 109 every couple
                        // of minutes while a pack is attached, so this needs no command, no
                        // send-allowlist entry and no polling. Because it REPEATS it is a level signal:
                        // unlike the old edge-driven charging flag it re-establishes itself after any
                        // reconnect and cannot go stale.
                        //
                        // Hardware-confirmed on WHOOP MG fw 50.39.1.0 (2026-09-01): three consecutive
                        // records, serial WBB5AP0000001, SoC 57.1% -> 56.9% -> 56.7% as the pack drained
                        // into the strap. That falling trend across a real physical process — not one
                        // plausible-looking value — is what establishes the SoC word as tenths of a
                        // percent. Gated by BatteryPackInfo.displayable below, so a wrong offset
                        // yields nothing rather than a fabricated reading.
                        // Matched on the event BYTE, not on the rendered label: an uncatalogued event
                        // renders as "0x6D(109)" only because nothing names it, so a future
                        // EventNumber entry would rename it and silently break a string match.
                        // A 5/MG event frame carries its event number at offset 10.
                        if (link.connectedFamily == DeviceFamily.WHOOP5 && frame.size > 10 &&
                            (frame[10].toInt() and 0xFF) == com.noop.protocol.BatteryPackInfo.PACK_INFO_EVENT
                        ) {
                            com.noop.protocol.BatteryPackInfo.decodeEventFrame(frame)?.let { info ->
                                val soc = info.socPct
                                // [displayable] is #1303's gate, not a second copy of it: present, a
                                // charge, and inside 0..100. Two definitions of one rule is how the
                                // command path and the event path end up disagreeing about the same
                                // pack, which is the drift decodeRecord() exists to prevent.
                                if (info.displayable && soc != null) {
                                    // SoC ONLY, deliberately (#1935). This event says a pack is
                                    // ATTACHED and how full it is, never that current is flowing.
                                    // It used to write charging=true as well, as the anti-staleness
                                    // half for a missed attach edge — but it repeats every couple of
                                    // minutes, so it outran the ~8 min BATTERY_LEVEL that corrects the
                                    // flag from the strap's own GAUGE, and a flat or badly seated pack
                                    // then read "charging" for the whole attachment instead of
                                    // self-correcting. BATTERY_PACK_CONNECTED(21) still lights the pill
                                    // on the attach edge, so the latency win survives; the gauge now
                                    // gets the last word, which is what iOS already did. A missed
                                    // attach edge costs at most one battery cadence of lag and is then
                                    // RIGHT, instead of being fast and possibly wrong.
                                    projection._state.update { s -> s.copy(packSocPct = soc) }
                                } else if (!info.present) {
                                    projection._state.update { s -> s.copy(packSocPct = null) }
                                }
                            }
                        }
                    }
                    // PR #577: the strap fired its firmware smart alarm (STRAP_DRIVEN_ALARM_EXECUTED,
                    // event 57). The next morning's alarm goes by the phone's clock (StrapAlarm.kt), not by this.
                    // This is NOT a gesture, so it MUST dispatch from here — the gesture branch never
                    // sees it (isGesture is false), which is exactly the bug being fixed. Gate on
                    // [replayedOffload] so a HISTORICAL alarm event replayed mid-backfill (old ts)
                    // is not told as one of now; only a live event fires. Twin of macOS
                    // FrameRouter → LiveState.onSmartAlarmFired.
                    if (smartAlarmFiredForEvent(ev, replayedOffload)) {
                        log("Strap fired its alarm (event 57)")
                        // #34: persist the fire so the debug export's Alarm block shows "last fired".
                        runCatching { NoopPrefs.of(context).edit().putLong("alarm.lastFiredAt", System.currentTimeMillis()).apply() }
                        strapLog.onSmartAlarmFired?.invoke()
                    }
                } else {
                    // Physical inputs — LIVE ONLY. handleFrame runs for EVERY frame (live AND during a
                    // backfill offload), so gate ONLY while backfilling: a replayed *historical* gesture
                    // (old ts) is ignored during a sync, but a real-time gesture on the live path fires
                    // ungated (#69). The live path MUST stay ungated — a grossly-stale strap RTC (fix
                    // #72) makes a real gesture's event_timestamp look "old", and gating the live path
                    // would silently drop every double-tap / wrist event. (macOS gates only on its
                    // backfill-skip path; Android has no GET_CLOCK correlation to gate in the strap's
                    // clock domain, so backfill uses wall-now — a historical replay is still old.)
                    val ts = (parsed.parsed["event_timestamp"] as? Int)?.toLong()
                    val nowSec = System.currentTimeMillis() / 1000L
                    val fresh = !history.backfilling || (ts != null && ts > 0 &&
                        kotlin.math.abs(nowSec - ts) <= LIVE_GESTURE_WINDOW_SECONDS)
                    if (fresh) {
                        projection._state.update { it.copy(lastEvent = ev) }
                        when {
                            ev.startsWith("DOUBLE_TAP") -> {
                                // Surfaced via lastEvent only — the decode is unchanged. AppViewModel's
                                // LiveState collector (dispatchDoubleTap) debounces on the event identity
                                // and runs the user's chosen DoubleTapAction (parity since 4.2.8).
                            }
                            ev.startsWith("WRIST_ON") -> {
                                livePersistence.wristEventThisLink = true
                                if (!projection._state.value.worn || projection._state.value.wristThisLink != true) {
                                    projection._state.update { it.copy(worn = true, wristThisLink = true) }
                                }
                            }
                            ev.startsWith("WRIST_OFF") -> {
                                livePersistence.wristEventThisLink = false
                                projection.endHeart()
                                if (projection._state.value.worn || projection._state.value.wristThisLink != false) {
                                    projection._state.update { it.clearedBiometrics().copy(worn = false, wristThisLink = false) }
                                }
                            }
                        }
                    }
                }
            }
        }

        else -> { /* ignore other packet types here (handled by the data layer in the full app) */ }
    }
}

/**
 * Parse a standard BLE Heart Rate Measurement (0x2A37).
 * Port of `BLEManager.parseStandardHR` + the StandardHeartRate parser:
 *   byte 0 = flags. bit0 = HR is u16 (else u8). bit4 = R-R intervals present (each u16 LE, 1/1024 s).
 * The standard profile is the RELIABLE source for both HR and R-R.
 */
internal fun WhoopClientAssembly.parseStandardHr(data: ByteArray, hrNotifyNowMs: Long) =
    parseStandardHr(data, hrNotifyNowMs, captureReceiptOwner().id)

internal fun WhoopClientAssembly.parseStandardHr(data: ByteArray, hrNotifyNowMs: Long, ownerId: String) {
    val parsed = StandardHeartRate.parse(data)
    if (parsed == null) {
        diagnostics.activeLinkSession?.invalidateRrWindow("malformed_2a37")
        return
    }
    val hr = parsed.hr
    val contact = parsed.contact
    if (hr in 30..220) diagnostics.liveHrSeenThisLink = true
    // WHOOP 5 sends milliseconds directly on 0x2A37 (non-compliant with BLE spec's
    // 1/1024-s unit). For other devices, convert per spec.
    val rr = if (link.connectedFamily == DeviceFamily.WHOOP5) parsed.rrRawTicks else parsed.rr

    // #2384: one line per 30s saying the standard profile delivered a reading, and whether it was
    // usable. Emitted BEFORE the gates below, which is the whole point: a value they drop leaves no
    // other trace. Port of the iOS `HR notify:` line.
    val session = diagnostics.activeLinkSession
    session?.recordPacketType("STD_HR_2A37")
    if (session != null) {
        val rrFlagWithoutWords = (data[0].toInt() and 0x10) != 0 && parsed.rrRawTicks.isEmpty()
        when {
            contact == com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED ->
                session.invalidateRrWindow("contact_not_detected", requireWearEvidence = true)
            rrFlagWithoutWords || hr !in 30..220 -> session.invalidateRrWindow("invalid_2a37")
            session.recordLiveRrPacket(
                diagnostics.linkClock.monoMs(),
                hr,
                parsed.rrRawTicks,
                contactDetected = contact == com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED,
            ) -> persistDiagnosticLinkIdentity(session)
        }
    }
    diagnostics.liveProvenanceRing.record(
        com.noop.ble.ledger.TimestampProvenance.tagLiveStandardHr(
            hrBpm = hr,
            rrIntervalsMs = rr,
            rrRawTicks = parsed.rrRawTicks,
            phoneRxAtMs = hrNotifyNowMs,
        ),
    )
    if (shouldLogStandardHrNotify(link.lastStandardHrNotifyLogMs, hrNotifyNowMs)) {
        link.lastStandardHrNotifyLogMs = hrNotifyNowMs
        log(standardHrNotifyLine(hr, rr.size))
    }

    // R-R: the standard profile is the reliable source — surface whenever present.
    if (rr.isNotEmpty()) projection._state.update { it.withRRIntervals(rr) }
    projection.noteHeart(hr.takeIf { it in 30..220 }, rr.filter { it > 0 }, contact)
    // HR: accept only physiologically plausible values; reject 0/garbage (off-wrist).
    if (hr in 30..220) {
        // Whether it is a heart rate to show is not decided here: noteHeart above keeps it with what the strap said of the skin.
        noteLiveHr()
        // The standard profile streaming is data flow, not a bond: bonded / encryptedBond stay with the
        // OS bond state and the encrypted hello result (wo-link-wire), so nothing is marked here.
        linkDataFlowing()
        // 5/MG has no WHOOP4 confirmed-write handshake: once HR streams the link counts as established for
        // sync, keep-alive, alarm re-arm, last-device save and the connected display, as before wo-link-wire.
        // `bonded` is untouched. The keep-alive starts here, on this transition.
        if (link.connectedFamily != DeviceFamily.WHOOP4 && !projection._state.value.linkEstablished) {
            projection._state.update { it.copy(hrLinked = true) }
            log("WHOOP 5/MG: live HR streaming - link established (bond state unchanged).")
            startKeepAlive()
        }
    }

    // Record it continuously — independent of the realtime stream or which screen is open.
    // Port of BLEManager.parseStandardHR -> collector.ingestStandardHR(hr:rr:at:).
    ingestStandardHr(hr, rr, contact, hrNotifyNowMs, link.connectedFamily, ownerId)
}

/** Single funnel for battery readings (port of LiveState.setBattery). */
internal fun WhoopClientAssembly.setBattery(pct: Double) {
    projection._state.update { it.copy(batteryPct = pct, batteryIsOld = false) }
    // Battery test mode: one tagged (t, soc) line per reading, gated zero-cost when off (the gate is a
    // single SharedPreferences bool read; the formatter below only runs when the mode is on). Rides the
    // redacting log() sink; the Room battery series is the readout + trace source (#713, Test Centre).
    if (decoder.testCentre.active(com.noop.testcentre.TestDomain.BATTERY)) {
        log(BatterySocLine.format(pct, System.currentTimeMillis() / 1000L),
            com.noop.testcentre.TestDomain.BATTERY)
    }
}


internal fun WhoopClientAssembly.buildGattCallback(): BluetoothGattCallback = object : BluetoothGattCallback() {

    @SuppressLint("MissingPermission")
    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (dispatchGattCallback { onConnectionStateChange(g, status, newState) }) return
        if (g in link.releasedHandles) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) closeReleased(g)
            return
        }
        if (!(newState == BluetoothProfile.STATE_DISCONNECTED && g === link.gatt) && isStaleGatt(g, "a connection-state change")) return
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                if (!linkEvent(LinkInput.GattConnected)) return
                // Port of didConnect: mark connected, negotiate a larger ATT MTU, THEN discover.
                handler.removeCallbacks(link.scanTimeoutRunnable)
                // #2406: how long a passive wait had been outstanding, reported BEFORE
                // cancelPendingReconnect clears it and before the backoff counter below is reset,
                // since both are part of what the line says.
                link.passiveReconnectSinceMs?.let { since ->
                    link.passiveReconnectSinceMs = null
                    log(passiveReconnectAnsweredLine(
                        waitedSeconds = (diagnostics.diagnosticElapsedClock() - since) / 1000,
                        attempts = link.failedReconnectAttempts))
                }
                // #1030 (ryanbr): a real link is up — cancel any pending involuntary reconnect so a
                // stale backoff timer can't fire and reset+close this connection.
                cancelPendingReconnect()
                // The strap answered a connect request, so any status-147 establishment-timeout streak
                // is over (the wedged-radio suspicion must accumulate afresh next time). 147 is about the
                // link never coming up at all and has no pause to un-latch, so this needs no dwell guard.
                history.establishTimeout.reset()
                // Diagnostic only (see linkUpSinceMs): how long this link is held before it drops is
                // exactly what distinguishes a healthy connection from the flapping loop that keeps
                // the reconnect streak — and so the scan mode — pinned at its most power-hungry.
                history.linkUpSinceMs = diagnostics.diagnosticElapsedClock()
                startDiagnosticLinkSession(
                    address = runCatching { g.device?.address }.getOrNull(),
                    bondState = runCatching { g.device?.bondState }.getOrNull(),
                    advertisedName = runCatching { g.device?.name }.getOrNull(),
                )
                // #1809: this link's inbound tally starts empty, so the epitaph on disconnect reports
                // exactly what arrived on THIS link and never a previous session's traffic.
                decoder.inboundFrames = 0; decoder.inboundBytes = 0; decoder.cmdChannelFrames = 0
                // #2397: and the per-link signal shape, for the same reason.
                history.rssiReads = 0; history.rssiWorstDbm = null; history.rssiSumDbm = 0
                // Same guarantee for the rejection tally: a link that opens without a preceding clean
                // teardown would otherwise report the previous link's rejections as its own.
                decoder.rejectTally.reset(); decoder.loggedRejectReasons.clear(); decoder.loggedPuffinWrapperRoutings.clear(); decoder.unnamedUnheardLossOn = null
                // #1635: same guarantee for the banked tally. Clearing only on teardown would be enough if
                // every link ended in one; a link that begins without a preceding clean teardown would
                // otherwise open holding the previous link's rows and report them as banked on this one.
                decoder.liveHr.set(0); decoder.liveRr.set(0); decoder.offloadHr.set(0); decoder.offloadRr.set(0)
                // Fork (DX23876), Android plan D-5: the shared core banks this link's frames beside us.
                StrapNativeSession.resetTally()
                decoder.offloadGravity.set(0); decoder.offloadResp.set(0); decoder.offloadSkinTemp.set(0)
                decoder.offloadSpo2.set(0); decoder.offloadSteps.set(0); decoder.offloadChunks.set(0)
                decoder.realtimeArmedThisLink = false
                // A connect succeeded → clear the stale-bond re-pair guide UNLESS we are in a known
                // bond-loop (#617). In that loop the strap "connects" every ~3 s before timing out
                // again, so clearing here wiped the guide on EVERY cycle: it flashed for ~1 s and
                // vanished, so the user could never read it (#711). While tripped, keep the guide and
                // clear it once THIS connection proves healthy (survives the loop's quick-timeout window,
                // below) or on a clean teardown. Twin of macOS BLEManager.didConnect.
                val keepGuide = history.postBondLoop.tripped
                projection._state.update { it.copy(
                    connected = true, advertisingName = g.device.name,
                    // The pairing page's own search goes on beside a link, and says so.
                    scanning = link.scanning && probes.scanningForList,
                    statusNote = null, encryptedBond = false, historyCaptureBlocked = false,
                    reconnectGuide = if (keepGuide) it.reconnectGuide else null,
                ) }
                synchronized(commands.mgReadBackLock) {
                    history.connectGeneration += 1
                    clearMgConfigReadBackCache()
                }
                // T2-6: Clear reconnect backoff immediately when ACL-held at the prior disconnect
                // (preserving #173/#313 for co-resident WHOOP app links), but gate non-ACL-held links
                // behind a 30s survival dwell so marginal-range status=8 flaps do not reset backoff to
                // 3s direct-connect forever. Uses [lastDisconnectWasAclHeld] (sampled after our prior
                // GATT closed) because getConnectedDevices(GATT) here always includes our own link.
                if (link.failedReconnectAttempts > 0) {
                    val resetDelayMs = reconnectBackoffResetDelayMs(link.lastDisconnectWasAclHeld)
                    if (resetDelayMs <= 0L) {
                        resetReconnectBackoff()
                    } else {
                        runOnThisLink(resetDelayMs) {
                            if (projection._state.value.connected) resetReconnectBackoff()
                        }
                    }
                }
                (context.applicationContext as? com.noop.NoopApplication)?.deviceRegistry?.let { registry ->
                    adoptSourceIdentity(g, registry::all)
                }
                val seed = deviceId
                ioScope.launch { CoreShadowHost.ensureStarted(context, seed, followActive = false) }
                history.capturePriority.connected(g, g.device?.address, history.connectGeneration)
                history.endDiagnostic.reset()
                history.unconfirmedHistoryAttemptTokens.clear()
                capture.imuSession.linkChanged(up = true)
                if (keepGuide) {
                    // Clear the guide only if the SAME continuous connection survives the window (a
                    // reconnect/loop cycle bumps connectGeneration, so a transient cycle-connect can't
                    // satisfy the guard even though the device address is identical across cycles).
                    runIfConnectionSurvives(history.postBondLoop.quickTimeoutWindowMs + 1_000L) {
                        history.postBondLoop.reset()        // survived the window → the bond-loop is resolved
                        projection._state.update { it.copy(reconnectGuide = null) }
                    }
                }
                // Multi-WHOOP: publish the connected strap's stable BLE address so SourceCoordinator can
                // adopt it onto the active registry device's peripheralId on first connect. Additive twin
                // of macOS BLEManager.connectedPeripheralUUID (set in didConnect). Decoupled from the
                // registry — the coordinator observes this; the connect flow below is unchanged.
                probes._connectedPeripheralAddress.value = g.device.address
                // Connection test mode: report the connect latency + the uptime-start marker the readout
                // reads. Gated zero-cost (the CONNECTION bool is read before any string is built).
                // Behaviour-neutral diagnostics only - the connect flow below is unchanged. Twin of macOS.
                // #1020: both stamped OUTSIDE the gate. Test Centre is usually switched on AFTER
                // something looks wrong, and noteLocalTeardown() writes are themselves ungated - so a
                // clear that only ran when the mode was already on would let a PREVIOUS session's origin
                // survive, printing a stale via=bondWatchdog where via=unknown is the honest answer.
                // Field assignments, not log lines: no cost when the mode is off.
                link.connectedAtMs = diagnostics.diagnosticElapsedClock()
                link.lastLocalTeardown = null
                if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                    val nowUnix = System.currentTimeMillis() / 1000L
                    val latencyMs = history.connectAttemptStartedAtMs?.let { diagnostics.diagnosticElapsedClock() - it }
                    log("connect up gen=${history.connectGeneration} latencyMs=${latencyMs ?: "?"} uptimeStart=$nowUnix",
                        com.noop.testcentre.TestDomain.CONNECTION)
                }
                link.serviceDiscoveryKicked.set(false)
                // Capture link signal strength (logged via onReadRemoteRssi) — the scan
                // "Discovered … (rssi …)" line never fires on a direct/auto-reconnect, so a weak-link
                // sync (drops, busy storms) is otherwise undiagnosable. DEFERRED past the connect
                // handshake: Android runs ONE GATT op at a time, so reading RSSI here (before
                // requestMtu) could make requestMtu return false → MTU skipped → offload capped. A
                // stray read after setup is harmless (just no RSSI line). (PR #241)
                // safeGatt: a late RSSI read can land just after the radio went off (#314) — guard it.
                runOnThisLink(RSSI_READ_DELAY_MS) { readLinkRssi() }
                // Negotiate a larger MTU before discovery so offload can exceed 20-byte notifications.
                link.gattOps?.let { ops ->
                    operations.negotiateMtu(g, history.connectGeneration) {
                        link.mtuRequestedAtMs = diagnostics.diagnosticElapsedClock()
                        safeGatt("requestMtu") { ops.requestMtuCompat(GATT_MTU) }.also { accepted ->
                            log(if (accepted) "Connected — requesting MTU $GATT_MTU before discovery"
                                else "Connected — MTU request rejected; continuing setup")
                        }
                    }
                }
                // Discovery waits in the queue through passive observation and any explicit request.
                kickServiceDiscovery(g, history.connectGeneration, "MTU setup")
            }
            BluetoothProfile.STATE_DISCONNECTED -> {
                // Port of didDisconnectPeripheral: tear down, then auto-rescan unless intentional.
                handleDisconnect(status)
            }
        }
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        if (Looper.myLooper() != handler.looper) {
            operations.callbackHandler.post { onMtuChanged(g, mtu, status) }
            return
        }
        if (isStaleGatt(g, "an MTU result")) return
        operations.mtuResult(g, history.connectGeneration, status == BluetoothGatt.GATT_SUCCESS && mtu >= GATT_MTU)
        // Dedupe the OnePlus double-MTU GATT bug (#50): the OnePlus Nord 2 stack fires onMtuChanged
        // TWICE in quick succession with the SAME mtu/status. Discovery no longer starts from this
        // callback, but duplicate telemetry is still noise and should not repeat future callback work.
        val now = diagnostics.diagnosticElapsedClock()
        if (now - link.lastMtuAtMs < DUPLICATE_MTU_WINDOW_MS && mtu == link.lastMtuValue) {
            val dupMs = if (link.mtuRequestedAtMs > 0L) now - link.mtuRequestedAtMs else -1L
            log("Ignoring duplicate MTU callback (mtu=$mtu) — OnePlus/spurious" +
                if (dupMs >= 0L) " (${dupMs}ms after request)" else "")
            return
        }
        link.lastMtuValue = mtu
        link.lastMtuAtMs = now
        val settledMs = if (link.mtuRequestedAtMs > 0L) now - link.mtuRequestedAtMs else -1L
        // #1997: a refused exchange has to READ as refused. "MTU negotiated: 23 (status=4)" looks like
        // a result, and a triager has to already know that 23 is the default the link falls back to.
        val mtuOutcome = if (status == BluetoothGatt.GATT_SUCCESS) {
            // Unchanged on the healthy path: this line appears in every connection log and dropping
            // its status would be a change nobody asked for. Only the refusal renders differently.
            "MTU negotiated: $mtu (status=$status)"
        } else {
            "MTU exchange REFUSED (${gattStatusLabel(status)}) — link stays at the $mtu-byte default"
        }
        log(mtuOutcome +
            if (settledMs >= 0L) " — settled ${settledMs}ms after request" else "")
    }

    /** #533: what the controller and the strap ACTUALLY settled on — the request is only a preference
     *  and the peer can decline, so this is the only way to know whether 2M took (and whether WHOOP
     *  supports it at all). Fires on any PHY change, including a fall back to 1M on a marginal link, so
     *  a before/after strap log shows the negotiated PHY next to the offload's records/sec.
     *  Log-only: nothing branches on the PHY. */
    override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
        if (dispatchGattCallback { onPhyUpdate(g, txPhy, rxPhy, status) }) return
        if (isStaleGatt(g, "a PHY update")) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            link.negotiatedTxPhy = txPhy
            link.negotiatedRxPhy = rxPhy
        }
        val declined = didDecline2mPhy(link.phy2mRequestedThisLink, txPhy, status)
        if (declined) {
            link.phy2mDeclinedThisLink = true
        }
        link.phy2mRequestedThisLink = false
        log("PHY negotiated: tx=${phyLabel(txPhy)} rx=${phyLabel(rxPhy)} (status=$status)" +
            if (declined) " — 2M declined for this link" else "")
        // T1-5 / M3: if a fast offload finished and ran exitBackfilling() before onPhyUpdate(2M)
        // landed, release back to 1M now so LE 2M never leaks into idle.
        if (shouldReleaseLate2mPhyUpdate(
                declined = declined,
                backfilling = history.backfilling,
                fastLinkPhyEnabled = deviceCommands.fastLinkPhyEnabled,
                negotiatedTxPhy = link.negotiatedTxPhy,
                negotiatedRxPhy = link.negotiatedRxPhy,
            )
        ) {
            releasePreferredPhy()
        }
    }

    override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
        if (dispatchGattCallback { onReadRemoteRssi(g, rssi, status) }) return
        if (isStaleGatt(g, "an RSSI result")) return
        operations.complete(g, history.connectGeneration, GattOpKind.RSSI)
        if (status != BluetoothGatt.GATT_SUCCESS) return
        // #2332: reject implausible readings HERE rather than in the formatter, where the read status
        // is known. See [rssiReadingIsUsable] for why it is a band.
        if (!rssiReadingIsUsable(rssi)) {
            log("Signal: RSSI read returned $rssi dBm (out of band) — not recorded")
            return
        }
        log("Signal: RSSI $rssi dBm")
        // Timestamp FIRST, value second. The epitaph snapshots the value and then reads this clock, so
        // publishing in the other order leaves a window where a fresh value is paired with the PREVIOUS
        // reading's time - an age up to a full read interval too old, on the one number whose whole job
        // is to say how close to the drop the reading was. Both are @Volatile, so this order is the
        // guarantee: a reader that sees the new value cannot then see an older clock.
        history.lastRssiAtMs = diagnostics.diagnosticElapsedClock()
        history.lastRssiDbm = rssi
        // #2397: fold into the per-link shape. AFTER the stale guard, for the same reason the stash
        // is: a late answer from a dead link must not be counted against the live one's summary.
        history.rssiReads += 1
        history.rssiSumDbm += rssi
        history.rssiWorstDbm = history.rssiWorstDbm?.let { minOf(it, rssi) } ?: rssi
    }

    @SuppressLint("MissingPermission")
    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
        if (dispatchGattCallback { onServicesDiscovered(g, status) }) return
        if (isStaleGatt(g, "a service discovery result")) return
        if (!operations.complete(g, history.connectGeneration, GattOpKind.DISCOVERY)) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("Service discovery failed: ${gattStatusLabel(status)}")
            retryDiscovery(g)
            return
        }
        // Port of didDiscoverServices → didDiscoverCharacteristicsFor, collapsed: Android
        // delivers ALL services+characteristics in one callback, so we walk them directly.

        // 1. Custom service: capture the cmd-write char, FIRE THE BOND, queue the notify subs.
        val whoop4 = g.getService(WHOOP4_SERVICE)
        val whoop5 = g.getService(WHOOP5_SERVICE)
        if (whoop4 != null) {
            // Verified WHOOP 4.0 path: capture the cmd-write char + queue the notify subscriptions.
            // We do NOT fire the bond write here. Android allows only ONE outstanding GATT operation,
            // so writing the bond frame now would race the CCCD descriptor writes below and the stack
            // would reject every subscription — the strap bonds (the confirmed write succeeds) but no
            // notifications ever enable, so HR/battery/events stay empty (issue #12). The bond write
            // is deferred to startSession(), which runs once every notification is on.
            link.connectedFamily = DeviceFamily.WHOOP4
            link.familyEstablished = true
            com.noop.core.StrapNativeSession.family(whoop5 = false)
            // Record the family on connect, not only in the scan path (persistSelectedModel is
            // otherwise called only from onScanResult). A strap reached via the co-resident
            // easy-connect route (getConnectedDevices / bondedDevices adopt, no scan) would never
            // persist its model, leaving model-gated UI stale for a genuinely-connected strap.
            persistSelectedModel(WhoopModel.WHOOP4)
            capture.cmdCharacteristic = whoop4.getCharacteristic(CMD_WRITE_CHAR)
            whoop4.getCharacteristic(CMD_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
            whoop4.getCharacteristic(EVENT_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
            whoop4.getCharacteristic(DATA_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
        } else if (whoop5 != null) {
            // EXPERIMENTAL WHOOP 5.0/MG: opens with CLIENT_HELLO (sent in startSession, after the
            // standard HR/battery notifications are enabled), not the WHOOP4 confirmed-write bond.
            link.connectedFamily = DeviceFamily.WHOOP5
            link.familyEstablished = true
            com.noop.core.StrapNativeSession.family(whoop5 = true)
            // Persist on connect too (see the WHOOP4 branch): otherwise an easy-connect 5/MG never
            // records WHOOP5_MG, so the 5/MG-only controls (raw capture, broadcast HR, deep data)
            // gated on noop.selectedWhoopModel stay hidden until the strap is live-detected that
            // session — even when it is the active paired device. This makes the choice stick.
            persistSelectedModel(WhoopModel.WHOOP5_MG)
            log("WHOOP 5/MG detected — will send CLIENT_HELLO after subscribing (experimental).")
            projection._state.update { it.copy(whoop5Detected = true) }
            capture.cmdCharacteristic = whoop5.getCharacteristic(WHOOP5_CMD_WRITE_CHAR)
            // #1635: dump what the strap actually OFFERS, once per strap. Every characteristic in this
            // file is looked up by a hardcoded UUID, so anything the 5/MG exposes that nobody guessed
            // has never been visible. Reads the already-discovered tree — no GATT operation, no
            // traffic, and nothing that can provoke the teardown a write to an encrypted
            // characteristic provokes, which is why it works on a strap that never bonds.
            //
            // ONCE PER STRAP, not once per connect. The tree is static for a given device, and this is
            // ~30 lines — on a strap in a reconnect loop, re-emitting it every few seconds would evict
            // the connect/drop/bond evidence from a fixed-size rolling buffer with a verbatim repeat of
            // something that has not changed. Keyed on the address so switching straps still dumps.
            if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION) &&
                link.gattTreeDumpedFor != g.device.address
            ) {
                link.gattTreeDumpedFor = g.device.address
                val tree = runCatching {
                    g.services.map { svc ->
                        svc.uuid.toString() to svc.characteristics.map { it.uuid.toString() to it.properties }
                    }
                }.getOrDefault(emptyList())
                for (line in gattTreeLines(tree)) {
                    log(line, com.noop.testcentre.TestDomain.CONNECTION)
                }
            }
            // #1635: print what fd4b0002 actually declares. Android exposes no link-encryption state,
            // so the property bitmask and the OS bond state are the only proxies available — and the
            // CLIENT_HELLO has been written WITH RESPONSE since June without anyone checking whether
            // this characteristic supports that. One capture settles it.
            // Descriptive only. Whether we will actually write with response is not known here — the
            // #1635 suppression decision happens later in startSession — so asserting it would be a
            // confidently wrong line on exactly the straps this is about. The verdict is emitted at
            // the write itself, where the write type is a fact rather than an assumption.
            if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                capture.cmdCharacteristic?.let {
                    log(characteristicCapabilityLine(
                        uuid = it.uuid.toString(),
                        properties = it.properties,
                        writingWithResponse = false,
                    ), com.noop.testcentre.TestDomain.CONNECTION)
                }
            }
            // #1949: and what we HAVE with the strap, next to what it offers. The sibling dump above
            // covers fd4b0002, the write char; this covers the four NOTIFY chars the offload and the
            // realtime IMU producer both arrive on. A capture showed all four discovered, one
            // standard-HR subscribe, and nothing more — which reads identically to the strap refusing
            // them. Only HEART_RATE_CHAR and BATTERY_CHAR reach `cccdQueue` below on a 5/MG, so
            // "subscribed=no" here is the app's own doing and the log should say so rather than
            // leave it to be inferred. Local reads only, like its sibling: no GATT operation.
            //
            // Per CONNECT, unlike the tree above which is once per strap, and the difference is the
            // point: the tree is static for a device while this is exactly the state that changes
            // between links — a bond acquired, a hello written, the opt-in flipped. Seven lines
            // against that sibling's thirty, so a reconnect loop costs a quarter as much as the
            // enumeration that deliberately declined to repeat.
            if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                val notifyDump = runCatching {
                    WHOOP5_NOTIFY_CHARS.mapNotNull { u ->
                        whoop5.getCharacteristic(u)?.let { ch ->
                            NotifyCharDump(
                                uuid = u.toString().take(8),
                                hasCccd = ch.getDescriptor(CCCD) != null,
                            )
                        }
                    }
                }.getOrDefault(emptyList())
                for (line in whoop5PairingDumpLines(
                    bondState = runCatching { g.device.bondState }.getOrDefault(-1),
                    didBond = link.didBond,
                    helloWrittenThisLink = link.helloWrittenThisLink,
                    probeOptedIn = runCatching {
                        PuffinExperiment.from(context).unbondedOffload
                    }.getOrDefault(false),
                    notifyChars = notifyDump,
                )) {
                    log(line, com.noop.testcentre.TestDomain.CONNECTION)
                }
            }
        } else {
            log("Custom WHOOP service not found on this peripheral")
        }
        if (whoop4 != null || whoop5 != null) {
            diagnostics.activeLinkSession?.setHardwareFamily(diagnosticFamilyTag(link.connectedFamily))
            diagnostics._linkIdentityRevision.update { it + 1 }
        }
        // The reassembler frames per family — 5/MG uses a different length encoding (declLen @[2..4],
        // total +8) than WHOOP4 (length @[1..3], total +4), so it must match the connected strap.
        link.reassemblers.clear()

        // 2. Standard HR profile (works unbonded — the reliable HR + R-R source).
        g.getService(HEART_RATE_SERVICE)?.getCharacteristic(HEART_RATE_CHAR)?.let { commands.cccdQueue.add(it) }

        // 3. Standard battery profile (plain %).
        g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_CHAR)?.let { commands.cccdQueue.add(it) }

        // Enable notifications one at a time. When the queue is fully drained, startSession() fires
        // the first command (bond / CLIENT_HELLO) — never racing the descriptor writes.
        //
        // OnePlus double-MTU GATT bug settle (#50): on the OnePlus Nord 2, the stack is still
        // unsettled immediately after service discovery — the first CCCD descriptor write races it
        // and comes back BUSY (then every subscribe wedges and the WHOOP 4.0 bond never completes).
        // Give it a short beat to settle before the first write. The delay (~450ms) is well inside
        // the bond watchdog, so it can't cause a bounce; cancelled in reset/teardown like every other
        // posted runnable. Other devices drain immediately (unchanged behaviour).
        if (Build.MANUFACTURER.equals("OnePlus", ignoreCase = true)) {
            log("OnePlus detected — settling ${ONEPLUS_CCCD_SETTLE_MS}ms before first CCCD write (#50)")
            runOnThisLink(ONEPLUS_CCCD_SETTLE_MS, ::drainCccdQueue)
        } else {
            drainCccdQueue(g)
        }
    }

    override fun onCharacteristicWrite(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (dispatchGattCallback { onCharacteristicWrite(g, characteristic, status) }) return
        if (isStaleGatt(g, "a write completion")) return
        if (!commands.writeInFlight) {
            if (commands.pendingRetry != null && characteristic === capture.cmdCharacteristic) {
                cancelRetryOfWriteDeliveredDespiteBusy(characteristic.uuid, fromBondWrite = false)
                drainWriteQueue()
            }
            return
        }
        if (commands.expectedWrite !== characteristic) return
        commands.expectedAck?.let { pending ->
            if (pending.ownerGatt !== g || pending.linkGeneration != history.connectGeneration ||
                pending.cmd != CommandNumber.HISTORICAL_DATA_RESULT || pending.commandSeq == null) return
            commands.expectedAck = null
            if (status != BluetoothGatt.GATT_SUCCESS && history.sync.ownsSelection(pending.ackOwner)) {
                history.sync.frameLost()
                pending.commandSeq?.let {
                    commands.submittedAcks.remove(it)
                    commands.submittedAckDeadlineMs.remove(it)
                    if (commands.ackGeneration == history.connectGeneration) {
                        commands.quarantinedAckSeqs.add(it)
                    }
                }
            }
            // A GATT completion releases the queue only. The echoed strap response owns confirmation.
            commands.expectedWrite = null
            finishCharacteristicWrite()
            return
        }
        commands.expectedWrite = null
        if (operations.complete(g, history.connectGeneration, GattOpKind.LOCAL_WRITE, characteristic)) {
            // A local write callback releases transport capacity; it carries no ATT bond proof.
            commands.writeInFlight = false
            drainWriteQueue()
            return
        }
        // Port of didWriteValueFor: a CONFIRMED-write completion (no error) == bonding succeeded.
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("Confirmed write failed: ${gattStatusLabel(status)}")
            // #1635: a FAILED completion is still a completion, and it carries two obligations.
            //
            // Report it: before this, a failed callback produced no line at all and then a false
            // "NO write callback" at disconnect — the outcome line tells the truth instead.
            //
            // And release the window, but ONLY for the hello's own write. Clearing it stops the
            // disconnect path counting the same cycle twice (which would trip the give-up at half the
            // intended streak on exactly the auth refusals that already worked), and leaving it open on
            // a hello that definitively failed would let the NEXT completion on fd4b0002 — DISABLE_ALARM
            // and every other puffin command share it — satisfy both halves of the bond gate below and
            // declare a bond the strap never granted. A FOREIGN write failing says nothing about the
            // hello, so it must not consume the window a genuine ack is still owed.
            val failedHelloChar = characteristic.uuid == WHOOP5_CMD_WRITE_CHAR && link.clientHelloWriteAtMs != null
            link.msSinceClientHello?.let { elapsed ->
                log(clientHelloOutcomeLine(
                    isHelloChar = failedHelloChar,
                    charUuid = characteristic.uuid.toString(),
                    elapsedMs = elapsed,
                    status = gattStatusLabel(status),
                ))
            }
            if (failedHelloChar) link.clientHelloWriteAtMs = null
            if (failedHelloChar) {
                linkEvent(LinkInput.EncryptedResult(false))
                diagnostics.activeLinkSession?.setBondState("BOND_REFUSED")
                if (isInsufficientAuthStatus(status)) {
                    diagnostics.activeLinkSession?.setBondRefusal(com.noop.ble.ledger.LinkIdentity.BOND_REFUSAL_SMP_AUTH)
                }
            }
            // Multi-WHOOP stale-pin recovery (#52). A status of INSUFFICIENT_AUTHENTICATION (5) /
            // INSUFFICIENT_ENCRYPTION (15) on the bond write == the strap refused the encrypted bond
            // (the Android twin of the iOS "Encryption/Authentication is insufficient" error). When a
            // STALE registry pin points at a strap that keeps refusing but a DIFFERENT strap bonded
            // fine this run, connect() otherwise drops the working strap and loops forever on the dead
            // pin (encryptedBond never turns true, which also kills buzz/haptics that gate on it).
            // Count consecutive refusals on the PINNED strap; after the limit, hand the pin to the
            // live-bonding strap so the registry re-adopts it. (Reimplemented under NoopApp, #52.)
            noteBondRefusalIfPinned(g.device.address, status)
            // Separately (#78): count the refusal toward the user-facing pairing hint. A 5/MG still
            // bonded to the official WHOOP app keeps refusing the just-works bond; after two refusals
            // we surface concrete pairing-mode guidance. Independent of the pin recovery above.
            noteBondRefusalForPairingHint(status, g.device.address)
            // Connection test mode: surface the failed-encrypt / "held by another central" hint as an
            // upfront tagged line. INSUFFICIENT_AUTHENTICATION (5) / INSUFFICIENT_ENCRYPTION (15) ==
            // the strap is still bonded to the official WHOOP app or a stale OS pairing. Gated
            // zero-cost; diagnostic only. Twin of the macOS didWriteValueFor emit.
            if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                val insufficient = status == 5 || status == 15
                log(
                    if (insufficient)
                        "otherCentral bondWrite refused=insufficient (strap likely held by the WHOOP app or a stale pairing; cannot start a fresh encrypted bond)"
                    else "otherCentral bondWrite failed=status$status",
                    com.noop.testcentre.TestDomain.CONNECTION,
                )
            }
        } else if (!link.didBond && link.connectedFamily == DeviceFamily.WHOOP5) {
            // #1635: report WHICH characteristic completed, then gate the bond on it. This branch used
            // to match on family alone, so ANY completion on a 5/MG link was taken as the CLIENT_HELLO
            // ack. The field capture that sized it saw exactly that: the hello was rejected by the stack
            // (nothing owed), DISABLE_ALARM's completion landed on the SAME characteristic a moment
            // later, and the link was declared bonded on the strength of it.
            val isHelloChar = characteristic.uuid == WHOOP5_CMD_WRITE_CHAR
            // Read BEFORE the diagnostic below zeroes it — the gate needs the pre-clear value.
            val helloElapsed = link.msSinceClientHello
            val helloOutstanding = helloElapsed != null
            if (helloElapsed != null) {
                log(clientHelloOutcomeLine(
                    isHelloChar = isHelloChar,
                    charUuid = characteristic.uuid.toString(),
                    elapsedMs = helloElapsed,
                    status = gattStatusLabel(status),
                ))
                // Consume the window ONLY for the hello's own completion. A foreign completion that
                // cleared it would make a genuine ack arriving afterwards look unsolicited, costing a
                // real bond — the one regression this gate must not introduce.
                //
                // An UNACKED hello leaves the window open, and no later command can inherit it: the
                // hello holds `writeInFlight` until its callback fires, and drainWriteQueue refuses to
                // start a write while one is in flight (#1095 keys off exactly that stuck state).
                if (isHelloChar) link.clientHelloWriteAtMs = null
            } else {
                // Declining must not be silent — see [clientHelloDeclinedLine].
                log(clientHelloDeclinedLine(
                    charUuid = characteristic.uuid.toString(),
                    status = gattStatusLabel(status),
                ))
            }
            // Only the hello's OWN completion is evidence of a bond. Declining here withholds the
            // bond declaration and nothing else: the in-flight slot is released and the write queue
            // drains at the end of this callback either way.
            if (completionIsClientHelloAck(
                    isHelloChar = isHelloChar,
                    helloOutstanding = helloOutstanding,
                    alreadyBonded = link.didBond,
                    isWhoop5 = true,
                )
            ) {
                // EXPERIMENTAL (issue #17): the CLIENT_HELLO is now a confirmed write, so this ACK means
                // just-works bonding completed. Now subscribe the puffin notify chars (realtime HR rides
                // these as REALTIME_DATA — the strap rejected them on the unauthenticated link), then arm
                // realtime HR with puffin framing. Mirrors the macOS post-bond flow.
                // A completed write means the STACK finished it. Encryption is a property of the
                // link, and on Android only the OS bond state attests it — so the two are split here
                // rather than inferred from one another. See [helloCompletionProvesEncryptedBond]:
                // the field capture has "acked after 5ms" and "BOND_NONE" two seconds apart on the
                // same link, for a strap an HCI capture shows refusing SMP outright.
                val encrypted = helloCompletionProvesEncryptedBond(
                    osBonded = g.device.bondState == BluetoothDevice.BOND_BONDED,
                )
                linkEvent(LinkInput.OsBondState(g.device.bondState == BluetoothDevice.BOND_BONDED))
                if (!linkEvent(LinkInput.EncryptedResult(encrypted, protocolAcknowledged = true))) {
                    finishCharacteristicWrite()
                    return
                }
                cancelBondWatchdog()          // the hello is answered either way — nothing left to time out (#50)
                link.bondedDirectAttempt = false   // fast-path connect reached a real session (#78 fork)
                // Everything below claims something about the STRAP'S WILLINGNESS TO BOND, and a write
                // completion is not evidence of that. Clearing them on an unencrypted completion is how
                // a strap that never bonds gets recorded as one that bonds fine — and it retires the
                // very counters that exist to notice it never did.
                if (encrypted) {
                    setHelloDeferredRun(0)        // the handshake works on this strap; the run is over
                    link.helloDeferredGuidanceLogged = false
                    captureArchive.helloOverrideAttempts = 0     // #1635: the strap answered — the override's budget resets
                    captureArchive.helloOverrideExhaustedLogged = false
                    noteGenuineBond(g.device.address)   // #52: this strap bonds fine; clears any pin-refusal streak
                    clearPairingHint()            // #78: a genuine bond means the pairing guidance no longer applies
                    link.staleDirectFailures = 0       // genuine bond — clear the wiped-bond counter (#84 parity)
                    link.staleBondRemoved = false      // ...and re-arm the one-shot stale-pairing clear
                }
                diagnostics.activeLinkSession?.setHardwareFamily(diagnosticFamilyTag(link.connectedFamily))
                diagnostics.activeLinkSession?.setBondState(if (encrypted) "BOND_BONDED_ENCRYPTED" else "BOND_UNENCRYPTED")
                // Owner decision (#87): a hello acknowledged with no Android bond is NOT pairing. bonded and
                // encryptedBond stay false so every pairing-gated settings write and the automatic realtime
                // re-arm stay closed; hrLinked keeps the link established so HR that is arriving displays.
                if (!encrypted) projection._state.update { it.copy(hrLinked = true) }
                history.bondedAtMs = diagnostics.diagnosticElapsedClock()   // #617: stamp the bond so handleDisconnect can spot a bond-then-quick-timeout loop
                if (encrypted) {
                    emitConnectionBondState("encryptedBond family=whoop5 (CLIENT_HELLO acked)")
                    log("WHOOP 5/MG: CLIENT_HELLO acked — link established; subscribing notify chars (experimental).")
                } else {
                    log(helloElapsed?.let { helloAckedWithoutEncryptionLine(it, bondStateName(g.device.bondState)) }
                        ?: "CLIENT_HELLO completed without an OS bond; timing unknown")
                }
                g.getService(WHOOP5_SERVICE)?.let { svc ->
                    for (u in WHOOP5_NOTIFY_CHARS) svc.getCharacteristic(u)?.let { commands.cccdQueue.add(it) }
                }
                // The 5/MG handshake tail (GET_CLOCK + the offload kick) runs when THIS CCCD drain
                // completes — see drainCccdQueue's queue-empty branch. Hardware-validated ordering:
                // CLIENT_HELLO → subscribe puffin chars → clock → history. (#78 fork)
                drainCccdQueue(g)
                // #927: RE-DERIVE the want at arm time, never the precomputed [wantsRealtime]: that value
                // can be up to a keep-alive tick (30 s) stale, and a reconnect just OUTSIDE the overnight
                // window would re-arm the stream from it and stay armed until the next tick.
                val realtimeWantNow = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
                livePersistence.wantsRealtime = realtimeWantNow
                if (realtimeWantNow && encrypted && !livePersistence.realtimeArmed) { livePersistence.realtimeArmed = true; decoder.realtimeArmedThisLink = true; send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1)) }
                // #2384: start the live-stream keep-alive HERE, on the hello-acked branch, exactly as the
                // Swift twin does in its own `.whoop5` branch. Its only other Android caller is
                // [runConnectHandshake], which is WHOOP4-only (the guard is a few lines below), and the
                // live-HR latch in [parseStandardHr] is guarded by `!state.linkEstablished` — which the update
                // at the top of THIS block has just closed (bonded = true). So a 5/MG that bonds by CLIENT_HELLO started no
                // keep-alive at all, on any link, and with it none of what that tick owns: the one-shot
                // 0x2A37 re-subscribe when the stream goes quiet, the stall bounce, the #1865 realtime
                // re-arm, the #927 overnight-window re-derivation, the #2332 periodic RSSI read and the
                // ~60s battery poll. Every recovery for a dead live stream sat behind a start condition
                // that a dead live stream cannot meet.
                //
                // A reporter's log shows the shape of the absence rather than the bug itself: ten links,
                // `live hr=0 rr=0` on every one, exactly one `Signal: RSSI` line per link (the read at
                // connect, never the periodic one) and a battery cadence with a 13-minute hole in it.
                //
                // Idempotent and cheap to reach twice: [startKeepAlive] cancels its own callback before
                // re-posting, and [keepAliveFire] returns unless the link is connected and bonded, stands
                // aside entirely while backfilling, and carries the wide 5/MG stall fuse (#580/#1414).
                startKeepAlive()
            }
        } else if (commands.bondWriteOutstanding && !link.didBond && link.connectedFamily == DeviceFamily.WHOOP4) {
            linkEvent(LinkInput.OsBondState(g.device.bondState == BluetoothDevice.BOND_BONDED))
            if (!linkEvent(LinkInput.EncryptedResult(true, protocolAcknowledged = true))) {
                finishCharacteristicWrite()
                return
            }
            cancelBondWatchdog()          // secure handshake completed — stand the watchdog down (#50)
            noteGenuineBond(g.device.address)   // #52: this strap bonds fine; clears any pin-refusal streak
            clearPairingHint()            // #78: a genuine bond means the pairing guidance no longer applies
            diagnostics.activeLinkSession?.setHardwareFamily(diagnosticFamilyTag(link.connectedFamily))
            diagnostics.activeLinkSession?.setBondState("BOND_BONDED_ENCRYPTED")
            history.bondedAtMs = diagnostics.diagnosticElapsedClock()   // #617: stamp the bond so handleDisconnect can spot a bond-then-quick-timeout loop
            emitConnectionBondState("encryptedBond family=whoop4 (confirmed write acked)")
            log("BONDED (confirmed write acknowledged) — custom channels should now flow")
        }

        // Run the connect handshake EXACTLY ONCE per connection. didWriteValueFor / onCharacteristicWrite
        // re-fires on EVERY with-response write (the bond write, etc.); the guard prevents re-blasting
        // the handshake at the strap mid-session — THE iOS "won't serve" root cause from the Swift notes.
        // WHOOP 5.0/MG uses CLIENT_HELLO, not this WHOOP4 command sequence, so it is skipped for it.
        if (!link.connectHandshakeDone && link.connectedFamily == DeviceFamily.WHOOP4 && link.didBond &&
            linkEvent(LinkInput.HandshakeReady())) {
            commands.handshakeRecoveryAttempts = 0
            runConnectHandshake()
        }

        finishCharacteristicWrite()
    }

    private fun finishCharacteristicWrite() {
        commands.bondWriteOutstanding = false
        handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
        commands.writeInFlight = false
        drainWriteQueue()
    }

    override fun onDescriptorWrite(
        g: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (dispatchGattCallback { onDescriptorWrite(g, descriptor, status) }) return
        if (isStaleGatt(g, "a descriptor write completion")) return
        if (!commands.cccdInFlight || descriptor.characteristic !== commands.cccdInFlightChar || commands.cccdInFlightChar?.getDescriptor(CCCD) !== descriptor) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("Notify enable failed for ${descriptor.characteristic?.uuid}: ${gattStatusLabel(status)}")
            // #1635: on the puffin notify chars during the unbonded probe, this IS the result — the
            // generic line above cannot say so, because it is written for a transient stack failure
            // and this is a verdict about whether the offload needs an encrypted link at all.
            descriptor.characteristic?.uuid?.let { u ->
                if (link.unbondedProbeSubscribing && u in WHOOP5_NOTIFY_CHARS) noteUnbondedProbeRefused(u, status)
                else if (u in WHOOP5_NOTIFY_CHARS && u !in commands.confirmedNotifyChars) {
                    val retries = commands.cccdRetriesByChar.getOrDefault(u, 0)
                    if (linkController.mayRetryCccd(retries)) {
                        commands.cccdRetriesByChar[u] = retries + 1
                        commands.cccdQueue.add(descriptor.characteristic)
                    }
                }
            }
        } else {
            log("Subscribed ${descriptor.characteristic?.uuid}")
            // #1635: only a CONFIRMED puffin subscribe counts toward the probe's claim that the strap
            // serves these chars unbonded.
            descriptor.characteristic?.uuid?.let { u ->
                if (link.unbondedProbeSubscribing && u in WHOOP5_NOTIFY_CHARS) link.unbondedProbeSubscribed++
            }
            // A subscribe landed — clear THIS characteristic's BUSY-retry budget. Per characteristic
            // since 2026-11-22: the counter used to be global, so clearing it here replenished the
            // budget for the others too and a run of failures across the four puffin chars spent one
            // budget between them.
            descriptor.characteristic?.uuid?.let { commands.cccdRetriesByChar.remove(it) }
            // Count the puffin channels the offload can actually arrive on. Read by
            // [CccdDrainPolicy.handshakeMayComplete] before the handshake tail, and by the
            // empty-offload streak, which must not blame a firmware for our own failed subscribe.
            descriptor.characteristic?.uuid?.let {
                if (it in WHOOP5_NOTIFY_CHARS) {
                    commands.confirmedNotifyChars.add(it)
                    val ready = !missingPuffinChannel()
                    projection._state.update { live -> live.copy(subscriptionsReady = ready) }
                }
                if (it == WHOOP5_NOTIFY_CHARS.first()) replayPendingImuStopIfReady()
            }
        }
        // The matched descriptor is the only operation that can release this slot.
        releaseCccdSlot()
        // Retire this write's sequence.
        commands.cccdInFlightSeq.incrementAndGet()
        drainCccdQueue(g)
        drainWriteQueue()
    }

    // Android 13+ delivers the value as a parameter; older APIs read it off the characteristic.
    override fun onCharacteristicChanged(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        val receipt = captureReceiptOwner()
        val uuid = characteristic.uuid
        val hrRecvMs = if (uuid == HEART_RATE_CHAR) diagnostics.linkClock.wallMs() else null
        val epoch = diagnostics.streamAcceptanceEpoch
        val elapsedMs = diagnostics.diagnosticElapsedClock()
        val generation = history.connectGeneration
        if (dispatchGattCallback { routeNotification(g, uuid, value, elapsedMs, epoch, generation, hrRecvMs, receipt) }) return
        routeNotification(g, uuid, value, elapsedMs, epoch, generation, hrRecvMs, receipt)
    }

    private fun routeNotification(
        g: BluetoothGatt, uuid: UUID, value: ByteArray, elapsedMs: Long, epoch: Long, generation: Int,
        hrRecvMs: Long?, receipt: StrapReceiptOwner,
    ) {
        if (isStaleGatt(g, "a notification") || generation != history.connectGeneration) return
        onInbound(g, uuid, value, receipt, elapsedMs, epoch, hrRecvMs)
    }

    @Deprecated("Deprecated in API 33; retained for API 26..32 where the value-bearing overload isn't called")
    override fun onCharacteristicChanged(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        @Suppress("DEPRECATION")
        val value = characteristic.value?.copyOf() ?: return
        onCharacteristicChanged(g, characteristic, value)
    }

    // Result of an explicit readCharacteristic (refreshBattery's 0x2A19 read) — route it like a
    // notification so the existing battery handler in onInbound runs. Android 13+ passes the value.
    override fun onCharacteristicRead(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int,
    ) {
        val receipt = captureReceiptOwner()
        val uuid = characteristic.uuid
        val generation = history.connectGeneration
        fun deliver() {
            if (isStaleGatt(g, "a read result") || generation != history.connectGeneration) return
            val kind = if (characteristic.uuid == BATTERY_CHAR) GattOpKind.BATTERY else GattOpKind.READ
            if ((operations.activeKind == GattOpKind.READ || operations.activeKind == GattOpKind.BATTERY) &&
                !operations.complete(g, generation, kind, characteristic)) return
            if (status == BluetoothGatt.GATT_SUCCESS) onInbound(g, uuid, value, receipt)
            else noteReadFailure(uuid, status)
        }
        if (!dispatchGattCallback { deliver() }) deliver()
    }

    @Deprecated("Deprecated in API 33; retained for API 26..32 where the value-bearing overload isn't called")
    override fun onCharacteristicRead(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        @Suppress("DEPRECATION")
        val value = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value?.copyOf() ?: return else ByteArray(0)
        onCharacteristicRead(g, characteristic, value, status)
    }
}
