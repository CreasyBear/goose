import Foundation
import GooseAppState

/// Plays an hour of measured R-R intervals at their recorded pace. Only recorded beats are ever played: a stretch with
/// no beats for more than 2.5 s is not waited through and not filled in, the cursor steps over it and says so.
enum GooseRRPlayback {
    struct Beat: Equatable, Sendable {
        /// Position in the recorded trace, used by the chart cursor.
        let offsetSec: Double
        /// Elapsed playback time, built from the measured intervals even when timestamps share a second.
        let delaySec: Double
        let skippedSec: Double
    }

    static func schedule(_ trace: MicroNightTrace, from cursor: Double) -> [Beat] {
        guard let start = trace.beats.firstIndex(where: { $0.offsetSec >= cursor }) else { return [] }
        var previousOffset = cursor
        var previousInterval = 0.0
        var runOrigin = 0.0
        var runElapsed = 0.0
        return trace.beats[start...].map { beat in
            let gap = beat.offsetSec - previousOffset
            let skipped = gap > GooseSpacetimeMicroEngine.gapThresholdSec
            // Play the first beat immediately. At each dropout jump the chart cursor to the next run's
            // recorded anchor, with just one measured pulse interval and no wait for the unobserved time.
            runElapsed += previousInterval
            if skipped {
                runOrigin += runElapsed
                runElapsed = 0
            }
            previousOffset = beat.offsetSec
            previousInterval = beat.rrMs / 1_000
            return Beat(offsetSec: beat.offsetSec, delaySec: runOrigin + runElapsed, skippedSec: skipped ? gap : 0)
        }
    }

    /// Replays both traces against the same monotonic origin, each on its own measured interval clock.
    @MainActor
    static func play(
        primary: MicroNightTrace,
        compare: MicroNightTrace?,
        startOffset: Double,
        isPlaying: () -> Bool,
        onBeat: (_ isPrimary: Bool, _ offsetSec: Double) -> Void,
        onSkip: (_ seconds: Double) -> Void
    ) async {
        let current = schedule(primary, from: startOffset)
        guard let end = current.last?.delaySec else { return }
        let prior = compare.map { schedule($0, from: startOffset) } ?? []
        let clock = ContinuousClock()
        let origin = clock.now
        var currentIndex = 0, priorIndex = 0
        while !Task.isCancelled, isPlaying() {
            let a = currentIndex < current.count ? current[currentIndex] : nil
            let b = priorIndex < prior.count ? prior[priorIndex] : nil
            let isPrimary = (a?.delaySec ?? .infinity) <= (b?.delaySec ?? .infinity)
            guard let beat = isPrimary ? a : b, beat.delaySec <= end else { return }
            do {
                try await clock.sleep(until: origin.advanced(by: .seconds(beat.delaySec)))
            } catch {
                return
            }
            guard !Task.isCancelled, isPlaying() else { return }
            if isPrimary {
                if beat.skippedSec > 0 { onSkip(beat.skippedSec) }
                currentIndex += 1
            } else {
                priorIndex += 1
            }
            onBeat(isPrimary, beat.offsetSec)
        }
    }
}

/// What a beat actually produces, from the R-R output mode, the app's own sound and haptics switches, and whether a
/// prior night is being compared. The words under the mode switch are these facts, so they never promise an output
/// that will not happen.
struct GooseRROutput: Equatable, Sendable {
    /// A tap on every beat: soft for the measured night, sharp for a compared one (`GoosePiezoPlayer.phaseBeatHaptic`).
    let haptic: Bool
    /// A piezo tick on every beat when sound is active (`primary` softer/lower, `compare` crisper/higher).
    let sound: Bool
    let caption: String

    init(mode: PhaseOutputMode, soundAllowed: Bool, hapticsAllowed: Bool, comparing: Bool) {
        haptic = mode.hapticsEnabled && hapticsAllowed
        sound = mode.soundEnabled && soundAllowed
        var parts: [String] = []
        if mode.hapticsEnabled {
            if !hapticsAllowed {
                parts.append("Haptics are off in More.")
            } else {
                parts.append(comparing ? "A soft tap on each beat in this trace, a sharp tap on each prior-night beat."
                    : "A tap on each beat in this trace.")
            }
        }
        if mode.soundEnabled {
            if !soundAllowed {
                parts.append("Sound is off in More.")
            } else {
                parts.append(comparing ? "A soft tick on each beat in this trace and a crisp tick on each prior-night beat, muted by the silent switch."
                    : "A soft tick on each beat in this trace, muted by the silent switch.")
            }
        }
        if !haptic && !sound { parts.append("The cursor follows the beats in silence.") }
        caption = parts.joined(separator: " ")
    }
}

/// The R-R output mode on disk (`PhaseOutputMode.persistenceKey`). Until one is chosen it follows the app's sound and
/// haptics switches.
struct GooseRROutputStore: @unchecked Sendable {
    let defaults: UserDefaults?

    /// The sheet can be constructed before its environment is installed. Bind at load/save.
    static let launch = GooseRROutputStore(defaults: nil)

    @MainActor func resolved(in session: GooseStoreCoordinator) -> Self {
        defaults == nil ? session.rrOutput.store : self
    }

    func load(soundEnabled: Bool, hapticsEnabled: Bool) -> PhaseOutputMode {
        PhaseOutputMode(persistedValue: defaults?.string(forKey: PhaseOutputMode.persistenceKey),
                        fallback: PhaseOutputMode(soundEnabled: soundEnabled, hapticsEnabled: hapticsEnabled))
    }

    func save(_ mode: PhaseOutputMode) {
        defaults?.set(mode.rawValue, forKey: PhaseOutputMode.persistenceKey)
    }
}

@Observable
@MainActor
final class GooseRROutputSession {
    nonisolated init() {}
    var store: GooseRROutputStore = .launch
    var sampleChoice: PhaseOutputMode?
}

/// A sheet's live selection and the in-memory choice shared by sheets in one Sample session.
@MainActor
@Observable
final class GooseRROutputPreference {
    private let liveStore: () -> GooseRROutputStore
    private var liveChoice: PhaseOutputMode?

    init(liveStore: @escaping () -> GooseRROutputStore = { .launch }) {
        self.liveStore = liveStore
    }

    func load(source: GooseDataMode, session: GooseStoreCoordinator, soundEnabled: Bool, hapticsEnabled: Bool) -> PhaseOutputMode {
        if source == .live {
            return liveChoice ?? liveStore().resolved(in: session).load(soundEnabled: soundEnabled, hapticsEnabled: hapticsEnabled)
        }
        return session.rrOutput.sampleChoice ?? PhaseOutputMode(soundEnabled: soundEnabled, hapticsEnabled: hapticsEnabled)
    }

    func save(_ mode: PhaseOutputMode, source: GooseDataMode, session: GooseStoreCoordinator) {
        if source == .live {
            liveStore().resolved(in: session).save(mode)
            liveChoice = mode
        } else {
            session.rrOutput.sampleChoice = mode
        }
    }
}

extension PhaseOutputMode {
    var label: String {
        switch self {
        case .hapticAndPiezo: "Haptic + Piezo"
        case .hapticOnly: "Haptic"
        case .quiet: "Quiet"
        }
    }
}
