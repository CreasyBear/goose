import Foundation
import GooseAppState
import GooseBiohack
import Observation
import StrandCore
import WhoopStore

/// The owner's everyday settings, all in the App Group defaults (the app's own when there is no App Group).
struct GooseAppPrefs: Equatable, Sendable {
    var pureOled = false
    var highContrast = false
    var monoTint = false
    var soundEnabled = true
    var hapticsEnabled = true
    var demoMode = false
    /// Hide dose names on widgets and the Lock Screen (`GooseDosePrefs.hideCompoundNamesKey`); on by default.
    var hideDoseNames = true
    /// Hero numeral face (`5×7` dot-matrix default, tabular sans opt-in).
    var numeralStyle: GooseNumeralStyle = .dotMatrix

    var tabularNumerals: Bool {
        get { numeralStyle == .tabular }
        set { numeralStyle = newValue ? .tabular : .dotMatrix }
    }

    var dotMatrixNumerals: Bool {
        get { numeralStyle == .dotMatrix }
        set { numeralStyle = newValue ? .dotMatrix : .tabular }
    }

    private static let prefix = "goose.prefs."

    static let pureOledKey = prefix + "pure_oled"
    static let highContrastKey = prefix + "high_contrast"
    static let monoTintKey = prefix + "mono_tint"
    static let piezoSoundKey = prefix + "piezo_sound"
    static let piezoHapticsKey = prefix + "piezo_haptics"
    static let hideDoseNamesKey = prefix + "hide_dose_names"
    static let tabularNumeralsKey = prefix + "tabular_numerals"

    /// Canonical portable v2 preference keys (`DC-DUR-051..057`). Strictly excludes BLE safety gates, consent, and onboarding.
    static let portableV2Keys: [String] = [
        pureOledKey,
        highContrastKey,
        monoTintKey,
        piezoSoundKey,
        piezoHapticsKey,
        hideDoseNamesKey,
        tabularNumeralsKey,
    ]

    init() {}

    init(defaults: UserDefaults) {
        func flag(_ key: String, _ fallback: Bool) -> Bool { Self.strictBool(defaults.object(forKey: Self.prefix + key)) ?? fallback }
        pureOled = flag("pure_oled", false)
        highContrast = flag("high_contrast", false)
        monoTint = flag("mono_tint", false)
        soundEnabled = flag("piezo_sound", true)
        hapticsEnabled = flag("piezo_haptics", true)
        hideDoseNames = flag("hide_dose_names", true)
        numeralStyle = flag("tabular_numerals", false) ? .tabular : .dotMatrix
    }

    func save(to defaults: UserDefaults) {
        let values = ["pure_oled": pureOled, "high_contrast": highContrast, "mono_tint": monoTint, "piezo_sound": soundEnabled,
                      "piezo_haptics": hapticsEnabled, "hide_dose_names": hideDoseNames,
                      "tabular_numerals": numeralStyle == .tabular]
        for (key, value) in values { defaults.set(value, forKey: Self.prefix + key) }
    }

    /// Exports only explicitly set portable v2 `Bool` preferences, preserving explicit `false` (`DC-DUR-051..057`).
    static func exportPortableV2(from defaults: UserDefaults) -> [String: Bool] {
        var out: [String: Bool] = [:]
        for key in portableV2Keys {
            if let value = strictBool(defaults.object(forKey: key)) {
                out[key] = value
            }
        }
        return out
    }

    /// Applies portable v2 `Bool` preferences strictly (rejecting numeric/string surrogates) without copying local permissions.
    /// `goose.prefs.hide_dose_names` is also mirrored into `groupDefaults` so widget privacy stays synchronized (`DC-DUR-056`).
    @discardableResult
    static func applyPortableV2(
        _ values: [String: Any],
        to defaults: UserDefaults,
        groupDefaults: UserDefaults? = nil
    ) -> (applied: Set<String>, skipped: Set<String>) {
        var applied = Set<String>()
        var skipped = Set<String>()
        for key in portableV2Keys {
            guard let raw = values[key] else { continue }
            guard let boolValue = strictBool(raw) else {
                skipped.insert(key)
                continue
            }
            defaults.set(boolValue, forKey: key)
            if let groupDefaults, groupDefaults !== defaults {
                groupDefaults.set(boolValue, forKey: key)
            }
            applied.insert(key)
        }
        return (applied, skipped)
    }

    static func strictBool(_ raw: Any?) -> Bool? {
        guard let num = raw as? NSNumber, CFGetTypeID(num) == CFBooleanGetTypeID() else { return nil }
        return num.boolValue
    }
}

/// `@Observable` store owning persistent user preferences, BLE safety gates, theme derivation, and consent/onboarding state.
///
/// While sample data shows, the settings are the sample's own (`showSample`): every page reads and writes those, and they are
/// thrown away with it. Nothing has to be put back afterwards, because the user's were never written to.
@MainActor
@Observable
final class GoosePrefsStore {
    nonisolated static let demoLaunchArgument = "-GOOSE_DEMO_SEED"
    nonisolated static let tabularNumeralsLaunchArgument = "-GOOSE_TABULAR_NUMERALS"
    nonisolated static let termsVersion = GooseDosePrefs.termsVersion
    nonisolated private static let onboardingKey = "goose.onboardingCompleted"
    nonisolated private static let consentVersionKey = GooseDosePrefs.consentVersionKey

    /// The user's own settings in the App Group, which the widget reads too. Always these, also while sample data shows.
    let defaults: UserDefaults
    /// What the user's pages keep for themselves. A seeded launch (`GooseThreePatientBoot`) has settings of its own.
    @ObservationIgnored private let ownPages: UserDefaults
    /// The sample's settings while it shows.
    private var sampleSettings: UserDefaults?
    /// The settings that the pages show and change now, for `@AppStorage`: set once, on the root view (`GooseApp`). Code that is
    /// no view reads the same ones from `GoalPreferences.standard`. No page names `UserDefaults.standard`.
    var pageSettings: UserDefaults { sampleSettings ?? ownPages }
    let demoForcedByLaunch: Bool
    private let tabularByLaunch: Bool

    var prefs: GooseAppPrefs {
        didSet {
            guard prefs != oldValue, !reading else { return }
            if prefs.demoMode != oldValue.demoMode {
                onDemoModeChanged?()
                return
            }
            guard isSettled() else { return }
            prefs.save(to: sampleSettings ?? defaults)
            // A new palette only re-renders: nothing in a bundle depends on it, so it reloads nothing.
            if prefs.hideDoseNames != oldValue.hideDoseNames, sampleSettings == nil {
                onHideDoseNamesChanged?()
            }
        }
    }

    /// What the user lets Goose tell their strap. The strap asks what is saved (`GooseBleSafetyGates.current`), and goes on by it
    /// while sample data shows. The sample person has no strap and has allowed nothing, so a page shows both as off.
    var bleGates: GooseBleSafetyGates {
        didSet {
            if isSettled(), sampleSettings == nil, !reading, bleGates != oldValue {
                bleGates.save(to: defaults)
            }
        }
    }

    var theme: GooseSwiftUITheme { GooseSwiftUITheme(pureOled: prefs.pureOled, highContrast: prefs.highContrast) }
    private(set) var onboardingCompleted: Bool
    private(set) var consentAccepted: Bool

    @ObservationIgnored private var reading = false

    /// False while sample data opens or closes: nothing is saved then.
    @ObservationIgnored var isSettled: () -> Bool = { true }
    @ObservationIgnored var onDemoModeChanged: (() -> Void)?
    @ObservationIgnored var onHideDoseNamesChanged: (() -> Void)?

    init(arguments: [String] = CommandLine.arguments, defaults: UserDefaults, ownPages: UserDefaults = .standard) {
        self.defaults = defaults
        self.ownPages = ownPages
        onboardingCompleted = defaults.bool(forKey: Self.onboardingKey)
        consentAccepted = GooseDosePrefs.hasConsent(defaults)
        demoForcedByLaunch = arguments.contains(Self.demoLaunchArgument)
        let tabular = arguments.contains(Self.tabularNumeralsLaunchArgument)
        tabularByLaunch = tabular
        prefs = Self.own(defaults, tabular: tabular)
        bleGates = GooseBleSafetyGates(defaults: defaults)
        GoalPreferences.standard = ownPages
    }

    private static func own(_ defaults: UserDefaults, tabular: Bool) -> GooseAppPrefs {
        var own = GooseAppPrefs(defaults: defaults)
        if tabular { own.numeralStyle = .tabular }
        return own
    }

    /// Changes `prefs` or `bleGates` to what is stored, which is no change by the user and is not saved again.
    private func read(_ change: () -> Void) {
        reading = true
        change()
        reading = false
    }

    func acceptConsent(inSample: Bool) {
        guard !inSample, !consentAccepted else { return }
        defaults.set(Self.termsVersion, forKey: Self.consentVersionKey)
        consentAccepted = GooseDosePrefs.hasConsent(defaults)
    }

    func completeOnboarding(inSample: Bool) {
        guard !inSample, !onboardingCompleted else { return }
        defaults.set(true, forKey: Self.onboardingKey)
        onboardingCompleted = defaults.bool(forKey: Self.onboardingKey)
    }

    /// Reads the user's settings again, after a restored backup wrote them. Whether sample data was asked for stays.
    func reloadLivePrefsFromDefaults() {
        let hidden = prefs.hideDoseNames
        defer { if hidden != prefs.hideDoseNames { onHideDoseNamesChanged?() } }
        read {
            let asked = prefs.demoMode
            prefs = Self.own(defaults, tabular: tabularByLaunch)
            prefs.demoMode = asked
        }
    }

    /// Sample data was asked for and did not open.
    func withdrawSample() {
        read { prefs.demoMode = false }
    }

    /// From now on the pages show and change `settings`. `GooseSampleSession` has put the display settings of now into them, so
    /// the sample looks like the user's own app.
    func showSample(_ settings: UserDefaults) {
        sampleSettings = settings
        GoalPreferences.standard = settings
        read { bleGates = GooseBleSafetyGates() }
    }

    /// From now on the pages show and change the user's own settings again, as they were.
    func showOwn() {
        guard sampleSettings != nil else { return }
        sampleSettings = nil
        GoalPreferences.standard = ownPages
        read {
            let asked = prefs.demoMode
            prefs = Self.own(defaults, tabular: tabularByLaunch)
            prefs.demoMode = asked
            bleGates = GooseBleSafetyGates(defaults: defaults)
        }
    }

    /// The settings suite a launch uses: the app's own, or a Debug UI test's cold install.
    nonisolated static var launchDefaults: UserDefaults {
        #if DEBUG
        if let cold = GooseUITestColdStart.current { return cold.defaults }
        if let storeDir = WidgetSnapshot.uiTestStoreDirectory() {
            let key = storeDir.lastPathComponent.filter { $0.isLetter || $0.isNumber || $0 == "-" }
            if !key.isEmpty, let defaults = UserDefaults(suiteName: "goose.uitest.store.\(key)") {
                return defaults
            }
        }
        #endif
        return WidgetSnapshot.sharedDefaults()
    }
}
