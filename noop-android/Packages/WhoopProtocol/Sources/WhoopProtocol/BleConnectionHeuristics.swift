import Foundation

/// Detects a marginal Bluetooth radio that can't sustain the WHOOP 4 R10/R11 raw realtime stream
/// (#80). On a flaky radio (2016 Mac / OpenCore) the link dies the *instant* NOOP arms that
/// high-bandwidth burst, then the auto-rescan reconnects, re-arms, and dies again — an endless loop.
///
/// The tell is a CONNECTION TIMEOUT that lands shortly after we armed realtime: arm -> die -> rescan ->
/// arm -> die. We don't trip on a single drop (links die for benign reasons), but on >= `tripThreshold`
/// CONSECUTIVE arm-then-quick-timeout cycles. Once tripped, the caller skips arming R10/R11 on the next
/// connect and relies on the independent low-bandwidth 0x2A37 standard HR profile, which NOOP already
/// subscribes — live HR survives on a radio that otherwise couldn't, and even if 0x2A37 stays silent the
/// arm/die loop stops. Pure + value-typed so the decision is unit-testable without a CoreBluetooth seam.
public struct MarginalRadioDetector: Sendable, Equatable {
    /// How many consecutive arm-then-quick-timeout cycles before we fall back to standard-HR-only.
    /// 2 (not 1): one drop is noise; two in a row right after arming is the radio buckling under the burst.
    public let tripThreshold: Int
    /// A timeout only counts as "right after arming" if it lands within this window. A drop minutes into a
    /// healthy session is unrelated to the arm burst and must NOT be blamed on it (that would mis-trip a
    /// good radio whose link merely flaps later).
    public let quickTimeoutWindow: TimeInterval

    public private(set) var consecutiveArmTimeouts = 0
    /// True once we've tripped: the next connect should skip the R10/R11 arm and run standard-HR-only.
    public private(set) var tripped = false

    public init(tripThreshold: Int = 2, quickTimeoutWindow: TimeInterval = 20) {
        self.tripThreshold = tripThreshold
        self.quickTimeoutWindow = quickTimeoutWindow
    }

    /// A connection ended. `wasArmed` = we had armed R10/R11 this connection; `secondsSinceArm` = how long
    /// after arming the link ended (nil if we never armed); `timedOut` = the drop looks like a connection
    /// timeout (vs. an intentional disconnect, a bond reset, etc.). Returns true if THIS event tripped the
    /// fallback (a freshly-crossed threshold), so the caller can log/surface it exactly once.
    public mutating func connectionEnded(wasArmed: Bool, secondsSinceArm: TimeInterval?, timedOut: Bool) -> Bool {
        // Only a timeout that lands within the window after we actually armed the burst is evidence the
        // radio choked on the arm. Anything else (clean session that later flapped, non-timeout error,
        // never armed) breaks the streak — a single healthy spell should clear prior suspicion.
        let armCausedTimeout = wasArmed && timedOut
            && (secondsSinceArm.map { $0 <= quickTimeoutWindow } ?? false)
        guard armCausedTimeout else {
            consecutiveArmTimeouts = 0
            return false
        }
        consecutiveArmTimeouts += 1
        if !tripped && consecutiveArmTimeouts >= tripThreshold {
            tripped = true
            return true        // freshly tripped — caller logs/surfaces once
        }
        return false
    }

    /// Clear all suspicion: a clean session is flowing, or the user explicitly re-requested the full
    /// stream (Live re-open / manual Start HR). Lets a transient radio hiccup recover instead of
    /// permanently pinning the user to standard-HR mode.
    public mutating func reset() {
        consecutiveArmTimeouts = 0
        tripped = false
    }
}

/// Detects a WHOOP 4 "bond-loop" (#617): the strap bonds successfully, then the encrypted link drops
/// ~1s later with a CONNECTION TIMEOUT (`CBError.connectionTimeout`), the auto-rescan reconnects, it
/// bonds again, and dies again — an endless bond->timeout cycle on macOS/iOS that never settles and never
/// tells the user why.
///
/// The tell is a TIMEOUT drop that lands shortly after a GENUINE bond: bond -> die-soon -> rescan -> bond ->
/// die-soon. A bond that survives well past the window is healthy and breaks the streak — links flap for
/// benign reasons minutes in, and a late drop must NOT be blamed on the bond. We don't trip on a single
/// cycle (one quick drop is noise); we trip on >= `tripThreshold` CONSECUTIVE bond-then-quick-timeout
/// cycles. Once tripped, BLEManager surfaces the EXISTING re-pair guide (`state.reconnectGuide`) so the
/// user gets the forget-and-re-pair steps instead of watching a silent loop drain the battery.
///
/// Pure + value-typed so the decision is unit-testable without a CoreBluetooth seam — same shape as
/// `MarginalRadioDetector`.
public struct PostBondTimeoutLoopDetector: Sendable, Equatable {
    /// How many consecutive bond-then-quick-timeout cycles before we surface the re-pair guide.
    /// 2 (not 1): one quick post-bond drop is noise; two in a row is the loop, not a fluke.
    public let tripThreshold: Int
    /// A timeout only counts as "right after bonding" if it lands within this window of the bond. A drop
    /// well into a healthy session is unrelated to bonding and must NOT count (that would mis-trip a good
    /// link that merely flapped later). Generous vs the radio detector's 20s: the loop's signature is a
    /// near-immediate (~1s) drop, but pre-loop links can limp a few seconds before timing out.
    public let quickTimeoutWindow: TimeInterval

    public private(set) var consecutiveBondTimeouts = 0
    /// True once we've tripped: BLEManager has surfaced (or should surface) the re-pair guide.
    public private(set) var tripped = false

    public init(tripThreshold: Int = 2, quickTimeoutWindow: TimeInterval = 8) {
        self.tripThreshold = tripThreshold
        self.quickTimeoutWindow = quickTimeoutWindow
    }

    /// A connection ended. `wasBonded` = the link reached a genuine encrypted bond this connection;
    /// `secondsSinceBond` = how long after bonding the link ended (nil if we never bonded); `timedOut` =
    /// the drop looks like a connection timeout (vs an intentional disconnect, a bond reset, a clean close).
    /// Returns true if THIS event tripped the loop (a freshly-crossed threshold), so the caller can
    /// log/surface the guide exactly once.
    public mutating func connectionEnded(wasBonded: Bool, secondsSinceBond: TimeInterval?, timedOut: Bool) -> Bool {
        // Only a timeout that lands within the window after we actually bonded is evidence of the loop.
        // Anything else (never bonded, non-timeout close, a drop long after a healthy bond) breaks the
        // streak — a single healthy spell should clear prior suspicion.
        let bondThenQuickTimeout = wasBonded && timedOut
            && (secondsSinceBond.map { $0 <= quickTimeoutWindow } ?? false)
        guard bondThenQuickTimeout else {
            consecutiveBondTimeouts = 0
            return false
        }
        consecutiveBondTimeouts += 1
        if !tripped && consecutiveBondTimeouts >= tripThreshold {
            tripped = true
            return true        // freshly tripped — caller surfaces the re-pair guide once
        }
        return false
    }

    /// Clear all suspicion: a clean session is flowing, or the user explicitly disconnected. Lets a
    /// transient bond hiccup recover instead of permanently flagging the link as bond-looping.
    public mutating func reset() {
        consecutiveBondTimeouts = 0
        tripped = false
    }
}

/// #747 / #750: decides when a strap that keeps REFUSING the encrypted bond ("Encryption/Authentication is
/// insufficient", no genuine bond in between) has refused enough times that hammering it further is
/// pointless. Two responsibilities, both pure so they're unit-testable without a CoreBluetooth seam:
///
///  - #747 PAUSE: after `giveUpThreshold` consecutive refusals the auto-reconnect should STOP re-kicking
///    (it can't bond without the user freeing the strap / re-pairing), so the caller pauses the rescan and
///    surfaces an honest hint instead of looping forever and draining the battery.
///  - #750 EPITAPH: at the same moment, emit ONE summary "epitaph" line recording how the bond attempt
///    died (the streak + an opaque, install-local id), so a shared strap log carries the cause without any
///    PII (no MAC, no serial, just the count and a short opaque token).
///
/// The streak accumulates across the reconnect loop (a disconnect does NOT reset it) and is cleared only by
/// a genuine bond or an explicit user reconnect, exactly like BLEManager's existing `bondRefusalStreak`.
public struct BondRefusalGiveUp: Sendable, Equatable {
    /// Consecutive bond refusals before we PAUSE auto-reconnect + write the epitaph. 5 (not 2, where the
    /// pairing HINT already shows): the hint asks the user to act; we give them several reconnect cycles to
    /// do it before we stop hammering. A genuinely held/stale strap reaches 5 within a couple of minutes.
    ///
    /// This is the AUTH-REFUSAL number specifically, and `recordRefusal` takes a per-refusal override for
    /// that reason: an unanswered handshake asks the user for nothing, so waiting five cycles for a decision
    /// they cannot make just buys ~4.8s link drops. See `giveUpThresholdFor`.
    public let giveUpThreshold: Int

    public private(set) var refusals = 0
    /// True once `giveUpThreshold` is reached: auto-reconnect should pause and the epitaph has been (or
    /// should be) written. Stays true until `reset()` so the pause holds across the loop.
    public private(set) var gaveUp = false

    public init(giveUpThreshold: Int = 5) { self.giveUpThreshold = giveUpThreshold }

    /// Record one bond refusal. Returns true if THIS refusal freshly crossed the give-up threshold (so the
    /// caller pauses the reconnect + writes the epitaph exactly once).
    public mutating func recordRefusal(threshold: Int? = nil) -> Bool {
        refusals += 1
        if !gaveUp && refusals >= (threshold ?? giveUpThreshold) {
            gaveUp = true
            return true
        }
        return false
    }

    /// Clear the streak: a genuine bond landed, or the user explicitly reconnected. Re-arms auto-reconnect.
    public mutating func reset() {
        refusals = 0
        gaveUp = false
    }

    /// #750: the one-line bond-refusal EPITAPH. Records the streak + an OPAQUE install-local id only, never
    /// a MAC or serial. `opaqueId` should be a short token derived from the CoreBluetooth-local peripheral
    /// UUID (per-install, not the hardware address), which carries no PII. Pure so a fixture pins it. No
    /// em-dash (project rule). Byte-identical to the Android twin.
    public static func epitaphLine(refusals: Int, opaqueId: String) -> String {
        "Bond epitaph: the strap [\(opaqueId)] refused the encrypted bond \(refusals)x in a row with no successful bond - giving up auto-reconnect to stop hammering it. It is almost certainly held by the official WHOOP app or a stale phone pairing. Free it (close the WHOOP app, put the strap in pairing mode, forget it in Bluetooth settings) then reconnect in NOOP."
    }

    /// #747: the honest user-facing hint shown when auto-reconnect pauses. Tells them WHY it stopped and how
    /// to get going again. Pure; no em-dash. Byte-identical to the Android twin.
    public static func pausedHint() -> String {
        "NOOP stopped retrying because your strap keeps refusing to pair. It is likely still held by the official WHOOP app, or your phone is holding an old pairing. Close the WHOOP app, put the strap in pairing mode (tap until the LEDs flash blue), and if it is listed in your Bluetooth settings choose Forget This Device. Then tap Connect to try again."
    }

    /// #1635: the log epitaph for the SUPPRESSION path.
    ///
    /// Separate from [epitaphLine] because that one asserts a cause ("almost certainly held by the
    /// official WHOOP app") that only an auth refusal supports. Reusing it here would print a confident
    /// explanation for a write that simply vanished.
    ///
    /// Pure. Byte-identical to the Kotlin `BondRefusalGiveUp.helloSuppressedEpitaph`.
    public static func helloSuppressedEpitaph(refusals: Int, opaqueId: String) -> String {
        "Bond epitaph: the strap [\(opaqueId)] never acknowledged the secure handshake \(refusals)x in a row, and the attempt is what drops the link - leaving the handshake off so live heart rate keeps streaming. Tap Connect to try it again."
    }

    /// #1635: the hint shown when the hello is switched off and the link is KEPT.
    ///
    /// Nothing is paused on this branch, so it must not say auto-reconnect stopped. It names what was lost
    /// and what to try, without asserting a cause.
    ///
    /// Pure. Byte-identical to the Kotlin `BondRefusalGiveUp.helloSuppressedHint`.
    public static func helloSuppressedHint() -> String {
        "The secure handshake with your strap never completes, and the attempt itself is what drops the link. NOOP has switched it off for this strap so live heart rate keeps streaming. History sync stays unavailable until it pairs, and so do motion, skin temperature, SpO₂ and respiratory rate, so sleep is staged from heart rate alone. Some straps have paired again after being put in pairing mode. Tap until the LEDs flash blue, then tap Connect."
    }

    /// The paused hint for a bond that failed WITHOUT the strap ever answering (#1635).
    ///
    /// Pure. Byte-identical to the Kotlin `BondRefusalGiveUp.pausedHintHandshakeUnanswered`.
    public static func pausedHintHandshakeUnanswered() -> String {
        "NOOP stopped retrying because the secure handshake with your strap never completes: the strap does not answer, and the link drops a few seconds later. Auto-reconnect is paused so it stops draining both batteries. Tap Connect to try again, and if it keeps happening please share your strap log."
    }

    /// #750: a short OPAQUE token from a CoreBluetooth-local peripheral UUID for the epitaph. The CB UUID is
    /// per-install (NOT the hardware MAC), and we keep only its first 8 hex chars, so the token is stable
    /// within a log but carries no device-identifying PII. Pure + deterministic. Twin of the Android helper.
    public static func opaqueId(fromLocalUUID uuid: String) -> String {
        let hex = uuid.replacingOccurrences(of: "-", with: "").lowercased()
        return String(hex.prefix(8))
    }
}
