/// Eligibility at the moment a native destination can actually be shown.
public struct GooseLaunchAdmission: Equatable, Sendable {
    public let generation: UInt64
    public let ready: Bool

    public init(generation: UInt64, live: Bool, consent: Bool, unlocked: Bool, unobstructed: Bool) {
        self.generation = generation
        ready = live && consent && unlocked && unobstructed
    }
}
