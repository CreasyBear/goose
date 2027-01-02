/// Inputs already known to the native launch coordinator. Projecting a hold
/// must never require a session, a store probe, or a new database connection.
public enum RecoveryKind: Sendable, Equatable {
    case locked, safeMode, update, crash, restart, journalHold, restoreHold
}

public struct RecoverySnapshot: Sendable, Equatable {
    public let generation: Int64
    public let kind: RecoveryKind
    public let busy: Bool

    public init(generation: Int64, kind: RecoveryKind, busy: Bool = false) {
        self.generation = generation
        self.kind = kind
        self.busy = busy
    }
}

public struct RecoveryRead: Sendable, Equatable {
    public let generation: Int64
    public let kind: RecoveryKind
    public let canRetry, canRestart, nativeHold: Bool

    public static func project(_ snapshot: RecoverySnapshot) -> Self {
        let kind = snapshot.kind
        return Self(generation: snapshot.generation, kind: kind,
                    canRetry: !snapshot.busy && kind == .locked,
                    canRestart: !snapshot.busy && [.restart, .safeMode, .crash].contains(kind),
                    nativeHold: kind == .restoreHold || kind == .journalHold)
    }
}

public struct DataSettingsQuery: Sendable, Equatable {
    /// Apple Health exposes sharing authorization. It does not disclose which reads were denied.
    public enum Sharing: Sendable { case checking, unavailable, notRequested, denied, someAllowed, failed }
    public let generation: UInt64
    public let sample, held, busy: Bool
    public let sharing: Sharing

    public init(generation: UInt64, sample: Bool, held: Bool, busy: Bool = false, sharing: Sharing = .checking) {
        self.generation = generation
        self.sample = sample
        self.held = held
        self.busy = busy
        self.sharing = sharing
    }
}

public typealias DataSettingsRead = DataSettingsProjection

public struct DataSettingsProjection: Sendable, Equatable {
    public let generation: UInt64
    public let restriction: String?
    public let canExport, canRestore, canOpenSettings: Bool
    public let sharingStatus: String

    public static func load(_ request: DataSettingsQuery) async throws -> Self {
        try Task.checkCancellation()
        return project(request)
    }

    public static func project(_ request: DataSettingsQuery) -> Self {
        let restriction: String? = request.sample ? "Not in sample data" :
            request.held ? "Your data is locked. Finish recovery before continuing." : nil
        let ready = restriction == nil && !request.busy
        let status = switch request.sharing {
        case .checking: "Checking"
        case .unavailable: "Unavailable on this install"
        case .notRequested: "Not requested"
        case .denied: "Sharing off in Settings"
        case .someAllowed: "Some sharing allowed"
        case .failed: "Could not check sharing"
        }
        return Self(generation: request.generation, restriction: restriction,
                    canExport: ready, canRestore: ready, canOpenSettings: restriction == nil,
                    sharingStatus: restriction ?? status)
    }
}
