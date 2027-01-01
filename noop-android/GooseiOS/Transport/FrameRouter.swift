import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics
import StrandCore

/// Pure decode→state router. Takes a COMPLETE (already reassembled) frame, decodes it with
/// WhoopProtocol.parseFrame, and updates LiveState. No CoreBluetooth — fully unit-testable.
@MainActor
public final class FrameRouter {
    private let state: LiveState
    /// Called when the strap pushes an EVENT packet (WHOOP's strap-as-clock catch-up signal). The
    /// BLEManager wires this to a rate-limited requestSync(.strap). nil in pure/unit contexts.
    /// #1193: the WHOOP 4.0 strap serial, decoded from the `GET_HELLO_HARVARD` (35) response. A 4.0 has
    /// no DIS serial, so this is its only stable identity — see `Whoop4HelloSerial`. Fires on every hello;
    /// the manager decides whether it is confirmed enough to adopt.
    var onStrapSerial: ((String) -> Void)?

    /// What the strap's clock reads now, as far as it has said. Its events carry its own time.
    var eventSource: () -> String = { "" }
    var strapClockNow: () -> Int? = { nil }

    /// The last word about skin contact on this link. The strap's own live frames carry none, so it is the one its
    /// heart-rate service gave. Nil while it has given none, and then the frame is believed (`SkinContact`).
    var lastSkinContact: () -> StandardHRContact? = { nil }
    var onSyncTrigger: (() -> Void)?
    /// The strap answered one of the wrist alarm's commands (66, 67 or 69), on either family. The frame is intact.
    /// `BleGattTransport` reads it for `GooseWristAlarm`; nil in pure/unit contexts.
    var onAlarmAnswer: ((WhoopCommand, [UInt8]) -> Void)?
    /// The strap says by itself, just now, that its alarm was set (true) or cleared: by Goose, or by another app.
    var onAlarmChanged: ((Bool) -> Void)?

    /// Which family's framing to decode with. Set per connection by BLEManager. WHOOP 5.0/MG frames
    /// use the CRC16/offset-8 envelope; the biometric field decode for puffin is still a stub, so
    /// WHOOP 5 custom frames currently surface only their envelope (live HR/battery come from the
    /// standard 0x2A37/0x2A19 profiles instead).
    var family: DeviceFamily = .whoop4 {
        // #900: a fresh connection is a fresh capture session — re-arm the per-command raw-frame dump so
        // each connect can re-capture the disputed COMMAND_RESPONSE prefix once. `family` is set fresh per
        // connection by BLEManager (connectCore), so this is the per-session reset hook.
        didSet {
            rawDumpedRespCmds.removeAll(); loggedFirmwareGate = nil
            rejectTally = FrameRejectTally(); loggedRejectReasons.removeAll()
            wristSaid = nil
        }
    }

    /// Rejected frames on this connection, per reason, plus the one named counter for the class that
    /// used to pass the gates (payload CRC32 verified, envelope not). Reset per connection alongside the
    /// other per-connection routing state, since that is the unit the readout is about.
    public private(set) var rejectTally = FrameRejectTally()

    /// Reasons already reported on this connection, so the Test Centre line is one per REASON rather
    /// than one per frame: a noisy link rejects continuously, and a per-frame line would bury the
    /// transition that carries the information.
    private var loggedRejectReasons: Set<FrameRejectReason> = []

    /// #900: resp command names (e.g. "GET_BATTERY_LEVEL(26)") whose raw COMMAND_RESPONSE frame has already
    /// been dumped this connection. The provenance dump fires once per command per session so a 4.0's
    /// per-poll battery reads don't flood the strap log. Reset when `family` is set at connect.
    /// #1634: last firmware-gate line logged, so a stable per-connection value is not repeated on every
    /// hello. Cleared alongside the other per-connection routing state.
    private var loggedFirmwareGate: String?

    private var rawDumpedRespCmds: Set<String> = []

    public init(state: LiveState) {
        self.state = state
    }

    /// Handle one complete frame (bytes including 0xAA SOF and the crc32 trailer).
    /// Parse-then-forward shim (#47). Kept so existing callers/tests that pass raw bytes are unchanged;
    /// the live BLE seam now parses ONCE and calls `handle(parsed:frame:)` directly.
    public func handle(frame: [UInt8]) {
        handle(parsed: parseFrame(frame, family: family), frame: frame)
    }

    /// #47: the caller parses the frame ONCE at the BLE seam and threads the result here, so a live
    /// WHOOP4 frame is decoded once instead of 2–3× (router + clock-correlation + collector). `frame` is
    /// still passed for the byte-level sub-decoders below.
    public func handle(parsed: ParsedFrame, frame: [UInt8]) {
        #if DEBUG
        // Guard the "parse once == parse per consumer" invariant in dev/test builds only (assert is stripped
        // from Release): a threading bug (wrong family / stale frame) trips here, never on a user's wrist.
        assert(parsed == parseFrame(frame, family: family),
               "FrameRouter.handle: threaded ParsedFrame != fresh parse (#47 parse-once invariant)")
        #endif
        // ONE gate, the verifier's FULL verdict: header checksum, payload CRC32 and structural length
        // together. This used to be two steps — a parse-succeeded flag, then a separate payload-CRC
        // check — and between them sat the class this change closes: a frame whose payload CRC32 is
        // right while its header checksum or declared length is not. Never let bad bytes drive state.
        guard parsed.ok else {
            noteRejectedFrame(parsed)
            return
        }

        // #987: stamp frame liveness for the Connection readout's "last frame" row. A plain (non-
        // published, see LiveState) Int write, so the raw flood costs no re-renders here.
        state.noteFrameRouted()

        // live perf: only republish when the value actually changed. The type-43 raw flood arrives
        // continuously and repeats the SAME frame type, and each `@Published` write fires
        // `objectWillChange` → a full LiveView.body re-eval (these frames are separate BLE
        // notifications, so SwiftUI can't coalesce them). Guarding collapses a steady flood to one
        // re-eval per genuine change instead of one per frame.
        if state.lastFrameType != parsed.typeName {
            state.lastFrameType = parsed.typeName
        }

        switch parsed.typeName {
        case "REALTIME_DATA", "REALTIME_RAW_DATA":
            // Reject 0 / out-of-range spikes from realtime streams; AppModel medians the rest.
            // Some firmware exposes live BPM only on the R10/R11 raw stream after acknowledging
            // BLE_REALTIME_HR_ON, so the UI can consume it even though persistence still ignores raw43.
            // live perf: skip the publish when HR is unchanged — the raw flood carries the same HR
            // byte across many frames, so an unguarded write re-renders the whole console for nothing.
            // `hear` does that, and keeps the time of each one.
            // Without skin there is no heart rate and no beat.
            let contact = lastSkinContact()
            if let hr = parsed.parsed["heart_rate"]?.intValue, StandardHRMapping.isHeartRate(hr, contact: contact) { state.hear(hr) }
            // The realtime stream usually reports rr_count=0; only update R-R when this frame
            // actually carries intervals, so we don't wipe R-R sourced from the 0x2A37 profile.
            // setRRIntervals also feeds the Live console's rolling rrRecent buffer.
            if let rr = parsed.parsed["rr_intervals"]?.intArrayValue, !rr.isEmpty, SkinContact(contact).hasHeart {
                state.setRRIntervals(rr)
            }

        case "COMMAND_RESPONSE":
            if let pct = parsed.parsed["battery_pct"]?.doubleValue {
                state.setBattery(pct)
            }
            // #592: GET_EXTENDED_BATTERY_INFO / GET_BATTERY_LEVEL responses may carry pack voltage.
            if let mv = parsed.parsed["battery_mV"]?.intValue {
                state.batteryMv = mv
            }
            // Firmware version from the connect handshake: WHOOP 4.0 decodes `fw_harvard`
            // (REPORT_VERSION_INFO), WHOOP 5/MG decodes `fw_version` (GET_HELLO). Take whichever the
            // decoder produced; one branch covers both families. It's stable for the connection, so
            // only republish on a real change. Surfaced on the Devices card.
            if let fw = parsed.parsed["fw_version"]?.stringValue ?? parsed.parsed["fw_harvard"]?.stringValue,
               state.strapFirmware != fw {
                state.strapFirmware = fw
                // Persist so the debug export can name the firmware offline (state clears on disconnect).
                UserDefaults.standard.set(fw, forKey: "noop.lastFirmware")
            }

            // #1634: the 5/MG hello decoded no firmware. The guards fail closed by design, so this is the
            // only place that can say WHY - a different generation byte vs a MOVED offset. Logged once per
            // connection (the value is stable), so a capture from an undecoded strap carries the evidence.
            if let gate = parsed.parsed["fw_gate"]?.stringValue, loggedFirmwareGate != gate {
                loggedFirmwareGate = gate
                state.append(log: gate, domain: .connection)
            }
            // Advertising-name replies (WHOOP 4.0 / Harvard). GET (cmd 76) carries the current name in
            // its payload; SET (cmd 77) carries only a result byte. The schema has no field decode for
            // either, so pull them straight from the frame bytes. The COMMAND_RESPONSE inner is
            // [type,seq,cmd,origin_seq,result,payload…] starting at offset 4, with crc32 at `length`.
            // cmdName carries a "(rawValue)" suffix (Schema.enumName appends it, e.g.
            // "GET_ALARM_TIME(67)"), so match by prefix like every other cmdName consumer in the
            // codebase - never by equality, which is silently dead.
            // Reboot ack (#166): log the COMMAND_RESPONSE result for a user reboot on BOTH families. This is
            // the accept/reject signal — the same one that exposed 5/MG haptics rejection (result=0x03) — so
            // a 5/MG owner's strap log confirms whether the (unverified) puffin reboot frame is accepted
            // (0x00) or rejected. Log-only. A reboot that's accepted may drop the link before/after this ack.
            // POWER_CYCLE_STRAP is matched too: it's the 4.0 reboot probe's candidate B (#235), and its
            // result byte is exactly what tells "opcode rejected (recognized, wrong args)" from "ignored".
            if let cmd = parsed.cmdName, cmd.hasPrefix("REBOOT_STRAP") || cmd.hasPrefix("POWER_CYCLE_STRAP") {
                // bhelm/noop#4: read the result at the FAMILY's offset (4.0 @8, 5/MG @12) and judge it with
                // the family's own polarity. 5/MG's CommandResult table is 1=SUCCESS / 0=FAILURE (BodyLocation
                // Probe, MG vectors), so a raw byte at the fixed 4.0 offset read the inner *type* byte on 5/MG
                // and printed REJECTED on a successful reboot — the Kotlin twin already judged the decoded
                // result name and was correct. 4.0's result-code meaning stays the probe's (unverified) 0=accepted.
                let r = Self.commandResultByte(in: frame, family: family)
                let rhex = r.map { String(format: "0x%02x", UInt8(truncatingIfNeeded: $0)) } ?? "none"
                let accepted = (family == .whoop5) ? (r == 1) : (r == 0)
                let verdict = r == nil ? "no result byte" : (accepted ? "accepted" : "REJECTED")
                state.append(log: "reboot: strap acked result=\(rhex) (\(verdict))")
            }
            // #1823: the clock exchange, on BOTH families. NOOP wrote "clock synced" the instant it queued
            // the writes and never read the answer, so a strap log asserted the clock was set while the
            // readout said 1970/71 — two contradictory lines with nothing to separate them. Same
            // accept/reject shape REBOOT_STRAP already uses: the family's own result offset and polarity
            // (5/MG 1=SUCCESS, 4.0 0=SUCCESS). LOG-ONLY; it never gates behaviour.
            if let cmd = parsed.cmdName, cmd.hasPrefix("SET_CLOCK") || cmd.hasPrefix("GET_CLOCK") {
                // NO accept/reject verdict here, on EITHER family, and that is deliberate.
                //
                // 4.0's 0=accepted is the reboot probe's own explicitly UNVERIFIED reading. And on 5/MG
                // the result byte may not exist at all for this command: the captured-frame fixture builds
                // a puffin COMMAND_RESPONSE as [36, seq, cmd] + payload at offset 8, so @11 is already
                // PAYLOAD and the @12 that `commandResultByte` reads is a payload byte, not a result code.
                // REBOOT_STRAP's use of it was validated against reboot's own frames; nothing establishes
                // it for the clock.
                //
                // Inventing a verdict from that is precisely the fault this line was added to fix - the
                // old "clock synced" log asserted an outcome nobody had checked. So quote the evidence
                // and let a maintainer decode it: the byte at the family's result offset, and the WHOLE
                // frame (#900's format), uncapped. A truncated clock frame answers nothing, and the full
                // frame is what makes a wrong offset assumption visible instead of silently misleading.
                let r = Self.commandResultByte(in: frame, family: family)
                let rhex = r.map { String(format: "0x%02x", UInt8(truncatingIfNeeded: $0)) } ?? "none"
                state.append(log: "clock: \(cmd) reply byte@resultOffset=\(rhex) "
                                + "frame=\(Self.fullFrameHex(frame))",
                             domain: .connection)
            }
            if family == .whoop4, let cmd = parsed.cmdName {
                if cmd.hasPrefix("TOGGLE_GENERIC_HR_PROFILE") {
                    // #2400: this is evidence that the strap answered opcode 14, not a read-back of the
                    // advertising state. Preserve the raw result byte + frame so another firmware's
                    // response can be compared without turning an acknowledgement into a false verdict.
                    let r = Self.commandResultByte(in: frame, family: family)
                    let rhex = r.map { String(format: "0x%02x", UInt8(truncatingIfNeeded: $0)) } ?? "none"
                    state.append(log: "Broadcast HR: WHOOP 4 command response received "
                                 + "resultByte=\(rhex), effect not confirmed "
                                 + "frame=\(Self.fullFrameHex(frame))")
                } else if cmd.hasPrefix("GET_ADVERTISING_NAME_HARVARD") {
                    if let name = Self.advertisingName(in: frame), !name.isEmpty {
                        state.advertisingName = name
                    }
                } else if cmd.hasPrefix("SET_ADVERTISING_NAME_HARVARD") {
                    state.renameStatus = Self.renameAck(for: Self.commandResultByte(in: frame))
                } else if cmd.hasPrefix("GET_ALARM_TIME") {
                    // Log only: `StrapAlarm` reads what it says, from `onAlarmAnswer` below. The raw bytes stand here because the
                    // 4.0 layout is undocumented (#34).
                    state.append(log: "Alarm: strap answered the readback [raw \(Self.commandResponsePayloadHex(in: frame) ?? "empty")]")
                } else if cmd.hasPrefix("SET_ALARM_TIME") {
                    // #34 (issue comment 2026-07-12): the strap's OWN answer to the arm we just sent — the
                    // accept/reject datum that was previously thrown away. The send only proves that the app
                    // transmitted the frame; if the firmware drops it, the GET_ALARM_TIME readback reads back
                    // epoch 0 (the exact signature in this report). Logging the raw result byte lets a future
                    // report distinguish a strap that accepted the arm from one that rejected it. LOG-ONLY,
                    // never gates behaviour. The WHOOP 4.0 result-code meaning is UNVERIFIED (the 5/MG puffin
                    // table is 0=FAILURE 1=SUCCESS 2=PENDING 3=UNSUPPORTED, but the 4.0 reboot probe assumed
                    // 0=accepted), so this claims NO verdict — it surfaces the byte, nothing more.
                    let r = Self.commandResultByte(in: frame)
                    let rhex = r.map { String(format: "0x%02x", UInt8(truncatingIfNeeded: $0)) } ?? "none"
                    state.append(log: "Alarm: strap answered the arm (SET_ALARM_TIME) with result=\(rhex) — log-only, 4.0 result-code meaning unverified")
                } else if cmd.hasPrefix("GET_HELLO_HARVARD") {
                    // #1303: capture aid for WHOOP-4.0 stable-serial identity. The strap serial lives in this
                    // GET_HELLO_HARVARD (cmd 35) response. This used to dump the payload RAW, which answered
                    // the question — the serial is the 9-char alnum run at offset 14 — but a captured 4.0
                    // response is 131 bytes carrying TWO alnum runs, and the second (offset 24, 54 chars) is
                    // the device key. Reporters attach strap logs to public issues, and Test Centre is
                    // normally enabled BECAUSE they were asked for one, so the gate below selects for the
                    // logs most likely to be shared rather than the least.
                    //
                    // The structural probe answers the same question without that: it reports every printable
                    // run by offset and length, and quotes only alnum runs 6...20 chars. The serial (9) is
                    // still shown; the key (54) falls outside and is withheld by the probe rather than by
                    // this caller, so the rule cannot be got wrong here. `knownNameOffset: -1` because 16 is
                    // the 5/MG device-name offset and means nothing in a cmd-35 payload — passing it would
                    // mislabel whatever run happened to start there. Log-only; decodes/persists nothing.
                    let helloPay = Self.commandResponsePayload(in: frame) ?? []
                    // #1193: the identity read is UNGATED, unlike the probe below it. Adoption has to
                    // work for every 4.0 user, and Test Centre is off for almost all of them — gating it
                    // would ship a stable id only to the people already debugging. The decoder reads a
                    // fixed 9-byte window and can never reach the device key beside it, so nothing here
                    // widens what an ordinary session touches.
                    if let serial = Whoop4HelloSerial.decode(payload: helloPay) { onStrapSerial?(serial) }
                }
            }
            let cmdOffset = family == .whoop5 ? 10 : 6
            if frame.count > cmdOffset, let command = WhoopCommand(rawValue: frame[cmdOffset]),
               [.setAlarmTime, .getAlarmTime, .disableAlarm].contains(command) {
                onAlarmAnswer?(command, frame)
            }
            // #900: surface a non-SUCCESS COMMAND_RESPONSE on BOTH families (a result=UNSUPPORTED here is how
            // the MG haptics rejection #48 would show), and — the key part — annotate a reply that DELIVERED
            // ITS VALUE rather than reporting a bare failure. The 4.0 GET_BATTERY_LEVEL replies on record carry
            // a zeroed [seq][result] prefix, so a battery read that returned a good percentage logs as
            // "FAILURE(0)"; a failure line next to a gauge reading 42% is the artefact that gets quoted as a
            // fault that isn't there — that is how #900 started. The line still prints (hiding it would hide the
            // anomaly), it just no longer reads as a failure. Twin of the Kotlin WhoopBleClient annotation (#923).
            if let result = parsed.parsed["result"]?.stringValue, !result.hasPrefix("SUCCESS") {
                let cmdName = parsed.cmdName ?? "?"
                let note: String
                if let pct = parsed.parsed["battery_pct"]?.doubleValue {
                    note = " (the reply still carried a value: battery \(String(format: "%.1f", pct))%"
                         + " — the result byte on this reply is not established, see #900)"
                } else {
                    note = ""
                }
                state.append(log: "Command response: \(cmdName) → \(result)\(note)")
                // #900: dump the FULL raw frame once per command per connection, so a normal (shareable)
                // strap-log export carries the disputed [seq][result] prefix bytes with known provenance — the
                // one capture the issue is blocked on. Full frame (not the post-prefix payload, which hides
                // those very bytes); matches the GET_DATA_RANGE raw-frame line (#451) and the format #900's
                // fixtures are quoted in. Rate-limited: a 4.0 hits this branch on every battery poll.
                // …with ONE command held back, DEFENSIVELY. A WHOOP 4.0 `GET_HELLO_HARVARD(35)` response is
                // 131 bytes whose body carries the strap's DEVICE KEY (the 54-char alnum run at offset 24,
                // beside the serial at 14), and this dump is ungated — "normal (shareable)" is the point of
                // it. On the captures on record cmd 35 answers SUCCESS, so it does not reach this branch at
                // all today; the skip is not fixing an observed leak. It exists because the branch's own
                // premise is that a 4.0 misreports its result: the documented zeroed-[seq][result] artefact
                // is exactly why GET_BATTERY_LEVEL lands here while carrying a good value, and nothing makes
                // cmd 35 immune to the same artefact on another firmware. One command whose body is a secret
                // is the one #900 can spare — it needs the PREFIX provenance, which every other command
                // reaching here supplies. Cmd 35's content stays covered, structurally and with the key
                // withheld, by the HelloIdentityProbe line above. Twin of the Android skip.
                // The 5/MG hello has the same privacy requirement for its session token.
                if !rawDumpedRespCmds.contains(cmdName), !cmdName.hasPrefix("GET_HELLO") {
                    rawDumpedRespCmds.insert(cmdName)
                    state.append(log: "  raw frame (#900 — [seq][result] provenance): \(Self.fullFrameHex(frame))")
                }
            }

        case "CONSOLE_LOGS":
            // The 5/MG strap narrates its own sync engine here — "BLE: PullStats: Data: N, Events: N…",
            // "History burst success. Trim: 0x…", "Historical Dump Complete". Android has mirrored this
            // into the strap log since #78 and calls it gold for protocol research; this side decoded the
            // text and then dropped it on the floor, so an Apple strap log has never carried a word of it.
            //
            // It is worth more than curiosity. `PullStats: Data: 0` is the STRAP stating it sent no
            // records, which is a far stronger answer to a "synced but no data" report (#1683) than NOOP
            // inferring emptiness from its own decode — the difference between the strap saying nothing
            // was there and us saying we found nothing.
            //
            // Capped at 300 characters to match the Kotlin twin exactly; the ring buffer holds 2k lines.
            appendStrapConsole(parsed)

        case "EVENT":
            if let ev = parsed.parsed["event"]?.stringValue {
                // #92: don't surface the live-HR stream toggle (BLE_REALTIME_HR_ON/OFF) in "Last
                // Event" — it's internal plumbing that fires on every connect and just confuses
                // users. Every other event (wrist, double-tap, battery, bonded…) still shows.
                if !ev.hasPrefix("BLE_REALTIME_HR") {
                    state.lastEvent = ev
                }
                // A double-tap is handed on BEFORE the sync kick below, because what it triggers is
                // usually a buzz that says "that registered", and a write that follows the sync
                // request reaches the strap after it. The strap then starts the history transfer
                // first and plays the buzz behind it: in a 16 Sep 2026 gym log the four taps that
                // kicked a sync buzzed 1.0–2.8 s after the strap sensed them, and most of the others
                // in under one. Live only (this path never sees historical replay, which goes through
                // the Backfiller). Event strings are "NAME(rawValue)".
                if ev.hasPrefix("DOUBLE_TAP") {
                    dispatchDoubleTapOnce(eventTimestamp: parsed.parsed["event_timestamp"]?.intValue)
                }
                // Strap-pushed event = "I may have new data" → kick a (rate-limited) sync.
                onSyncTrigger?()
                // Belt-and-suspenders: a BLE_BONDED event confirms the link is bonded.
                // (BLEManager also sets bonded=true when the confirmed write succeeds.)
                if ev.hasPrefix("BLE_BONDED") {
                    state.bonded = true
                }
                // BATTERY_LEVEL events carry the only charging flag the strap reports (wire
                // observation: u8 bit0, ~every 8 min on captured links). Flag only — battery %
                // keeps its family-specific source (#77).
                // The strap also sends events from its history: after a sync that was cut short, frames still arrive that no
                // session takes. Those say how it was, not how it is.
                // An event without a time is of an unknown age, so it does not say how the strap is now.
                // Neither does one that comes before the strap has said what its own clock reads.
                let ago = parsed.parsed["event_timestamp"]?.intValue.flatMap { at in strapClockNow().map { $0 - at } }
                let isNow = ago.map { (0...Self.liveGestureWindowSeconds).contains($0) } ?? false
                if isNow, ev.hasPrefix("BATTERY_LEVEL"),
                   let ch = parsed.parsed["battery_charging"]?.intValue {
                    state.charging = (ch != 0)
                }
                // #592: the same battery event carries pack voltage (mv@21) — surface it on the Devices card.
                if isNow, ev.hasPrefix("BATTERY_LEVEL"), let mv = parsed.parsed["battery_mV"]?.intValue {
                    state.batteryMv = mv
                }
                // The same pushed BATTERY_LEVEL event also carries the real SoC% (soc@17/10, what history
                // already banks) — drive the LIVE battery % from it too, not only from the polled
                // GET_BATTERY_LEVEL command-response. Otherwise a stalled/late poll (or a fresh LiveState
                // after relaunch) blanks the % to "—" while charging — read from THIS same event — keeps
                // updating (the WHOOP 4.0 report). The family-specific
                // #77 concern was the 0x2A19 stub, a different source.
                if ev.hasPrefix("BATTERY_LEVEL"), let ago, ago >= 0, let pct = parsed.parsed["battery_pct"]?.doubleValue {
                    state.setBattery(pct, at: Int(state.arrival.timeIntervalSince1970) - max(0, ago))
                }
                // The strap raises CHARGING_ON(7)/CHARGING_OFF(8) the instant a pack goes on or comes off —
                // flip the pill directly instead of waiting on the ~8-min BATTERY_LEVEL cadence above. Ported
                // from tanarchytan/noop @72ac14d9. Twin of the Kotlin WhoopBleClient handler.
                if isNow, ev.hasPrefix("CHARGING_ON") {
                    state.charging = true
                } else if isNow, ev.hasPrefix("CHARGING_OFF") {
                    state.charging = false
                }
                // #1826: BATTERY_PACK_CONNECTED(21) / BATTERY_PACK_REMOVED(22), declared in the shared
                // schema and handled on neither platform until @Zebsi235 measured them. On a 5/MG they
                // fire on every attach and detach and LEAD the 7/8 edges above, so the pill responds when
                // a pack goes on instead of waiting to catch a later edge. A WHOOP 4.0 never sends them.
                if isNow, ev.hasPrefix("BATTERY_PACK_CONNECTED") {
                    state.charging = true
                } else if isNow, ev.hasPrefix("BATTERY_PACK_REMOVED") {
                    state.charging = false
                    // A detached pack must not leave its last charge sitting on the device card.
                    state.packSocPct = nil
                }
                // The 5/MG pack's own charge. The strap volunteers the full pack record in uncatalogued
                // event 109 every couple of minutes while a pack is attached, so this adds no command,
                // send-allowlist entry, polling, or other wire traffic. Match the event BYTE rather than
                // its rendered "0x6D(109)" label: adding a schema name later must not break the route.
                //
                // `BatteryPackInfo.displayable` is the one shared safety gate for both transports:
                // present, carrying a charge, and inside 0...100. A moved offset therefore yields no
                // reading rather than a confident wrong one. Unlike Android's history path, this router is
                // live-only, so a replayed offload event cannot move live state.
                if family == .whoop5, frame.count > 10,
                   Int(frame[10]) == BatteryPackInfo.packInfoEvent,
                   let info = BatteryPackInfo.decodeEventFrame(frame) {
                    if info.displayable, let soc = info.socPct {
                        // SoC only: pack presence does not prove that current is flowing (#1935).
                        state.packSocPct = soc
                    } else if !info.present {
                        state.packSocPct = nil
                    }
                }
                // The other physical inputs the strap exposes — live only, as above. The double-tap
                // was handled before the sync kick.
                if ev.hasPrefix("WRIST_ON") {
                    handleWrist(on: true, at: parsed.parsed["event_timestamp"]?.intValue, now: strapClockNow(), duringSync: false)
                } else if ev.hasPrefix("WRIST_OFF") {
                    handleWrist(on: false, at: parsed.parsed["event_timestamp"]?.intValue, now: strapClockNow(), duringSync: false)
                } else if ev.hasPrefix("STRAP_DRIVEN_ALARM_EXECUTED") {
                    // Fire observability (#401 close-out): Android has always logged this line
                    // (WhoopBleClient.handleFrame); iOS/macOS silently ran the callback, which is why a
                    // "did it actually buzz?" report could never be settled from a strap log ("log
                    // successes" forensics rule). With the sent line and the readback line (GET_ALARM_TIME)
                    // this makes every future report one-log decidable.
                    state.append(log: "Alarm: strap-driven wake fired (event 57)")
                    // Nothing is sent here: the strap is still buzzing. `GooseWristAlarm` gives it the next
                    // morning two minutes after the alarm's time.
                }
                if isNow { noteAlarmChange(ev, at: parsed.parsed["event_timestamp"]?.intValue) }
            }

        default:
            break
        }
    }

    // MARK: - Advertising-name decode (WHOOP 4.0 / Harvard)

    /// Offset of the inner `[type][seq][cmd][origin_seq][result][payload…]` in a WHOOP 4.0 frame:
    /// SOF(1) + length(2) + crc8(1). Mirrors `WhoopCommand.frame` / `parseFrame`.
    nonisolated private static let whoop4InnerOffset = 4

    /// Extract the advertising name from a GET_ADVERTISING_NAME COMMAND_RESPONSE: printable ASCII from
    /// the payload that follows [type,seq,cmd,origin_seq,result] (payload starts at inner+5), up to the
    /// crc32 trailer at `length`. Mirrors the whoop-rename prototype's `extract_name`. nil if too short.
    static func advertisingName(in frame: [UInt8]) -> String? {
        guard frame.count > 2 else { return nil }
        let length = Int(frame[1]) | (Int(frame[2]) << 8)        // crc32 starts here
        let start = whoop4InnerOffset + 5                        // skip type,seq,cmd,origin_seq,result
        guard length <= frame.count, start < length else { return nil }
        let printable = frame[start..<length].filter { $0 >= 32 && $0 < 127 }
        return String(decoding: printable, as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// The result byte of a COMMAND_RESPONSE: the family's inner offset + 4 ([type,seq,cmd,origin_seq]
    /// then result). WHOOP 4.0's inner starts at offset 4 (result @8); WHOOP 5/MG's starts at 8 (result
    /// @12 — the "+4 shift", Framing/Interpreter). Defaults to `.whoop4` so the WHOOP-4-only callers
    /// (rename, alarm-SET ack) stay untouched; only the both-families reboot ack passes the live family
    /// (bhelm/noop#4 — reading @8 on a 5/MG frame hit the inner type byte, not the result).
    nonisolated static func commandResultByte(in frame: [UInt8], family: DeviceFamily = .whoop4) -> Int? {
        let inner = (family == .whoop5) ? 8 : whoop4InnerOffset
        let idx = inner + 4
        return idx < frame.count ? Int(frame[idx]) : nil
    }

    // MARK: - Alarm-readback decode (WHOOP 4.0, GET_ALARM_TIME cmd 67 - #401 close-out)

    /// The payload of a COMMAND_RESPONSE: the bytes after [type,seq,cmd,origin_seq,result] (payload
    /// starts at inner+5) up to the crc32 trailer at `length`. Same envelope walk as
    /// `advertisingName(in:)`. nil when the frame is too short to carry any payload.
    ///
    /// `family` defaults to `.whoop4` so every existing caller (alarm readback, advertising name, the
    /// cmd-35 dump) is untouched, exactly as `commandResultByte` does — and for the same reason it had
    /// to: the inner starts at 4 on a WHOOP 4.0 and at 8 on a 5/MG, so reading a 5/MG frame at the 4.0
    /// offset returns four bytes of envelope dressed as payload rather than failing visibly.
    nonisolated static func commandResponsePayload(in frame: [UInt8],
                                                   family: DeviceFamily = .whoop4) -> [UInt8]? {
        let lengthOffset = family == .whoop5 ? 2 : 1
        guard frame.count > lengthOffset + 1 else { return nil }
        let declaredLength = Int(frame[lengthOffset]) | (Int(frame[lengthOffset + 1]) << 8)
        let length = family == .whoop5 ? declaredLength + 4 : declaredLength  // CRC32 starts here
        let inner = family == .whoop5 ? 8 : whoop4InnerOffset
        let start = inner + 5                                    // skip type,seq,cmd,origin_seq,result
        guard length <= frame.count, start < length else { return nil }
        return Array(frame[start..<length])
    }

    /// Space-separated lowercase hex of a COMMAND_RESPONSE payload, for the raw-hex diagnostic fallback
    /// when a readback payload doesn't decode. nil when the frame carries no payload.
    /// #1823: takes `family` because `commandResponsePayload` slices at a family-specific inner offset
    /// (5/MG 8, 4.0 its own). This wrapper used to drop the argument and always slice at the 4.0 offset,
    /// so a 5/MG payload came back shifted - the same fixed-offset mistake the REBOOT_STRAP comment
    /// records, and it would have mis-read the clock payload on the family the clock diagnostic is for.
    /// Defaulted to `.whoop4` so the existing WHOOP4-gated alarm caller is unchanged.
    nonisolated static func commandResponsePayloadHex(in frame: [UInt8],
                                                      family: DeviceFamily = .whoop4) -> String? {
        guard let payload = commandResponsePayload(in: frame, family: family), !payload.isEmpty else { return nil }
        return payload.map { String(format: "%02x", $0) }.joined(separator: " ")
    }

    /// #900: the entire frame (0xAA SOF through the crc32 trailer) as contiguous lowercase hex — the
    /// provenance format #900's fixtures are quoted in (e.g. "aa0f00c324141a0000…"). Unlike
    /// `commandResponsePayloadHex`, this keeps the [type,seq,cmd,origin_seq,result] prefix, which is the
    /// exact region #900 needs to inspect. Mirrors the Android `frame.joinToString("") { "%02x" }` dump.
    nonisolated static func fullFrameHex(_ frame: [UInt8]) -> String {
        frame.map { String(format: "%02x", $0) }.joined()
    }

    /// Whether a 5/MG accepted a command: SUCCESS (1), or FAILURE (0) and UNSUPPORTED (3). Nil while it is PENDING (2) or
    /// says something else. A WHOOP 4.0's codes are not established, so it has no such answer.
    nonisolated static func isAccepted(in frame: [UInt8]) -> Bool? {
        switch commandResultByte(in: frame, family: .whoop5) {
        case 1: return true
        case 0, 3: return false
        default: return nil
        }
    }

    /// Human-readable ack for a SET_ADVERTISING_NAME result byte (same codes as the prototype:
    /// 0 Failure, 1 Success, 2 Pending, 3 Unsupported).
    static func renameAck(for result: Int?) -> String {
        switch result {
        case 1:  return "Renamed, your strap reboots to apply the new name."
        case 0:  return "The strap rejected the rename (failure)."
        case 2:  return "Rename pending…"
        case 3:  return "This strap firmware doesn't support renaming."
        default: return "Rename sent - re-scan to confirm the new name."
        }
    }

    /// Live-gesture freshness window (s). A DOUBLE_TAP / WRIST_ON / WRIST_OFF fires its live handler only
    /// if its event_timestamp is within this of `now` — so a *replayed historical* gesture during a
    /// backfill offload (old ts) is ignored, but a real-time one fires even mid-sync.
    static let liveGestureWindowSeconds = 45

    /// How far back a DOUBLE_TAP arriving through a sync still earns a log line. Ten minutes covers a
    /// gym session's syncs; anything older is ordinary history being offloaded, and stays silent.
    static let lateGestureLogSeconds = 600

    /// Parse an EVENT frame and fire ONLY the live physical-gesture handlers (double-tap / wrist) iff the
    /// event is recent. Called for offload frames during backfill — where `handle(frame:)` is skipped —
    /// so a real-time gesture still works mid-offload (#69: the 5/MG offload runs for minutes). `now`
    /// MUST be in the SAME clock domain as event_timestamp (the strap's RTC): the caller passes the
    /// strap's own clock-now (BLEManager.strapClockNow), so the gate is robust to a grossly-stale strap
    /// RTC (fix #72) — a live gesture is ~now in the strap's clock, a historical replay is old in it.
    /// Deliberately does NOT touch lastEvent / sync trigger / bonded / battery — those stay on the normal
    /// handle(frame:) path, so backfill UI behaviour is otherwise unchanged.
    /// Mirror a CONSOLE_LOGS frame's text even during a backfill.
    ///
    /// The strap narrates its sync engine EXACTLY while offloading — "BLE: PullStats: Data: N",
    /// "History burst success. Trim: 0x…", "Historical Dump Complete" — and offload frames are routed
    /// straight to the Backfiller, bypassing `handle` entirely. So the `case "CONSOLE_LOGS"` there only
    /// ever sees the rare console frame that arrives outside a sync, which is not the one worth having.
    /// This is the same carve-out `dispatchLiveGestureIfFresh` makes for a live gesture mid-offload.
    ///
    /// Same cheap pre-check as that method: a single type-byte compare skips the CRC + FieldBuilder
    /// decode for the thousands of type-47 records a sync produces, so the cost on the offload path is a
    /// byte compare per frame. Family-aware (WHOOP4 type @[4], 5/MG @[8]).
    func mirrorStrapConsoleIfPresent(frame: [UInt8]) {
        guard frameTypeName(frame, family: family) == "CONSOLE_LOGS" else { return }
        let parsed = parseFrame(frame, family: family)
        // The full verdict, in one step — the frame is parsed right here, so `ok` already covers the
        // payload CRC32 the second condition used to check separately.
        guard parsed.ok else { return }
        appendStrapConsole(parsed)
    }

    /// Count one rejected frame and say something about it exactly once (D3).
    ///
    /// Two different visibility rules, on purpose:
    ///
    /// - The class where the payload CRC32 VERIFIED while the envelope did not is announced always-on,
    ///   at its first sighting. It is the class that passed every gate before this change, it is what
    ///   the hardware run's abort criterion reads, and it costs nothing on a link where it never
    ///   happens — which is the whole point of leaving rare-event evidence unconditional.
    /// - The ordinary per-connection detail sits behind the Test Centre's Connection domain, one line
    ///   per REASON. A resync after a lost notification rejects frames routinely and always has; a line
    ///   per frame would be noise, and the general per-reason counter is explicitly NOT the abort signal.
    ///
    /// Each line reports only what the parse result observed: the reason the verifier gave, and the
    /// packet type the decoder actually read (a rejected frame keeps it).
    private func noteRejectedFrame(_ parsed: ParsedFrame) {
        let hadAdmittedClass = rejectTally.payloadCRCOKButEnvelopeRejected > 0
        let reason = rejectTally.note(parsed)
        if !hadAdmittedClass && rejectTally.payloadCRCOKButEnvelopeRejected > 0 {
            state.append(log: "Frame rejected while its payload CRC32 verified "
                         + "(reason=\(reason.rawValue), type=\(parsed.typeName), \(parsed.lenBytes) bytes) "
                         + "— the frame class that reached live state before the integrity gate.")
        }
    }

    /// Count an OFFLOAD frame's verdict on this connection (D3).
    ///
    /// The BLE seam routes a replayed history frame straight to the Backfiller, so `handle(parsed:frame:)`
    /// — the only caller of `noteRejectedFrame` — never sees it. Without this the tally, and with it the
    /// ONE counter the hardware run's abort criterion is read from, stays at zero during exactly the
    /// traffic in which a wrongly-emptied and then acked section is a permanent loss. The verdict is
    /// formed once at the seam and handed over here; nothing is parsed twice.
    ///
    /// The line reports only what the verifier observed. There is no packet type in it because nothing
    /// decoded one on this path — naming the offload is what this evidence can attribute.
    func noteOffloadFrameVerdict(_ check: FrameCheck) {
        let hadAdmittedClass = rejectTally.payloadCRCOKButEnvelopeRejected > 0
        let reason = rejectTally.note(check)
        guard reason != .none else { return }
        if !hadAdmittedClass && rejectTally.payloadCRCOKButEnvelopeRejected > 0 {
            state.append(log: "Frame rejected while its payload CRC32 verified "
                         + "(reason=\(reason.rawValue), during a history offload) "
                         + "— the frame class that reached live state before the integrity gate.")
        }
    }

    /// Fold the reassembler's monotonic below-minimum drop count into this connection's tally, so a byte
    /// run dropped before any parser saw it still shows up as a rejection with the reason
    /// "belowMinimumLength" instead of vanishing. Idempotent — only the growth since the last call is
    /// added, so the BLE seam can call it after every notification.
    func noteReassemblerDrops(_ monotonicTotal: Int) {
        rejectTally.absorbReassemblerDrops(monotonicTotal)
    }

    /// The same fold for the reassembler's header-checksum drops, which are a DIFFERENT event: a floor
    /// drop is a malformed frame, this is a read cursor that was not on a frame boundary at all.
    func noteReassemblerHeaderDrops(_ monotonicTotal: Int) {
        rejectTally.absorbReassemblerHeaderDrops(monotonicTotal)
    }

    /// The one place the strap's own narration reaches the log, so the live and offload paths cannot
    /// drift in what they emit. Capped at 300 characters to match the Kotlin twin exactly.
    private func appendStrapConsole(_ parsed: ParsedFrame) {
        guard parsed.typeName == "CONSOLE_LOGS",
              let txt = parsed.parsed["log"]?.stringValue, !txt.isEmpty else { return }
        state.append(log: "strap: \(String(txt.prefix(300)))")
    }

    /// Without the strap's time, `now` is nil and nothing is known to be live.
    func dispatchLiveGestureIfFresh(frame: [UInt8], now: Int?) {
        // #47: this fires for EVERY frame on the OFFLOAD path (thousands of type-47 records over a
        // multi-minute sync) purely to catch a rare EVENT gesture. Cheap type-only pre-check skips the full
        // CRC + FieldBuilder decode for non-EVENT frames — byte-identical: an EVENT frame still gets the
        // full parse + CRC guard below; a non-EVENT frame was discarded at the `typeName == "EVENT"` guard
        // anyway. Family-aware (WHOOP4 type @[4], 5/MG @[8]).
        guard let now, frameTypeName(frame, family: family) == "EVENT" else { return }
        let parsed = parseFrame(frame, family: family)
        // Same single gate as `handle`: a gesture changes worn state, so it may only come from an
        // intact frame. `frameTypeName` is a type PEEK and says nothing about integrity.
        guard parsed.ok else { return }
        guard parsed.typeName == "EVENT", let ev = parsed.parsed["event"]?.stringValue else { return }
        guard let ts = parsed.parsed["event_timestamp"]?.intValue, ts > 0 else { return }   // fail closed
        let age = now - ts
        guard abs(age) <= FrameRouter.liveGestureWindowSeconds else {
            // A recent double-tap reaching us through a sync gets a line, so a tap reported as "did not
            // register" can be checked: a live dispatch leaves "Double-tap → …" at that moment, and a
            // tap that only ever came through a sync leaves just this. It asserts only the delivery seen.
            if ev.hasPrefix("DOUBLE_TAP"), age > 0, age <= FrameRouter.lateGestureLogSeconds {
                state.append(log: GooseHost.stamped(
                    "Double-tap (strap time \(ts)) arrived \(age) s late during a sync; "
                    + "not acted on (live window \(FrameRouter.liveGestureWindowSeconds) s)"))
            }
            return
        }
        if ev.hasPrefix("DOUBLE_TAP") {
            dispatchDoubleTapOnce(eventTimestamp: ts)
        } else if ev.hasPrefix("WRIST_ON") {
            handleWrist(on: true, at: ts, now: now, duringSync: true)
        } else if ev.hasPrefix("WRIST_OFF") {
            handleWrist(on: false, at: ts, now: now, duringSync: true)
        } else {
            noteAlarmChange(ev, at: ts)
        }
    }

    /// Events 56 and 59. The strap says each one live, and once more from its history, so the same one is told once.
    private var alarmChangeSaid: (event: String, at: Int)?

    private func noteAlarmChange(_ event: String, at ts: Int?) {
        let isSet = event.hasPrefix("STRAP_DRIVEN_ALARM_SET")
        guard let ts, isSet || event.hasPrefix("STRAP_DRIVEN_ALARM_DISABLED"),
              alarmChangeSaid?.event != event || alarmChangeSaid?.at != ts else { return }
        alarmChangeSaid = (event, ts)
        state.append(log: "Alarm: the strap says that its alarm was \(isSet ? "set" : "cleared")")
        onAlarmChanged?(isSet)
    }

    /// The newest word of the strap about the wrist on this link, by the strap's own clock.
    private var wristSaid: (on: Bool, at: Int)?

    /// Whether a word about the wrist says how it is now. The strap says each one live, and once more from its history. That
    /// second one is no news, and it may be older than what the strap has said since. Without the strap's time nobody can tell,
    /// and it is taken.
    private func isNews(on: Bool, at ts: Int, now: Int, duringSync: Bool) -> Bool {
        guard now - ts <= Self.liveGestureWindowSeconds else { return false }
        // A clock that was set back since leaves the last one ahead of all that comes.
        guard let last = wristSaid, last.at <= now + Self.liveGestureWindowSeconds else { return true }
        return ts > last.at || (ts == last.at && on != last.on && !duringSync)
    }

    /// A live WRIST_ON / WRIST_OFF, from either route. Each one leaves a line, always on: whether a strap sends them
    /// live decides how soon the Live HR banner can show the dash — a WHOOP 5.0 does, about two seconds after it
    /// leaves the wrist (a tester's log, 24 Sep 2026, read from the silence that followed, since nothing named them).
    private func handleWrist(on: Bool, at ts: Int?, now: Int?, duringSync: Bool) {
        if let ts {
            if let now, !isNews(on: on, at: ts, now: now, duringSync: duringSync) {
                state.append(log: GooseHost.stamped("Strap: \(on ? "WRIST_ON" : "WRIST_OFF") (strap time \(ts)) is not new; nothing changed"))
                return
            }
            wristSaid = (on, ts)
        }
        let changes = state.worn != on
        state.append(log: GooseHost.stamped("Strap: \(on ? "WRIST_ON" : "WRIST_OFF")"
                                           + (duringSync ? " during a sync" : "")
                                           + (changes && !on ? "; live heart rate cleared" : "")))
        guard changes else { return }
        state.worn = on
        if !on { state.clearLiveHeartRate() }   // nothing shown may outlive the strap leaving the wrist
        state.onWristChange?(on)
    }

    // MARK: - Double-tap de-duplication

    /// `event_timestamp`s of the DOUBLE_TAPs recently handed to the app.
    ///
    /// ONE physical gesture can reach us TWICE. It arrives live through `handle(frame:)`, and then
    /// again when the strap offloads its banked event log — `dispatchLiveGestureIfFresh` runs over
    /// every offload frame and accepts any event whose timestamp is within
    /// `liveGestureWindowSeconds` (45 s) of now, which a gesture from moments ago obviously is.
    ///
    /// `AppModel.handleDoubleTap`'s 1.2 s debounce cannot catch that: the replay can land many
    /// seconds after the tap, by which time the debounce has long expired. The result is a phantom
    /// second gesture — and with the Lift Log claiming the double-tap, a phantom gesture silently
    /// advances the session and costs a logged set.
    ///
    /// The event's OWN timestamp is what distinguishes the two cases: one gesture replayed carries
    /// one timestamp, while two genuine taps carry two. Nil fails OPEN (dispatch), because a real
    /// gesture must never be swallowed by a missing field.
    ///
    /// A SET, not a single slot. Remembering only the last dispatched timestamp suppresses a replay
    /// solely when the replayed event is the most recent one dispatched, and a real offload does not
    /// oblige. Interleave two taps and each replay looks new again:
    ///
    ///     tap A live -> last = A
    ///     tap B live -> last = B
    ///     replay A   -> A != B, dispatches
    ///     replay B   -> B != A, dispatches
    ///
    /// Two phantom advances, and a multi-minute offload that re-walks its banked log repeats the
    /// whole pattern — three taps measured as twelve in `FrameRouterDoubleTapDedupTests`. That is the
    /// failure this de-duplication exists to prevent, surviving inside it.
    ///
    /// BOUNDED two ways, because this lives on the BLE path for the lifetime of a connection: entries
    /// outside `liveGestureWindowSeconds` of the incoming event are dropped (past that, the freshness
    /// guard in `dispatchLiveGestureIfFresh` refuses the replay anyway, so remembering it buys
    /// nothing), and a hard cap covers a strap whose clock jumps rather than advances.
    private var dispatchedDoubleTapEventTs: [WhoopEvent.Identity] = []

    /// Far above any plausible number of double-taps inside a 45-second window; a backstop against a
    /// clock that jumps, not a working limit.
    private static let dispatchedDoubleTapMemory = 32

    private func dispatchDoubleTapOnce(eventTimestamp ts: Int?) {
        if let ts {
            let identity = WhoopEvent.Identity(source: eventSource(), kind: "DOUBLE_TAP", strapSecond: ts)
            guard !dispatchedDoubleTapEventTs.contains(identity) else {
                // Only a gesture actually held back leaves a line, so a tap reported as missing can be
                // told apart from a replay being suppressed.
                state.append(log: GooseHost.stamped(
                    "Double-tap (strap time \(ts)) not dispatched: that event was already handled"))
                return
            }
            // Prune BEFORE appending, so the event just accepted is always the one kept.
            dispatchedDoubleTapEventTs.removeAll {
                abs(ts - $0.strapSecond) > FrameRouter.liveGestureWindowSeconds
            }
            dispatchedDoubleTapEventTs.append(identity)
            if dispatchedDoubleTapEventTs.count > FrameRouter.dispatchedDoubleTapMemory {
                dispatchedDoubleTapEventTs.removeFirst(
                    dispatchedDoubleTapEventTs.count - FrameRouter.dispatchedDoubleTapMemory)
            }
        }
        state.onDoubleTap?()
    }
}
