import struct StrandAnalytics.GooseInstant
import StrandCore
import StrandAnalytics

// The one strap state and its nine names. The Kotlin twin is `com.noop.biohack.format.GooseStrapState`; the
// `strapState` rows of `Tools/parity_cases/format/goose_formatter.json` hold the two together.

/// The mark in the chip.
public enum GooseStrapMark: String, Hashable, Sendable, CaseIterable {
    case filledGood, filledMiddle, hollowRing, turningRing
}

/// What a tap on the state opens.
public enum GooseStrapTap: String, Hashable, Sendable, CaseIterable {
    case strapPage
    /// Where Bluetooth is turned on.
    case bluetooth
    /// Where permission is given.
    case permission
    case pairing
}

/// What the phone knows about the strap right now.
public struct GooseStrapFacts: Hashable, Sendable {
    public var sample: Bool
    public var paired: Bool
    public var allowed: Bool
    public var bluetoothOn: Bool
    public var linked: Bool
    public var ready: Bool
    /// `nil` when the strap has not said.
    public var worn: Bool?
    public var syncing: Bool
    /// Percent.
    public var battery: Double?

    public init(sample: Bool, paired: Bool, allowed: Bool, bluetoothOn: Bool, linked: Bool, ready: Bool, worn: Bool?,
                syncing: Bool, battery: Double?) {
        self.sample = sample
        self.paired = paired
        self.allowed = allowed
        self.bluetoothOn = bluetoothOn
        self.linked = linked
        self.ready = ready
        self.worn = worn
        self.syncing = syncing
        self.battery = battery
    }
}

public enum GooseStrapState: Hashable, Sendable {
    case connected(battery: Double?)
    case syncing
    case connecting
    /// Also a strap that is being looked for.
    case notConnected
    case offWrist
    case bluetoothOff
    case notAllowed
    case nonePaired
    case sample

    /// Adapter for already captured presentation facts, with no additional wall-clock read.
    public static func resolve(_ facts: GooseStrapFacts) -> GooseStrapState {
        guard let instant = try? GooseInstant(validatingEpochSeconds: 0) else { return .notConnected }
        let owner = StrapLinkSignals.Owner(source: "selected", generation: 0)
        var signals = StrapLinkSignals(owner: owner, observed: owner, at: instant)
        signals.service = facts.allowed ? .available : .permissionRevoked
        signals.radioOn = facts.bluetoothOn || !facts.allowed
        signals.connected = facts.linked
        signals.encryptedBond = facts.ready
        signals.handshakeComplete = facts.ready
        signals.subscriptionsReady = facts.ready
        signals.syncing = facts.syncing
        return resolve(facts, status: StrapOperationalTruth.project(signals, now: instant))
    }

    public static func resolve(_ facts: GooseStrapFacts, status: StrapLinkStatus) -> GooseStrapState {
        if facts.sample { return .sample }
        if !facts.paired { return .nonePaired }
        switch status.state {
        case .revoked: return .notAllowed
        case .radioOff: return .bluetoothOff
        case .disconnected, .deferred: return .notConnected
        default: break
        }
        if facts.worn == false { return .offWrist }
        switch status.state {
        case .ready: return .connected(battery: facts.battery)
        case .syncing: return .syncing
        default: return .connecting
        }
    }

    public var text: String {
        switch self {
        case .connected(let battery):
            if let battery, (0...100).contains(battery) { "Connected \(GooseFormatter.percent(battery).text)" } else { "Connected" }
        case .syncing: "Syncing"
        case .connecting: "Connecting"
        case .notConnected: "Not connected"
        case .offWrist: "Off wrist"
        case .bluetoothOff: "Bluetooth off"
        case .notAllowed: "Bluetooth not allowed"
        case .nonePaired: "No strap paired"
        case .sample: "Sample data"
        }
    }

    public var mark: GooseStrapMark {
        switch self {
        case .connected: .filledGood
        case .syncing, .connecting: .turningRing
        case .notConnected, .nonePaired: .hollowRing
        case .offWrist, .bluetoothOff, .notAllowed, .sample: .filledMiddle
        }
    }

    public var tapOpens: GooseStrapTap {
        switch self {
        case .bluetoothOff: .bluetooth
        case .notAllowed: .permission
        case .nonePaired: .pairing
        default: .strapPage
        }
    }
}
