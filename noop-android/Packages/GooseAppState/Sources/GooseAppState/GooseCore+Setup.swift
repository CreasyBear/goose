/// Consent is scoped to one displayed version. The native arrival owner supplies its
/// decision and the already-known recovery snapshot. No launch probe belongs here.
public struct SetupQuery: Equatable, Sendable {
    public let generation: Int64
    public let termsVersion: String
    public let consentAccepted, completed, checked: Bool
    public let recovery: RecoverySnapshot?

    public init(generation: Int64, termsVersion: String, consentAccepted: Bool,
                completed: Bool, checked: Bool, recovery: RecoverySnapshot? = nil) {
        self.generation = generation
        self.termsVersion = termsVersion
        self.consentAccepted = consentAccepted
        self.completed = completed
        self.checked = checked
        self.recovery = recovery
    }
}

public enum SetupAction: Sendable { case sample, liveSource, skip, acceptTerms, complete }
public enum SetupDecision: Sendable { case refused, needsConsent, recordConsent, proceed }

public struct SetupRead: Equatable, Sendable {
    public let request: SetupQuery
    public var requiresSetup: Bool { !request.completed || !request.consentAccepted }

    /// A checkbox is only a draft. After recordConsent the host must obtain a
    /// new read with persisted acceptance before dispatching the original action.
    public func decision(_ action: SetupAction, generation: Int64, termsVersion: String) -> SetupDecision {
        guard generation == request.generation, generation >= 0, request.recovery == nil,
              !termsVersion.isEmpty, termsVersion == request.termsVersion else { return .refused }
        switch action {
        case .sample: return .proceed
        case .complete: return request.consentAccepted ? .proceed : .refused
        case .liveSource, .skip:
            guard request.checked else { return .needsConsent }
        case .acceptTerms: break
        }
        return request.consentAccepted ? .proceed : .recordConsent
    }
}

extension GooseAppState {
    public static func setup(_ request: SetupQuery) -> SetupRead { SetupRead(request: request) }
}

extension RecoveryRead {
    /// Recheck the original offer against the native owner's current state at dispatch.
    public func admits(_ current: RecoverySnapshot?) -> Bool {
        guard let current, generation >= 0, !nativeHold, !current.busy,
              generation == current.generation, kind == current.kind else { return false }
        return canRetry || canRestart
    }
}
