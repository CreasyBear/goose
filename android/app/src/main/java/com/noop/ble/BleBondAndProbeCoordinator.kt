package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.link.LinkController
import com.noop.ble.link.LinkInput
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.ParsedFrame
import com.noop.protocol.Whoop5Variant
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Coordinates OS/app bonding, bond-watchdog escalation, DIS identity/attestation, and the `#1635`
 * unbonded WHOOP 5/MG offload probe.
 */
internal fun WhoopClientAssembly.onBondStateChanged(previous: Int, current: Int, address: String?, reason: Int? = null) {
    if (dispatchGattCallback { onBondStateChanged(previous, current, address, reason) }) return
    if (address != null && address.equals(link.lastDeviceAddress, ignoreCase = true)) {
        if (previous == BluetoothDevice.BOND_BONDING &&
            current == BluetoothDevice.BOND_NONE &&
            linkController.snapshot.isBonding
        ) {
            if (linkEvent(LinkInput.BondRefused)) link.gatt?.let { handle ->
                safeGatt("disconnect refused bond") { handle.disconnect(); true }
            }
        } else {
            linkEvent(LinkInput.OsBondState(current == BluetoothDevice.BOND_BONDED))
            diagnostics.activeLinkSession?.setBondState(bondStateName(current))
        }
    }
    val helloMs = link.msSinceClientHello
    val bondMs = link.explicitBondRequestedAtMs
        .takeIf { it > 0L }?.let { diagnostics.diagnosticElapsedClock() - it }
    val since = helloMs ?: bondMs
    val label = if (helloMs != null) "CLIENT_HELLO" else "the pairing request"
    if (!shouldTraceBondState(address, link.lastDeviceAddress, since != null)) return
    link.sawBondTransitionThisLink = true
    log(bondStateTraceLine(previous, current, address, since, label, reason))
}

internal fun WhoopClientAssembly.helloDeferredRun(): Int =
    runCatching { NoopPrefs.of(context).getInt(link.helloDeferredKey, 0) }.getOrDefault(0)

internal fun WhoopClientAssembly.setHelloDeferredRun(value: Int) {
    runCatching { NoopPrefs.of(context).edit().putInt(link.helloDeferredKey, value).apply() }
}

internal fun WhoopClientAssembly.setUnbondedProbeSilentLinks(value: Int) {
    runCatching { PuffinExperiment.from(context).setUnbondedProbeSilentLinks(link.lastDeviceAddress, value) }
}

internal fun WhoopClientAssembly.setUnbondedProbeInconclusiveLinks(value: Int) {
    runCatching { PuffinExperiment.from(context).setUnbondedProbeInconclusiveLinks(link.lastDeviceAddress, value) }
}

internal fun WhoopClientAssembly.chargeUnbondedProbeInconclusive() {
    val spent = link.unbondedProbeInconclusiveLinks + 1
    setUnbondedProbeInconclusiveLinks(spent)
    log("Unbonded offload probe: inconclusive link budget now $spent/$UNBONDED_PROBE_MAX_INCONCLUSIVE_LINKS" +
        " (local teardowns are not strap verdicts, but the probe must still terminate (#1804)).")
}

internal fun WhoopClientAssembly.readDisIdentityUnbonded(g: BluetoothGatt) {
    val refused = runCatching {
        disRefusedPrefKey(g.device.address)?.let {
            context.getSharedPreferences(NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
                .getBoolean(it, false)
        } ?: false
    }.getOrDefault(false)
    if (!shouldReadDisUnbonded(
            isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5,
            bonded = link.didBond,
            alreadyReadThisLink = history.disRead,
            previouslyRefused = refused,
        )
    ) return
    log("DIS: trying the identity read on an UNbonded link — unproven, and a refusal is itself the" +
        " answer to whether DIS needs an encrypted bond (#490)")
    link.disChainInFlight = readDisIdentity()
}

internal fun WhoopClientAssembly.scheduleUnbondedOffloadProbe() {
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.postDelayed(link.unbondedProbeStartRunnable, BATTERY_ON_CONNECT_DELAY_MS * 4)
}

internal fun WhoopClientAssembly.unbondedOffloadPreviouslyRefused(address: String?): Boolean = runCatching {
    unbondedOffloadRefusedPrefKey(address)?.let {
        context.getSharedPreferences(NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
            .getBoolean(it, false)
    } ?: false
}.getOrDefault(false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.beginUnbondedOffloadProbe(g: BluetoothGatt) {
    val refused = unbondedOffloadPreviouslyRefused(g.device.address)
    val probeNow = linkController.probeSnapshot
    val isWhoop5Now = link.connectedFamily == DeviceFamily.WHOOP5
    val optedInNow = PuffinExperiment.from(context).unbondedOffload
    val bondedNow = link.didBond
    val helloWrittenNow = link.helloWrittenThisLink
    val alreadyProbedNow = probeNow.startedThisLink
    val silentLinksNow = link.unbondedProbeSilentLinks
    val inconclusiveLinksNow = link.unbondedProbeInconclusiveLinks
    if (!shouldProbeUnbondedOffload(
            isWhoop5 = isWhoop5Now,
            optedIn = optedInNow,
            bonded = bondedNow,
            helloWrittenThisLink = helloWrittenNow,
            alreadyProbedThisLink = alreadyProbedNow,
            previouslyRefused = refused,
            silentLinksSoFar = silentLinksNow,
            inconclusiveLinksSoFar = inconclusiveLinksNow,
        )
    ) {
        if (!probeNow.skipLogged) {
            linkController.dispatchProbe(LinkController.ProbeInput.MarkSkipLogged)
            unbondedProbeSkippedLine(
                isWhoop5 = isWhoop5Now,
                optedIn = optedInNow,
                bonded = bondedNow,
                helloWrittenThisLink = helloWrittenNow,
                alreadyProbedThisLink = alreadyProbedNow,
                previouslyRefused = refused,
                silentLinksSoFar = silentLinksNow,
                inconclusiveLinksSoFar = inconclusiveLinksNow,
            )?.let { log(it, com.noop.testcentre.TestDomain.CONNECTION) }
        }
        return
    }
    if (unbondedProbeShouldWaitForDis(link.disChainInFlight, probeNow.deferrals)) {
        val afterDefer = linkController.dispatchProbe(LinkController.ProbeInput.DeferredForDis)
        if (afterDefer.deferrals == 1) log(unbondedProbeWaitingForDisLine())
        handler.removeCallbacks(link.unbondedProbeStartRunnable)
        handler.postDelayed(link.unbondedProbeStartRunnable, UNBONDED_PROBE_DEFER_MS)
        return
    }
    if (link.disChainInFlight) log(unbondedProbeStoppedWaitingLine(probeNow.deferrals))
    val svc = g.getService(WHOOP5_SERVICE) ?: return
    linkController.dispatchProbe(LinkController.ProbeInput.Started)
    var queued = 0
    for (u in WHOOP5_NOTIFY_CHARS) svc.getCharacteristic(u)?.let { commands.cccdQueue.add(it); queued++ }
    if (queued == 0) {
        log("Unbonded offload probe: the strap exposes none of the puffin notify chars on this link" +
            " — nothing to subscribe, so there is no question to ask (#1635)")
        return
    }
    linkController.dispatchProbe(LinkController.ProbeInput.BeginSubscribing)
    log(unbondedProbeStartLine())
    drainCccdQueue(g)
}

internal fun WhoopClientAssembly.noteUnbondedProbeRefused(uuid: UUID, status: Int) {
    linkController.dispatchProbe(LinkController.ProbeInput.SubscribeRefused)
    log(puffinSubscribeRefusedLine(uuid.toString(), gattStatusLabel(status)))
    if (link.explicitBondRequestedThisLink) {
        log("Unbonded offload probe: not latching that refusal — a pairing was requested on this link," +
            " so the failure is not attributable to the strap (#1635)")
        return
    }
    runCatching {
        unbondedOffloadRefusedPrefKey(link.lastDeviceAddress)?.let {
            context.getSharedPreferences(NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(it, true).apply()
        }
    }
}

internal fun WhoopClientAssembly.chargeUnbondedProbeSilence() {
    val spent = link.unbondedProbeSilentLinks + 1
    setUnbondedProbeSilentLinks(spent)
    if (unbondedProbeStillWorthAsking(spent)) return
    log(unbondedProbeGaveUpLine(spent))
}

internal fun WhoopClientAssembly.askUnbondedProbeQuestion() {
    val snap = linkController.dispatchProbe(
        LinkController.ProbeInput.QuestionAsked(diagnostics.diagnosticElapsedClock()),
    )
    log(unbondedProbeAskingLine(
        subscribed = snap.subscribedCount,
        total = WHOOP5_NOTIFY_CHARS.size,
        waitMs = UNBONDED_PROBE_REPLY_WAIT_MS,
    ))
    send(CommandNumber.GET_CLOCK, byteArrayOf())
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    handler.postDelayed(link.unbondedProbeVerdictRunnable, UNBONDED_PROBE_REPLY_WAIT_MS)
}

internal fun WhoopClientAssembly.concludeUnbondedProbe() {
    val snap = linkController.probeSnapshot
    if (!snap.awaitingReply) return
    linkController.dispatchProbe(LinkController.ProbeInput.Conclude)
    val waited = diagnostics.diagnosticElapsedClock() - snap.askedAtMs
    if (snap.evidence != LinkController.LinkProbeEvidence.ANSWERS_COMMANDS) {
        log(unbondedProbeSilentLine(
            waitedMs = waited,
            sawNotifications = snap.evidence == LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS,
        ))
        chargeUnbondedProbeSilence()
        return
    }
    log(unbondedProbeAnsweredLine())
    log(unbondedProbeBacklogCaveatLine())
    setUnbondedProbeSilentLinks(0)
    setUnbondedProbeInconclusiveLinks(0)
    if (!linkEvent(LinkInput.HandshakeReady(receiveOnly = true))) return
    projection._state.update { it.copy(hrLinked = true) }
    readStrapClock()
    if (!history.backfillStarted) {
        history.backfillStarted = true
        runOnThisLink(INITIAL_BACKFILL_DELAY_MS) { requestSync(BackfillTrigger.CONNECT) }
        startBackfillTimer()
    }
}

internal fun WhoopClientAssembly.noteUnbondedProbeFrame(parsed: ParsedFrame) {
    if (!linkController.probeSnapshot.awaitingReply) return
    val mapped = when (unbondedProbeEvidenceOf(ok = parsed.ok, crcOk = parsed.crcOk, typeName = parsed.typeName)) {
        UnbondedProbeEvidence.NONE -> LinkController.LinkProbeEvidence.NONE
        UnbondedProbeEvidence.SERVES_NOTIFICATIONS -> LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS
        UnbondedProbeEvidence.ANSWERS_COMMANDS -> LinkController.LinkProbeEvidence.ANSWERS_COMMANDS
    }
    val next = linkController.dispatchProbe(LinkController.ProbeInput.FrameObserved(mapped))
    if (next.evidence == LinkController.LinkProbeEvidence.ANSWERS_COMMANDS) {
        handler.post(link.unbondedProbeVerdictRunnable)
    }
}

internal fun WhoopClientAssembly.onUnbondedProbeDisconnected(status: Int) {
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    val probe = linkController.probeSnapshot
    if (probe.subscribing || probe.awaitingReply) {
        val uptime = if (link.connectedAtMs > 0L) diagnostics.diagnosticElapsedClock() - link.connectedAtMs else -1L
        if (unbondedProbeLinkLostIsLocalTeardown(status)) {
            val stage = if (probe.subscribing) 1 else 2
            log(unbondedProbeLinkLostLocalTeardownLine(
                uptimeMs = uptime,
                stage = stage,
                localTeardownOrigin = link.lastLocalTeardown,
            ))
            chargeUnbondedProbeInconclusive()
        } else {
            log(
                if (probe.subscribing) unbondedProbeLinkLostLine(
                    uptimeMs = uptime,
                    confirmedSubscribes = probe.subscribedCount,
                    total = WHOOP5_NOTIFY_CHARS.size,
                ) else unbondedProbeLinkLostAskingLine(
                    uptimeMs = uptime,
                    waitedMs = if (probe.askedAtMs > 0L) diagnostics.diagnosticElapsedClock() - probe.askedAtMs else -1L,
                ),
            )
            chargeUnbondedProbeSilence()
        }
    }
}

internal fun WhoopClientAssembly.noteWhoop5VariantFromDis(g: BluetoothGatt) {
    val variant = Whoop5Variant.from(diagnostics.disSerial, diagnostics.disHwRev, diagnostics.disModelNumber)
    probes._whoop5Variant.value = variant
    val prefix = diagnostics.disSerial?.trim()?.uppercase()?.take(3) ?: "?"
    log("DIS: serialPrefix=$prefix hwRev=${diagnostics.disHwRev ?: "?"} -> variant=${variant.label}")
    diagnostics.activeLinkSession?.setDis(
        model = diagnostics.disModelNumber, hwRev = diagnostics.disHwRev, serial = diagnostics.disSerial,
        variant = if (variant == Whoop5Variant.UNKNOWN) com.noop.ble.ledger.LinkIdentity.VARIANT_UNRESOLVED else variant.label,
    )
    reconcileModelFromAttestation(variant)
    diagnostics.disSerial?.let { dispatchSerialForOrigin(it, captureSerialOrigin(g)) }
    replayPendingImuStopIfReady()
    if (g === link.gatt) runReadyReplacement()
}

internal fun WhoopClientAssembly.reconcileModelFromAttestation(variant: Whoop5Variant) {
    if (variant == Whoop5Variant.UNKNOWN) return
    val attestingAddress = link.lastDeviceAddress
    if (attestingAddress == null) {
        log("DIS attestation (variant=${variant.label}) not applied — the connected strap's address is unknown")
        return
    }
    val generation = history.connectGeneration
    ioScope.launch {
        val devices = when (val result = com.noop.core.StorePort.pairedDevices(com.noop.core.PairedDevicesRequest())) {
            is com.noop.core.Result.Ok -> result.value.value.filter { it.status != "archived" }
            is com.noop.core.Result.Err -> {
                log("DIS attestation could not read paired devices: " + result.error)
                return@launch
            }
        }
        if (generation != history.connectGeneration || link.lastDeviceAddress != attestingAddress) return@launch
        val byAddress = devices.firstOrNull { it.peripheralId?.value?.equals(attestingAddress, ignoreCase = true) == true }
        val attesting = byAddress ?: devices.singleOrNull()?.takeIf { it.peripheralId == null }
        if (attesting == null) {
            log("DIS attestation (variant=${variant.label}) not applied — ${devices.size} paired devices" +
                " and none carries this strap's address, so it cannot be attributed")
            return@launch
        }
        if (DeviceFamily.forRegistryDevice(attesting.model, attesting.brand) == DeviceFamily.WHOOP4) {
            repository.setDeviceModel(attesting.id.value, "WHOOP 5.0 / MG")
            log("Corrected device model \"${attesting.model}\" -> \"WHOOP 5.0 / MG\" from DIS attestation (variant=${variant.label})")
        }
    }
}

internal fun WhoopClientAssembly.clearPairingHintForUserConnect() = clearPairingHint(genuineBond = false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.bondWatchdogContext(): String =
    "(family=${link.connectedFamily} writeInFlight=${commands.writeInFlight} didBond=${link.didBond} " +
        "encryptedBond=${projection._state.value.encryptedBond})"

internal fun WhoopClientAssembly.onBondWatchdog() {
    if (link.didBond || link.gatt == null) return
    if (operations.activeKind == GattOpKind.DISCOVERY || commands.cccdInFlight || (commands.writeInFlight && commands.expectedWrite != null)) {
        armBondWatchdog()
        return
    }
    val attributable = deviceCommands.commandChannelReady
    val gaveUp = linkController.recordBondBounce(attributable = attributable)
    if (!attributable && linkController.shouldStopBouncingWithoutCommandChannel()) {
        log("Service discovery still had not returned after " +
            "${linkController.bondUnattributableBounces} bounces — standing the watchdog down for " +
            "the rest of this link instead of bouncing again. Auto-reconnect is NOT paused: nothing " +
            "here is evidence about pairing, and the link is left up in case live HR is still " +
            "arriving on it. " + bondWatchdogContext())
        cancelBondWatchdog()
        return
    }
    link.intentionalDisconnect = false
    if (gaveUp) {
        log("Bond handshake never completed after ${linkController.bondAttributableBounces} escalating " +
            "tries (${linkController.bondConsecutiveBounces} link bounces in total, the rest before " +
            "the command channel existed) " + bondWatchdogContext() +
            " — pausing auto-reconnect and surfacing the re-pair guide (#971)")
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            projection._state.update {
                it.copy(
                    reconnectGuide = """
                Your strap connects but never finishes pairing with NOOP. This is almost always a stale Bluetooth pairing, usually after a WHOOP firmware update, or the official WHOOP app holding the strap. NOOP works fine once it's re-paired:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent(),
                )
            }
        }
    } else {
        log(
            if (attributable) {
                "Bond handshake stuck for ${linkController.currentBondWindowMs() / 1000}s — bouncing " +
                    "link to retry (attempt ${linkController.bondConsecutiveBounces}, #50/#971) " +
                    bondWatchdogContext()
            } else {
                "Service discovery had not returned after " +
                    "${linkController.currentBondWindowMs() / 1000}s — bouncing link to retry (attempt " +
                    "${linkController.bondConsecutiveBounces}, #50/#971). NOT counted toward the " +
                    "re-pair give-up: nothing was discovered and no handshake was written, so this says " +
                    "nothing about whether the strap will bond. Usually a weak link — check the RSSI " +
                    "and the MTU settle time above. " + bondWatchdogContext()
            },
        )
        if (link.connectedFamily == DeviceFamily.WHOOP5 && !link.didBond && commands.writeInFlight &&
            linkController.bondAttributableBounces >= 2 && projection._state.value.reconnectGuide == null
        ) {
            log("WHOOP 5/MG: CLIENT_HELLO never acknowledged across ${linkController.bondAttributableBounces} silent bounces — surfacing the re-pair guide early (#1095)")
            projection._state.update {
                it.copy(
                    reconnectGuide = """
                Your WHOOP 5.0/MG connects and reads battery, but never finishes pairing with NOOP, so no health data comes through. This is almost always the official WHOOP app still holding the strap (a 5.0 pairs with one phone at a time), or a stale Bluetooth pairing:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent(),
                )
            }
        }
    }
    noteLocalTeardown("bondWatchdog")
    try {
        link.gatt?.disconnect()
    } catch (t: Throwable) {
        log("bond watchdog bounce: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
        teardownAfterGattFailure()
    }
}

internal fun WhoopClientAssembly.armBondWatchdog() {
    handler.removeCallbacks(link.bondWatchdogRunnable)
    handler.postDelayed(link.bondWatchdogRunnable, linkController.currentBondWindowMs())
}

internal fun WhoopClientAssembly.cancelBondWatchdog() {
    handler.removeCallbacks(link.bondWatchdogRunnable)
}

internal fun WhoopClientAssembly.noteGenuineBond(address: String?) {
    if (address != null) link.lastBondedAddress = address
    link.pinnedBondRefusals = 0
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.noteBondRefusalIfPinned(failedAddress: String?, status: Int) {
    if (!isInsufficientAuthStatus(status) || link.didBond) return
    val pinned = target.preferredAddress ?: return
    if (failedAddress == null || !failedAddress.equals(pinned, ignoreCase = true)) return
    link.pinnedBondRefusals++
    log("Multi-WHOOP: pinned strap $pinned refused the encrypted bond (${gattStatusLabel(status)}, refusal ${link.pinnedBondRefusals}/$PIN_BOND_REFUSAL_LIMIT)")
    val working = link.lastBondedAddress
    if (link.pinnedBondRefusals >= PIN_BOND_REFUSAL_LIMIT && working != null && !working.equals(pinned, ignoreCase = true)) {
        readoptWorkingStrap(working = working, awayFrom = pinned)
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.readoptWorkingStrap(working: String, awayFrom: String) {
    log("Multi-WHOOP: pinned strap $awayFrom unreachable after ${link.pinnedBondRefusals} bond refusals — re-adopting the live strap $working")
    link.pinnedBondRefusals = 0
    target.preferredAddress = null
    link.lastDevice = null
    resetReconnectBackoff()
    link.intentionalDisconnect = false
    noteLocalTeardown("readopt")
    try {
        link.gatt?.disconnect()
    } catch (t: Throwable) {
        log("re-adopt: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
        teardownAfterGattFailure()
    }
}

internal fun WhoopClientAssembly.isInsufficientAuthStatus(status: Int): Boolean =
    status == GATT_INSUFFICIENT_AUTHENTICATION || status == GATT_INSUFFICIENT_ENCRYPTION

internal fun WhoopClientAssembly.noteBondRefusalForPairingHint(
    status: Int,
    failedAddress: String?,
    helloUnacked: Boolean = false,
) {
    val authRefusal = isInsufficientAuthStatus(status)
    if (!countsAsBondRefusal(authRefusal, helloUnacked, link.didBond, link.connectedFamily)) return
    link.bondRefusalStreak++
    if (link.bondGiveUp.gaveUp) {
        log("WHOOP 5/MG: bond still refused during a paused-state probe (streak ${link.bondRefusalStreak}) - the give-up stays latched")
    } else if (link.bondRefusalStreak >= BOND_REFUSAL_HINT_THRESHOLD) {
        if (projection._state.value.pairingHint == null) {
            log("WHOOP 5/MG: encrypted bond refused ${link.bondRefusalStreak} times — surfacing pairing guidance (#78)")
        }
        if (authRefusal) {
            projection._state.update { it.copy(pairingHint = PAIRING_HINT_TEXT, statusNote = PAIRING_HINT_TEXT) }
        }
    }
    if (link.bondGiveUp.recordRefusal(giveUpThresholdFor(authRefusal, link.bondGiveUp.giveUpThreshold))) {
        val opaque = BondRefusalGiveUp.opaqueId(failedAddress ?: "device")
        val suppress = giveUpSuppressesHello(authRefusal)
        if (suppress) {
            runCatching { NoopPrefs.setHelloSuppressed(context, failedAddress, true) }
            log(BondRefusalGiveUp.helloSuppressedEpitaph(link.bondGiveUp.refusals, opaque))
        } else {
            linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
            standingConnectWhilePausedIfDue()
            log(BondRefusalGiveUp.epitaphLine(link.bondGiveUp.refusals, opaque))
        }
        projection._state.update {
            it.copy(
                pairingHint = when {
                    suppress -> BondRefusalGiveUp.helloSuppressedHint()
                    authRefusal -> BondRefusalGiveUp.pausedHint()
                    else -> BondRefusalGiveUp.pausedHintHandshakeUnanswered()
                },
            )
        }
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("bond gaveUp refusals=${link.bondGiveUp.refusals} id=$opaque " +
                if (suppress) "(hello suppressed, staying connected)" else "(auto-reconnect paused)",
                com.noop.testcentre.TestDomain.CONNECTION)
        }
    }
}

internal fun WhoopClientAssembly.clearPairingHint(genuineBond: Boolean = true) {
    link.bondRefusalStreak = 0
    if (pairingHintClearDropsSuppressionLatch(genuineBond)) {
        runCatching { NoopPrefs.setHelloSuppressed(context, link.lastDeviceAddress, false) }
    }
    link.explicitBondGiveUpLogged = false
    link.bondGiveUp.reset()
    linkController.resetBondWatchdog()
    if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
    if (projection._state.value.pairingHint != null) {
        projection._state.update {
            val clearedNote = if (it.statusNote == PAIRING_HINT_TEXT) null else it.statusNote
            it.copy(pairingHint = null, statusNote = clearedNote)
        }
    }
}
