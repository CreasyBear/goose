import Foundation

/// Output channels for R-R playback. The raw strings are the persisted and Codable representation.
public enum PhaseOutputMode: String, Codable, CaseIterable, Sendable {
    case hapticAndPiezo
    case hapticOnly
    case quiet

    public static let persistenceKey = "goose.prefs.phase_output_mode"

    public init(persistedValue: String?, fallback: Self = .hapticAndPiezo) {
        self = persistedValue.flatMap(Self.init(rawValue:)) ?? fallback
    }

    /// Exports the persisted portable v2 mode only when explicitly stored and valid (`DC-DUR-049`).
    public static func exportPortable(from defaults: UserDefaults) -> String? {
        guard let raw = defaults.object(forKey: persistenceKey) as? String,
              let mode = Self(rawValue: raw) else { return nil }
        return mode.rawValue
    }

    /// Validates and applies an optional portable v2 mode without overwriting existing state on malformed input (`DC-DUR-049`).
    @discardableResult
    public static func applyPortable(_ raw: Any?, to defaults: UserDefaults) -> Bool {
        guard let text = raw as? String, let mode = Self(rawValue: text) else { return false }
        defaults.set(mode.rawValue, forKey: persistenceKey)
        return true
    }

    public init(soundEnabled: Bool, hapticsEnabled: Bool) {
        if soundEnabled {
            self = .hapticAndPiezo
        } else {
            self = hapticsEnabled ? .hapticOnly : .quiet
        }
    }

    public var soundEnabled: Bool { self == .hapticAndPiezo }
    public var hapticsEnabled: Bool { self != .quiet }

    public var next: Self {
        switch self {
        case .hapticAndPiezo: .hapticOnly
        case .hapticOnly: .quiet
        case .quiet: .hapticAndPiezo
        }
    }
}
