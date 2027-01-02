import StrandAnalytics

public struct StrapLinkSignals: Equatable, Sendable {
    public enum Service: Sendable, Equatable { case available, deferred, permissionRevoked }
    public enum Scoring: Sendable, Equatable { case current, backlog, unknown }
    public struct Owner: Sendable, Equatable {
        public let source: String
        public let generation: Int
        public init(source: String, generation: Int) {
            self.source = source
            self.generation = generation
        }
    }
    public let owner: Owner
    public let observed: Owner
    public let at: GooseInstant
    public var radioOn = true
    public var service = Service.available
    public var connected = false
    public var encryptedBond = false
    public var handshakeComplete = false
    public var subscriptionsReady = false
    public var writeQueueWedged = false
    public var ecgStopPending = false
    public var imuStopPending = false
    public var unsettledHistory = false
    public var offloadBlocked = false
    public var syncing = false
    public var scoring = Scoring.current

    public init(owner: Owner, observed: Owner, at: GooseInstant) {
        self.owner = owner
        self.observed = observed
        self.at = at
    }
}

public struct StrapLinkStatus: Equatable, Sendable {
    public enum State: Sendable, Equatable {
        case radioOff, revoked, deferred, disconnected, unbonded, handshake, subscriptions
        case wedged, ecgStop, imuStop, fenced, blocked, backlog, unknown, syncing, ready
    }
    public enum Action: Sendable, Equatable {
        case bluetooth, permissions, resume, reconnect, stopECG, stopIMU, sync, score
    }
    public let state: State
    public let reason: String
    public let action: Action?
}

public enum StrapOperationalTruth {
    /// Only evidence from the selected link, already observed at the read instant, can establish readiness.
    public static func project(_ s: StrapLinkSignals, now: GooseInstant) -> StrapLinkStatus {
        typealias Status = StrapLinkStatus
        if s.owner != s.observed || s.at > now || s.owner.source.isEmpty {
            return Status(state: .disconnected, reason: "Link evidence is stale.", action: .reconnect)
        }
        if !s.radioOn { return Status(state: .radioOff, reason: "Bluetooth is off.", action: .bluetooth) }
        if s.service == .permissionRevoked { return Status(state: .revoked, reason: "Connection permission was revoked.", action: .permissions) }
        if s.service == .deferred { return Status(state: .deferred, reason: "Background connection is paused.", action: .resume) }
        if !s.connected { return Status(state: .disconnected, reason: "Strap is disconnected.", action: .reconnect) }
        if !s.encryptedBond { return Status(state: .unbonded, reason: "Encrypted link is unavailable.", action: .reconnect) }
        if !s.handshakeComplete { return Status(state: .handshake, reason: "Strap handshake is incomplete.", action: .reconnect) }
        if !s.subscriptionsReady { return Status(state: .subscriptions, reason: "Required strap channels are unavailable.", action: .reconnect) }
        if s.writeQueueWedged { return Status(state: .wedged, reason: "A strap write has stalled.", action: .reconnect) }
        if s.ecgStopPending { return Status(state: .ecgStop, reason: "ECG cessation is unconfirmed.", action: .stopECG) }
        if s.imuStopPending { return Status(state: .imuStop, reason: "IMU cessation is unconfirmed.", action: .stopIMU) }
        if s.unsettledHistory { return Status(state: .fenced, reason: "Previous history transfer is unsettled.", action: .reconnect) }
        if s.offloadBlocked && !s.syncing { return Status(state: .blocked, reason: "History offload is blocked.", action: .sync) }
        if s.scoring == .backlog { return Status(state: .backlog, reason: "Synced data awaits scoring.", action: .score) }
        if s.scoring == .unknown { return Status(state: .unknown, reason: "Score freshness is unknown.", action: .score) }
        if s.syncing { return Status(state: .syncing, reason: "History sync is in progress.", action: nil) }
        return Status(state: .ready, reason: "Strap is ready to sync.", action: nil)
    }
}
